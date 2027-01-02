package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.mosh.input.SshLaneState
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Supervises the session of one connected machine and runs its reconnect loop. [RealHerdrSshClient] makes one
 * supervisor for each machine that completed a connect, and no other part of the client opens a session for it.
 *
 * In default mode (`lazyMode = false`, SSH endpoint machines):
 * 1. The supervisor starts in [State.Live]. When the session closes ([sessionLost]) or a liveness check fails
 *    ([reconnectNow]), it starts the reconnect loop in [scope] at once.
 * 2. [SshAuthResult.Success] ends the loop in [State.Live].
 * 3. [SshAuthResult.NetworkError] starts the next attempt after [delayAfter].
 * 4. Each other result ends the loop in [State.NeedsUser].
 * 5. While the device has no default network ([networkLost]), the loop waits for [reconnectNow].
 *
 * In lazy mode (`lazyMode = true`, Mosh machines, decision 6):
 * - A session close or failed liveness check in [State.Live] moves to [State.LossHold] (2 s timer, D2) in the
 *   foreground, or [State.Dormant] in the background.
 * - A network event ([networkChanged]) in the foreground moves to [State.NetworkSettle] (5 s timer, reset on each
 *   new network change up to 15 s in all). A session close does nothing in [State.NetworkSettle]. When the timer
 *   ends, the supervisor runs [checkLiveness] if the session is open, or enters [State.Reconnecting] if it is closed.
 * - [networkLost] moves active states to [State.Dormant].
 * - A background move stops [State.LossHold] into [State.Dormant], stops [State.NetworkSettle] into [State.Live] if
 *   the session is open or [State.Dormant] if closed, and stops [State.Reconnecting] into [State.Dormant] when no
 *   SSH-only operation waits.
 * - Triggers follow decision 6, R6, and R8: [ReconnectTrigger.SshKey] starts a reconnect only from [State.Dormant];
 *   [ReconnectTrigger.SshOperation] starts a reconnect from [State.Dormant], [State.LossHold], and
 *   [State.NetworkSettle]; [ReconnectTrigger.UserOrForeground] also starts a reconnect from [State.NeedsLogin] and
 *   [State.Failed] (R3). Nothing leaves [State.Stopped].
 * - Non-network failures classify into [LazyFailureClass.NeedsLogin], [LazyFailureClass.Failed], or
 *   [LazyFailureClass.Stopped].
 */
