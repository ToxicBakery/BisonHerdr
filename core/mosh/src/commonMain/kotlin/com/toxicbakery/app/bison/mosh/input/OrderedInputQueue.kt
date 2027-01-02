package com.toxicbakery.app.bison.mosh.input

import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrLimits
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The state of the SSH control lane used by [OrderedInputQueue] to route SSH-class input (decision 5 and decision 6).
 */
enum class SshLaneState {
    Live,
    Dormant,
    LossHold,
    NetworkSettle,
    Reconnecting,
    NeedsLogin,
    Failed,
    Stopped,
}

/**
 * Outcome of one single-shot SSH call on the input lane (decision 5).
 *
 * The SSH call path never retries on a new worker and never uses a one-shot fallback channel.
 */
sealed interface SshCallResult {
    /** The call wrote to the input lane and Herdr returned an accepted reply. */
    data object Success : SshCallResult

    /** The call waited for the input lane lock past its deadline before writing. */
    data object LockWaitTimedOut : SshCallResult

    /** The call failed before writing anything to the SSH lane (for example `SessionUnavailableException`). */
    data class FailedBeforeWrite(val reason: String? = null) : SshCallResult

    /** The call wrote to the lane, and Herdr returned an error reply (for example `invalid_key`) with no effect. */
    data class ErrorReply(val reason: String? = null) : SshCallResult

    /** The call wrote to the lane, and `remote-api-bridge` returned an empty reply. */
    data object EmptyReply : SshCallResult

    /** The call wrote to the lane, and the reply deadline passed. The queue never sends a written call again. */
    data object ReplyTimedOut : SshCallResult
}

/**
 * The Mosh session interface consumed by [OrderedInputQueue].
 */
interface MoshInputSink {
    /** The newest screen modes of this Mosh session, used to classify mouse events. */
    val screenModes: ScreenModes

    /** The smoothed RTT in milliseconds, or null before the first RTT sample. */
    val smoothedRttMs: Long?

    /** The count of user events acknowledged by `mosh-server`. */
    val acknowledgedEventCount: StateFlow<Long>

    /** The count of user events confirmed by the server echo ack (wire fact 15). */
    val echoedEventCount: StateFlow<Long>

    /** True after the server sent the end state (`2^64 - 1`). */
    val isEnded: StateFlow<Boolean>

    /**
     * Queues [bytes] into the Mosh user stream and returns the event index in the stream, or null when the session
     * ended or closed.
     */
    suspend fun sendKeys(bytes: ByteArray, waitForEchoAck: Boolean = false): Long?

    /**
     * When the session is parked, waits until [eventIndex] is acknowledged within the wake limit (R10).
     * Returns true when unparked or when the wake succeeded; returns false when the wake limit passed.
     */
    suspend fun awaitDeliveredIfParked(eventIndex: Long): Boolean = true
}

/**
 * Adapts a [MoshConnection] of [MoshScreen] to [MoshInputSink].
 */
class MoshConnectionInputSink(
    private val connection: MoshConnection<MoshScreen>,
) : MoshInputSink {
    override val screenModes: ScreenModes get() = connection.hostState.value.modes
    override val smoothedRttMs: Long? get() = connection.smoothedRttMs.value
    override val acknowledgedEventCount: StateFlow<Long> get() = connection.acknowledgedEventCount
    override val echoedEventCount: StateFlow<Long> get() = connection.echoedEventCount
    override val isEnded: StateFlow<Boolean> get() = connection.isEnded

    override suspend fun sendKeys(bytes: ByteArray, waitForEchoAck: Boolean): Long? =
        connection.sendKeys(bytes, waitForEchoAck)
}

/**
 * The single-shot SSH call interface consumed by [OrderedInputQueue] (decision 5).
 */
interface SshInputCaller {
    /** Returns the current [SshLaneState] of the machine. */
    fun laneState(): SshLaneState

    /** Requests a control-lane reconnect. Called only when an SSH key meets [SshLaneState.Dormant]. */
    fun requestReconnect()

    /**
     * Called when an SSH call passes its reply deadline after the write.
     *
     * Closes the input worker so the blocked read ends. When [inLiveState] is true, starts the control-lane liveness
     * check. In any other state, starts no reconnect.
     */
    fun onWriteDeadlineExceeded(inLiveState: Boolean)

    /** Sends [keys] with `pane.send_keys` on the single-shot input lane. */
    suspend fun sendKeys(
        paneId: String,
        keys: List<String>,
        lockWaitDeadlineMs: Long,
        replyDeadlineMs: Long,
    ): SshCallResult

    /** Sends [text] with `pane.send_input` and `keys: []` on the single-shot input lane. */
    suspend fun sendLargePaste(
        paneId: String,
        text: String,
        lockWaitDeadlineMs: Long,
        replyDeadlineMs: Long,
    ): SshCallResult

    /** Sends one held [event] over SSH on the single-shot path when the pane is not on Mosh. */
    suspend fun sendFallbackInput(
        paneId: String,
        event: ClientPaneInputEvent,
    ): SshCallResult

    /** Sends a composer prompt ([text] then Enter) over SSH on the single-shot path when the pane is not on Mosh. */
    suspend fun sendFallbackComposerPrompt(
        paneId: String,
        text: String,
    ): SshCallResult
}

/** Outcome of [OrderedInputQueue.enqueueInputAndWait]. */
enum class InputDeliveryOutcome {
    /** The input went out (and was acknowledged if the session was parked). */
    Sent,

    /** A paste exceeded `HerdrLimits.MAX_REQUEST_BYTES` and was refused before send. */
    Refused,

    /** A parked session wake passed its 10 s limit without server acknowledgment (R10). */
    WakeTimedOut,

    /** The queue closed or the send failed. */
    Failed,
}

/** Outcome of [OrderedInputQueue.enqueueComposerSubmitAndWait]. */
enum class ComposerSubmitOutcome {
    /** Both the paste and its held Enter went out (and were acknowledged if parked). */
    Sent,

