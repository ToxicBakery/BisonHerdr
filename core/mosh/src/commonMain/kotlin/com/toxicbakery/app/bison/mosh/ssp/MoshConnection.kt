package com.toxicbakery.app.bison.mosh.ssp

import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.mosh.wire.HostEvent
import com.toxicbakery.app.bison.mosh.wire.MoshCipher
import com.toxicbakery.app.bison.mosh.wire.MoshKey
import com.toxicbakery.app.bison.mosh.wire.UserEvent
import com.toxicbakery.logging.Arbor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** The result of [MoshConnection.awaitConnected]. */
sealed interface MoshConnectResult {
    /** The server replied with an authentic datagram. */
    data class Connected(val firstRttMs: Long?) : MoshConnectResult

    /** No authentic reply came within the timeout. */
    data class TimedOut(val reason: String) : MoshConnectResult

    /** The connection closed before an authentic reply came. */
    data object Closed : MoshConnectResult
}

/**
 * The coroutine event loop over [SspTransport] and a [DatagramPort] for one Mosh session (decision 4 and decision 6).
 *
 * One coroutine owns [SspTransport], so the state machine never runs on two threads at the same time. The loop
 * selects on received datagrams from [port], commands from callers, and the next timer deadline of [SspTransport].
 *
 * - [roam] opens a new local socket while it keeps the sequence counter of the session. While parked, it defers the
 *   socket change until the next unpark or wake.
 * - [park] stops all sends so the session sends zero datagrams in the background. A new user event while parked
 *   wakes the session on a new socket until the server acknowledges it (or echoes it when requested), bounded by
 *   [wakeTimeout], and then parks again.
 * - [refresh] performs the recovery resize of decision 3: it sends a resize to one row less, waits until the host
 *   diff confirms that size, and then sends the target size in a new user state so the server sends a full paint.
 */