internal class SessionSupervisor(
    private val machineId: String,
    private val scope: CoroutineScope,
    private val delayAfter: (failures: Int) -> Duration,
    private val isSessionLive: () -> Boolean,
    private val attempt: suspend () -> SshAuthResult,
    private val events: SessionEvents,
    val lazyMode: Boolean = false,
    private val isInForeground: () -> Boolean = { true },
    private val checkLiveness: (suspend () -> LivenessResult)? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val lossHoldDelay: Duration = DEFAULT_LOSS_HOLD_DELAY,
    private val networkSettleDelay: Duration = DEFAULT_NETWORK_SETTLE_DELAY,
    private val networkSettleCap: Duration = DEFAULT_NETWORK_SETTLE_CAP,
) {

    /** The state of the session of the machine. */
    sealed interface State {
        /** The session is open. */
        data object Live : State

        /** The session closed in the foreground (lazy mode). A 2 s timer runs (D2). */
        data object LossHold : State

        /** No session and no attempt (lazy mode). The control poll pauses. */
        data object Dormant : State

        /** The app is in the foreground and the default network changed (lazy mode). A 5 s settle timer runs. */
        data object NetworkSettle : State

        /**
         * The loop runs. [failures] is the number of failed attempts since the start of the loop or since the last
         * [reconnectNow]. [attemptRunning] is true while an attempt runs, and false while the loop waits.
         */
        data class Reconnecting(val failures: Int, val attemptRunning: Boolean) : State

        /** No attempt (lazy mode). The control lane needs interactive login or key unlock. */
        data class NeedsLogin(val result: SshAuthResult) : State

        /** No attempt (lazy mode). The control lane failed with a non-network error (R3). */
        data class Failed(val result: SshAuthResult) : State

        /** The loop stopped, because [result] needs the user (non-lazy mode). */
        data class NeedsUser(val result: SshAuthResult) : State

        /** [stop] ended the supervisor, or a [LazyFailureClass.Stopped] cause stopped lazy reconnects. */
        data object Stopped : State
    }

    /** The kind of trigger that asks a lazy supervisor to open the SSH control lane (decision 6, R6, R8). */
    enum class ReconnectTrigger {
        /** An SSH-only operation (RPC, non-Mosh agent prompt, new Mosh pane start, non-Mosh pane read). */
        SshOperation,

        /** An SSH-class key from the Mosh input queue. Starts a reconnect only in [State.Dormant] (R6, R8). */
        SshKey,

        /** A tap on the control lane mark or a move of the app to the foreground. */
        UserOrForeground,
    }

    /** Cause class of a non-network failure in lazy mode (decision 6). */
    enum class LazyFailureClass {
        NeedsLogin,
        Stopped,
        Failed,
    }

    private data class LoopStart(
        val epoch: Long,
        val state: State,
        val job: Job,
    )

    private data class TimerTransition(
        val epoch: Long,
        val state: State,
        val timer: Job?,
        val cancelledTimer: Job?,
    )

    private val lock = Any()
    private val notifyLock = Any()
    private val mutableState = MutableStateFlow<State>(State.Live)

    /** The current state. Only the supervisor changes it. */
    val state: StateFlow<State> = mutableState.asStateFlow()

    /** A signal from [reconnectNow] or [triggerReconnect] that stops the delay between two attempts. */
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)

    // Only a block that holds [lock] reads and writes these fields.
    private var loop: Job? = null
    private var timerJob: Job? = null
    private var timerGeneration: Long = 0L
    private var stateEpoch: Long = 0L
    private var settleCapStart: TimeMark? = null
    private var pendingSshOperations: Int = 0

    // Only a block that holds [notifyLock] reads and writes this field.
    private var lastNotifiedEpoch: Long = 0L

    /** True while the device has no default network (non-lazy mode). Only a block that holds [lock] writes it. */
    @Volatile
    private var networkLost = false

    /**
     * Tells the supervisor that the session closed. [cause] is the error that showed the loss, or null.
     *
     * In non-lazy [State.Live], starts the reconnect loop at once if [isSessionLive] agrees that the session is
     * closed. In lazy [State.Live], moves to [State.LossHold] in the foreground or [State.Dormant] in the background.
     * In all other states (including [State.NetworkSettle]), this does nothing.
     */
    fun sessionLost(cause: Throwable? = null) {
        if (!lazyMode) {
            val started = synchronized(lock) {
                if (mutableState.value == State.Live && !isSessionLive()) {
                    startLoopLocked(attemptRunning = true)
                } else {
                    null
                }
            }
            if (started != null) {
                notifyLoopStarted(started, cause)
                started.job.start()
            }
            return
        }
        val transition = synchronized(lock) {
            if (mutableState.value != State.Live || isSessionLive()) {
                null
            } else if (isInForeground()) {
                enterLossHoldLocked()
            } else {
                enterDormantLocked()
            }
        }
        if (transition != null) {
            transition.cancelledTimer?.cancel()
            notifyLazyStateIfFresh(transition.epoch, transition.state)
            transition.timer?.start()
        }
    }

    /**
     * Reports that a liveness check failed in [State.Live] (for example on foreground resume or after an SSH key
     * write deadline). Unlike [sessionLost], this acts also when [isSessionLive] still thinks the socket is open.
     *
     * In non-lazy mode, delegates to [reconnectNow]. In lazy [State.Live], enters [State.LossHold] in the foreground
     * or [State.Dormant] in the background. In all other states, does nothing.
     */
    fun livenessFailed() {
        if (!lazyMode) {
            reconnectNow()
            return
        }
        val transition = synchronized(lock) {
            if (mutableState.value != State.Live) {
                null
            } else if (isInForeground()) {
                enterLossHoldLocked()
            } else {
                enterDormantLocked()
            }
        }
        if (transition != null) {
            transition.cancelledTimer?.cancel()
            notifyLazyStateIfFresh(transition.epoch, transition.state)
            transition.timer?.start()
        }
    }

    /**
     * Tells a lazy supervisor that the default network became available or changed its link properties (`onAvailable`
     * or `onLinkPropertiesChanged`).
     *
     * In the foreground, active states (`Live`, `LossHold`, `Dormant`, `Reconnecting`, `NetworkSettle`) enter or
     * reset [State.NetworkSettle] (5 s timer, bounded by [networkSettleCap] = 15 s). In the background, `Live` and
     * `Dormant` stay unchanged, `LossHold` moves to `Dormant`, `NetworkSettle` moves to `Live` or `Dormant`, and
     * `Reconnecting` moves to `Dormant` if no SSH-only operation waits (or wakes the loop if one waits).
     * `NeedsLogin`, `Failed`, and `Stopped` ignore network events.
     */
    fun networkChanged() {
        if (!lazyMode) {
            reconnectNow()
            return
        }
        var stateToNotify: State? = null
        var notifyEpoch = 0L
        var shouldCancelJob: Job? = null
        var shouldCancelLoop: Job? = null
        var startedTimer: Job? = null
        var runSettleExpiryNow = false
        var expiryGen = 0L

        synchronized(lock) {
            val current = mutableState.value
            when (current) {
                State.Live,
                State.LossHold,
                State.Dormant,
                State.NetworkSettle,
                is State.Reconnecting,
                -> {
                    if (isInForeground()) {
                        shouldCancelLoop = detachLoopLocked()
                        shouldCancelJob = detachTimerLocked()
                        val capStart = if (current == State.NetworkSettle) {
                            settleCapStart ?: timeSource.markNow().also { settleCapStart = it }
                        } else {
                            timeSource.markNow().also { settleCapStart = it }
                        }
                        val remainingCap = (networkSettleCap - capStart.elapsedNow()).coerceAtLeast(Duration.ZERO)
                        if (current != State.NetworkSettle) {
                            notifyEpoch = setStateLocked(State.NetworkSettle)
                            stateToNotify = State.NetworkSettle
                        }
                        val gen = ++timerGeneration
                        if (remainingCap <= Duration.ZERO) {
                            runSettleExpiryNow = true
                            expiryGen = gen
                        } else {
                            val wait = minOf(networkSettleDelay, remainingCap)
                            val job = createSettleTimerLocked(gen, wait)
                            timerJob = job
                            startedTimer = job
                        }
                    } else {
                        // In the background, do not start NetworkSettle or run a liveness check.
                        when (current) {
                            State.LossHold -> {
                                shouldCancelJob = detachTimerLocked()
                                notifyEpoch = setStateLocked(State.Dormant)
                                stateToNotify = State.Dormant
                            }

                            State.NetworkSettle -> {
                                shouldCancelJob = detachTimerLocked()
                                settleCapStart = null
                                val next = if (isSessionLive()) State.Live else State.Dormant
                                notifyEpoch = setStateLocked(next)
                                stateToNotify = next
                            }

                            is State.Reconnecting -> {
                                if (pendingSshOperations == 0) {
                                    shouldCancelLoop = detachLoopLocked()
                                    notifyEpoch = setStateLocked(State.Dormant)
                                    stateToNotify = State.Dormant
                                } else {
                                    wakeUp.trySend(Unit)
                                }
                            }

                            State.Live,
                            State.Dormant,
                            -> Unit
                        }
                    }
                }

                is State.NeedsLogin,
                is State.Failed,
                is State.NeedsUser,
                State.Stopped,
                -> Unit
            }
        }

        shouldCancelLoop?.cancel()
        shouldCancelJob?.cancel()
        stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
        startedTimer?.start()
        if (runSettleExpiryNow) {
            scope.launch { onNetworkSettleElapsed(expiryGen) }
        }
    }

    /**
     * Tells a lazy supervisor that the app moved to the foreground ([inForeground] = true) or to the background
     * ([inForeground] = false).
     *
     * Returns true only when [inForeground] is true and the current state is [State.Live], so the caller runs the
     * one-shot foreground liveness check.
     */
    fun onForegroundChanged(inForeground: Boolean): Boolean {
        if (!lazyMode) return inForeground
        if (inForeground) {
            var startedLoop: LoopStart? = null
            var checkLiveInForeground = false
            var cancelledTimer: Job? = null
            synchronized(lock) {
                when (val current = mutableState.value) {
                    State.Live -> checkLiveInForeground = true
                    State.LossHold,
                    State.Dormant,
                    State.NetworkSettle,
                    is State.NeedsLogin,
                    is State.Failed,
                    -> {
                        cancelledTimer = detachTimerLocked()
                        settleCapStart = null
                        startedLoop = startLoopLocked(attemptRunning = true)
                    }

                    is State.Reconnecting -> {
                        if (!current.attemptRunning) {
                            setStateLocked(State.Reconnecting(current.failures, attemptRunning = true))
                        }
                        wakeUp.trySend(Unit)
                    }

                    is State.NeedsUser,
                    State.Stopped,
                    -> Unit
                }
            }
            cancelledTimer?.cancel()
            startedLoop?.let { started ->
                notifyLoopStarted(started)
                started.job.start()
            }
            return checkLiveInForeground
        } else {
            var stateToNotify: State? = null
            var notifyEpoch = 0L
            var cancelledTimer: Job? = null
            var cancelledLoop: Job? = null
            synchronized(lock) {
                when (mutableState.value) {
                    State.LossHold -> {
                        cancelledTimer = detachTimerLocked()
                        notifyEpoch = setStateLocked(State.Dormant)
                        stateToNotify = State.Dormant
                    }

                    State.NetworkSettle -> {
                        cancelledTimer = detachTimerLocked()
                        settleCapStart = null
                        val next = if (isSessionLive()) State.Live else State.Dormant
                        notifyEpoch = setStateLocked(next)
                        stateToNotify = next
                    }

                    is State.Reconnecting -> {
                        if (pendingSshOperations == 0) {
                            cancelledLoop = detachLoopLocked()
                            notifyEpoch = setStateLocked(State.Dormant)
                            stateToNotify = State.Dormant
                        }
                    }

                    State.Live,
                    State.Dormant,
                    is State.NeedsLogin,
                    is State.Failed,
                    is State.NeedsUser,
                    State.Stopped,
                    -> Unit
                }
            }
            cancelledLoop?.cancel()
            cancelledTimer?.cancel()
            stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
            return false
        }
    }

    /**
     * Requests a reconnect from a lazy supervisor according to [trigger] (decision 6, R6, R8):
     * - [ReconnectTrigger.SshKey]: acts only in [State.Dormant].
     * - [ReconnectTrigger.SshOperation]: acts in [State.Dormant], [State.LossHold], [State.NetworkSettle], and wakes
     *   a waiting [State.Reconnecting] loop.
     * - [ReconnectTrigger.UserOrForeground]: acts in all of the above plus [State.NeedsLogin] and [State.Failed] (R3).
     *   In [State.Live], acts only when the session is already closed.
     * - Nothing leaves [State.Stopped].
     */
    fun triggerReconnect(trigger: ReconnectTrigger) {
        if (!lazyMode) {
            reconnectNow()
            return
        }
        var startedLoop: LoopStart? = null
        var cancelledTimer: Job? = null
        synchronized(lock) {
            when (val current = mutableState.value) {
                State.Dormant -> {
                    startedLoop = startLoopLocked(attemptRunning = true)
                }

                State.LossHold,
                State.NetworkSettle,
                -> {
                    if (trigger != ReconnectTrigger.SshKey) {
                        cancelledTimer = detachTimerLocked()
                        settleCapStart = null
                        startedLoop = startLoopLocked(attemptRunning = true)
                    }
                }

                is State.NeedsLogin,
                is State.Failed,
                -> {
                    if (trigger == ReconnectTrigger.UserOrForeground) {
                        startedLoop = startLoopLocked(attemptRunning = true)
                    }
                }

                is State.Reconnecting -> {
                    if (trigger != ReconnectTrigger.SshKey) {
                        if (!current.attemptRunning) {
                            setStateLocked(State.Reconnecting(current.failures, attemptRunning = true))
                        }
                        wakeUp.trySend(Unit)
                    }
                }

                State.Live -> {
                    if (trigger == ReconnectTrigger.UserOrForeground && !isSessionLive()) {
                        startedLoop = startLoopLocked(attemptRunning = true)
                    }
                }

                is State.NeedsUser,
                State.Stopped,
                -> Unit
            }
        }
        cancelledTimer?.cancel()
        startedLoop?.let { started ->
            notifyLoopStarted(started)
            started.job.start()
        }
    }

    /**
     * Runs [block] while marking one SSH-only operation as active. In lazy mode, a background move does not abort
     * [State.Reconnecting] into [State.Dormant] while an SSH-only operation waits. Once the last operation finishes,
     * if the app is in the background and the loop is waiting between attempts, it moves to [State.Dormant].
     */
    suspend fun <T> withPendingSshOperation(block: suspend () -> T): T {
        synchronized(lock) { pendingSshOperations++ }
        return try {
            block()
        } finally {
            var stateToNotify: State? = null
            var notifyEpoch = 0L
            var cancelledLoop: Job? = null
            synchronized(lock) {
                pendingSshOperations = (pendingSshOperations - 1).coerceAtLeast(0)
                if (lazyMode && pendingSshOperations == 0 && !isInForeground()) {
                    val current = mutableState.value
                    if (current is State.Reconnecting && !current.attemptRunning) {
                        cancelledLoop = detachLoopLocked()
                        notifyEpoch = setStateLocked(State.Dormant)
                        stateToNotify = State.Dormant
                    }
                }
            }
            cancelledLoop?.cancel()
            stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
        }
    }

    /**
     * Starts an attempt now, with no delay. A failed liveness check calls this function after a network change in
     * non-lazy mode.
     *
     * In non-lazy [State.Live], starts the loop even when the client still thinks that the session is open. While the
     * loop waits, stops the delay or the wait for a network ([networkLost]), and restarts the backoff delays. In lazy
     * mode, acts as [ReconnectTrigger.UserOrForeground]. In [State.NeedsUser] and [State.Stopped], does nothing.
     */
    fun reconnectNow() {
        if (lazyMode) {
            triggerReconnect(ReconnectTrigger.UserOrForeground)
            return
        }
        val started = synchronized(lock) {
            when (mutableState.value) {
                State.Live -> {
                    networkLost = false
                    startLoopLocked(attemptRunning = true)
                }

                is State.Reconnecting -> {
                    networkLost = false
                    wakeUp.trySend(Unit)
                    null
                }

                State.LossHold,
                State.Dormant,
                State.NetworkSettle,
                is State.NeedsLogin,
                is State.Failed,
                is State.NeedsUser,
                State.Stopped,
                -> null
            }
        }
        if (started != null) {
            notifyLoopStarted(started)
            started.job.start()
        }
    }

    /**
     * Tells the supervisor that the device lost its default network, and that the client closed the session. [cause]
     * tells why, or is null.
     *
     * In non-lazy mode, holds the loop in [State.Reconnecting] (`attemptRunning = false`) until [reconnectNow].
     * In lazy mode, moves `Live`, `LossHold`, `NetworkSettle`, and `Reconnecting` to [State.Dormant] (decision 6).
     * `NeedsLogin`, `Failed`, `NeedsUser`, and `Stopped` stay unchanged.
     */
    fun networkLost(cause: Throwable? = null) {
        if (!lazyMode) {
            val started = synchronized(lock) {
                when (mutableState.value) {
                    State.Live -> {
                        networkLost = true
                        startLoopLocked(attemptRunning = false)
                    }

                    is State.Reconnecting -> {
                        networkLost = true
                        null
                    }

                    State.LossHold,
                    State.Dormant,
                    State.NetworkSettle,
                    is State.NeedsLogin,
                    is State.Failed,
                    is State.NeedsUser,
                    State.Stopped,
                    -> null
                }
            }
            if (started != null) {
                notifyLoopStarted(started, cause)
                started.job.start()
            }
            return
        }

        var stateToNotify: State? = null
        var notifyEpoch = 0L
        var cancelledTimer: Job? = null
        var cancelledLoop: Job? = null
        synchronized(lock) {
            when (mutableState.value) {
                State.Live,
                State.LossHold,
                State.NetworkSettle,
                is State.Reconnecting,
                -> {
                    cancelledLoop = detachLoopLocked()
                    cancelledTimer = detachTimerLocked()
                    settleCapStart = null
                    notifyEpoch = setStateLocked(State.Dormant)
                    stateToNotify = State.Dormant
                }

                State.Dormant,
                is State.NeedsLogin,
                is State.Failed,
                is State.NeedsUser,
                State.Stopped,
                -> Unit
            }
        }
        cancelledLoop?.cancel()
        cancelledTimer?.cancel()
        stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
    }

    /**
     * Suspends until the state is [State.Live], [State.NeedsUser], or [State.Stopped]. Returns true when the session
     * is live, and false when the supervisor stopped permanently.
     *
     * In lazy mode, the control poll pauses through `LossHold`, `Dormant`, `NetworkSettle`, `Reconnecting`,
     * `NeedsLogin`, and `Failed`, and resumes when the state returns to [State.Live].
     */
    suspend fun awaitLive(): Boolean =
        state.first { it == State.Live || it is State.NeedsUser || it == State.Stopped } == State.Live

    /**
     * Waits only for the attempt that runs now, for a user input or SSH-only operation. Returns true when the session
     * is live.
     *
     * While the loop waits between two attempts, or when the supervisor is in a non-attempt state (`Dormant`,
     * `LossHold`, `NetworkSettle`, `NeedsLogin`, `Failed`, `NeedsUser`, `Stopped`), returns false at once.
     */
    suspend fun awaitCurrentAttempt(): Boolean {
        val current = state.value
        if (current == State.Live) return true
        if (current !is State.Reconnecting || !current.attemptRunning) return false
        return state.first { it !is State.Reconnecting || !it.attemptRunning } == State.Live
    }

    /** Stops the loop, cancels any timer, and ends the supervisor. The state then stays [State.Stopped]. */
    fun stop() {
        var cancelledLoop: Job? = null
        var cancelledTimer: Job? = null
        synchronized(lock) {
            cancelledLoop = detachLoopLocked()
            cancelledTimer = detachTimerLocked()
            settleCapStart = null
            setStateLocked(State.Stopped)
        }
        cancelledLoop?.cancel()
        cancelledTimer?.cancel()
    }

    /**
     * Moves to [State.LossHold] and creates the lazy 2 s timer (D2). Call only while the caller holds [lock].
     */
    private fun enterLossHoldLocked(): TimerTransition {
        val cancelledTimer = detachTimerLocked()
        settleCapStart = null
        val epoch = setStateLocked(State.LossHold)
        val gen = ++timerGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(lossHoldDelay)
            onLossHoldElapsed(gen)
        }
        timerJob = job
        return TimerTransition(epoch = epoch, state = State.LossHold, timer = job, cancelledTimer = cancelledTimer)
    }

    /**
     * Moves to [State.Dormant] and detaches any timer. Call only while the caller holds [lock].
     */
    private fun enterDormantLocked(): TimerTransition {
        val cancelledTimer = detachTimerLocked()
        settleCapStart = null
        val epoch = setStateLocked(State.Dormant)
        return TimerTransition(epoch = epoch, state = State.Dormant, timer = null, cancelledTimer = cancelledTimer)
    }

    private fun onLossHoldElapsed(gen: Long) {
        var startedLoop: LoopStart? = null
        var stateToNotify: State? = null
        var notifyEpoch = 0L
        synchronized(lock) {
            if (timerGeneration != gen || mutableState.value != State.LossHold) return
            timerJob = null
            if (isInForeground()) {
                startedLoop = startLoopLocked(attemptRunning = true)
            } else {
                notifyEpoch = setStateLocked(State.Dormant)
                stateToNotify = State.Dormant
            }
        }
        startedLoop?.let { started ->
            notifyLoopStarted(started)
            started.job.start()
        } ?: stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
    }

    private fun createSettleTimerLocked(gen: Long, wait: Duration): Job =
        scope.launch(start = CoroutineStart.LAZY) {
            delay(wait)
            onNetworkSettleElapsed(gen)
        }

    private suspend fun onNetworkSettleElapsed(gen: Long) {
        var shouldRunCheck = false
        var startedLoop: LoopStart? = null
        var stateToNotify: State? = null
        var notifyEpoch = 0L

        synchronized(lock) {
            if (timerGeneration != gen || mutableState.value != State.NetworkSettle) return
            if (!isInForeground()) {
                timerJob = null
                settleCapStart = null
                val next = if (isSessionLive()) State.Live else State.Dormant
                notifyEpoch = setStateLocked(next)
                stateToNotify = next
            } else if (!isSessionLive()) {
                timerJob = null
                settleCapStart = null
                startedLoop = startLoopLocked(attemptRunning = true)
            } else {
                shouldRunCheck = true
            }
        }

        if (!shouldRunCheck) {
            startedLoop?.let { started ->
                notifyLoopStarted(started)
                started.job.start()
            } ?: stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
            return
        }

        val livenessResult = runLivenessCheckSafely()

        var verifiedLive = false
        synchronized(lock) {
            if (timerGeneration != gen || mutableState.value != State.NetworkSettle) return
            timerJob = null
            settleCapStart = null
            when (livenessResult) {
                LivenessResult.Live -> {
                    notifyEpoch = setStateLocked(State.Live)
                    stateToNotify = State.Live
                    verifiedLive = true
                }

                is LivenessResult.Dead -> {
                    if (isInForeground()) {
                        startedLoop = startLoopLocked(attemptRunning = true)
                    } else {
                        notifyEpoch = setStateLocked(State.Dormant)
                        stateToNotify = State.Dormant
                    }
                }
            }
        }

        startedLoop?.let { started ->
            notifyLoopStarted(started)
            started.job.start()
            return
        }
        stateToNotify?.let { notifyLazyStateIfFresh(notifyEpoch, it) }
        if (verifiedLive) {
            events.onLivenessVerified(machineId, afterNetworkChange = true)
        }
    }

    private suspend fun runLivenessCheckSafely(): LivenessResult {
        val check = checkLiveness ?: return if (isSessionLive()) LivenessResult.Live else LivenessResult.Dead(null)
        return try {
            check()
        } catch (error: CancellationException) {
            if (!currentCoroutineContext().isActive) throw error
            LivenessResult.Dead(null)
        } catch (_: Exception) {
            LivenessResult.Dead(null)
        }
    }

    /** Detaches and returns the current [loop] without cancelling it inside [lock]. */
    private fun detachLoopLocked(): Job? {
        val existing = loop
        loop = null
        return existing
    }

    /** Detaches and returns the current [timerJob], bumping [timerGeneration]. */
    private fun detachTimerLocked(): Job? {
        timerGeneration++
        val existing = timerJob
        timerJob = null
        return existing
    }

    /** Updates [mutableState] and increments [stateEpoch]. Call only while the caller holds [lock]. */
    private fun setStateLocked(next: State): Long {
        mutableState.value = next
        return ++stateEpoch
    }

    /**
     * Creates a lazy reconnect loop and records it in [loop]. Call only while the caller holds [lock].
     *
     * The caller notifies [events] before it starts [LoopStart.job], so that a fast attempt cannot outrun the
     * initial reconnect notification.
     */
    private fun startLoopLocked(attemptRunning: Boolean): LoopStart {
        val nextState = State.Reconnecting(failures = 0, attemptRunning = attemptRunning)
        val epoch = setStateLocked(nextState)
        // Remove a signal of an earlier loop.
        wakeUp.tryReceive()
        // Record the lazy job before the caller starts it, so that the loop can compare itself with [loop].
        val job = scope.launch(start = CoroutineStart.LAZY) { runLoop() }
        loop = job
        return LoopStart(epoch = epoch, state = nextState, job = job)
    }

    private suspend fun runLoop() {
        val job = currentCoroutineContext()[Job]
        try {
            var failures = 0
            while (true) {
                if (!lazyMode && networkLost) {
                    // Each attempt fails with no network. Wait for reconnectNow, and then start the delays again.
                    if (setStateIfCurrentLoop(job, State.Reconnecting(failures, attemptRunning = false)) == null) return
                    wakeUp.receive()
                    failures = 0
                    continue
                }
                if (setStateIfCurrentLoop(job, State.Reconnecting(failures, attemptRunning = true)) == null) return
                when (val result = runAttempt()) {
                    SshAuthResult.Success -> {
                        val epoch = setStateIfCurrentLoop(job, State.Live, finishLoop = true)
                        if (epoch != null) {
                            notifyLazyStateIfFresh(epoch, State.Live)
                            events.onReconnected(machineId)
                        }
                        return
                    }

                    is SshAuthResult.NetworkError -> {
                        if (lazyMode) {
                            val dormantEpoch = synchronized(lock) {
                                if (loop !== job || mutableState.value == State.Stopped) {
                                    return
                                }
                                if (!isInForeground() && pendingSshOperations == 0) {
                                    loop = null
                                    setStateLocked(State.Dormant)
                                } else {
                                    null
                                }
                            }
                            if (dormantEpoch != null) {
                                notifyLazyStateIfFresh(dormantEpoch, State.Dormant)
                                return
                            }
                        }
                        failures++
                        val nextDelay = delayAfter(failures)
                        if (setStateIfCurrentLoop(job, State.Reconnecting(failures, attemptRunning = false)) == null) {
                            return
                        }
                        events.onReconnectFailed(machineId, failures, result, nextDelay)
                        // A signal from reconnectNow or triggerReconnect stops the delay and resets backoff.
                        if (withTimeoutOrNull(nextDelay) { wakeUp.receive() } != null) failures = 0
                    }

                    // All other results are non-network failures.
                    else -> {
                        if (!lazyMode) {
                            if (setStateIfCurrentLoop(job, State.NeedsUser(result), finishLoop = true) != null) {
                                events.onNeedsUser(machineId, result)
                            }
                            return
                        }
                        val nextState = when (classifyLazyFailure(result)) {
                            LazyFailureClass.NeedsLogin -> State.NeedsLogin(result)
                            LazyFailureClass.Stopped -> State.Stopped
                            LazyFailureClass.Failed -> State.Failed(result)
                        }
                        val epoch = setStateIfCurrentLoop(job, nextState, finishLoop = true)
                        if (epoch != null) {
                            events.onNeedsUser(machineId, result)
                            notifyLazyStateIfFresh(epoch, nextState)
                        }
                        return
                    }
                }
            }
        } finally {
            // The loop can end with no result, for example when its scope is cancelled. Do not leave the state at
            // Reconnecting, because then a poll and a user input wait for an attempt that never comes.
            synchronized(lock) {
                if (loop === job && mutableState.value is State.Reconnecting) {
                    loop = null
                    setStateLocked(State.Stopped)
                }
            }
        }
    }

    /**
     * Runs [attempt]. An unexpected error from the attempt is [SshAuthResult.Failed], so that the loop stops.
     *
     * A [CancellationException] goes up only when the loop is cancelled. A [CancellationException] from inside the
     * attempt, for example the timeout of a `withTimeout`, is also [SshAuthResult.Failed].
     */
    private suspend fun runAttempt(): SshAuthResult =
        try {
            attempt()
        } catch (error: CancellationException) {
            if (!currentCoroutineContext().isActive) throw error
            SshAuthResult.Failed(error)
        } catch (error: Exception) {
            SshAuthResult.Failed(error)
        }

    /**
     * Sets [next] and returns the new epoch only when [job] is still the active [loop] and the state is not
     * [State.Stopped].
     */
    private fun setStateIfCurrentLoop(
        job: Job?,
        next: State,
        finishLoop: Boolean = false,
    ): Long? = synchronized(lock) {
        if (loop !== job || mutableState.value == State.Stopped) {
            null
        } else {
            val epoch = setStateLocked(next)
            if (next == State.Live) networkLost = false
            if (finishLoop) loop = null
            epoch
        }
    }

    /** Sends [state] to [events] only when no newer transition replaced [epoch]. */
    private fun notifyLazyStateIfFresh(epoch: Long, state: State) {
        if (!lazyMode) return
        synchronized(notifyLock) {
            if (epoch <= lastNotifiedEpoch) return
            val currentEpoch = synchronized(lock) { stateEpoch }
            if (currentEpoch != epoch) return
            lastNotifiedEpoch = epoch
            notifyLazyState(state)
        }
    }

    /** Sends the initial reconnect notifications only when no newer transition replaced [started]. */
    private fun notifyLoopStarted(started: LoopStart, cause: Throwable? = null) {
        synchronized(notifyLock) {
            if (started.epoch <= lastNotifiedEpoch) return
            val currentEpoch = synchronized(lock) { stateEpoch }
            if (currentEpoch != started.epoch) return
            lastNotifiedEpoch = started.epoch
            if (lazyMode) notifyLazyState(started.state)
            events.onReconnecting(machineId, cause)
        }
    }

    private fun notifyLazyState(state: State) {
        if (!lazyMode) return
        val laneState = when (state) {
            State.Live -> MoshControlLaneState.Open
            is State.NeedsLogin -> MoshControlLaneState.NeedsLogin
            is State.NeedsUser,
            State.Stopped,
            -> MoshControlLaneState.Stopped

            State.LossHold,
            State.Dormant,
            State.NetworkSettle,
            is State.Reconnecting,
            is State.Failed,
            -> MoshControlLaneState.Offline
        }
        val cause = (state as? State.Failed)?.let { failed ->
            when (val res = failed.result) {
                is SshAuthResult.Failed ->
                    res.cause.message?.takeIf { it.isNotBlank() } ?: res.cause::class.simpleName ?: "Unknown error"

                else -> res::class.simpleName ?: "Failed"
            }
        }
        events.onLazyStateChanged(
            machineId = machineId,
            laneState = laneState,
            sshLaneState = state.toSshLaneState(),
            cause = cause,
        )
    }

    companion object {
        /** The foreground hold delay after an unexpected session loss (D2). */
        val DEFAULT_LOSS_HOLD_DELAY: Duration = 2.seconds

        /** The foreground settle delay after a default network change (decision 6). */
        val DEFAULT_NETWORK_SETTLE_DELAY: Duration = 5.seconds

        /** The maximum total settle window across repeated network changes (decision 6). */
        val DEFAULT_NETWORK_SETTLE_CAP: Duration = 15.seconds

        private const val MAX_CAUSE_DEPTH = 16

        /**
         * Classifies a non-network [result] into its lazy control-lane cause class (decision 6):
         * - [LazyFailureClass.NeedsLogin]: `UserAuthRequired(keyNeedsUserForEachSign = false)`, `InputRequired`,
         *   `InputCancelled`, or `Failed` with a [MissingSecretException] in the cause chain.
         * - [LazyFailureClass.Stopped]: `HostKeyUnknown`, `HostKeyChanged`, `AuthFailed`, `KeyMissing`,
         *   `UserAuthRequired(keyNeedsUserForEachSign = true)`, or `LocalNetworkBlocked`.
         * - [LazyFailureClass.Failed]: each other `Failed` result.
         */
        fun classifyLazyFailure(result: SshAuthResult): LazyFailureClass = when (result) {
            is SshAuthResult.UserAuthRequired ->
                if (result.keyNeedsUserForEachSign) LazyFailureClass.Stopped else LazyFailureClass.NeedsLogin

            is SshAuthResult.InputRequired,
            is SshAuthResult.InputCancelled,
            -> LazyFailureClass.NeedsLogin

            is SshAuthResult.Failed -> {
                val hasMissingSecret = generateSequence(result.cause) { it.cause }
                    .take(MAX_CAUSE_DEPTH)
                    .any { it is MissingSecretException }
                if (hasMissingSecret) LazyFailureClass.NeedsLogin else LazyFailureClass.Failed
            }

            is SshAuthResult.HostKeyUnknown,
            is SshAuthResult.HostKeyChanged,
            is SshAuthResult.AuthFailed,
            is SshAuthResult.KeyMissing,
            is SshAuthResult.LocalNetworkBlocked,
            -> LazyFailureClass.Stopped

            SshAuthResult.Success,
            is SshAuthResult.NetworkError,
            -> LazyFailureClass.Failed
        }

        /** Maps a [SessionSupervisor.State] to its [SshLaneState] for `OrderedInputQueue`. */
        fun State.toSshLaneState(): SshLaneState = when (this) {
            State.Live -> SshLaneState.Live
            State.LossHold -> SshLaneState.LossHold
            State.Dormant -> SshLaneState.Dormant
            State.NetworkSettle -> SshLaneState.NetworkSettle
            is State.Reconnecting -> SshLaneState.Reconnecting
            is State.NeedsLogin -> SshLaneState.NeedsLogin
            is State.Failed -> SshLaneState.Failed
            is State.NeedsUser,
            State.Stopped,
            -> SshLaneState.Stopped
        }
    }
}