    /** The prompt exceeded the request limit, failed to paste, or its held Enter was dropped (R2, R9). */
    PromptNotSent,

    /** A parked session wake passed its 10 s limit without server acknowledgment (R10). */
    WakeTimedOut,
}

/**
 * Diagnostic and UI feedback events emitted by [OrderedInputQueue].
 */
sealed interface OrderedInputEvent {
    /** A paste was refused before send because its JSON line exceeded [HerdrLimits.MAX_REQUEST_BYTES] (R7). */
    data class PasteRefused(val paneId: String, val requestBytes: Int, val reason: String) : OrderedInputEvent

    /** A large paste over SSH did not arrive or could not go out. */
    data class PasteFailed(val paneId: String, val reason: String) : OrderedInputEvent

    /** A composer prompt or inline reply was refused or its held Enter was dropped (R2, R9, R10). */
    data class PromptNotSent(val paneId: String, val reason: String, val countedUnconfirmed: Boolean) : OrderedInputEvent
}

/**
 * Per-pane ordered input queue with the Mosh/SSH order barrier, single-shot SSH call rules, composer submit rule,
 * detach item, and session transition handling (decision 5).
 *
 * One processor coroutine drains items in FIFO order:
 * - A Mosh key goes into the Mosh user stream at once when no SSH key, held composer Enter, or detach is ahead.
 * - Consecutive SSH keys merge into one `pane.send_keys` call; non-adjacent SSH keys stay separate ("Up, x, Down").
 * - Before an SSH key or SSH large paste, the queue waits for an echo ack of `S` (the newest Mosh event index), plus
 *   200 ms when `S` ends with a lone ESC or holds a paste.
 * - When the server acknowledges `S` with no echo ack in 1 s, the barrier proceeds as if the echo ack arrived.
 * - When the server does not acknowledge `S` in 1 s from the first send of `S`, an SSH key goes over Mosh in CSI
 *   form (R5 case 1), and a large paste is refused so the queue releases.
 * - While the SSH lane is not [SshLaneState.Live], or after a write deadline until [onControlLaneVerified] runs (R5
 *   case 4), SSH keys go over Mosh in CSI form. Only [SshLaneState.Dormant] calls [SshInputCaller.requestReconnect]
 *   (R6, R8).
 * - A composer submit up to 128 KiB sends the paste as one Mosh state, holds later input, and sends `\r` 300 ms
 *   after the echo ack (or 1 s after ack + 300 ms), bounded by 10 s from first send. On a D4 switch, fallback,
 *   session end, session stop, or wake timeout, the queue drops the held `\r` even after server ack, increments
 *   [notConfirmedCount], and emits [OrderedInputEvent.PromptNotSent] (R9, R10).
 * - A detach item sends `0x02 q` (skipping the `0x02` rule), waits up to 2 s for the end state, and routes later
 *   input over SSH.
 */