class MoshConnection<S>(
    private val port: DatagramPort,
    cipher: MoshCipher,
    initialState: S,
    initialColumns: Int,
    initialRows: Int,
    scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val wakeTimeout: Duration = DEFAULT_WAKE_TIMEOUT,
    maxHostStates: Int = HostStateStore.MAX_STATES,
    applyEvents: (state: S, events: List<HostEvent>) -> S,
) : AutoCloseable {

    private class TrackedState<S>(val value: S, val columns: Int, val rows: Int)

    private data class PendingRefresh(
        val probeColumns: Int,
        val probeRows: Int,
        val targetColumns: Int,
        val targetRows: Int,
        val probeEventIndex: Long,
    )

    private sealed interface ParkState {
        data object Active : ParkState
        data object Parked : ParkState
        data class Waking(
            val targetEventIndex: Long,
            val waitForEchoAck: Boolean,
            val deadlineMs: Long,
        ) : ParkState
    }

    private sealed interface Command {
        class Push(
            val event: UserEvent,
            val waitForEchoAck: Boolean,
            val updateTargetSize: Boolean,
            val result: CompletableDeferred<Long?>,
        ) : Command

        class Roam(val done: CompletableDeferred<Unit>) : Command
        class Park(val parked: Boolean, val done: CompletableDeferred<Unit>) : Command
        class Refresh(val done: CompletableDeferred<Unit>) : Command
    }

    private val startMark: TimeMark = timeSource.markNow()

    private val hostStore = HostStateStore(
        initial = TrackedState(initialState, MoshScreen.INITIAL_COLUMNS, MoshScreen.INITIAL_ROWS),
        maxStates = maxHostStates,
    ) { tracked, events ->
        var cols = tracked.columns
        var rows = tracked.rows
        for (event in events) {
            if (event is HostEvent.Resize) {
                cols = event.columns
                rows = event.rows
            }
        }
        TrackedState(applyEvents(tracked.value, events), cols, rows)
    }

    private val transport = SspTransport(
        cipher = cipher,
        hostStates = hostStore,
        startMs = 0L,
    )

    private val commands = Channel<Command>(Channel.UNLIMITED)

    private var targetColumns: Int = initialColumns
    private var targetRows: Int = initialRows
    private var parkState: ParkState = ParkState.Active
    private var pendingRefresh: PendingRefresh? = null

    private val _hostState = MutableStateFlow(initialState)

    /** The newest host state received from the server. */
    val hostState: StateFlow<S> = _hostState.asStateFlow()

    private val _hostStateNumber = MutableStateFlow(0uL)

    /** The state number of the newest host state received from the server. */
    val hostStateNumber: StateFlow<ULong> = _hostStateNumber.asStateFlow()

    private val _echoAck = MutableStateFlow(0uL)

    /** The echo ack of the newest host state: the newest user state that the application got (wire fact 15). */
    val echoAck: StateFlow<ULong> = _echoAck.asStateFlow()

    private val _acknowledgedState = MutableStateFlow(0uL)

    /** The newest user state number that the server acknowledged. */
    val acknowledgedState: StateFlow<ULong> = _acknowledgedState.asStateFlow()

    private val _pushedEventCount = MutableStateFlow(0L)

    /** The count of user events pushed into the user stream. */
    val pushedEventCount: StateFlow<Long> = _pushedEventCount.asStateFlow()

    private val _acknowledgedEventCount = MutableStateFlow(0L)

    /** The count of user events that the server acknowledged. */
    val acknowledgedEventCount: StateFlow<Long> = _acknowledgedEventCount.asStateFlow()

    private val _echoedEventCount = MutableStateFlow(0L)

    /** The count of user events that the application on the server got. */
    val echoedEventCount: StateFlow<Long> = _echoedEventCount.asStateFlow()

    private val _rttSamples = MutableSharedFlow<Long>(
        extraBufferCapacity = RTT_SAMPLE_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Each measured RTT sample in milliseconds. */
    val rttSamples: SharedFlow<Long> = _rttSamples.asSharedFlow()

    private val _smoothedRttMs = MutableStateFlow<Long?>(null)

    /** The smoothed RTT in milliseconds, or null before the first sample. */
    val smoothedRttMs: StateFlow<Long?> = _smoothedRttMs.asStateFlow()

    private val _lastContactAtMs = MutableStateFlow<Long?>(null)

    /** The monotonic time in milliseconds since connection start of the newest authentic datagram, or null. */
    val lastContactAtMs: StateFlow<Long?> = _lastContactAtMs.asStateFlow()

    private val _lastContactMark = MutableStateFlow<TimeMark?>(null)

    /** The [TimeMark] of the newest authentic datagram, or null before the first authentic datagram. */
    val lastContactMark: StateFlow<TimeMark?> = _lastContactMark.asStateFlow()

    private val _authenticDatagramCount = MutableStateFlow(0L)

    /** The count of authentic datagrams that this connection received from the server. */
    val authenticDatagramCount: StateFlow<Long> = _authenticDatagramCount.asStateFlow()

    private val _lastRoamSendMark = MutableStateFlow<TimeMark?>(null)

    /** The [TimeMark] of the first datagram that went out on the newest socket after a roam or unpark, or null. */
    val lastRoamSendMark: StateFlow<TimeMark?> = _lastRoamSendMark.asStateFlow()

    private val _isEnded = MutableStateFlow(false)

    /** True after the server sends the end state (`2^64 - 1`). */
    val isEnded: StateFlow<Boolean> = _isEnded.asStateFlow()

    private val _isParked = MutableStateFlow(false)

    /** True while the session is parked, also during a wake for a single user state. */
    val isParked: StateFlow<Boolean> = _isParked.asStateFlow()

    private val _isWaking = MutableStateFlow(false)

    /** True while a parked session sends a single user state and waits for confirmation. */
    val isWaking: StateFlow<Boolean> = _isWaking.asStateFlow()

    private val _wakeTimedOut = MutableStateFlow(false)

    /** True after a wake from park hit [wakeTimeout] without confirmation (decision 6, R10). */
    val wakeTimedOut: StateFlow<Boolean> = _wakeTimedOut.asStateFlow()

    private val _sentDatagramCount = MutableStateFlow(0L)

    /** The count of datagrams sealed and sent by this connection. */
    val sentDatagramCount: StateFlow<Long> = _sentDatagramCount.asStateFlow()

    private val _isClosed = MutableStateFlow(false)

    /** True after [close] stops the connection. */
    val isClosed: Boolean get() = _isClosed.value

    private val loopJob: Job

    init {
        require(initialColumns >= 1 && initialRows >= 1) {
            "The initial size ${initialColumns}x$initialRows is not valid."
        }
        require(!wakeTimeout.isNegative()) {
            "The wake timeout $wakeTimeout is negative."
        }
        transport.push(UserEvent.Resize(initialColumns, initialRows))
        _pushedEventCount.value = transport.userStream.pushedCount
        loopJob = scope.launch { runLoop() }
    }

    /**
     * Waits up to [timeout] for the first authentic datagram from the server (decision 1 and decision 6).
     *
     * Closes the connection when [timeout] ends with no authentic reply.
     */
    suspend fun awaitConnected(timeout: Duration = CONNECT_TIMEOUT): MoshConnectResult {
        val result = withTimeoutOrNull(timeout) {
            combine(_lastContactAtMs, _isClosed) { contact, closed ->
                when {
                    contact != null -> MoshConnectResult.Connected(_smoothedRttMs.value)
                    closed -> MoshConnectResult.Closed
                    else -> null
                }
            }.first { outcome -> outcome != null }
        }
        if (result != null) return result
        close()
        return MoshConnectResult.TimedOut(timeoutReason(port.remoteAddress, timeout))
    }

    /**
     * Queues key [bytes] for delivery to the server. Returns the event index in the user stream, or null when the
     * session ended or closed.
     *
     * When the session is parked, this call wakes it on a new socket until the server acknowledges the event (or
     * echoes it when [waitForEchoAck] is true), up to [wakeTimeout], and then parks it again.
     */
    suspend fun sendKeys(bytes: ByteArray, waitForEchoAck: Boolean = false): Long? {
        if (_isClosed.value || _isEnded.value) return null
        val deferred = CompletableDeferred<Long?>()
        val command = Command.Push(
            event = UserEvent.Keys(bytes.copyOf()),
            waitForEchoAck = waitForEchoAck,
            updateTargetSize = false,
            result = deferred,
        )
        if (!commands.trySend(command).isSuccess) return null
        return deferred.await()
    }

    /**
     * Queues a terminal resize to [columns] by [rows]. Returns the event index in the user stream, or null when the
     * session ended or closed.
     */
    suspend fun resize(columns: Int, rows: Int): Long? {
        require(columns >= 1 && rows >= 1) { "The size ${columns}x$rows is not valid." }
        if (_isClosed.value || _isEnded.value) return null
        val deferred = CompletableDeferred<Long?>()
        val command = Command.Push(
            event = UserEvent.Resize(columns, rows),
            waitForEchoAck = false,
            updateTargetSize = true,
            result = deferred,
        )
        if (!commands.trySend(command).isSuccess) return null
        return deferred.await()
    }

    /**
     * Opens a new local socket with the same sequence counter and sends a datagram at once. When the session is
     * parked (and not in a wake), defers the socket change until the next unpark or wake.
     */
    suspend fun roam() {
        if (_isClosed.value || _isEnded.value) return
        val done = CompletableDeferred<Unit>()
        if (!commands.trySend(Command.Roam(done)).isSuccess) return
        done.await()
    }

    /**
     * Parks or unparks the session. While [parked] is true, the connection sends no datagrams. When [parked] becomes
     * false, the connection opens a new socket and sends one datagram at once.
     */
    suspend fun park(parked: Boolean) {
        if (_isClosed.value || _isEnded.value) return
        val done = CompletableDeferred<Unit>()
        if (!commands.trySend(Command.Park(parked, done)).isSuccess) return
        done.await()
    }

    /**
     * Triggers the recovery resize of decision 3: sends a resize to one row less, waits for the host diff to confirm
     * that size, and then sends the target size in a new user state so the server sends a full paint.
     */
    suspend fun refresh() {
        if (_isClosed.value || _isEnded.value) return
        val done = CompletableDeferred<Unit>()
        if (!commands.trySend(Command.Refresh(done)).isSuccess) return
        done.await()
    }

    override fun close() {
        if (_isClosed.value) return
        _isClosed.value = true
        commands.close()
        loopJob.cancel()
        port.close()
        drainPendingCommandsOnClose()
    }

    private fun nowMs(): Long = startMark.elapsedNow().inWholeMilliseconds

    private suspend fun runLoop() {
        try {
            pollAndSend()
            while (!_isClosed.value) {
                awaitNextEvent()
                if (!_isClosed.value) {
                    pollAndSend()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            _isClosed.value = true
            commands.close()
            port.close()
            drainPendingCommandsOnClose()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitNextEvent() {
        val timeoutMs = nextTimeoutDelayMs()
        select<Unit> {
            commands.onReceiveCatching { result ->
                val command = result.getOrNull() ?: run {
                    _isClosed.value = true
                    return@onReceiveCatching
                }
                handleCommand(command)
            }
            port.incoming.onReceiveCatching { result ->
                val packet = result.getOrNull() ?: run {
                    _isClosed.value = true
                    return@onReceiveCatching
                }
                handleIncoming(packet)
                drainIncomingBatch()
            }
            if (timeoutMs != null) {
                onTimeout(timeoutMs) {
                    // The loop calls pollAndSend right after select returns.
                }
            }
        }
    }

    private fun drainIncomingBatch() {
        var count = 0
        while (count < MAX_INCOMING_BATCH && !_isClosed.value && !transport.isEnded) {
            val next = port.incoming.tryReceive()
            if (next.isClosed) {
                _isClosed.value = true
                break
            }
            val packet = next.getOrNull() ?: break
            handleIncoming(packet)
            count++
        }
    }

    private fun handleIncoming(packet: ByteArray) {
        val now = nowMs()
        val previousContact = transport.lastContactAtMs
        val result = transport.receive(packet, now)
        if (!result.isAuthentic) return
        result.rttSampleMs?.let { sample ->
            _smoothedRttMs.value = transport.smoothedRttMs
            _rttSamples.tryEmit(sample)
        }
        publishTransportProgress()
        maybeCompleteRefresh()
        maybeFinishWake()
        // Publish contact mark before datagram count so observers read the fresh mark.
        if (transport.lastContactAtMs != previousContact) {
            _lastContactMark.value = timeSource.markNow()
            _lastContactAtMs.value = transport.lastContactAtMs
        }
        _authenticDatagramCount.value += 1L
    }

    private suspend fun handleCommand(command: Command) {
        when (command) {
            is Command.Push -> {
                var eventIndex: Long? = null
                try {
                    eventIndex = handlePush(command)
                } finally {
                    command.result.complete(eventIndex)
                }
            }
            is Command.Roam -> try {
                handleRoam()
            } finally {
                command.done.complete(Unit)
            }
            is Command.Park -> try {
                handlePark(command.parked)
            } finally {
                command.done.complete(Unit)
            }
            is Command.Refresh -> try {
                handleRefresh()
            } finally {
                command.done.complete(Unit)
            }
        }
    }

    private suspend fun handlePush(command: Command.Push): Long? {
        if (transport.isEnded || _isClosed.value) return null
        if (command.updateTargetSize && command.event is UserEvent.Resize) {
            targetColumns = command.event.columns
            targetRows = command.event.rows
            pendingRefresh = null
        }
        val eventIndex = transport.push(command.event)
        _pushedEventCount.value = transport.userStream.pushedCount
        startOrExtendWakeIfParked(eventIndex, command.waitForEchoAck)
        return eventIndex
    }

    private suspend fun handleRoam() {
        if (transport.isEnded || _isClosed.value) return
        when (parkState) {
            // A parked session changes its socket at the next unpark or wake (decision 6).
            ParkState.Parked -> Unit
            ParkState.Active, is ParkState.Waking -> roamNow()
        }
    }

    private suspend fun handlePark(parked: Boolean) {
        if (transport.isEnded || _isClosed.value) return
        if (parked) {
            parkState = ParkState.Parked
            _isParked.value = true
            _isWaking.value = false
            return
        }
        if (parkState == ParkState.Active) return
        parkState = ParkState.Active
        _isParked.value = false
        _isWaking.value = false
        roamNow()
    }

    private suspend fun handleRefresh() {
        if (transport.isEnded || _isClosed.value) return
        val existing = pendingRefresh
        if (existing != null && existing.targetColumns == targetColumns && existing.targetRows == targetRows) {
            return
        }
        val probeRows = if (targetRows > 1) targetRows - 1 else targetRows + 1
        val probeColumns = targetColumns
        val probeIndex = transport.push(UserEvent.Resize(probeColumns, probeRows))
        _pushedEventCount.value = transport.userStream.pushedCount
        pendingRefresh = PendingRefresh(
            probeColumns = probeColumns,
            probeRows = probeRows,
            targetColumns = targetColumns,
            targetRows = targetRows,
            probeEventIndex = probeIndex,
        )
        startOrExtendWakeIfParked(probeIndex, waitForEchoAck = false)
    }

    private suspend fun startOrExtendWakeIfParked(targetEventIndex: Long, waitForEchoAck: Boolean) {
        val now = nowMs()
        val deadlineMs = now + wakeTimeout.inWholeMilliseconds
        when (val current = parkState) {
            ParkState.Active -> Unit
            ParkState.Parked -> {
                parkState = ParkState.Waking(
                    targetEventIndex = targetEventIndex,
                    waitForEchoAck = waitForEchoAck,
                    deadlineMs = deadlineMs,
                )
                _isWaking.value = true
                roamNow()
            }
            is ParkState.Waking -> {
                parkState = ParkState.Waking(
                    targetEventIndex = maxOf(current.targetEventIndex, targetEventIndex),
                    waitForEchoAck = current.waitForEchoAck || waitForEchoAck,
                    deadlineMs = maxOf(current.deadlineMs, deadlineMs),
                )
                _isWaking.value = true
            }
        }
    }

    private fun maybeCompleteRefresh() {
        val pending = pendingRefresh ?: return
        if (transport.isEnded) {
            pendingRefresh = null
            return
        }
        val newest = hostStore.newest.state
        val confirmed = transport.userStream.acknowledgedCount >= pending.probeEventIndex &&
            newest.columns == pending.probeColumns &&
            newest.rows == pending.probeRows
        if (!confirmed) return
        pendingRefresh = null
        val restoreIndex = transport.push(UserEvent.Resize(pending.targetColumns, pending.targetRows))
        _pushedEventCount.value = transport.userStream.pushedCount
        val current = parkState
        if (current is ParkState.Waking) {
            parkState = current.copy(targetEventIndex = maxOf(current.targetEventIndex, restoreIndex))
        }
    }

    private fun maybeFinishWake() {
        val waking = parkState as? ParkState.Waking ?: return
        val reached = if (waking.waitForEchoAck) {
            transport.userStream.echoedCount >= waking.targetEventIndex
        } else {
            transport.userStream.acknowledgedCount >= waking.targetEventIndex
        }
        if (reached) {
            parkState = ParkState.Parked
            _isWaking.value = false
        }
    }

    private suspend fun pollAndSend() {
        val now = nowMs()
        when (val current = parkState) {
            ParkState.Parked -> return
            is ParkState.Waking -> {
                maybeFinishWake()
                if (parkState is ParkState.Parked) return
                if (now >= current.deadlineMs) {
                    parkState = ParkState.Parked
                    _isWaking.value = false
                    _wakeTimedOut.value = true
                    return
                }
            }
            ParkState.Active -> {
                if (transport.isRoamDue(now)) {
                    roamNow()
                    return
                }
            }
        }
        val packets = transport.poll(now)
        sendAll(packets)
    }

    private suspend fun roamNow() {
        reopenSocketQuietly()
        val now = nowMs()
        transport.onRoamed(now)
        val packets = transport.poll(now)
        if (packets.isNotEmpty()) {
            val sendMark = timeSource.markNow()
            sendAll(packets)
            _lastRoamSendMark.value = sendMark
        }
    }

    private suspend fun sendAll(packets: List<ByteArray>) {
        if (packets.isEmpty()) return
        for (packet in packets) {
            if (_isClosed.value) return
            port.send(packet)
        }
        _sentDatagramCount.value = transport.sentDatagramCount
    }

    private suspend fun reopenSocketQuietly() {
        try {
            port.reopen()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DatagramPortException) {
            log.w(error) { "Could not open a new UDP socket for ${port.remoteAddress}." }
        }
    }

    private fun nextTimeoutDelayMs(): Long? {
        val now = nowMs()
        return when (val current = parkState) {
            ParkState.Parked -> null
            ParkState.Active -> {
                val deadline = transport.nextDeadlineMs(now)
                if (deadline == Long.MAX_VALUE) null else (deadline - now).coerceAtLeast(0L)
            }
            is ParkState.Waking -> {
                val sspDeadline = transport.nextDeadlineMs(now)
                val deadline = minOf(sspDeadline, current.deadlineMs)
                (deadline - now).coerceAtLeast(0L)
            }
        }
    }

    private fun publishTransportProgress() {
        val newest = hostStore.newest
        _hostState.value = newest.state.value
        _hostStateNumber.value = newest.number
        _echoAck.value = newest.echoAck
        _acknowledgedState.value = transport.userStream.acknowledgedState
        _acknowledgedEventCount.value = transport.userStream.acknowledgedCount
        _echoedEventCount.value = transport.userStream.echoedCount
        if (transport.isEnded) {
            _isEnded.value = true
        }
    }

    private fun drainPendingCommandsOnClose() {
        while (true) {
            val command = commands.tryReceive().getOrNull() ?: break
            when (command) {
                is Command.Push -> command.result.complete(null)
                is Command.Roam -> command.done.complete(Unit)
                is Command.Park -> command.done.complete(Unit)
                is Command.Refresh -> command.done.complete(Unit)
            }
        }
    }

    companion object {
        /** The default handshake wait before the client treats UDP as blocked (decision 1 and decision 6). */
        val CONNECT_TIMEOUT: Duration = 3.seconds

        /** The default limit for a wake of a parked session (decision 6, R10). */
        val DEFAULT_WAKE_TIMEOUT: Duration = 10.seconds

        private const val RTT_SAMPLE_BUFFER_CAPACITY = 64
        private const val MAX_INCOMING_BATCH = 64
        private val log = Arbor.tag("MoshConnection")

        /**
         * Opens a [MoshConnection] whose host state is a [MoshScreen] driven by [terminal].
         */
        fun open(
            port: DatagramPort,
            key: MoshKey,
            initialColumns: Int,
            initialRows: Int,
            scope: CoroutineScope,
            terminal: MoshTerminal = MoshTerminal(),
            timeSource: TimeSource = TimeSource.Monotonic,
            wakeTimeout: Duration = DEFAULT_WAKE_TIMEOUT,
            maxHostStates: Int = HostStateStore.MAX_STATES,
        ): MoshConnection<MoshScreen> = MoshConnection(
            port = port,
            cipher = MoshCipher(key),
            initialState = MoshScreen.INITIAL,
            initialColumns = initialColumns,
            initialRows = initialRows,
            scope = scope,
            timeSource = timeSource,
            wakeTimeout = wakeTimeout,
            maxHostStates = maxHostStates,
            applyEvents = terminal::apply,
        )

        internal fun timeoutReason(remoteAddress: String, timeout: Duration): String {
            val seconds = timeout.inWholeSeconds
            val label = if (seconds > 0 && seconds * 1000L == timeout.inWholeMilliseconds) {
                "$seconds s"
            } else {
                "${timeout.inWholeMilliseconds} ms"
            }
            return "No UDP reply from $remoteAddress in $label. The network can block UDP."
        }
    }
}