class OrderedInputQueue(
    val paneId: String,
    private val sshCaller: SshInputCaller,
    scope: CoroutineScope,
    initialSink: MoshInputSink? = null,
    startInSshFallback: Boolean = false,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val composerEnterLimitMs: Long = COMPOSER_ENTER_LIMIT_MS,
    private val onEvent: ((OrderedInputEvent) -> Unit)? = null,
) : AutoCloseable {

    private sealed interface SessionMode {
        /** Session is starting, restarting, or waiting for the attach check; input stays queued. */
        data object Starting : SessionMode

        /** Session is attached to [sink]; [generation] changes on every transition to cancel active waits. */
        data class Attached(val sink: MoshInputSink, val generation: Long) : SessionMode

        /** Pane uses SSH single-shot input (fallback to `pane.read`, after D4, or after detach). */
        data object SshOnly : SessionMode

        /** Queue closed; no further items run. */
        data object Closed : SessionMode
    }

    private sealed interface QueueItem {
        data class Input(
            val event: ClientPaneInputEvent,
            val done: CompletableDeferred<InputDeliveryOutcome>? = null,
        ) : QueueItem

        data class ComposerSubmit(
            val text: String,
            val done: CompletableDeferred<ComposerSubmitOutcome>? = null,
        ) : QueueItem

        data class Detach(
            val waitTimeoutMs: Long,
            val done: CompletableDeferred<Boolean>? = null,
        ) : QueueItem
    }

    private enum class BarrierOutcome {
        Ready,
        AckTimedOut,
        Aborted,
    }

    private val startMark: TimeMark = timeSource.markNow()
    private var nextGeneration: Long = 1L

    private val initialMode: SessionMode = when {
        initialSink != null -> SessionMode.Attached(initialSink, nextGeneration++)
        startInSshFallback -> SessionMode.SshOnly
        else -> SessionMode.Starting
    }

    private val sessionMode = MutableStateFlow(initialMode)
    private val incoming = Channel<QueueItem>(Channel.UNLIMITED)
    private val pending = ArrayDeque<QueueItem>()

    private val _events = MutableSharedFlow<OrderedInputEvent>(
        extraBufferCapacity = EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Diagnostic and UI events emitted by this queue. */
    val events: SharedFlow<OrderedInputEvent> = _events.asSharedFlow()

    private val _notConfirmedCount = MutableStateFlow(0)

    /** Count of dropped held composer Enter events and unconfirmed transitions counted in `NotConfirmed`. */
    val notConfirmedCount: StateFlow<Int> = _notConfirmedCount.asStateFlow()

    private val _isIdle = MutableStateFlow(true)

    /** True when no queued or in-flight item remains. */
    val isIdle: StateFlow<Boolean> = _isIdle.asStateFlow()

    @Volatile
    private var sshStalledAfterWriteDeadline: Boolean = false

    @Volatile
    private var wakeTimedOutFlag: Boolean = false

    private var lastMoshEventIndex: Long = 0L
    private var lastMoshSentAtMs: Long = 0L
    private var lastMoshNeedsExtraSettle: Boolean = false
    private var settledUpToEventIndex: Long = 0L
    private var trackedSinkGeneration: Long = if (initialMode is SessionMode.Attached) initialMode.generation else -1L

    private val processorJob: Job = scope.launch { runProcessor() }

    /** Enqueues one semantic pane [event] in FIFO order. */
    fun enqueue(event: ClientPaneInputEvent): Boolean {
        if (sessionMode.value is SessionMode.Closed) return false
        _isIdle.value = false
        return incoming.trySend(QueueItem.Input(event)).isSuccess
    }

    /** Enqueues one semantic pane [event] in FIFO order and waits for its delivery outcome. */
    suspend fun enqueueInputAndWait(event: ClientPaneInputEvent): InputDeliveryOutcome {
        if (sessionMode.value is SessionMode.Closed) return InputDeliveryOutcome.Failed
        val done = CompletableDeferred<InputDeliveryOutcome>()
        _isIdle.value = false
        if (!incoming.trySend(QueueItem.Input(event, done)).isSuccess) return InputDeliveryOutcome.Failed
        return done.await()
    }

    /** Enqueues a composer prompt or inline reply [text] using rule R2. */
    fun enqueueComposerSubmit(text: String): Boolean {
        if (sessionMode.value is SessionMode.Closed) return false
        _isIdle.value = false
        return incoming.trySend(QueueItem.ComposerSubmit(text)).isSuccess
    }

    /** Enqueues a composer prompt or inline reply [text] using rule R2 and waits for its outcome. */
    suspend fun enqueueComposerSubmitAndWait(text: String): ComposerSubmitOutcome {
        if (sessionMode.value is SessionMode.Closed) return ComposerSubmitOutcome.PromptNotSent
        val done = CompletableDeferred<ComposerSubmitOutcome>()
        _isIdle.value = false
        if (!incoming.trySend(QueueItem.ComposerSubmit(text, done)).isSuccess) {
            return ComposerSubmitOutcome.PromptNotSent
        }
        return done.await()
    }

    /** Enqueues a Mosh detach (`0x02 q`) followed by a wait of up to [waitTimeoutMs] for the end state. */
    fun enqueueDetach(waitTimeoutMs: Long = DETACH_END_TIMEOUT_MS): Boolean {
        if (sessionMode.value is SessionMode.Closed) return false
        _isIdle.value = false
        return incoming.trySend(QueueItem.Detach(waitTimeoutMs)).isSuccess
    }

    /**
     * Enqueues a Mosh detach (`0x02 q`), waits up to [waitTimeoutMs] for the end state, and returns true when the
     * session reached the end state cleanly. Later input waits behind this detach item.
     */
    suspend fun enqueueDetachAndWait(waitTimeoutMs: Long = DETACH_END_TIMEOUT_MS): Boolean {
        if (sessionMode.value is SessionMode.Closed) return false
        val done = CompletableDeferred<Boolean>()
        _isIdle.value = false
        if (!incoming.trySend(QueueItem.Detach(waitTimeoutMs, done)).isSuccess) return false
        return done.await()
    }

    /** Transitions the queue to [sink] after the attach check passes, releasing held input over Mosh. */
    fun onAttached(sink: MoshInputSink) {
        if (sessionMode.value is SessionMode.Closed) return
        wakeTimedOutFlag = false
        sessionMode.value = SessionMode.Attached(sink, nextGeneration++)
    }

    /** Transitions the queue back to `Starting` while a replacement session starts. Drops any held composer Enter (R9). */
    fun onSessionRestarting() {
        if (sessionMode.value is SessionMode.Closed) return
        sessionMode.value = SessionMode.Starting
    }

    /**
     * Switches the pane to SSH single-shot input on fallback to `pane.read` or on a D4 switch.
     *
     * Drops any held composer Enter (R9). Queued items that never went to Mosh drain over SSH in order.
     */
    fun onFallbackToSsh() {
        if (sessionMode.value is SessionMode.Closed) return
        sessionMode.value = SessionMode.SshOnly
    }

    /** Alias for [onFallbackToSsh] at a D4 UDP-loss switch (R9). */
    fun onD4Switch() = onFallbackToSsh()

    /**
     * Records that a wake of a parked session hit its 10 s limit (R10).
     *
     * Drops any held composer Enter and stops delivery to the timed-out session.
     */
    fun onWakeTimedOut() {
        if (sessionMode.value is SessionMode.Closed) return
        wakeTimedOutFlag = true
        sessionMode.value = SessionMode.Starting
    }

    /**
     * Clears the R5 case 4 SSH write-deadline stall after a control-lane liveness check or connect passes.
     */
    fun onControlLaneVerified() {
        sshStalledAfterWriteDeadline = false
    }

    /** Suspends until all items queued so far have finished processing (or the queue closes). */
    suspend fun awaitIdle() {
        _isIdle.first { idle -> idle || sessionMode.value is SessionMode.Closed }
    }

    /** Stops the session permanently, dropping any held composer Enter (R9). */
    fun onSessionStopped() {
        if (sessionMode.value is SessionMode.Closed) return
        sessionMode.value = SessionMode.Closed
        incoming.close()
    }

    /** Stops the queue and drops any held composer Enter (R9). */
    override fun close() {
        if (sessionMode.value is SessionMode.Closed) return
        sessionMode.value = SessionMode.Closed
        incoming.close()
        processorJob.cancel()
        _isIdle.value = true
    }

    private fun nowMs(): Long = startMark.elapsedNow().inWholeMilliseconds

    private suspend fun runProcessor() {
        try {
            while (sessionMode.value !is SessionMode.Closed) {
                drainIncomingIntoPending()
                if (pending.isEmpty()) {
                    _isIdle.value = true
                    val next = incoming.receiveCatching().getOrNull() ?: break
                    _isIdle.value = false
                    pending.addLast(next)
                    drainIncomingIntoPending()
                }
                val mode = waitUntilRunnableMode() ?: break
                drainIncomingIntoPending()
                if (pending.isEmpty()) continue
                when (mode) {
                    is SessionMode.Attached -> processNextAttached(mode)
                    SessionMode.SshOnly -> processNextSshOnly()
                    SessionMode.Starting, SessionMode.Closed -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            completeRemainingPendingOnClose()
            _isIdle.value = true
        }
    }

    private fun completeRemainingPendingOnClose() {
        drainIncomingIntoPending()
        while (pending.isNotEmpty()) {
            when (val item = pending.removeFirst()) {
                is QueueItem.Input -> item.done?.complete(InputDeliveryOutcome.Failed)
                is QueueItem.ComposerSubmit -> item.done?.complete(ComposerSubmitOutcome.PromptNotSent)
                is QueueItem.Detach -> item.done?.complete(false)
            }
        }
    }

    private fun emitEvent(event: OrderedInputEvent) {
        onEvent?.invoke(event)
        _events.tryEmit(event)
    }

    private fun drainIncomingIntoPending() {
        while (true) {
            val item = incoming.tryReceive().getOrNull() ?: break
            pending.addLast(item)
        }
    }

    private suspend fun waitUntilRunnableMode(): SessionMode? {
        val current = sessionMode.value
        if (current is SessionMode.Attached || current is SessionMode.SshOnly) return current
        if (current is SessionMode.Closed) return null
        val next = sessionMode.first { mode -> mode !is SessionMode.Starting }
        return if (next is SessionMode.Closed) null else next
    }

    private fun resetMoshStateIfSinkChanged(mode: SessionMode.Attached) {
        if (trackedSinkGeneration != mode.generation) {
            trackedSinkGeneration = mode.generation
            lastMoshEventIndex = 0L
            lastMoshSentAtMs = 0L
            lastMoshNeedsExtraSettle = false
            settledUpToEventIndex = 0L
        }
    }

    private suspend fun processNextAttached(mode: SessionMode.Attached) {
        resetMoshStateIfSinkChanged(mode)
        val sink = mode.sink
        if (sink.isEnded.value) {
            // Session ended before this item went out; wait for restart or fallback so nothing is lost.
            sessionMode.compareAndSet(mode, SessionMode.Starting)
            return
        }

        val item = pending.first()
        when (item) {
            is QueueItem.Input -> processAttachedInput(mode, item)
            is QueueItem.ComposerSubmit -> {
                pending.removeFirst()
                val outcome = processAttachedComposerSubmit(mode, item.text)
                item.done?.complete(outcome)
            }
            is QueueItem.Detach -> {
                pending.removeFirst()
                val endedCleanly = processDetach(mode, item.waitTimeoutMs)
                item.done?.complete(endedCleanly)
            }
        }
    }

    private suspend fun processAttachedInput(mode: SessionMode.Attached, firstItem: QueueItem.Input) {
        val sink = mode.sink
        when (val classified = KeyClassifier.classify(paneId, firstItem.event, sink.screenModes)) {
            InputClass.Ignored -> {
                pending.removeFirst()
                firstItem.done?.complete(InputDeliveryOutcome.Sent)
            }

            is InputClass.RefusedPaste -> {
                pending.removeFirst()
                emitEvent(OrderedInputEvent.PasteRefused(paneId, classified.requestBytes, classified.reason))
                firstItem.done?.complete(InputDeliveryOutcome.Refused)
            }

            is InputClass.Mosh -> {
                val eventIndex = pushToMoshReturningIndex(sink, classified.encoded)
                if (eventIndex != null) {
                    pending.removeFirst()
                    val delivered = sink.awaitDeliveredIfParked(eventIndex)
                    firstItem.done?.complete(
                        if (delivered) InputDeliveryOutcome.Sent else InputDeliveryOutcome.WakeTimedOut,
                    )
                } else if (wakeTimedOutFlag) {
                    pending.removeFirst()
                    firstItem.done?.complete(InputDeliveryOutcome.WakeTimedOut)
                    sessionMode.compareAndSet(mode, SessionMode.Starting)
                } else {
                    // Session ended before send; keep item in pending for restart or fallback.
                    sessionMode.compareAndSet(mode, SessionMode.Starting)
                }
            }

            is InputClass.SshKey -> {
                // Coalesce consecutive SSH keys (barrier step 7) without jumping over non-SSH items.
                val batch = collectConsecutiveSshKeys(sink.screenModes)
                sendSshKeyBatch(mode, batch)
            }

            is InputClass.SshLargePaste -> {
                pending.removeFirst()
                val ok = sendSshLargePaste(mode, classified.text, classified.requestBytes)
                firstItem.done?.complete(if (ok) InputDeliveryOutcome.Sent else InputDeliveryOutcome.Failed)
            }
        }
    }

    private data class QueuedSshKey(
        val original: ClientPaneInputEvent,
        val done: CompletableDeferred<InputDeliveryOutcome>?,
        val spec: String,
        val fallback: MoshEncodedInput?,
    )

    private fun collectConsecutiveSshKeys(modes: ScreenModes): List<QueuedSshKey> {
        drainIncomingIntoPending()
        val batch = ArrayList<QueuedSshKey>()
        while (pending.isNotEmpty()) {
            val head = pending.first() as? QueueItem.Input ?: break
            val classified = KeyClassifier.classify(paneId, head.event, modes)
            if (classified !is InputClass.SshKey) break
            pending.removeFirst()
            batch.add(QueuedSshKey(head.event, head.done, classified.spec, classified.fallback))
        }
        return batch
    }

    private suspend fun sendSshKeyBatch(mode: SessionMode.Attached, batch: List<QueuedSshKey>) {
        if (batch.isEmpty()) return
        val sink = mode.sink

        // Wait for the order barrier before reading lane state (barrier steps 2-6).
        when (awaitOrderBarrier(mode)) {
            BarrierOutcome.Aborted -> {
                // Session transitioned before any key went out; re-queue at the front in original order.
                for (i in batch.lastIndex downTo 0) {
                    pending.addFirst(QueueItem.Input(batch[i].original, batch[i].done))
                }
                return
            }

            BarrierOutcome.AckTimedOut -> {
                // Barrier step 5 / R5 case 1: server did not ack S in 1 s -> send SSH keys over Mosh in CSI form.
                sendFallbackCsiBatch(mode, batch)
                return
            }

            BarrierOutcome.Ready -> Unit
        }

        // Check lane state after barrier (barrier step 6) and R5 case 4 write-deadline stall.
        val lane = sshCaller.laneState()
        if (lane != SshLaneState.Live || sshStalledAfterWriteDeadline) {
            if (lane == SshLaneState.Dormant) {
                sshCaller.requestReconnect()
            }
            sendFallbackCsiBatch(mode, batch)
            return
        }

        val srttMs = sink.smoothedRttMs ?: 0L
        val lockDeadline = SSH_KEY_DEADLINE_BASE_MS + srttMs
        val replyDeadline = SSH_KEY_DEADLINE_BASE_MS + srttMs
        val specs = batch.map { key -> key.spec }

        when (sshCaller.sendKeys(paneId, specs, lockDeadline, replyDeadline)) {
            SshCallResult.Success -> {
                batch.forEach { it.done?.complete(InputDeliveryOutcome.Sent) }
            }

            SshCallResult.LockWaitTimedOut,
            is SshCallResult.FailedBeforeWrite,
            is SshCallResult.ErrorReply,
            -> {
                // R5 cases 2 and 3, and error reply (for example invalid_key): send over Mosh in CSI form.
                sendFallbackCsiBatch(mode, batch)
            }

            SshCallResult.ReplyTimedOut -> {
                // R5 case 4: written call never resends; stall subsequent SSH keys until liveness check passes.
                sshStalledAfterWriteDeadline = true
                sshCaller.onWriteDeadlineExceeded(inLiveState = sshCaller.laneState() == SshLaneState.Live)
                batch.forEach { it.done?.complete(InputDeliveryOutcome.Failed) }
            }

            SshCallResult.EmptyReply -> {
                // Written call with empty reply: never resend to avoid duplicate keys.
                batch.forEach { it.done?.complete(InputDeliveryOutcome.Failed) }
            }
        }
    }

    private suspend fun sendFallbackCsiBatch(mode: SessionMode.Attached, batch: List<QueuedSshKey>) {
        val sink = mode.sink
        for (index in batch.indices) {
            val encoded = batch[index].fallback
            if (encoded == null) {
                batch[index].done?.complete(InputDeliveryOutcome.Sent)
                continue
            }
            val eventIndex = pushToMoshReturningIndex(sink, encoded)
            if (eventIndex == null) {
                // Re-queue remaining unsent keys if session ended mid-batch.
                for (rem in batch.lastIndex downTo index) {
                    pending.addFirst(QueueItem.Input(batch[rem].original, batch[rem].done))
                }
                sessionMode.compareAndSet(mode, SessionMode.Starting)
                return
            }
            val delivered = sink.awaitDeliveredIfParked(eventIndex)
            batch[index].done?.complete(
                if (delivered) InputDeliveryOutcome.Sent else InputDeliveryOutcome.WakeTimedOut,
            )
        }
    }

    private suspend fun sendSshLargePaste(
        mode: SessionMode.Attached,
        text: String,
        requestBytes: Int,
    ): Boolean {
        val sink = mode.sink
        when (awaitOrderBarrier(mode)) {
            BarrierOutcome.Aborted -> {
                pending.addFirst(QueueItem.Input(ClientPaneInputEvent.Paste(text)))
                return false
            }
            BarrierOutcome.AckTimedOut -> {
                // Paste has no CSI form: refuse and release queue (decision 5).
                emitEvent(
                    OrderedInputEvent.PasteFailed(paneId, "Server did not acknowledge prior Mosh state in 1 s."),
                )
                return false
            }
            BarrierOutcome.Ready -> Unit
        }

        val lane = sshCaller.laneState()
        if (lane != SshLaneState.Live || sshStalledAfterWriteDeadline) {
            emitEvent(OrderedInputEvent.PasteFailed(paneId, "The SSH lane is not open for a large paste."))
            return false
        }

        val srttMs = sink.smoothedRttMs ?: 0L
        val lockDeadline = SSH_KEY_DEADLINE_BASE_MS + srttMs
        val replyDeadline = largePasteReplyDeadlineMs(srttMs, requestBytes)

        return when (val result = sshCaller.sendLargePaste(paneId, text, lockDeadline, replyDeadline)) {
            SshCallResult.Success -> true

            SshCallResult.LockWaitTimedOut -> {
                emitEvent(OrderedInputEvent.PasteFailed(paneId, "Large paste waited past the lock deadline."))
                false
            }

            is SshCallResult.FailedBeforeWrite -> {
                emitEvent(
                    OrderedInputEvent.PasteFailed(paneId, result.reason ?: "Large paste failed before write."),
                )
                false
            }

            is SshCallResult.ErrorReply -> {
                emitEvent(OrderedInputEvent.PasteFailed(paneId, result.reason ?: "Herdr refused the paste."))
                false
            }

            SshCallResult.EmptyReply -> {
                emitEvent(OrderedInputEvent.PasteFailed(paneId, "Herdr returned an empty reply for the paste."))
                false
            }

            SshCallResult.ReplyTimedOut -> {
                sshStalledAfterWriteDeadline = true
                sshCaller.onWriteDeadlineExceeded(inLiveState = sshCaller.laneState() == SshLaneState.Live)
                emitEvent(OrderedInputEvent.PasteFailed(paneId, "Large paste timed out waiting for a reply."))
                false
            }
        }
    }

    private suspend fun processAttachedComposerSubmit(
        mode: SessionMode.Attached,
        text: String,
    ): ComposerSubmitOutcome {
        if (text.isEmpty()) return ComposerSubmitOutcome.Sent
        val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, text)
        if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
            emitEvent(
                OrderedInputEvent.PromptNotSent(
                    paneId = paneId,
                    reason = "The prompt request has $requestBytes bytes, which exceeds ${HerdrLimits.MAX_REQUEST_BYTES} bytes.",
                    countedUnconfirmed = false,
                ),
            )
            return ComposerSubmitOutcome.PromptNotSent
        }

        val utf8Bytes = text.encodeToByteArray().size
        return if (utf8Bytes > KeyClassifier.MAX_MOSH_PASTE_BYTES) {
            processLargeComposerSubmit(mode, text, requestBytes)
        } else {
            processMoshComposerSubmit(mode, text)
        }
    }

    private suspend fun processMoshComposerSubmit(
        mode: SessionMode.Attached,
        text: String,
    ): ComposerSubmitOutcome {
        val sink = mode.sink
        val paste = MoshKeyEncoder.encodePaste(text)
        val pasteIndex = sink.sendKeys(paste.bytes, waitForEchoAck = true)
        if (pasteIndex == null) {
            dropHeldComposerEnter("The Mosh session ended before the prompt paste went out.")
            sessionMode.compareAndSet(mode, SessionMode.Starting)
            return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
        }
        val pasteSentAtMs = nowMs()
        lastMoshEventIndex = pasteIndex
        lastMoshSentAtMs = pasteSentAtMs
        lastMoshNeedsExtraSettle = true

        val overallDeadlineMs = pasteSentAtMs + composerEnterLimitMs

        var enterSent = false
        var dropped = false
        try {
            // Phase 1: wait for server acknowledgment (or echo ack) of the paste state, bounded by the 10 s limit.
            val ackArrived = awaitEventOrAbort(
                mode = mode,
                targetIndex = pasteIndex,
                waitForEcho = false,
                deadlineMs = overallDeadlineMs,
            )
            if (!ackArrived) {
                dropped = true
                dropHeldComposerEnter("The prompt paste had no server acknowledgment before transition or timeout.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }

            // Phase 2: wait for echo ack, up to 1 s after server ack (and still bounded by the 10 s overall limit).
            val ackAtMs = nowMs()
            val echoWaitDeadlineMs = minOf(ackAtMs + ECHO_ACK_FALLBACK_MS, overallDeadlineMs)
            val echoState = awaitEchoOrFallbackOrAbort(
                mode = mode,
                targetIndex = pasteIndex,
                echoDeadlineMs = echoWaitDeadlineMs,
                overallDeadlineMs = overallDeadlineMs,
            )
            if (!echoState) {
                // R9: even after server ack, D4 / fallback / session end / stop / wake timeout / 10 s limit drops \r.
                dropped = true
                dropHeldComposerEnter("The prompt was not sent.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }

            // Phase 3: wait 300 ms after echo ack (or 1 s after ack), still aborting on transition or 10 s limit.
            val remainingBeforeLimit = overallDeadlineMs - nowMs()
            if (remainingBeforeLimit < COMPOSER_ENTER_DELAY_MS) {
                if (remainingBeforeLimit > 0L) {
                    delayOrAbort(mode, remainingBeforeLimit)
                }
                dropped = true
                dropHeldComposerEnter("The held Enter passed the 10 s time limit.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }
            if (!delayOrAbort(mode, COMPOSER_ENTER_DELAY_MS)) {
                dropped = true
                dropHeldComposerEnter("The prompt was not sent.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }

            if (isAborted(mode)) {
                dropped = true
                dropHeldComposerEnter("The prompt was not sent.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }

            val enterIndex = pushToMoshReturningIndex(sink, MoshKeyEncoder.encodeComposerEnter())
            if (enterIndex == null) {
                dropped = true
                dropHeldComposerEnter("The Mosh session ended before Enter went out.")
                sessionMode.compareAndSet(mode, SessionMode.Starting)
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }
            val delivered = sink.awaitDeliveredIfParked(enterIndex)
            if (!delivered) {
                dropped = true
                dropHeldComposerEnter("The held Enter passed the wake limit.")
                return ComposerSubmitOutcome.WakeTimedOut
            }
            enterSent = true
            return ComposerSubmitOutcome.Sent
        } catch (cancelled: CancellationException) {
            if (!enterSent && !dropped) {
                dropHeldComposerEnter("The session stopped before Enter went out.")
            }
            throw cancelled
        }
    }

    private suspend fun processLargeComposerSubmit(
        mode: SessionMode.Attached,
        text: String,
        requestBytes: Int,
    ): ComposerSubmitOutcome {
        val sink = mode.sink
        when (awaitOrderBarrier(mode)) {
            BarrierOutcome.Aborted -> {
                dropHeldComposerEnter("The prompt was not sent.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }
            BarrierOutcome.AckTimedOut -> {
                emitEvent(
                    OrderedInputEvent.PromptNotSent(
                        paneId = paneId,
                        reason = "Server did not acknowledge prior Mosh state in 1 s.",
                        countedUnconfirmed = false,
                    ),
                )
                return ComposerSubmitOutcome.PromptNotSent
            }
            BarrierOutcome.Ready -> Unit
        }

        val lane = sshCaller.laneState()
        if (lane != SshLaneState.Live || sshStalledAfterWriteDeadline) {
            emitEvent(
                OrderedInputEvent.PromptNotSent(
                    paneId = paneId,
                    reason = "The SSH lane is not open for a large prompt.",
                    countedUnconfirmed = false,
                ),
            )
            return ComposerSubmitOutcome.PromptNotSent
        }

        val srttMs = sink.smoothedRttMs ?: 0L
        val lockDeadline = SSH_KEY_DEADLINE_BASE_MS + srttMs
        val replyDeadline = largePasteReplyDeadlineMs(srttMs, requestBytes)
        val result = sshCaller.sendLargePaste(paneId, text, lockDeadline, replyDeadline)
        if (result != SshCallResult.Success) {
            if (result == SshCallResult.ReplyTimedOut) {
                sshStalledAfterWriteDeadline = true
                sshCaller.onWriteDeadlineExceeded(inLiveState = sshCaller.laneState() == SshLaneState.Live)
            }
            emitEvent(
                OrderedInputEvent.PromptNotSent(
                    paneId = paneId,
                    reason = "The large prompt paste failed.",
                    countedUnconfirmed = false,
                ),
            )
            return ComposerSubmitOutcome.PromptNotSent
        }

        // Wait 300 ms after a success reply, then send Enter over Mosh (decision 5).
        var enterSent = false
        var dropped = false
        try {
            if (!delayOrAbort(mode, COMPOSER_ENTER_DELAY_MS) || isAborted(mode)) {
                dropped = true
                dropHeldComposerEnter("The prompt was not sent.")
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }

            val enterIndex = pushToMoshReturningIndex(sink, MoshKeyEncoder.encodeComposerEnter())
            if (enterIndex == null) {
                dropped = true
                dropHeldComposerEnter("The Mosh session ended before Enter went out.")
                sessionMode.compareAndSet(mode, SessionMode.Starting)
                return if (wakeTimedOutFlag) ComposerSubmitOutcome.WakeTimedOut else ComposerSubmitOutcome.PromptNotSent
            }
            val delivered = sink.awaitDeliveredIfParked(enterIndex)
            if (!delivered) {
                dropped = true
                dropHeldComposerEnter("The held Enter passed the wake limit.")
                return ComposerSubmitOutcome.WakeTimedOut
            }
            enterSent = true
            return ComposerSubmitOutcome.Sent
        } catch (cancelled: CancellationException) {
            if (!enterSent && !dropped) {
                dropHeldComposerEnter("The session stopped before Enter went out.")
            }
            throw cancelled
        }
    }

    private suspend fun processDetach(mode: SessionMode.Attached, waitTimeoutMs: Long): Boolean {
        val sink = mode.sink
        val detach = MoshKeyEncoder.encodeDetach()
        val index = sink.sendKeys(detach.bytes, waitForEchoAck = false)
        if (index != null && !sink.isEnded.value) {
            withTimeoutOrNull(waitTimeoutMs.coerceAtLeast(0L).milliseconds) {
                combine(sink.isEnded, sessionMode) { ended, currentMode ->
                    ended || currentMode != mode
                }.first { done -> done }
            }
        }
        val endedCleanly = sink.isEnded.value
        // After detach completes (or times out), later input goes as for a pane with no Mosh session.
        sessionMode.compareAndSet(mode, SessionMode.SshOnly)
        return endedCleanly
    }

    private suspend fun processNextSshOnly() {
        val item = pending.removeFirst()
        when (item) {
            is QueueItem.Input -> {
                val event = item.event
                if (event is ClientPaneInputEvent.Paste) {
                    val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, event.text)
                    if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
                        emitEvent(
                            OrderedInputEvent.PasteRefused(
                                paneId = paneId,
                                requestBytes = requestBytes,
                                reason = "The paste request exceeds ${HerdrLimits.MAX_REQUEST_BYTES} bytes.",
                            ),
                        )
                        item.done?.complete(InputDeliveryOutcome.Refused)
                        return
                    }
                }
                val result = sshCaller.sendFallbackInput(paneId, event)
                if (event is ClientPaneInputEvent.Paste && result != SshCallResult.Success) {
                    emitEvent(
                        OrderedInputEvent.PasteFailed(paneId, "The fallback paste failed."),
                    )
                }
                item.done?.complete(
                    if (result == SshCallResult.Success) InputDeliveryOutcome.Sent else InputDeliveryOutcome.Failed,
                )
            }

            is QueueItem.ComposerSubmit -> {
                if (item.text.isEmpty()) {
                    item.done?.complete(ComposerSubmitOutcome.Sent)
                    return
                }
                val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, item.text)
                if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
                    emitEvent(
                        OrderedInputEvent.PromptNotSent(
                            paneId = paneId,
                            reason = "The prompt request exceeds ${HerdrLimits.MAX_REQUEST_BYTES} bytes.",
                            countedUnconfirmed = false,
                        ),
                    )
                    item.done?.complete(ComposerSubmitOutcome.PromptNotSent)
                    return
                }
                val result = sshCaller.sendFallbackComposerPrompt(paneId, item.text)
                if (result != SshCallResult.Success) {
                    emitEvent(
                        OrderedInputEvent.PromptNotSent(
                            paneId = paneId,
                            reason = "The fallback prompt failed.",
                            countedUnconfirmed = false,
                        ),
                    )
                    item.done?.complete(ComposerSubmitOutcome.PromptNotSent)
                } else {
                    item.done?.complete(ComposerSubmitOutcome.Sent)
                }
            }

            is QueueItem.Detach -> {
                item.done?.complete(true)
            }
        }
    }

    private suspend fun pushToMoshReturningIndex(sink: MoshInputSink, encoded: MoshEncodedInput): Long? {
        val index = sink.sendKeys(encoded.bytes, waitForEchoAck = false) ?: return null
        lastMoshEventIndex = index
        lastMoshSentAtMs = nowMs()
        lastMoshNeedsExtraSettle = encoded.endsWithLoneEsc || encoded.isPaste
        return index
    }

    /**
     * Runs steps 2 to 5 of the order barrier for [lastMoshEventIndex] (`S`).
     */
    private suspend fun awaitOrderBarrier(mode: SessionMode.Attached): BarrierOutcome {
        val target = lastMoshEventIndex
        if (target <= 0L) return BarrierOutcome.Ready
        val sink = mode.sink

        if (sink.echoedEventCount.value < target) {
            val ackDeadlineMs = lastMoshSentAtMs + ACK_TIMEOUT_MS
            val acked = awaitEventOrAbort(
                mode = mode,
                targetIndex = target,
                waitForEcho = false,
                deadlineMs = ackDeadlineMs,
            )
            if (isAborted(mode)) return BarrierOutcome.Aborted
            if (!acked) return BarrierOutcome.AckTimedOut

            // Server acknowledged S; wait up to 1 s for echo ack (barrier step 4).
            if (sink.echoedEventCount.value < target) {
                val echoDeadlineMs = nowMs() + ECHO_ACK_FALLBACK_MS
                awaitEventOrAbort(
                    mode = mode,
                    targetIndex = target,
                    waitForEcho = true,
                    deadlineMs = echoDeadlineMs,
                )
                if (isAborted(mode)) return BarrierOutcome.Aborted
            }
        }

        // Barrier step 3: 200 ms extra settle after echo ack (or 1 s fallback) for lone ESC or paste.
        if (lastMoshNeedsExtraSettle && settledUpToEventIndex < target) {
            if (!delayOrAbort(mode, ESC_OR_PASTE_SETTLE_MS)) {
                return BarrierOutcome.Aborted
            }
            settledUpToEventIndex = target
        }
        return BarrierOutcome.Ready
    }

    private suspend fun awaitEventOrAbort(
        mode: SessionMode.Attached,
        targetIndex: Long,
        waitForEcho: Boolean,
        deadlineMs: Long,
    ): Boolean {
        val sink = mode.sink
        val reachedNow = if (waitForEcho) {
            sink.echoedEventCount.value >= targetIndex
        } else {
            sink.acknowledgedEventCount.value >= targetIndex || sink.echoedEventCount.value >= targetIndex
        }
        if (reachedNow) return !isAborted(mode)
        if (isAborted(mode)) return false
        val remaining = deadlineMs - nowMs()
        if (remaining <= 0L) return false

        val outcome = withTimeoutOrNull(remaining.milliseconds) {
            combine(
                sink.acknowledgedEventCount,
                sink.echoedEventCount,
                sink.isEnded,
                sessionMode,
            ) { acked, echoed, ended, currentMode ->
                when {
                    ended || currentMode != mode -> WaitSignal.Aborted
                    waitForEcho && echoed >= targetIndex -> WaitSignal.Reached
                    !waitForEcho && (acked >= targetIndex || echoed >= targetIndex) -> WaitSignal.Reached
                    else -> null
                }
            }.first { signal -> signal != null }
        }
        return outcome == WaitSignal.Reached
    }

    /**
     * Waits for echo ack of [targetIndex] up to [echoDeadlineMs]. Returns true if echo ack arrived OR [echoDeadlineMs]
     * elapsed before [overallDeadlineMs] without abort. Returns false on abort or if [overallDeadlineMs] passed.
     */
    private suspend fun awaitEchoOrFallbackOrAbort(
        mode: SessionMode.Attached,
        targetIndex: Long,
        echoDeadlineMs: Long,
        overallDeadlineMs: Long,
    ): Boolean {
        val sink = mode.sink
        if (isAborted(mode)) return false
        if (sink.echoedEventCount.value >= targetIndex) return nowMs() <= overallDeadlineMs
        val remaining = echoDeadlineMs - nowMs()
        if (remaining <= 0L) return !isAborted(mode) && nowMs() < overallDeadlineMs

        val outcome = withTimeoutOrNull(remaining.milliseconds) {
            combine(sink.echoedEventCount, sink.isEnded, sessionMode) { echoed, ended, currentMode ->
                when {
                    ended || currentMode != mode -> WaitSignal.Aborted
                    echoed >= targetIndex -> WaitSignal.Reached
                    else -> null
                }
            }.first { signal -> signal != null }
        }
        return when (outcome) {
            WaitSignal.Reached -> true
            WaitSignal.Aborted -> false
            null -> !isAborted(mode) && nowMs() < overallDeadlineMs
        }
    }

    private suspend fun delayOrAbort(mode: SessionMode.Attached, durationMs: Long): Boolean {
        if (isAborted(mode)) return false
        if (durationMs <= 0L) return true
        val sink = mode.sink
        val aborted = withTimeoutOrNull(durationMs.milliseconds) {
            combine(sink.isEnded, sessionMode) { ended, currentMode ->
                ended || currentMode != mode
            }.first { stop -> stop }
        }
        return aborted != true && !isAborted(mode)
    }

    private fun isAborted(mode: SessionMode.Attached): Boolean =
        mode.sink.isEnded.value || sessionMode.value != mode

    private fun dropHeldComposerEnter(reason: String) {
        _notConfirmedCount.value += 1
        emitEvent(OrderedInputEvent.PromptNotSent(paneId, reason, countedUnconfirmed = true))
    }

    private enum class WaitSignal {
        Reached,
        Aborted,
    }

    companion object {
        /** Barrier step 5: maximum wait for server acknowledgment from first send of `S`. */
        const val ACK_TIMEOUT_MS: Long = 1_000L

        /** Barrier step 4: maximum wait for echo ack after server acknowledgment arrives. */
        const val ECHO_ACK_FALLBACK_MS: Long = 1_000L

        /** Barrier step 3: extra wait after echo ack when `S` ends with a lone ESC or holds a paste. */
        const val ESC_OR_PASTE_SETTLE_MS: Long = 200L

        /** Base deadline (plus Mosh SRTT) for SSH key lock wait and reply wait. */
        const val SSH_KEY_DEADLINE_BASE_MS: Long = 1_000L

        /** Delay between composer paste echo ack (or SSH paste success) and `\r` (R2). */
        const val COMPOSER_ENTER_DELAY_MS: Long = 300L

        /** Overall time limit for a held composer `\r` from first send of the paste state (R10). */
        const val COMPOSER_ENTER_LIMIT_MS: Long = 10_000L

        /** Default maximum wait for the end state after a detach (`0x02 q`). */
        const val DETACH_END_TIMEOUT_MS: Long = 2_000L

        private const val LARGE_PASTE_BASE_DEADLINE_MS: Long = 2_000L
        private const val LARGE_PASTE_STEP_BYTES: Long = 32 * 1024L
        private const val EVENT_BUFFER_CAPACITY: Int = 64

        /**
         * Returns the post-write reply deadline for an SSH large paste: 2 s + 2 * SRTT + 1 s per 32 KiB of the JSON
         * request line (decision 5).
         */
        fun largePasteReplyDeadlineMs(srttMs: Long, requestBytes: Int): Long {
            val safeRtt = srttMs.coerceAtLeast(0L)
            val safeBytes = requestBytes.coerceAtLeast(0).toLong()
            return LARGE_PASTE_BASE_DEADLINE_MS + 2L * safeRtt + (safeBytes * 1_000L) / LARGE_PASTE_STEP_BYTES
        }
    }
}
