package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.input.ComposerSubmitOutcome
import com.toxicbakery.app.bison.mosh.input.InputDeliveryOutcome
import com.toxicbakery.app.bison.mosh.input.MoshInputSink
import com.toxicbakery.app.bison.mosh.input.MoshKeyEncoder
import com.toxicbakery.app.bison.mosh.input.OrderedInputEvent
import com.toxicbakery.app.bison.mosh.input.OrderedInputQueue
import com.toxicbakery.app.bison.mosh.input.SshCallResult
import com.toxicbakery.app.bison.mosh.input.SshInputCaller
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMark
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMarkInfo
import com.toxicbakery.app.bison.mosh.surface.MoshSurfaceComposer
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MouseEncoding
import com.toxicbakery.app.bison.mosh.term.MouseTracking
import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientMouseButton
import com.toxicbakery.app.bison.protocol.ClientMouseEvent
import com.toxicbakery.app.bison.protocol.ClientMouseKind
import com.toxicbakery.app.bison.protocol.ClientMousePosition
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.HerdrLimits
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.logging.Arbor
import java.net.DatagramSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The outcome of sending user bytes to a Mosh pane session, including wake confirmation (decision 6, R10). */
enum class MoshSendResult {
    /** The bytes entered an active, unparked Mosh user stream. */
    Sent,

    /** A parked session woke and the server confirmed the bytes within the wake limit. */
    Confirmed,

    /** A parked session hit the wake limit without confirmation, or was already disabled by R10. */
    NotConfirmed,

    /** No active Mosh session exists for the pane. */
    NoSession,
}

/**
 * Host SSH operations that [MoshUdpEngine] invokes for lifecycle recovery, D4 checks, and PID cleanup (decision 6).
 */
internal interface MoshHostOperations {
    /** Stops [processes] by PID over SSH. Returns true when the stop command completed cleanly. */
    suspend fun stopServers(machineId: String, processes: List<MoshServerProcess>): Boolean

    /**
     * Checks with `ps -p` which [processes] still run on the host.
     * Returns the set of alive PIDs, or null when the SSH check could not complete.
     */
    suspend fun checkLiveServerPids(machineId: String, processes: List<MoshServerProcess>): Set<Long>?

    /**
     * Starts Mosh sessions for [panes] on [machineId] (with the gate and attach check).
     * When [stopAllExisting] is true, stops all PIDs in the host PID file first.
     */
    suspend fun startPaneSessions(
        machineId: String,
        panes: List<MoshPaneTarget>,
        stopAllExisting: Boolean,
    ): MoshBootstrapBatchResult?

    /** Records a UDP failure for [machineId] on the current network in the 10-minute UDP failure memory. */
    fun recordUdpFailure(machineId: String, reason: String)

    /** Resets the shared RTT meter of [machineId] when its backbone changes. */
    fun resetRoundTrip(machineId: String)

    /** Refreshes the SSH `pane.read` surface of [machineId] after a fallback from Mosh to `pane.read`. */
    suspend fun refreshFallbackSurface(machineId: String)

    /** Returns true when the SSH control session of [machineId] is currently live. */
    fun isControlLaneLive(machineId: String): Boolean

    /** Returns the current [SshLaneState] for [machineId] from the supervisor, or [isControlLaneLive]. */
    fun controlLaneSshState(machineId: String): SshLaneState =
        if (isControlLaneLive(machineId)) SshLaneState.Live else SshLaneState.Dormant

    /** Requests a control-lane reconnect (called only when an SSH key meets [SshLaneState.Dormant]). */
    fun requestControlLaneReconnect(machineId: String) = Unit

    /** Requests a control-lane reconnect for an SSH-only operation (new pane start or non-Mosh pane read). */
    fun requestControlLaneReconnectForOperation(machineId: String) = requestControlLaneReconnect(machineId)

    /**
     * Closes the input worker after a post-write reply deadline, and starts a control-lane liveness check when
     * [inLiveState] is true (decision 5).
     */
    fun onInputWriteDeadlineExceeded(machineId: String, inLiveState: Boolean) = Unit

    /** Single-shot `pane.send_keys` on the input lane (no retry, no `pane.read`). */
    suspend fun sendKeysSingleShot(
        machineId: String,
        paneId: String,
        keys: List<String>,
        lockWaitDeadlineMs: Long,
        replyDeadlineMs: Long,
    ): SshCallResult = SshCallResult.FailedBeforeWrite("No SSH input handler configured")

    /** Single-shot `pane.send_input` with `keys: []` on the input lane (no retry, no `pane.read`). */
    suspend fun sendLargePasteSingleShot(
        machineId: String,
        paneId: String,
        text: String,
        lockWaitDeadlineMs: Long,
        replyDeadlineMs: Long,
    ): SshCallResult = SshCallResult.FailedBeforeWrite("No SSH input handler configured")

    /** Single-shot held input event over SSH when a pane falls back from Mosh (no retry). */
    suspend fun sendFallbackInputSingleShot(
        machineId: String,
        paneId: String,
        event: ClientPaneInputEvent,
    ): SshCallResult = SshCallResult.FailedBeforeWrite("No SSH input handler configured")

    /** Single-shot held composer prompt over SSH when a pane falls back from Mosh (no retry). */
    suspend fun sendFallbackComposerPromptSingleShot(
        machineId: String,
        paneId: String,
        text: String,
    ): SshCallResult = SshCallResult.FailedBeforeWrite("No SSH input handler configured")
}

/**
 * Android engine for per-pane Mosh UDP sessions and their full lifecycle (issue #22, decision 6).
 *
 * Each visible pane of the shown machine holds one [MoshConnection] to a host `mosh-server` running
 * `herdr terminal attach <terminal_id>`. For a machine on the Mosh backbone, this engine is the only source of frame
 * content: it composes Mosh screens and fallback `pane.read` ANSI text through [MoshSurfaceComposer] and publishes
 * each [PaneSurfaceFrame] in the frame lock of the machine, at most once each [FRAME_THROTTLE_INTERVAL] (16 ms).
 *
 * Lifecycle rules (decision 6):
 * - Hidden panes detach over Mosh (`0x02 q`, waiting up to 2 s for the end state) after 15 s off the screen.
 * - Ended sessions while the pane stays on the screen restart with the attach check and backoff (5 s, 30 s, 120 s).
 * - Silent servers (no reply for 10 s, also after one new socket, with no network change in the last 10 s and a
 *   `Live` SSH lane) stop by PID and restart. Two failed starts in 10 minutes fall back to `pane.read` (or frozen
 *   screen for [TransportMode.MoshOnly]), and the count resets at the next network change or foreground move.
 * - D4 UDP loss starts a 3 s window at the first datagram from a new socket (after a network change in the foreground
 *   or an unpark), never acts on a parked session, cancels on any authentic reply, verifies server PIDs with `ps -p`
 *   first (dead PIDs trigger restart, not D4), stops servers by PID (repeating on failure at the next `Live`), marks
 *   panes `UdpBlocked` plus `NotConfirmed` for unacknowledged keys, switches `AutoPreferMosh` to `SshEndpoint`, and
 *   retries Mosh at the next network change.
 * - Background parking stops all sends, wakes for a single user state up to 10 s (waiting for `onAvailable` when no
 *   network is available), applies R10 on wake timeout (never delivers later, never unparks, never sends a detach
 *   diff, stops by PID at open-lane detach or next SSH contact), detaches after 3 minutes in the background, and
 *   applies the long-background rule using the injected [elapsedRealtimeMs] clock (>= 3 minutes stops old servers
 *   by PID and starts fresh sessions with no unpark and no D4).
 */
class MoshUdpEngine(
    private val sshDebugLog: SshDebugLog,
    private val paneSurfaceBus: PaneSurfaceBus,
    private val sshStateManager: SshStateManager,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val frameThrottleInterval: Duration = FRAME_THROTTLE_INTERVAL,
    scope: CoroutineScope? = null,
    elapsedRealtimeMs: (() -> Long)? = null,
    private val hiddenPaneDetachDelay: Duration = HIDDEN_PANE_DETACH_DELAY,
    private val backgroundDetachDelay: Duration = BACKGROUND_DETACH_DELAY,
    private val longBackgroundThreshold: Duration = LONG_BACKGROUND_THRESHOLD,
    private val detachWaitTimeout: Duration = DETACH_WAIT_TIMEOUT,
    private val silenceRestartTimeout: Duration = SILENCE_RESTART_TIMEOUT,
    private val silencePostRoamTimeout: Duration = SILENCE_POST_ROAM_TIMEOUT,
    private val networkChangeSilenceSuppression: Duration = NETWORK_CHANGE_SILENCE_SUPPRESSION,
    private val d4Window: Duration = D4_WINDOW,
    private val restartBackoffDelays: List<Duration> = RESTART_BACKOFF_DELAYS,
    private val restartFailureWindow: Duration = RESTART_FAILURE_WINDOW,
    private val maxFailedStartsInWindow: Int = MAX_FAILED_STARTS_IN_WINDOW,
    private val wakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
    private val composerEnterLimitMs: Long = OrderedInputQueue.COMPOSER_ENTER_LIMIT_MS,
) : MoshSessionEngine, RealHerdrSshClient.MoshControlSink {

    internal val sessionScope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val engineStartMark: TimeMark = timeSource.markNow()
    private val elapsedRealtimeClock: () -> Long = elapsedRealtimeMs ?: {
        engineStartMark.elapsedNow().inWholeMilliseconds
    }

    @Volatile
    private var frameLock: (machineId: String, block: () -> Unit) -> Unit = { _, block -> block() }

    @Volatile
    private var rttListener: ((machineId: String, sample: Duration) -> Unit)? = null

    @Volatile
    private var serverStopper: (suspend (machineId: String, processes: List<MoshServerProcess>) -> Unit)? = null

    @Volatile
    private var hostOps: MoshHostOperations? = null

    @Volatile
    private var activeNetworkBinding: NetworkBinding = NetworkBinding.DEFAULT

    private val _networkAvailable = MutableStateFlow(true)

    /** Optional test observer invoked inside the frame lock right before each engine frame publishes. */
    @Volatile
    internal var onEngineFramePublished: ((machineId: String, frame: PaneSurfaceFrame) -> Unit)? = null

    private val machines = ConcurrentHashMap<String, MachineMoshState>()
    private val nextWatchId = AtomicLong(1L)

    private class PaneRestartHistory {
        var consecutiveRestarts: Int = 0
        val failedStartMarks: ArrayDeque<TimeMark> = ArrayDeque()

        fun prune(window: Duration) {
            while (failedStartMarks.isNotEmpty() && failedStartMarks.first().elapsedNow() >= window) {
                failedStartMarks.removeFirst()
            }
        }

        fun hasReachedFailureLimit(window: Duration, maxFailures: Int): Boolean {
            prune(window)
            return failedStartMarks.size >= maxFailures
        }

        fun recordFailure(now: TimeMark, window: Duration) {
            failedStartMarks.addLast(now)
            prune(window)
        }

        fun nextBackoff(delays: List<Duration>): Duration {
            val idx = consecutiveRestarts.coerceIn(0, delays.lastIndex)
            consecutiveRestarts++
            return delays[idx]
        }

        fun reset() {
            consecutiveRestarts = 0
            failedStartMarks.clear()
        }
    }

    private class D4Watch(
        val id: Long,
        val windowStartMark: TimeMark,
        val baselineContacts: Map<String, Long>,
        var sshVerifiedAfterChange: Boolean = false,
        var windowExpired: Boolean = false,
        var evaluating: Boolean = false,
    )

    private enum class SilenceAction {
        WaitMore,
        WaitForNetworkSuppression,
        RoamFirst,
        WaitForLiveLane,
        RestartNow,
    }

    private class PaneSession(
        val paneId: String,
        val terminalId: String,
        val pid: Long,
        val udpPort: Int,
        val connection: MoshConnection<MoshScreen>,
        var sentCols: Int,
        var sentRows: Int,
        var lastReplyMark: TimeMark,
        var collectorJob: Job? = null,
        var silenceJob: Job? = null,
        var detaching: Boolean = false,
        var r10Poisoned: Boolean = false,
        var roamedDuringSilence: Boolean = false,
        var wakeStartMark: TimeMark? = null,
        val pendingInputEventIndices: ArrayDeque<Long> = ArrayDeque(),
    ) {
        fun recordInputEvent(eventIndex: Long) {
            pendingInputEventIndices.addLast(eventIndex)
        }

        fun pruneAcknowledgedInputs(acknowledgedCount: Long) {
            while (pendingInputEventIndices.isNotEmpty() && pendingInputEventIndices.first() <= acknowledgedCount) {
                pendingInputEventIndices.removeFirst()
            }
        }

        fun unconfirmedInputCount(): Int {
            pruneAcknowledgedInputs(connection.acknowledgedEventCount.value)
            return pendingInputEventIndices.size
        }
    }

    private class MachineMoshState(
        val machineId: String,
        var transportMode: TransportMode,
        var snapshot: ClientShellSnapshot,
        var layout: PaneLayoutSnapshot?,
        val sessions: MutableMap<String, PaneSession> = LinkedHashMap(),
        val paneMarks: MutableMap<String, MoshPaneMarkInfo> = LinkedHashMap(),
        val fallbackAnsiByPane: MutableMap<String, String> = LinkedHashMap(),
        val frozenScreensByPane: MutableMap<String, MoshScreen> = LinkedHashMap(),
        var paneScrolls: Map<String, PaneSurfaceScroll> = emptyMap(),
        val lastReplyByPane: MutableMap<String, TimeMark> = LinkedHashMap(),
        val hiddenDetachJobs: MutableMap<String, Job> = LinkedHashMap(),
        val restartJobs: MutableMap<String, Job> = LinkedHashMap(),
        val startingPanes: MutableSet<String> = LinkedHashSet(),
        val detachingPanes: MutableSet<String> = LinkedHashSet(),
        val inputQueues: MutableMap<String, OrderedInputQueue> = LinkedHashMap(),
        val restartHistoryByPane: MutableMap<String, PaneRestartHistory> = LinkedHashMap(),
        val inUsePanesOnScreen: MutableSet<String> = LinkedHashSet(),
        val r10PoisonedPanes: MutableSet<String> = LinkedHashSet(),
        val pendingStopProcesses: MutableList<MoshServerProcess> = mutableListOf(),
        var viewportCols: Int? = null,
        var viewportRows: Int? = null,
        var focusedPaneIdOverride: String? = null,
        var parked: Boolean = false,
        var parkedAtRealtimeMs: Long? = null,
        var detachedInBackground: Boolean = false,
        var backgroundDetachJob: Job? = null,
        var needsFreshSessionsOnLive: Boolean = false,
        var d4FallbackActive: Boolean = false,
        var moshOnlyRetryPending: Boolean = false,
        var moshOnlyRetryReady: Boolean = false,
        var lastNetworkChangeMark: TimeMark? = null,
        var d4Watch: D4Watch? = null,
        var d4Job: Job? = null,
        var freshStartJob: Job? = null,
        var roamedCount: Int = 0,
        var controlLane: MoshControlLaneState = MoshControlLaneState.Open,
        var sshLaneState: SshLaneState = SshLaneState.Live,
        var controlLaneCause: String? = null,
        val controlLaneFlow: MutableStateFlow<MoshControlLaneState> = MutableStateFlow(MoshControlLaneState.Open),
        val revision: AtomicLong = AtomicLong(1L),
        var lastPublishMark: TimeMark? = null,
        var lastPublishedSignature: ComposeSignature? = null,
        val frameSignal: Channel<Unit> = Channel(Channel.CONFLATED),
        var framePublishJob: Job? = null,
    ) {
        lateinit var sshInputCaller: SshInputCaller
    }

    private data class VisiblePaneMetadata(
        val paneId: String,
        val label: String?,
        val agentDisplay: String?,
        val agentStatus: AgentStatus?,
    )

    private data class ComposeSignature(
        val bootId: String,
        val focusedPaneId: String?,
        val focusedPaneIdOverride: String?,
        val layout: PaneLayoutSnapshot?,
        val visiblePanes: List<VisiblePaneMetadata>,
        val moshScreens: Map<String, MoshScreen>,
        val fallbackAnsiByPane: Map<String, String>,
        val paneMarks: Map<String, MoshPaneMarkInfo>,
        val paneScrolls: Map<String, PaneSurfaceScroll>,
        val viewportCols: Int?,
        val viewportRows: Int?,
    )

    private data class ComposeInputs(
        val snapshot: ClientShellSnapshot,
        val layout: PaneLayoutSnapshot?,
        val revision: ULong,
        val moshScreens: Map<String, MoshScreen>,
        val fallbackAnsiByPane: Map<String, String>,
        val paneMarks: Map<String, MoshPaneMarkInfo>,
        val paneScrolls: Map<String, PaneSurfaceScroll>,
        val viewportCols: Int?,
        val viewportRows: Int?,
        val focusedPaneIdOverride: String?,
        val lastReplyByPane: Map<String, TimeMark>,
        val controlLane: MoshControlLaneState,
        val controlLaneCause: String?,
    )

    /** Sets the per-machine frame lock function (`RealHerdrSshClient.withFrameLock`). */
    internal fun setFrameLock(lock: (machineId: String, block: () -> Unit) -> Unit) {
        frameLock = lock
    }

    /** Sets the receiver of measured Mosh RTT samples (`RealHerdrSshClient.recordMoshRoundTrip`). */
    internal fun setRttListener(listener: (machineId: String, sample: Duration) -> Unit) {
        rttListener = listener
    }

    /** Sets the host stop callback that kills `mosh-server` PIDs over SSH when a session stops. */
    internal fun setServerStopper(stopper: suspend (machineId: String, processes: List<MoshServerProcess>) -> Unit) {
        serverStopper = stopper
    }

    /** Sets the SSH host operations bridge used for restarts, `ps -p` D4 checks, and fallback refreshes. */
    internal fun setHostOperations(operations: MoshHostOperations) {
        hostOps = operations
    }

    /** Returns the network key of the newest Android [NetworkBinding] reported by the transport manager. */
    internal fun currentNetworkKey(): String = activeNetworkBinding.networkKey

    /** Binds [socket] to the active Android network when one was reported. */
    internal fun bindUdpSocket(socket: DatagramSocket) {
        activeNetworkBinding.bindSocket(socket)
    }

    /** Updates the active network binding and marks the network as available. */
    internal fun updateNetworkBinding(binding: NetworkBinding?) {
        if (binding != null) {
            activeNetworkBinding = binding
        }
        _networkAvailable.value = true
    }

    /** Records that the device lost its default network. Mosh sessions stay open and their timers continue. */
    internal fun onNetworkLost(binding: NetworkBinding? = null) {
        if (binding == null || binding.networkKey == activeNetworkBinding.networkKey) {
            _networkAvailable.value = false
        }
    }

    /** Returns true when [machineId] is tracked by the Mosh engine (including parked, detached, or D4-fallback). */
    internal fun hasMoshMachine(machineId: String): Boolean = machines.containsKey(machineId)

    /**
     * Registers [attachedSessions] and non-Mosh [paneMarks] for [machineId], starts collecting each session's screen
     * and RTT updates, starts silence watchdogs, publishes the initial [MoshMachineState], and publishes the first
     * composed [PaneSurfaceFrame] inside the machine's frame lock.
     */
    internal fun attachMachine(
        machineId: String,
        snapshot: ClientShellSnapshot,
        layout: PaneLayoutSnapshot?,
        paneScrolls: Map<String, PaneSurfaceScroll>,
        viewportSize: Pair<Int, Int>?,
        attachedSessions: List<MoshPaneAttachResult.Attached>,
        paneMarks: Map<String, MoshPaneMarkInfo>,
        initialFallbackAnsi: Map<String, String> = emptyMap(),
        transportMode: TransportMode = TransportMode.AutoPreferMosh,
    ) {
        closeLocalSessions(machineId)

        val state = MachineMoshState(
            machineId = machineId,
            transportMode = transportMode,
            snapshot = snapshot,
            layout = layout,
            paneScrolls = paneScrolls,
            viewportCols = viewportSize?.first,
            viewportRows = viewportSize?.second,
        )
        state.sshInputCaller = createSshInputCaller(state)
        state.paneMarks.putAll(paneMarks)
        state.fallbackAnsiByPane.putAll(initialFallbackAnsi)
        for ((paneId, info) in paneMarks) {
            if (info.mark == MoshPaneMark.InUseElsewhere) {
                state.inUsePanesOnScreen += paneId
            }
            if (transportMode == TransportMode.MoshOnly &&
                (info.mark == MoshPaneMark.Failed || info.mark == MoshPaneMark.UdpBlocked)
            ) {
                state.moshOnlyRetryPending = true
            }
        }

        val initialRects = MoshSurfaceComposer.paneRects(
            snapshot = snapshot,
            layout = layout,
            viewportCols = viewportSize?.first,
            viewportRows = viewportSize?.second,
        )

        val now = timeSource.markNow()
        for (attached in attachedSessions) {
            val rect = initialRects[attached.paneId]
            val cols = rect?.width?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.columns
            val rows = rect?.height?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.rows
            state.paneMarks[attached.paneId] = MoshPaneMarkInfo(MoshPaneMark.Mosh)
            val contactMark = attached.connection.lastContactMark.value ?: now
            state.lastReplyByPane[attached.paneId] = contactMark
            attached.firstRttMs?.let { sampleMs ->
                rttListener?.invoke(machineId, sampleMs.milliseconds)
            }
            val session = PaneSession(
                paneId = attached.paneId,
                terminalId = attached.terminalId,
                pid = attached.pid,
                udpPort = attached.udpPort,
                connection = attached.connection,
                sentCols = cols,
                sentRows = rows,
                lastReplyMark = contactMark,
            )
            state.sessions[attached.paneId] = session
            state.fallbackAnsiByPane.remove(attached.paneId)
            val sink = createInputSink(state, session)
            val queue = getOrCreateQueueLocked(state, attached.paneId, initialSink = sink)
            queue.onAttached(sink)
        }

        // Put state in machines before coroutine launch so watchdogs and collectors always see it on first check.
        machines[machineId] = state
        publishLatestFrameNow(state)
        synchronized(state) {
            if (machines[machineId] === state) {
                for (session in state.sessions.values) {
                    if (!session.detaching) {
                        session.collectorJob = startSessionCollector(state, session)
                        if (!state.parked) {
                            session.silenceJob = startSilenceWatchdog(state, session)
                        }
                    }
                }
                state.framePublishJob = startFramePublisher(state)
            }
        }

        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Attached ${attachedSessions.size} Mosh pane session(s) for $machineId.",
        )
    }

    override fun isSessionActive(machineId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.sessions.isNotEmpty() }
    }

    override fun isMoshActive(machineId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { isMoshActiveLocked(state) }
    }

    private fun isMoshActiveLocked(state: MachineMoshState): Boolean =
        !state.d4FallbackActive && (
            state.sessions.isNotEmpty() ||
                state.restartJobs.isNotEmpty() ||
                state.startingPanes.isNotEmpty() ||
                (!state.parked && state.needsFreshSessionsOnLive) ||
                state.transportMode == TransportMode.MoshOnly
            )

    override fun isPaneSessionActive(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.sessions.containsKey(paneId) }
    }

    override fun activePaneIds(machineId: String): Set<String> {
        val state = machines[machineId] ?: return emptySet()
        return synchronized(state) { state.sessions.keys.toSet() }
    }

    override fun paneReadSkippedIds(machineId: String): Set<String> {
        val state = machines[machineId] ?: return emptySet()
        return synchronized(state) {
            if (state.transportMode == TransportMode.MoshOnly) {
                val visible = MoshSurfaceComposer.paneRects(
                    snapshot = state.snapshot,
                    layout = state.layout,
                    viewportCols = state.viewportCols,
                    viewportRows = state.viewportRows,
                ).keys
                state.sessions.keys + state.frozenScreensByPane.keys + visible
            } else {
                state.sessions.keys.toSet()
            }
        }
    }

    /** Returns the terminal modes of the active Mosh session for [paneId], or default modes. */
    fun paneModes(machineId: String, paneId: String): ScreenModes {
        val state = machines[machineId] ?: return ScreenModes()
        val connection = synchronized(state) { state.sessions[paneId]?.connection } ?: return ScreenModes()
        return connection.hostState.value.modes
    }

    override fun paneScreenText(machineId: String, paneId: String): String? {
        val state = machines[machineId] ?: return null
        val screen = synchronized(state) {
            state.sessions[paneId]?.connection?.hostState?.value ?: state.frozenScreensByPane[paneId]
        } ?: return null
        return screen.text()
    }

    /** Returns the active server processes of [machineId] (for host PID cleanup). */
    internal fun activeServerProcesses(machineId: String): List<MoshServerProcess> {
        val state = machines[machineId] ?: return emptyList()
        return synchronized(state) {
            state.sessions.values.map { session -> MoshServerProcess(session.terminalId, session.pid) }
        }
    }

    /** Returns true when the machine has a parked or active session that was disabled by R10. */
    internal fun isPanePoisonedByR10(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { paneId in state.r10PoisonedPanes }
    }

    /**
     * Returns true when [paneId] on [machineId] should route input and prompts through its [OrderedInputQueue]:
     * active Mosh session, starting/restarting/attach-check transition, detach in flight, or non-idle draining queue.
     */
    internal fun handlesPaneInput(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { handlesPaneInputLocked(state, paneId) }
    }

    /**
     * Enqueues a semantic pane [event] into the per-pane [OrderedInputQueue] of [paneId] on [machineId] (decision 5).
     *
     * Returns false when [paneId] is not managed by the Mosh engine (so the caller uses the SSH path) or when a paste
     * exceeds [HerdrLimits.MAX_REQUEST_BYTES] (refused before send, emitting [TransportFeedback.PasteTooLarge]).
     */
    internal fun enqueuePaneInput(
        machineId: String,
        paneId: String,
        event: ClientPaneInputEvent,
    ): Boolean {
        val state = machines[machineId] ?: return false
        if (event is ClientPaneInputEvent.Paste) {
            val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, event.text)
            if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
                sshStateManager.emitTransportFeedback(TransportFeedback.PasteTooLarge(machineId, paneId))
                sshDebugLog.record(
                    machineId = machineId,
                    tag = LOG_TAG,
                    message = "Refused paste to $paneId ($requestBytes bytes > ${HerdrLimits.MAX_REQUEST_BYTES}).",
                    isError = true,
                )
                return false
            }
        }
        val queue = synchronized(state) {
            if (!handlesPaneInputLocked(state, paneId)) return false
            getOrCreateQueueLocked(state, paneId, initialSink = state.sessions[paneId]?.let { createInputSink(state, it) })
        }
        return queue.enqueue(event)
    }

    /**
     * Enqueues a composer prompt [text] for [paneId] on [machineId] using rule R2 (paste + held Enter as a queue item).
     *
     * Returns false when [paneId] is not managed by the Mosh engine or when [text] exceeds
     * [HerdrLimits.MAX_REQUEST_BYTES] (emitting [TransportFeedback.PromptNotSent]).
     */
    internal fun enqueueComposerSubmit(
        machineId: String,
        paneId: String,
        text: String,
    ): Boolean {
        val state = machines[machineId] ?: return false
        if (text.isEmpty()) return true
        val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, text)
        if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
            sshStateManager.emitTransportFeedback(TransportFeedback.PromptNotSent(machineId, paneId))
            sshDebugLog.record(
                machineId = machineId,
                tag = LOG_TAG,
                message = "Refused prompt to $paneId ($requestBytes bytes > ${HerdrLimits.MAX_REQUEST_BYTES}).",
                isError = true,
            )
            return false
        }
        val queue = synchronized(state) {
            if (!handlesPaneInputLocked(state, paneId)) return false
            getOrCreateQueueLocked(state, paneId, initialSink = state.sessions[paneId]?.let { createInputSink(state, it) })
        }
        return queue.enqueueComposerSubmit(text)
    }

    /**
     * Converts a scroll request for [paneId] to [offsetFromBottom] into SGR mouse wheel events in the pane's
     * [OrderedInputQueue] when the Mosh screen shows a mouse mode and `?1006` (decision 5).
     *
     * Returns true when handled over Mosh, or false so the caller keeps the SSH `pane.scroll` RPC.
     */
    internal fun tryScrollPane(
        machineId: String,
        paneId: String,
        offsetFromBottom: Int,
    ): Boolean {
        val state = machines[machineId] ?: return false
        val wheelEvents: List<ClientPaneInputEvent.Mouse>
        val queue: OrderedInputQueue
        synchronized(state) {
            val session = state.sessions[paneId] ?: return false
            val modes = session.connection.hostState.value.modes
            if (modes.mouseTracking == MouseTracking.Off || modes.mouseEncoding != MouseEncoding.Sgr) {
                return false
            }
            val currentOffset = state.paneScrolls[paneId]?.offsetFromBottom?.toInt() ?: 0
            val targetOffset = offsetFromBottom.coerceAtLeast(0)
            val deltaLines = targetOffset - currentOffset
            if (deltaLines == 0) return true
            val steps = ((abs(deltaLines) + MoshKeyEncoder.DEFAULT_WHEEL_LINES - 1) / MoshKeyEncoder.DEFAULT_WHEEL_LINES)
                .coerceAtLeast(1)
            val kind = if (deltaLines > 0) ClientMouseKind.ScrollUp else ClientMouseKind.ScrollDown
            val col = (session.sentCols / 2).coerceAtLeast(0).toUShort()
            val row = (session.sentRows / 2).coerceAtLeast(0).toUShort()
            val existingScroll = state.paneScrolls[paneId] ?: PaneSurfaceScroll()
            state.paneScrolls = state.paneScrolls + (
                paneId to existingScroll.copy(offsetFromBottom = targetOffset.toUInt())
                )
            wheelEvents = List(steps) {
                ClientPaneInputEvent.Mouse(
                    ClientMouseEvent(
                        kind = kind,
                        button = ClientMouseButton.None,
                        position = ClientMousePosition(col = col, row = row),
                    ),
                )
            }
            queue = getOrCreateQueueLocked(state, paneId, initialSink = createInputSink(state, session))
        }
        for (ev in wheelEvents) {
            queue.enqueue(ev)
        }
        return true
    }

    /**
     * Sends a notification action key ([ClientKeyCode.Enter] for Approve, [ClientKeyCode.Escape] for Reject) to a Mosh
     * pane, waking a parked session when in the background (decision 5, decision 6, R10).
     *
     * Returns null when [paneId] has no Mosh session (so the caller uses SSH).
     */
    internal suspend fun sendNotificationKey(
        machineId: String,
        paneId: String,
        keyCode: ClientKeyCode,
    ): NotificationInputResult? {
        val state = machines[machineId] ?: return null
        val queue: OrderedInputQueue = synchronized(state) {
            if (paneId in state.r10PoisonedPanes) return NotificationInputResult.OpenAppToAnswer
            val session = state.sessions[paneId] ?: return null
            if (state.parked) session.wakeStartMark = timeSource.markNow()
            getOrCreateQueueLocked(state, paneId, initialSink = createInputSink(state, session))
        }
        return when (queue.enqueueInputAndWait(ClientPaneInputEvent.Key(ClientKeyEvent(code = keyCode)))) {
            InputDeliveryOutcome.Sent -> NotificationInputResult.Sent
            InputDeliveryOutcome.WakeTimedOut -> NotificationInputResult.OpenAppToAnswer
            InputDeliveryOutcome.Refused -> NotificationInputResult.Failed("Refused")
            InputDeliveryOutcome.Failed -> NotificationInputResult.Failed(null)
        }
    }

    /**
     * Sends a notification inline reply ([text] as paste + held Enter) to a Mosh pane, waking a parked session when in
     * the background (decision 5, decision 6, R2, R9, R10).
     *
     * Returns null when [paneId] has no Mosh session (so the caller uses SSH).
     */
    internal suspend fun sendNotificationReply(
        machineId: String,
        paneId: String,
        text: String,
    ): NotificationInputResult? {
        val state = machines[machineId] ?: return null
        val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, text)
        if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
            sshStateManager.emitTransportFeedback(TransportFeedback.PromptNotSent(machineId, paneId))
            return NotificationInputResult.PromptNotSent
        }
        val queue: OrderedInputQueue = synchronized(state) {
            if (paneId in state.r10PoisonedPanes) return NotificationInputResult.OpenAppToAnswer
            val session = state.sessions[paneId] ?: return null
            if (state.parked) session.wakeStartMark = timeSource.markNow()
            getOrCreateQueueLocked(state, paneId, initialSink = createInputSink(state, session))
        }
        return when (queue.enqueueComposerSubmitAndWait(text)) {
            ComposerSubmitOutcome.Sent -> NotificationInputResult.Sent
            ComposerSubmitOutcome.WakeTimedOut -> NotificationInputResult.OpenAppToAnswer
            ComposerSubmitOutcome.PromptNotSent -> NotificationInputResult.PromptNotSent
        }
    }

    /**
     * Initiates a queued detach (`0x02 q`) of [paneId] on [machineId] and waits up to [detachWaitTimeout] for the end
     * state. Any input enqueued after this call waits behind the detach item until the end state and then drains over
     * SSH (decision 5, test 17).
     */
    internal suspend fun detachPaneSession(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        val session = synchronized(state) {
            state.hiddenDetachJobs.remove(paneId)?.cancel()
            val existing = state.sessions[paneId] ?: return false
            existing.detaching = true
            existing.silenceJob?.cancel()
            existing.silenceJob = null
            state.detachingPanes += paneId
            existing
        }
        detachSessionAndRemove(state, session)
        return true
    }

    /** Suspends until [paneId]'s [OrderedInputQueue] has drained all queued and in-flight items. */
    internal suspend fun awaitPaneQueueIdle(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        val queue = synchronized(state) { state.inputQueues[paneId] } ?: return
        queue.awaitIdle()
    }

    /** Marks [paneId] as starting so input arriving before its attach check passes stays queued (test 16). */
    internal fun markPaneStartingForInput(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        synchronized(state) {
            state.startingPanes += paneId
            val queue = getOrCreateQueueLocked(state, paneId, initialSink = null)
            queue.onSessionRestarting()
        }
    }

    /**
     * Sets the [SshLaneState] for [machineId] directly (used by tests and PR 13's lazy control lane states).
     */
    internal fun setSshLaneState(machineId: String, laneState: SshLaneState) {
        val state = machines[machineId] ?: return
        val queues: List<OrderedInputQueue>
        synchronized(state) {
            state.sshLaneState = laneState
            queues = if (laneState == SshLaneState.Live) state.inputQueues.values.toList() else emptyList()
        }
        for (queue in queues) {
            queue.onControlLaneVerified()
        }
    }

    private fun handlesPaneInputLocked(state: MachineMoshState, paneId: String): Boolean {
        if (paneId in state.sessions ||
            paneId in state.startingPanes ||
            paneId in state.restartJobs ||
            paneId in state.detachingPanes ||
            paneId in state.r10PoisonedPanes
        ) {
            return true
        }
        val queue = state.inputQueues[paneId]
        return queue != null && !queue.isIdle.value
    }

    private fun getOrCreateQueueLocked(
        state: MachineMoshState,
        paneId: String,
        initialSink: MoshInputSink?,
        startInSshFallback: Boolean = false,
    ): OrderedInputQueue = state.inputQueues.getOrPut(paneId) {
        OrderedInputQueue(
            paneId = paneId,
            sshCaller = state.sshInputCaller,
            scope = sessionScope,
            initialSink = initialSink,
            startInSshFallback = startInSshFallback,
            timeSource = timeSource,
            composerEnterLimitMs = composerEnterLimitMs,
            onEvent = { event -> handleOrderedInputEvent(state, event) },
        )
    }

    private fun handleOrderedInputEvent(state: MachineMoshState, event: OrderedInputEvent) {
        when (event) {
            is OrderedInputEvent.PasteRefused -> {
                sshStateManager.emitTransportFeedback(TransportFeedback.PasteTooLarge(state.machineId, event.paneId))
                sshDebugLog.record(
                    machineId = state.machineId,
                    tag = LOG_TAG,
                    message = "Refused paste to ${event.paneId}: ${event.reason}",
                    isError = true,
                )
            }

            is OrderedInputEvent.PasteFailed -> {
                sshStateManager.emitTransportFeedback(TransportFeedback.PasteDidNotArrive(state.machineId, event.paneId))
                sshDebugLog.record(
                    machineId = state.machineId,
                    tag = LOG_TAG,
                    message = "Large paste to ${event.paneId} failed: ${event.reason}",
                    isError = true,
                )
            }

            is OrderedInputEvent.PromptNotSent -> {
                if (event.countedUnconfirmed) {
                    var updated = false
                    synchronized(state) {
                        if (machines[state.machineId] === state) {
                            val existing = state.paneMarks[event.paneId]
                            val nextMark = when {
                                existing == null || existing.mark == MoshPaneMark.Mosh -> MoshPaneMark.NotConfirmed
                                else -> existing.mark
                            }
                            state.paneMarks[event.paneId] = MoshPaneMarkInfo(
                                mark = nextMark,
                                unconfirmedCount = (existing?.unconfirmedCount ?: 0) + 1,
                                reason = existing?.reason ?: PROMPT_NOT_SENT_REASON,
                            )
                            updated = true
                        }
                    }
                    if (updated) {
                        publishMachineState(state)
                    }
                }
                sshStateManager.emitTransportFeedback(TransportFeedback.PromptNotSent(state.machineId, event.paneId))
                sshDebugLog.record(
                    machineId = state.machineId,
                    tag = LOG_TAG,
                    message = "Prompt not sent to ${event.paneId}: ${event.reason}",
                    isError = true,
                )
            }
        }
    }

    private fun createSshInputCaller(state: MachineMoshState): SshInputCaller = object : SshInputCaller {
        override fun laneState(): SshLaneState {
            val recorded = synchronized(state) { state.sshLaneState }
            if (recorded != SshLaneState.Live) return recorded
            val ops = hostOps ?: return SshLaneState.Live
            return ops.controlLaneSshState(state.machineId)
        }

        override fun requestReconnect() {
            hostOps?.requestControlLaneReconnect(state.machineId)
        }

        override fun onWriteDeadlineExceeded(inLiveState: Boolean) {
            hostOps?.onInputWriteDeadlineExceeded(state.machineId, inLiveState)
        }

        override suspend fun sendKeys(
            paneId: String,
            keys: List<String>,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            val ops = hostOps ?: return SshCallResult.FailedBeforeWrite("No SSH host operations")
            return ops.sendKeysSingleShot(state.machineId, paneId, keys, lockWaitDeadlineMs, replyDeadlineMs)
        }

        override suspend fun sendLargePaste(
            paneId: String,
            text: String,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            val ops = hostOps ?: return SshCallResult.FailedBeforeWrite("No SSH host operations")
            return ops.sendLargePasteSingleShot(state.machineId, paneId, text, lockWaitDeadlineMs, replyDeadlineMs)
        }

        override suspend fun sendFallbackInput(
            paneId: String,
            event: ClientPaneInputEvent,
        ): SshCallResult {
            val ops = hostOps ?: return SshCallResult.FailedBeforeWrite("No SSH host operations")
            return ops.sendFallbackInputSingleShot(state.machineId, paneId, event)
        }

        override suspend fun sendFallbackComposerPrompt(
            paneId: String,
            text: String,
        ): SshCallResult {
            val ops = hostOps ?: return SshCallResult.FailedBeforeWrite("No SSH host operations")
            return ops.sendFallbackComposerPromptSingleShot(state.machineId, paneId, text)
        }
    }

    private fun createInputSink(state: MachineMoshState, session: PaneSession): MoshInputSink =
        object : MoshInputSink {
            override val screenModes: ScreenModes get() = session.connection.hostState.value.modes
            override val smoothedRttMs: Long? get() = session.connection.smoothedRttMs.value
            override val acknowledgedEventCount: StateFlow<Long> get() = session.connection.acknowledgedEventCount
            override val echoedEventCount: StateFlow<Long> get() = session.connection.echoedEventCount
            override val isEnded: StateFlow<Boolean> get() = session.connection.isEnded

            override suspend fun sendKeys(bytes: ByteArray, waitForEchoAck: Boolean): Long? {
                val (isParked, poisoned) = synchronized(state) {
                    val isP = state.parked
                    val pois = session.r10Poisoned || session.paneId in state.r10PoisonedPanes
                    if (isP && !pois && session.wakeStartMark == null) {
                        session.wakeStartMark = timeSource.markNow()
                    }
                    isP to pois
                }
                if (poisoned) return null
                if (isParked && !_networkAvailable.value) {
                    val remaining = remainingWakeBudget(state, session)
                    val cameBack = if (remaining > Duration.ZERO) {
                        withTimeoutOrNull(remaining) {
                            _networkAvailable.first { available -> available }
                        }
                    } else {
                        null
                    }
                    if (cameBack == null) {
                        poisonSessionForR10(state, session, extraUnconfirmed = 1)
                        return null
                    }
                }
                if (isParked && remainingWakeBudget(state, session) <= Duration.ZERO) {
                    poisonSessionForR10(state, session, extraUnconfirmed = 1)
                    return null
                }
                val index = session.connection.sendKeys(bytes, waitForEchoAck = waitForEchoAck) ?: return null
                synchronized(state) {
                    session.recordInputEvent(index)
                }
                return index
            }

            override suspend fun awaitDeliveredIfParked(eventIndex: Long): Boolean {
                val isParked = synchronized(state) { state.parked }
                if (!isParked) return true
                if (session.r10Poisoned) return false
                val remaining = remainingWakeBudget(state, session)
                val outcome = if (remaining > Duration.ZERO) {
                    withTimeoutOrNull(remaining) {
                        combine(
                            session.connection.acknowledgedEventCount,
                            session.connection.wakeTimedOut,
                            session.connection.isEnded,
                        ) { acked, timedOut, ended ->
                            when {
                                acked >= eventIndex -> true
                                timedOut || ended || session.connection.isClosed -> false
                                else -> null
                            }
                        }.first { value -> value != null }
                    }
                } else {
                    null
                }
                if (outcome == true) {
                    synchronized(state) {
                        session.pruneAcknowledgedInputs(session.connection.acknowledgedEventCount.value)
                        session.wakeStartMark = null
                    }
                    return true
                }
                poisonSessionForR10(state, session, extraUnconfirmed = 0)
                return false
            }
        }

    private fun remainingWakeBudget(state: MachineMoshState, session: PaneSession): Duration {
        val start = synchronized(state) { session.wakeStartMark } ?: return wakeTimeout
        return (wakeTimeout - start.elapsedNow()).coerceAtLeast(Duration.ZERO)
    }

    override suspend fun sendInput(machineId: String, paneId: String, bytes: ByteArray): Boolean =
        when (sendInputWithConfirmation(machineId, paneId, bytes, waitForEchoAck = false)) {
            MoshSendResult.Sent, MoshSendResult.Confirmed -> true
            MoshSendResult.NotConfirmed, MoshSendResult.NoSession -> false
        }

    /**
     * Sends [bytes] to [paneId] on [machineId].
     *
     * When the session is parked, wakes it on the current network (waiting for `onAvailable` within [wakeTimeout]
     * when no network is available) and waits for server acknowledgment (or echo ack when [waitForEchoAck] is true).
     * When the limit passes with no confirmation, applies R10: never delivers that input later, never unparks that
     * session, marks the pane [MoshPaneMark.NotConfirmed], and queues the server PID for stop at next SSH contact.
     */
    suspend fun sendInputWithConfirmation(
        machineId: String,
        paneId: String,
        bytes: ByteArray,
        waitForEchoAck: Boolean = false,
    ): MoshSendResult {
        val state = machines[machineId] ?: return MoshSendResult.NoSession
        val (session, isParked, alreadyPoisoned) = synchronized(state) {
            Triple(
                state.sessions[paneId],
                state.parked,
                paneId in state.r10PoisonedPanes,
            )
        }
        if (alreadyPoisoned) return MoshSendResult.NotConfirmed
        if (session == null) return MoshSendResult.NoSession
        if (bytes.isEmpty()) return if (isParked) MoshSendResult.Confirmed else MoshSendResult.Sent

        if (!isParked) {
            val eventIndex = session.connection.sendKeys(bytes, waitForEchoAck = waitForEchoAck)
                ?: return MoshSendResult.NoSession
            synchronized(state) {
                session.recordInputEvent(eventIndex)
            }
            return MoshSendResult.Sent
        }

        // Parked wake path (decision 6, R10).
        val wakeStart = timeSource.markNow()
        if (!_networkAvailable.value) {
            val cameBack = withTimeoutOrNull(wakeTimeout) {
                _networkAvailable.first { available -> available }
            }
            if (cameBack == null) {
                poisonSessionForR10(state, session, extraUnconfirmed = 1)
                return MoshSendResult.NotConfirmed
            }
        }

        val remainingBeforeSend = (wakeTimeout - wakeStart.elapsedNow()).coerceAtLeast(Duration.ZERO)
        if (remainingBeforeSend <= Duration.ZERO) {
            poisonSessionForR10(state, session, extraUnconfirmed = 1)
            return MoshSendResult.NotConfirmed
        }

        val eventIndex = session.connection.sendKeys(bytes, waitForEchoAck = waitForEchoAck)
            ?: run {
                poisonSessionForR10(state, session, extraUnconfirmed = 1)
                return MoshSendResult.NotConfirmed
            }
        synchronized(state) {
            session.recordInputEvent(eventIndex)
        }

        val remainingAfterSend = (wakeTimeout - wakeStart.elapsedNow()).coerceAtLeast(Duration.ZERO)
        val confirmationFlow = if (waitForEchoAck) {
            session.connection.echoedEventCount
        } else {
            session.connection.acknowledgedEventCount
        }
        val outcome = withTimeoutOrNull(remainingAfterSend) {
            combine(
                confirmationFlow,
                session.connection.wakeTimedOut,
                session.connection.isEnded,
            ) { confirmedCount, timedOut, ended ->
                when {
                    confirmedCount >= eventIndex -> true
                    timedOut || ended || session.connection.isClosed -> false
                    else -> null
                }
            }.first { value -> value != null }
        }
        if (outcome == true) {
            synchronized(state) {
                session.pruneAcknowledgedInputs(session.connection.acknowledgedEventCount.value)
            }
            return MoshSendResult.Confirmed
        }

        poisonSessionForR10(state, session, extraUnconfirmed = 0)
        return MoshSendResult.NotConfirmed
    }

    override suspend fun refresh(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        val connection = synchronized(state) {
            state.lastPublishedSignature = null
            state.sessions[paneId]?.connection
        } ?: return false
        connection.refresh()
        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Sent Mosh recovery refresh to $paneId.",
        )
        return true
    }

    override suspend fun resize(machineId: String, cols: UShort, rows: UShort): Boolean {
        val state = machines[machineId] ?: return false
        val targetCols = cols.toInt().coerceIn(MIN_VIEWPORT_COLS, MAX_VIEWPORT_COLS)
        val targetRows = rows.toInt().coerceIn(MIN_VIEWPORT_ROWS, MAX_VIEWPORT_ROWS)
        val resizeActions = computeViewportResizeActions(state, targetCols, targetRows) ?: return true
        for ((connection, paneCols, paneRows) in resizeActions) {
            connection.resize(paneCols, paneRows)
        }
        state.frameSignal.trySend(Unit)
        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Updated Mosh viewport to ${targetCols}x$targetRows.",
        )
        return true
    }

    override fun onViewportResized(machineId: String, cols: Int, rows: Int) {
        val state = machines[machineId] ?: return
        val targetCols = cols.coerceIn(MIN_VIEWPORT_COLS, MAX_VIEWPORT_COLS)
        val targetRows = rows.coerceIn(MIN_VIEWPORT_ROWS, MAX_VIEWPORT_ROWS)
        val resizeActions = computeViewportResizeActions(state, targetCols, targetRows) ?: return
        if (resizeActions.isNotEmpty()) {
            sessionScope.launch {
                for ((connection, paneCols, paneRows) in resizeActions) {
                    connection.resize(paneCols, paneRows)
                }
            }
        }
        state.frameSignal.trySend(Unit)
    }

    override fun onControlSnapshot(
        machineId: String,
        snapshot: ClientShellSnapshot,
        layout: PaneLayoutSnapshot?,
        fallbackAnsiByPane: Map<String, String>,
        paneScrolls: Map<String, PaneSurfaceScroll>,
    ) {
        val state = machines[machineId] ?: return
        val resizeActions: List<Triple<MoshConnection<MoshScreen>, Int, Int>>
        val newPanesToStart = mutableListOf<MoshPaneTarget>()
        val hiddenPanesToSchedule = mutableListOf<String>()
        var triggerReconnectForNewOrFallbackPane = false
        var marksChanged = false
        var needsFramePublish = false

        synchronized(state) {
            state.snapshot = snapshot
            state.layout = layout
            state.paneScrolls = paneScrolls
            if (state.focusedPaneIdOverride != null && snapshot.focusedPaneId == state.focusedPaneIdOverride) {
                state.focusedPaneIdOverride = null
            }
            if (state.transportMode != TransportMode.MoshOnly) {
                for ((paneId, ansi) in fallbackAnsiByPane) {
                    if (paneId !in state.sessions) {
                        state.fallbackAnsiByPane[paneId] = ansi
                        if (ansi.isNotEmpty()) {
                            state.frozenScreensByPane.remove(paneId)
                        }
                    }
                }
            }

            val visibleRects = MoshSurfaceComposer.paneRects(
                snapshot = snapshot,
                layout = layout,
                viewportCols = state.viewportCols,
                viewportRows = state.viewportRows,
            )
            val visiblePaneIds = visibleRects.keys

            // A pane marked InUseElsewhere can try again after it leaves the screen (decision 1 step 4).
            val leftInUse = state.inUsePanesOnScreen.filter { paneId -> paneId !in visiblePaneIds }
            for (paneId in leftInUse) {
                state.inUsePanesOnScreen.remove(paneId)
                if (state.paneMarks[paneId]?.mark == MoshPaneMark.InUseElsewhere) {
                    state.paneMarks.remove(paneId)
                    marksChanged = true
                }
            }

            // Cancel hidden-detach timers for panes that came back on screen.
            for (paneId in visiblePaneIds) {
                state.hiddenDetachJobs.remove(paneId)?.cancel()
            }

            // Schedule 15 s detach for active panes that left the screen.
            for (paneId in state.sessions.keys) {
                if (paneId !in visiblePaneIds && paneId !in state.hiddenDetachJobs && !state.parked) {
                    hiddenPanesToSchedule += paneId
                }
            }

            // Cancel restart jobs for panes that left the screen.
            val leftRestarts = state.restartJobs.keys.filter { paneId -> paneId !in visiblePaneIds }
            for (paneId in leftRestarts) {
                state.restartJobs.remove(paneId)?.cancel()
            }

            // Auto-attach new panes that appeared on screen while live and unparked.
            val canStartIfLive = !state.parked &&
                !state.detachedInBackground &&
                !state.d4FallbackActive &&
                !state.moshOnlyRetryPending &&
                !state.needsFreshSessionsOnLive &&
                hostOps != null
            val canStartNew = canStartIfLive && state.controlLane == MoshControlLaneState.Open
            if (canStartIfLive && state.controlLane != MoshControlLaneState.Open) {
                // Decision 6: a new pane or a non-Mosh pane on screen triggers a control-lane reconnect from
                // Dormant, LossHold, or NetworkSettle (and does nothing in NeedsLogin, Failed, or Stopped).
                val hasVisibleNonMoshPane = visibleRects.keys.any { paneId ->
                    paneId !in state.sessions && paneId !in state.startingPanes && paneId !in state.r10PoisonedPanes
                }
                if (hasVisibleNonMoshPane) {
                    triggerReconnectForNewOrFallbackPane = true
                }
            }
            if (canStartNew) {
                var plannedCount = state.sessions.size + state.startingPanes.size
                for ((paneId, rect) in visibleRects) {
                    if (paneId in state.sessions ||
                        paneId in state.startingPanes ||
                        paneId in state.restartJobs ||
                        paneId in state.inUsePanesOnScreen ||
                        paneId in state.r10PoisonedPanes
                    ) {
                        continue
                    }
                    val existingMark = state.paneMarks[paneId]?.mark
                    if (existingMark == MoshPaneMark.Failed || existingMark == MoshPaneMark.UdpBlocked) {
                        continue
                    }
                    val history = state.restartHistoryByPane[paneId]
                    if (history != null && history.hasReachedFailureLimit(restartFailureWindow, maxFailedStartsInWindow)) {
                        continue
                    }
                    val terminalId = snapshot.panes
                        .firstOrNull { pane -> pane.paneId == paneId }
                        ?.terminalId
                        ?.takeIf { id -> id.isNotBlank() }
                        ?: continue
                    if (plannedCount >= MoshBootstrap.MAX_SESSIONS_PER_MACHINE) {
                        if (state.paneMarks[paneId]?.mark != MoshPaneMark.OverLimit) {
                            state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.OverLimit)
                            marksChanged = true
                        }
                        continue
                    }
                    plannedCount++
                    state.startingPanes += paneId
                    getOrCreateQueueLocked(state, paneId, initialSink = null).onSessionRestarting()
                    newPanesToStart += MoshPaneTarget(
                        paneId = paneId,
                        terminalId = terminalId,
                        columns = rect.width.toInt().coerceAtLeast(1),
                        rows = rect.height.toInt().coerceAtLeast(1),
                    )
                }
            }

            resizeActions = collectPendingSessionResizesLocked(state)
            needsFramePublish = buildComposeSignatureLocked(state) != state.lastPublishedSignature
        }

        for (paneId in hiddenPanesToSchedule) {
            scheduleHiddenPaneDetach(state, paneId)
        }
        if (triggerReconnectForNewOrFallbackPane) {
            hostOps?.requestControlLaneReconnectForOperation(state.machineId)
        }
        if (newPanesToStart.isNotEmpty()) {
            sessionScope.launch {
                startAdditionalPanes(state, newPanesToStart)
            }
        }
        if (resizeActions.isNotEmpty()) {
            sessionScope.launch {
                for ((connection, paneCols, paneRows) in resizeActions) {
                    connection.resize(paneCols, paneRows)
                }
            }
        }
        if (marksChanged) {
            publishMachineState(state)
        }
        if (needsFramePublish) {
            state.frameSignal.trySend(Unit)
        }
    }

    override fun onFallbackPaneAnsi(machineId: String, paneId: String, paneAnsi: String) {
        val state = machines[machineId] ?: return
        val changed = synchronized(state) {
            if (state.transportMode == TransportMode.MoshOnly || paneId in state.sessions) return
            val prev = state.fallbackAnsiByPane.put(paneId, paneAnsi)
            val unfroze = paneAnsi.isNotEmpty() && state.frozenScreensByPane.remove(paneId) != null
            prev != paneAnsi || unfroze
        }
        if (changed) state.frameSignal.trySend(Unit)
    }

    override fun onFallbackSurfaceUpdated(
        machineId: String,
        fallbackAnsiByPane: Map<String, String>,
        paneScrolls: Map<String, PaneSurfaceScroll>,
    ) {
        val state = machines[machineId] ?: return
        val needsFramePublish = synchronized(state) {
            state.paneScrolls = paneScrolls
            if (state.transportMode != TransportMode.MoshOnly) {
                for ((paneId, ansi) in fallbackAnsiByPane) {
                    if (paneId !in state.sessions) {
                        state.fallbackAnsiByPane[paneId] = ansi
                        if (ansi.isNotEmpty()) {
                            state.frozenScreensByPane.remove(paneId)
                        }
                    }
                }
            }
            buildComposeSignatureLocked(state) != state.lastPublishedSignature
        }
        if (needsFramePublish) {
            state.frameSignal.trySend(Unit)
        }
    }

    override fun onPaneFocused(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        val needsFramePublish = synchronized(state) {
            state.focusedPaneIdOverride = paneId
            buildComposeSignatureLocked(state) != state.lastPublishedSignature
        }
        if (needsFramePublish) {
            state.frameSignal.trySend(Unit)
        }
    }

    override suspend fun setSuspended(machineId: String, suspended: Boolean) {
        val state = machines[machineId] ?: return
        if (suspended) {
            parkMachine(state)
        } else {
            resumeMachineFromBackground(state)
        }
    }

    private suspend fun parkMachine(state: MachineMoshState) {
        val connections: List<MoshConnection<MoshScreen>>
        synchronized(state) {
            if (state.parked) return
            state.parked = true
            state.parkedAtRealtimeMs = elapsedRealtimeClock()
            state.detachedInBackground = false
            cancelD4WatchLocked(state)
            state.backgroundDetachJob?.cancel()
            state.freshStartJob?.cancel()
            state.freshStartJob = null
            for (job in state.hiddenDetachJobs.values) job.cancel()
            state.hiddenDetachJobs.clear()
            for (job in state.restartJobs.values) job.cancel()
            state.restartJobs.clear()
            for (session in state.sessions.values) {
                session.silenceJob?.cancel()
                session.silenceJob = null
            }
            connections = state.sessions.values.map { session -> session.connection }
            state.backgroundDetachJob = sessionScope.launch {
                delay(backgroundDetachDelay)
                performBackgroundDetach(state)
            }
        }
        for (connection in connections) {
            connection.park(true)
        }
        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "Parked ${connections.size} Mosh session(s).",
        )
    }

    private suspend fun resumeMachineFromBackground(state: MachineMoshState) {
        val nowRealtime = elapsedRealtimeClock()
        val staleConnectionsToClose: List<PaneSession>
        val sessionsToUnpark: List<PaneSession>
        val baselineContacts = LinkedHashMap<String, Long>()
        val isLongBackground: Boolean
        val hadDetached: Boolean
        val hasPoisonedPanes: Boolean

        synchronized(state) {
            if (!state.parked && !state.detachedInBackground && !state.moshOnlyRetryPending) return
            state.backgroundDetachJob?.cancel()
            state.backgroundDetachJob = null

            val parkedAt = state.parkedAtRealtimeMs
            isLongBackground = parkedAt != null &&
                (nowRealtime - parkedAt) >= longBackgroundThreshold.inWholeMilliseconds
            hadDetached = state.detachedInBackground
            hasPoisonedPanes = state.r10PoisonedPanes.isNotEmpty()

            // Decision 6: the next foreground move resets restart failure counts.
            for (history in state.restartHistoryByPane.values) {
                history.reset()
            }

            state.parked = false
            state.parkedAtRealtimeMs = null

            if (isLongBackground || hadDetached) {
                // Long background rule (>= 3 min) or already detached: do NOT unpark, no D4, stop old PIDs and start fresh.
                cancelD4WatchLocked(state)
                staleConnectionsToClose = state.sessions.values.toList()
                for (session in staleConnectionsToClose) {
                    session.detaching = true
                    session.silenceJob?.cancel()
                    session.silenceJob = null
                    session.collectorJob?.cancel()
                    session.collectorJob = null
                    // Keep the last MoshScreen on screen until the replacement attaches or fallback arrives.
                    state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
                    state.pendingStopProcesses += MoshServerProcess(session.terminalId, session.pid)
                }
                state.sessions.clear()
                state.lastReplyByPane.clear()
                val moshPaneIds = state.paneMarks.filterValues { it.mark == MoshPaneMark.Mosh }.keys.toList()
                for (paneId in moshPaneIds) {
                    state.paneMarks.remove(paneId)
                }
                state.detachedInBackground = false
                state.needsFreshSessionsOnLive = true
                sessionsToUnpark = emptyList()
            } else {
                staleConnectionsToClose = emptyList()
                sessionsToUnpark = state.sessions.values.filter { session -> !session.r10Poisoned }
                for (session in sessionsToUnpark) {
                    baselineContacts[session.paneId] = session.connection.authenticDatagramCount.value
                    session.lastReplyMark = timeSource.markNow()
                    session.roamedDuringSilence = false
                }
                if (hasPoisonedPanes) {
                    state.needsFreshSessionsOnLive = true
                }
                if (state.transportMode == TransportMode.MoshOnly && state.moshOnlyRetryPending) {
                    state.moshOnlyRetryReady = true
                }
            }
        }

        for (stale in staleConnectionsToClose) {
            stale.connection.close()
        }
        if (staleConnectionsToClose.isNotEmpty() || hadDetached) {
            updateBackboneSessionCount(state)
            publishMachineState(state)
            sshDebugLog.record(
                machineId = state.machineId,
                tag = LOG_TAG,
                message = "Background time reached 3 minutes or sessions detached; skipped unpark and scheduled fresh Mosh sessions.",
            )
            return
        }

        for (session in sessionsToUnpark) {
            session.connection.park(false)
        }

        val now = timeSource.markNow()
        synchronized(state) {
            if (machines[state.machineId] !== state || state.parked) return
            for (session in sessionsToUnpark) {
                if (state.sessions[session.paneId] === session) {
                    session.lastReplyMark = now
                    session.silenceJob?.cancel()
                    session.silenceJob = startSilenceWatchdog(state, session)
                }
            }
        }

        if (sessionsToUnpark.isNotEmpty()) {
            startD4Watch(state, baselineContacts, sessionsToUnpark)
        }
        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "Unparked ${sessionsToUnpark.size} Mosh session(s).",
        )
    }

    override suspend fun notifyNetworkRoamed(machineId: String): Int =
        onNetworkChanged(machineId, binding = null)

    /**
     * Handles a network change (`onAvailable` or `onLinkPropertiesChanged`) for [machineId].
     *
     * Updates [activeNetworkBinding], resets restart failure counts, roams active or waking sessions (binding new
     * sockets to the new network), starts a D4 window when unparked, and marks D4-fallback or `MoshOnly` machines to
     * retry Mosh when the control lane is `Live`. Never starts D4 while parked.
     */
    internal suspend fun onNetworkChanged(machineId: String, binding: NetworkBinding?): Int {
        updateNetworkBinding(binding)
        val state = machines[machineId] ?: return 0

        val isParked: Boolean
        val sessionsToRoam: List<PaneSession>
        val baselineContacts = LinkedHashMap<String, Long>()
        val newCount: Int
        synchronized(state) {
            state.roamedCount += 1
            newCount = state.roamedCount
            state.lastNetworkChangeMark = timeSource.markNow()
            // Decision 6: the next network change resets restart failure counts.
            for (history in state.restartHistoryByPane.values) {
                history.reset()
            }
            if (state.d4FallbackActive) {
                state.needsFreshSessionsOnLive = true
            }
            if (state.transportMode == TransportMode.MoshOnly && state.moshOnlyRetryPending) {
                state.moshOnlyRetryReady = true
            }
            isParked = state.parked
            if (isParked) {
                // Parked sessions change their socket at the next unpark, except sessions currently waking.
                sessionsToRoam = state.sessions.values.filter { session -> session.connection.isWaking.value }
            } else {
                sessionsToRoam = state.sessions.values.toList()
                for (session in sessionsToRoam) {
                    baselineContacts[session.paneId] = session.connection.authenticDatagramCount.value
                    session.roamedDuringSilence = false
                }
            }
        }

        for (session in sessionsToRoam) {
            session.connection.roam()
        }

        if (!isParked && sessionsToRoam.isNotEmpty()) {
            startD4Watch(state, baselineContacts, sessionsToRoam)
        }

        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Network change $newCount for ${sessionsToRoam.size} Mosh session(s) (parked=$isParked).",
        )
        return newCount
    }

    /**
     * Notifies the engine that the SSH control lane of [machineId] is `Live`.
     *
     * Retries any pending PID stops, completes D4 evaluation when [verifiedAfterChange] is true and the D4 window
     * expired with no reply, and launches fresh Mosh sessions after long background, background detach, R10 wake
     * timeout, or D4 fallback on a new network.
     */
    internal suspend fun onControlLaneLive(
        machineId: String,
        verifiedAfterChange: Boolean = false,
    ) {
        val state = machines[machineId] ?: return
        val pendingStops: List<MoshServerProcess>
        val watchToEvaluate: D4Watch?
        val shouldStartFresh: Boolean
        val isMoshOnlyRetry: Boolean
        val queuesToVerify: List<OrderedInputQueue>

        synchronized(state) {
            state.controlLane = MoshControlLaneState.Open
            state.sshLaneState = SshLaneState.Live
            state.controlLaneCause = null
            state.controlLaneFlow.value = MoshControlLaneState.Open
            queuesToVerify = state.inputQueues.values.toList()

            pendingStops = state.pendingStopProcesses.toList()

            val watch = state.d4Watch
            if (watch != null && verifiedAfterChange) {
                watch.sshVerifiedAfterChange = true
            }
            watchToEvaluate = if (
                watch != null &&
                watch.windowExpired &&
                watch.sshVerifiedAfterChange &&
                !watch.evaluating &&
                !state.parked
            ) {
                watch.evaluating = true
                watch
            } else {
                null
            }

            shouldStartFresh = !state.parked && state.needsFreshSessionsOnLive
            isMoshOnlyRetry = !state.parked &&
                state.transportMode == TransportMode.MoshOnly &&
                state.moshOnlyRetryReady
        }

        publishMachineState(state)
        for (queue in queuesToVerify) {
            queue.onControlLaneVerified()
        }

        if (pendingStops.isNotEmpty()) {
            val stopped = stopHostProcessesChecked(machineId, pendingStops)
            if (stopped) {
                synchronized(state) {
                    state.pendingStopProcesses.removeAll(pendingStops.toSet())
                }
            }
        }

        if (watchToEvaluate != null) {
            executeD4Evaluation(state, watchToEvaluate)
            return
        }

        if (shouldStartFresh) {
            startFreshSessionsAfterLifecycleEvent(state)
        } else if (isMoshOnlyRetry) {
            scheduleMoshOnlyRetries(state)
        }
    }

    /**
     * Synchronously marks the SSH control lane of [machineId] as open and clears any post-write stall on its input
     * queues (used on synchronous `State.Live` transitions before suspending lifecycle hooks run).
     */
    internal fun markControlLaneOpen(machineId: String) {
        val state = machines[machineId] ?: return
        val queues: List<OrderedInputQueue>
        synchronized(state) {
            state.controlLane = MoshControlLaneState.Open
            state.sshLaneState = SshLaneState.Live
            state.controlLaneCause = null
            state.controlLaneFlow.value = MoshControlLaneState.Open
            queues = state.inputQueues.values.toList()
        }
        publishMachineState(state)
        for (queue in queues) {
            queue.onControlLaneVerified()
        }
    }

    /** Notifies the engine that the SSH control lane of [machineId] left `Live`. */
    internal fun onControlLaneOffline(
        machineId: String,
        laneState: MoshControlLaneState = MoshControlLaneState.Offline,
        cause: String? = null,
        sshLaneState: SshLaneState = when (laneState) {
            MoshControlLaneState.Open -> SshLaneState.Live
            MoshControlLaneState.Offline -> if (cause != null) SshLaneState.Failed else SshLaneState.Dormant
            MoshControlLaneState.NeedsLogin -> SshLaneState.NeedsLogin
            MoshControlLaneState.Stopped -> SshLaneState.Stopped
        },
    ) {
        val state = machines[machineId] ?: return
        synchronized(state) {
            state.controlLane = laneState
            state.sshLaneState = sshLaneState
            state.controlLaneCause = cause
            state.controlLaneFlow.value = laneState
        }
        publishMachineState(state)
    }

    override suspend fun setShownMachine(machineId: String?) {
        sshStateManager.setShownMachine(machineId)
        val hiddenMachineIds = LinkedHashSet<String>()
        for (id in machines.keys) {
            if (id != machineId) hiddenMachineIds += id
        }
        for ((id, backbone) in sshStateManager.activeTransportBackbone.value) {
            if (id != machineId && backbone is ActiveBackbone.MoshUdp) {
                hiddenMachineIds += id
            }
        }
        for (hiddenId in hiddenMachineIds) {
            val processes = closeLocalSessions(hiddenId)
            resetHiddenBackboneToSsh(hiddenId)
            if (processes.isNotEmpty()) {
                stopHostProcessesChecked(hiddenId, processes)
                sshDebugLog.record(
                    machineId = hiddenId,
                    tag = LOG_TAG,
                    message = "Stopped ${processes.size} Mosh session(s) for $hiddenId.",
                )
            }
        }
    }

    /**
     * Replaces a stale [ActiveBackbone.MoshUdp] on a hidden connected machine with [ActiveBackbone.SshEndpoint].
     */
    private fun resetHiddenBackboneToSsh(machineId: String) {
        if (!sshStateManager.isMachineConnected(machineId)) return
        if (sshStateManager.activeTransportBackbone.value[machineId] !is ActiveBackbone.MoshUdp) return
        hostOps?.resetRoundTrip(machineId)
        sshStateManager.setBackbone(
            machineId = machineId,
            backbone = ActiveBackbone.SshEndpoint(
                rttMs = ActiveBackbone.UNMEASURED_RTT_MS,
                fallbackReason = null,
            ),
        )
        if (sshStateManager.roamingState.value[machineId] == RoamingStatus.RoamingReconnect) {
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.Healthy)
        }
    }

    override suspend fun stopPaneSession(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        val removed = synchronized(state) {
            state.hiddenDetachJobs.remove(paneId)?.cancel()
            state.restartJobs.remove(paneId)?.cancel()
            val queue = state.inputQueues.remove(paneId)
            queue?.onSessionStopped()
            val session = state.sessions.remove(paneId) ?: return@synchronized null
            session.detaching = true
            session.silenceJob?.cancel()
            session.silenceJob = null
            state.frozenScreensByPane.remove(paneId)
            state.lastReplyByPane.remove(paneId)
            state.paneMarks.remove(paneId)
            session
        } ?: return
        removed.collectorJob?.cancel()
        removed.connection.close()
        stopProcessesOrQueue(state, listOf(MoshServerProcess(removed.terminalId, removed.pid)))
        val remainingEmpty = synchronized(state) {
            state.sessions.isEmpty() && state.transportMode != TransportMode.MoshOnly
        }
        if (remainingEmpty) {
            closeLocalSessions(machineId)
            resetHiddenBackboneToSsh(machineId)
        } else {
            updateBackboneSessionCount(state)
            publishMachineState(state)
            state.frameSignal.trySend(Unit)
        }
    }

    override suspend fun stopSession(machineId: String) {
        val processes = closeLocalSessions(machineId)
        if (processes.isEmpty()) return
        stopHostProcessesChecked(machineId, processes)
        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Stopped ${processes.size} Mosh session(s) for $machineId.",
        )
    }

    /**
     * Synchronously closes all local UDP connections and coroutines for [machineId] without running an SSH command.
     * Returns the stopped host processes so a suspending caller can stop their remote `mosh-server` PIDs.
     */
    internal fun closeLocalSessions(machineId: String): List<MoshServerProcess> {
        val state = machines.remove(machineId) ?: return emptyList()
        val sessions: List<PaneSession>
        val queues: List<OrderedInputQueue>
        val pending: List<MoshServerProcess>
        synchronized(state) {
            cancelD4WatchLocked(state)
            state.backgroundDetachJob?.cancel()
            state.backgroundDetachJob = null
            state.freshStartJob?.cancel()
            state.freshStartJob = null
            for (job in state.hiddenDetachJobs.values) job.cancel()
            state.hiddenDetachJobs.clear()
            for (job in state.restartJobs.values) job.cancel()
            state.restartJobs.clear()
            state.framePublishJob?.cancel()
            state.framePublishJob = null
            state.frameSignal.close()
            queues = state.inputQueues.values.toList()
            state.inputQueues.clear()
            state.startingPanes.clear()
            state.detachingPanes.clear()
            sessions = state.sessions.values.toList()
            for (session in sessions) {
                session.detaching = true
                session.silenceJob?.cancel()
                session.silenceJob = null
            }
            state.sessions.clear()
            state.frozenScreensByPane.clear()
            state.lastReplyByPane.clear()
            pending = state.pendingStopProcesses.toList()
            state.pendingStopProcesses.clear()
        }
        for (queue in queues) {
            queue.close()
        }
        val processes = LinkedHashSet<MoshServerProcess>(sessions.size + pending.size)
        for (session in sessions) {
            session.collectorJob?.cancel()
            session.connection.close()
            processes += MoshServerProcess(session.terminalId, session.pid)
        }
        processes.addAll(pending)
        sshStateManager.clearMoshMachineState(machineId)
        return processes.toList()
    }

    /** Returns true when the machine's Mosh sessions are parked. */
    fun isParked(machineId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.parked }
    }

    /** Returns true when [machineId] has pending server PID stops waiting for the next `Live` lane. */
    internal fun hasPendingServerStops(machineId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.pendingStopProcesses.isNotEmpty() }
    }

    private fun startSessionCollector(
        state: MachineMoshState,
        session: PaneSession,
    ): Job = sessionScope.launch {
        val paneId = session.paneId
        val connection = session.connection
        launch {
            connection.hostState.collect {
                state.frameSignal.trySend(Unit)
            }
        }
        launch {
            connection.rttSamples.collect { sampleMs ->
                rttListener?.invoke(state.machineId, sampleMs.milliseconds)
            }
        }
        launch {
            connection.acknowledgedEventCount.collect { acked ->
                synchronized(state) {
                    session.pruneAcknowledgedInputs(acked)
                }
            }
        }
        launch {
            connection.authenticDatagramCount.collect { count ->
                if (count > 0L) {
                    val mark = connection.lastContactMark.value ?: timeSource.markNow()
                    var shouldRestoreHealthy = false
                    synchronized(state) {
                        if (state.sessions[paneId] === session) {
                            session.lastReplyMark = mark
                            session.roamedDuringSilence = false
                            state.lastReplyByPane[paneId] = mark
                            val watch = state.d4Watch
                            if (watch != null) {
                                val baseline = watch.baselineContacts[paneId] ?: 0L
                                if (count > baseline) {
                                    cancelD4WatchLocked(state)
                                }
                            }
                            if (!state.parked &&
                                sshStateManager.roamingState.value[state.machineId] == RoamingStatus.RoamingReconnect
                            ) {
                                shouldRestoreHealthy = true
                            }
                        }
                    }
                    if (shouldRestoreHealthy) {
                        sshStateManager.setRoamingStatus(state.machineId, RoamingStatus.Healthy)
                    }
                    publishMachineState(state)
                }
            }
        }
        launch {
            connection.isEnded.first { ended -> ended }
            sessionScope.launch {
                handleSessionEnded(state, session)
            }
        }
        launch {
            connection.wakeTimedOut.first { timedOut -> timedOut }
            val shouldPoison = synchronized(state) {
                machines[state.machineId] === state &&
                    state.sessions[paneId] === session &&
                    !session.r10Poisoned &&
                    !session.detaching
            }
            if (shouldPoison) {
                poisonSessionForR10(state, session, extraUnconfirmed = 0)
            }
        }
    }

    private fun startSilenceWatchdog(
        state: MachineMoshState,
        session: PaneSession,
    ): Job = sessionScope.launch {
        while (true) {
            val waitDuration = synchronized(state) {
                if (machines[state.machineId] !== state ||
                    state.sessions[session.paneId] !== session ||
                    session.detaching ||
                    state.parked
                ) {
                    return@launch
                }
                val elapsed = session.lastReplyMark.elapsedNow()
                (silenceRestartTimeout - elapsed).coerceAtLeast(Duration.ZERO)
            }
            if (waitDuration > Duration.ZERO) {
                delay(waitDuration)
                continue
            }

            val action = synchronized(state) {
                if (machines[state.machineId] !== state ||
                    state.sessions[session.paneId] !== session ||
                    session.detaching ||
                    state.parked
                ) {
                    return@launch
                }
                if (session.lastReplyMark.elapsedNow() < silenceRestartTimeout) {
                    return@synchronized SilenceAction.WaitMore
                }
                val netMark = state.lastNetworkChangeMark
                if (state.d4Watch != null ||
                    (netMark != null && netMark.elapsedNow() < networkChangeSilenceSuppression)
                ) {
                    return@synchronized SilenceAction.WaitForNetworkSuppression
                }
                if (session.paneId in state.hiddenDetachJobs) {
                    return@synchronized SilenceAction.WaitMore
                }
                if (!session.roamedDuringSilence) {
                    session.roamedDuringSilence = true
                    return@synchronized SilenceAction.RoamFirst
                }
                if (state.controlLane != MoshControlLaneState.Open) {
                    return@synchronized SilenceAction.WaitForLiveLane
                }
                SilenceAction.RestartNow
            }

            when (action) {
                SilenceAction.WaitMore -> delay(100.milliseconds)
                SilenceAction.WaitForNetworkSuppression -> {
                    val remaining = synchronized(state) {
                        val netMark = state.lastNetworkChangeMark
                        if (netMark == null) {
                            100.milliseconds
                        } else {
                            (networkChangeSilenceSuppression - netMark.elapsedNow()).coerceAtLeast(100.milliseconds)
                        }
                    }
                    delay(remaining)
                }

                SilenceAction.RoamFirst -> {
                    val contactsBefore = session.connection.authenticDatagramCount.value
                    session.connection.roam()
                    delay(silencePostRoamTimeout)
                    val replied = session.connection.authenticDatagramCount.value > contactsBefore
                    if (replied) {
                        synchronized(state) {
                            session.roamedDuringSilence = false
                        }
                    } else {
                        updateRoamingIfAllSessionsSilent(state)
                    }
                }

                SilenceAction.WaitForLiveLane -> {
                    updateRoamingIfAllSessionsSilent(state)
                    state.controlLaneFlow.first { lane -> lane == MoshControlLaneState.Open }
                }

                SilenceAction.RestartNow -> {
                    handleSilentSessionRestart(state, session)
                    return@launch
                }
            }
        }
    }

    private fun updateRoamingIfAllSessionsSilent(state: MachineMoshState) {
        val allSilent = synchronized(state) {
            if (state.parked || state.sessions.isEmpty()) return
            state.sessions.values.all { session ->
                session.lastReplyMark.elapsedNow() >= silenceRestartTimeout
            }
        }
        if (allSilent && sshStateManager.isMachineConnected(state.machineId)) {
            sshStateManager.setRoamingStatus(state.machineId, RoamingStatus.RoamingReconnect)
        }
    }

    private fun scheduleHiddenPaneDetach(state: MachineMoshState, paneId: String) {
        val job = sessionScope.launch {
            delay(hiddenPaneDetachDelay)
            val session = synchronized(state) {
                state.hiddenDetachJobs.remove(paneId)
                if (machines[state.machineId] !== state || state.parked) return@launch
                val visible = MoshSurfaceComposer.paneRects(
                    snapshot = state.snapshot,
                    layout = state.layout,
                    viewportCols = state.viewportCols,
                    viewportRows = state.viewportRows,
                ).keys
                if (paneId in visible) return@launch
                val existing = state.sessions[paneId] ?: return@launch
                existing.detaching = true
                existing.silenceJob?.cancel()
                existing.silenceJob = null
                state.detachingPanes += paneId
                existing
            }
            detachSessionAndRemove(state, session)
        }
        synchronized(state) {
            state.hiddenDetachJobs[paneId]?.cancel()
            state.hiddenDetachJobs[paneId] = job
        }
    }

    private suspend fun detachSessionAndRemove(state: MachineMoshState, session: PaneSession) {
        val queue = synchronized(state) {
            state.detachingPanes += session.paneId
            state.inputQueues[session.paneId]
        }
        val endedCleanly = when {
            session.r10Poisoned -> false
            queue != null -> queue.enqueueDetachAndWait(detachWaitTimeout.inWholeMilliseconds)
            else -> sendDetachAndWait(session.connection)
        }
        session.collectorJob?.cancel()
        session.connection.close()
        synchronized(state) {
            state.detachingPanes.remove(session.paneId)
            state.frozenScreensByPane.remove(session.paneId)
            if (state.sessions[session.paneId] === session) {
                state.sessions.remove(session.paneId)
                state.lastReplyByPane.remove(session.paneId)
                if (state.paneMarks[session.paneId]?.mark == MoshPaneMark.Mosh) {
                    state.paneMarks.remove(session.paneId)
                }
            }
        }
        if (session.r10Poisoned || !endedCleanly) {
            stopProcessesOrQueue(state, listOf(MoshServerProcess(session.terminalId, session.pid)))
        }
        updateBackboneSessionCount(state)
        publishMachineState(state)
        state.frameSignal.trySend(Unit)
        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "Detached hidden pane ${session.paneId} (endedCleanly=$endedCleanly).",
        )
    }

    private suspend fun performBackgroundDetach(state: MachineMoshState) {
        val sessionsToDetach: List<PaneSession>
        val poisonedToStopNow: List<MoshServerProcess>
        val laneOpen: Boolean
        synchronized(state) {
            if (machines[state.machineId] !== state || !state.parked) return
            state.detachedInBackground = true
            state.backgroundDetachJob = null
            sessionsToDetach = state.sessions.values.toList()
            for (session in sessionsToDetach) {
                session.detaching = true
                session.silenceJob?.cancel()
                session.silenceJob = null
                state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
                if (session.r10Poisoned) {
                    state.pendingStopProcesses += MoshServerProcess(session.terminalId, session.pid)
                }
            }
            state.sessions.clear()
            state.lastReplyByPane.clear()
            val moshMarks = state.paneMarks.filterValues { it.mark == MoshPaneMark.Mosh }.keys.toList()
            for (paneId in moshMarks) {
                state.paneMarks.remove(paneId)
            }
            state.needsFreshSessionsOnLive = true
            laneOpen = state.controlLane == MoshControlLaneState.Open
            poisonedToStopNow = if (laneOpen) state.pendingStopProcesses.toList() else emptyList()
        }

        for (session in sessionsToDetach) {
            if (!session.r10Poisoned) {
                val queue = synchronized(state) { state.inputQueues[session.paneId] }
                if (queue != null) {
                    queue.enqueueDetachAndWait(detachWaitTimeout.inWholeMilliseconds)
                } else {
                    sendDetachAndWait(session.connection)
                }
            }
            session.collectorJob?.cancel()
            session.connection.close()
        }

        if (poisonedToStopNow.isNotEmpty()) {
            val stopped = stopHostProcessesChecked(state.machineId, poisonedToStopNow)
            if (stopped) {
                synchronized(state) {
                    state.pendingStopProcesses.removeAll(poisonedToStopNow.toSet())
                }
            }
        }

        updateBackboneSessionCount(state)
        publishMachineState(state)
        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "Background detach completed for ${sessionsToDetach.size} Mosh session(s).",
        )
    }

    private suspend fun sendDetachAndWait(connection: MoshConnection<MoshScreen>): Boolean {
        if (connection.isClosed || connection.isEnded.value) return true
        connection.sendKeys(DETACH_BYTES) ?: return connection.isEnded.value
        val ended = withTimeoutOrNull(detachWaitTimeout) {
            connection.isEnded.first { isEnded -> isEnded }
        }
        return ended == true
    }

    private fun poisonSessionForR10(
        state: MachineMoshState,
        session: PaneSession,
        extraUnconfirmed: Int,
    ) {
        val process = MoshServerProcess(session.terminalId, session.pid)
        val unconfirmed: Int
        val queue: OrderedInputQueue?
        synchronized(state) {
            session.r10Poisoned = true
            session.detaching = true
            session.wakeStartMark = null
            session.silenceJob?.cancel()
            session.silenceJob = null
            queue = state.inputQueues[session.paneId]
            unconfirmed = (session.unconfirmedInputCount() + extraUnconfirmed).coerceAtLeast(1)
            if (state.sessions[session.paneId] === session) {
                state.sessions.remove(session.paneId)
                state.lastReplyByPane.remove(session.paneId)
            }
            state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
            state.r10PoisonedPanes += session.paneId
            state.pendingStopProcesses += process
            state.needsFreshSessionsOnLive = true
            state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                mark = MoshPaneMark.NotConfirmed,
                unconfirmedCount = unconfirmed,
                reason = WAKE_NOT_CONFIRMED_REASON,
            )
        }
        queue?.onWakeTimedOut()
        session.collectorJob?.cancel()
        session.connection.close()
        updateBackboneSessionCount(state)
        publishMachineState(state)
        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "Wake limit passed for ${session.paneId} (R10): closed session, marked $unconfirmed unconfirmed, queued PID ${session.pid} stop.",
            isError = true,
        )
    }

    private suspend fun handleSessionEnded(state: MachineMoshState, session: PaneSession) {
        val cause = MoshBootstrap.classifyEndedScreen(session.connection.hostState.value)
        val unconfirmed: Int
        val shouldRestart: Boolean
        val isOnScreen: Boolean

        synchronized(state) {
            if (machines[state.machineId] !== state || state.sessions[session.paneId] !== session || session.detaching) {
                return
            }
            session.detaching = true
            session.silenceJob?.cancel()
            session.silenceJob = null
            state.sessions.remove(session.paneId)
            state.lastReplyByPane.remove(session.paneId)
            unconfirmed = session.unconfirmedInputCount()
            state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
            val visible = MoshSurfaceComposer.paneRects(
                snapshot = state.snapshot,
                layout = state.layout,
                viewportCols = state.viewportCols,
                viewportRows = state.viewportRows,
            ).keys
            isOnScreen = session.paneId in visible

            when (cause) {
                EndedSessionCause.InUseElsewhere -> {
                    state.inUsePanesOnScreen += session.paneId
                    state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                        mark = MoshPaneMark.InUseElsewhere,
                        unconfirmedCount = unconfirmed,
                        reason = MoshBootstrap.PANE_IN_USE_REASON,
                    )
                    shouldRestart = false
                }

                EndedSessionCause.Failed -> {
                    state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                        mark = MoshPaneMark.Failed,
                        unconfirmedCount = unconfirmed,
                        reason = MoshBootstrap.MOSH_FAILED_REASON,
                    )
                    if (state.transportMode == TransportMode.MoshOnly) {
                        state.moshOnlyRetryPending = true
                    }
                    shouldRestart = false
                }

                EndedSessionCause.ReadInProgress,
                EndedSessionCause.SessionEnded,
                -> {
                    if (unconfirmed > 0) {
                        state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                            mark = MoshPaneMark.NotConfirmed,
                            unconfirmedCount = unconfirmed,
                        )
                    } else if (state.paneMarks[session.paneId]?.mark == MoshPaneMark.Mosh) {
                        state.paneMarks.remove(session.paneId)
                    }
                    shouldRestart = isOnScreen && !state.parked
                    if (shouldRestart) {
                        state.startingPanes += session.paneId
                    }
                }
            }
            if (state.transportMode != TransportMode.MoshOnly && !isMoshActiveLocked(state)) {
                state.frozenScreensByPane.clear()
            }
        }

        try {
            session.collectorJob?.cancel()
            session.connection.close()
            val queue = synchronized(state) { state.inputQueues[session.paneId] }
            if (shouldRestart) {
                queue?.onSessionRestarting()
            } else if (state.transportMode != TransportMode.MoshOnly) {
                queue?.onFallbackToSsh()
            } else {
                queue?.onSessionRestarting()
            }
            updateBackboneSessionCount(state)
            publishMachineState(state)
            state.frameSignal.trySend(Unit)

            if (shouldRestart) {
                schedulePaneRestart(state, session.paneId, session.terminalId, releaseStartingPane = true)
            } else if (state.transportMode != TransportMode.MoshOnly && cause != EndedSessionCause.SessionEnded) {
                refreshFallbackQuietly(state.machineId)
            }
        } catch (cancelled: CancellationException) {
            if (shouldRestart) {
                synchronized(state) {
                    state.startingPanes.remove(session.paneId)
                }
            }
            throw cancelled
        }
    }

    private suspend fun handleSilentSessionRestart(state: MachineMoshState, session: PaneSession) {
        val unconfirmed: Int
        synchronized(state) {
            if (machines[state.machineId] !== state ||
                state.sessions[session.paneId] !== session ||
                session.detaching ||
                state.parked
            ) {
                return
            }
            session.detaching = true
            session.silenceJob = null
            state.sessions.remove(session.paneId)
            state.lastReplyByPane.remove(session.paneId)
            // Keep the pane reserved while the old server stops so a poll cannot launch a duplicate start.
            state.startingPanes += session.paneId
            unconfirmed = session.unconfirmedInputCount()
            state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
            if (unconfirmed > 0) {
                state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                    mark = MoshPaneMark.NotConfirmed,
                    unconfirmedCount = unconfirmed,
                )
            } else if (state.paneMarks[session.paneId]?.mark == MoshPaneMark.Mosh) {
                state.paneMarks.remove(session.paneId)
            }
        }
        try {
            session.collectorJob?.cancel()
            session.connection.close()
            synchronized(state) { state.inputQueues[session.paneId] }?.onSessionRestarting()
            stopProcessesOrQueue(state, listOf(MoshServerProcess(session.terminalId, session.pid)))
            updateBackboneSessionCount(state)
            publishMachineState(state)
            state.frameSignal.trySend(Unit)
            sshDebugLog.record(
                machineId = state.machineId,
                tag = LOG_TAG,
                message = "Silent server PID ${session.pid} for ${session.paneId}; stopped and scheduled restart.",
                isError = true,
            )
            schedulePaneRestart(state, session.paneId, session.terminalId, releaseStartingPane = true)
        } catch (cancelled: CancellationException) {
            synchronized(state) {
                state.startingPanes.remove(session.paneId)
            }
            throw cancelled
        }
    }

    private fun schedulePaneRestart(
        state: MachineMoshState,
        paneId: String,
        terminalId: String,
        releaseStartingPane: Boolean = false,
    ) {
        val delayDuration: Duration
        synchronized(state) {
            if (releaseStartingPane) {
                state.startingPanes.remove(paneId)
            }
            if (machines[state.machineId] !== state || state.parked) return
            if (paneId in state.inUsePanesOnScreen || paneId in state.sessions || paneId in state.startingPanes) return
            val history = state.restartHistoryByPane.getOrPut(paneId) { PaneRestartHistory() }
            if (history.hasReachedFailureLimit(restartFailureWindow, maxFailedStartsInWindow)) {
                markPaneRestartExhaustedLocked(state, paneId, MoshBootstrap.MOSH_FAILED_REASON)
                if (state.transportMode != TransportMode.MoshOnly) {
                    state.inputQueues[paneId]?.onFallbackToSsh()
                    if (!isMoshActiveLocked(state)) {
                        state.frozenScreensByPane.clear()
                    }
                }
                publishMachineState(state)
                state.frameSignal.trySend(Unit)
                return
            }
            delayDuration = history.nextBackoff(restartBackoffDelays)
            state.restartJobs[paneId]?.cancel()
            state.restartJobs[paneId] = sessionScope.launch {
                runPaneRestartAttempt(state, paneId, terminalId, delayDuration)
            }
        }
    }

    private suspend fun runPaneRestartAttempt(
        state: MachineMoshState,
        paneId: String,
        terminalId: String,
        backoffDelay: Duration,
    ) {
        if (backoffDelay > Duration.ZERO) {
            delay(backoffDelay)
        }
        state.controlLaneFlow.first { lane -> lane == MoshControlLaneState.Open }

        val target: MoshPaneTarget? = synchronized(state) {
            if (machines[state.machineId] !== state ||
                state.parked ||
                state.d4FallbackActive ||
                paneId in state.sessions ||
                paneId in state.startingPanes ||
                paneId in state.inUsePanesOnScreen
            ) {
                state.restartJobs.remove(paneId)
                return@synchronized null
            }
            val rects = MoshSurfaceComposer.paneRects(
                snapshot = state.snapshot,
                layout = state.layout,
                viewportCols = state.viewportCols,
                viewportRows = state.viewportRows,
            )
            val rect = rects[paneId] ?: run {
                state.restartJobs.remove(paneId)
                return@synchronized null
            }
            val resolvedTid = state.snapshot.panes
                .firstOrNull { pane -> pane.paneId == paneId }
                ?.terminalId
                ?.takeIf { id -> id.isNotBlank() }
                ?: terminalId
            state.startingPanes += paneId
            MoshPaneTarget(
                paneId = paneId,
                terminalId = resolvedTid,
                columns = rect.width.toInt().coerceAtLeast(1),
                rows = rect.height.toInt().coerceAtLeast(1),
            )
        }
        if (target == null) return

        val ops = hostOps ?: run {
            synchronized(state) {
                state.startingPanes.remove(paneId)
                state.restartJobs.remove(paneId)
            }
            return
        }

        val batch = try {
            ops.startPaneSessions(state.machineId, listOf(target), stopAllExisting = false)
        } catch (cancelled: CancellationException) {
            synchronized(state) {
                state.startingPanes.remove(paneId)
                state.restartJobs.remove(paneId)
            }
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Restart start failed for $paneId on ${state.machineId}." }
            null
        }

        val outcome = batch?.paneResults?.get(paneId)
        var reschedule = false
        var refreshFallback = false
        synchronized(state) {
            state.restartJobs.remove(paneId)
            if (machines[state.machineId] !== state || state.parked) {
                state.startingPanes.remove(paneId)
                if (outcome is MoshPaneAttachResult.Attached) {
                    outcome.connection.close()
                }
                return
            }
            when (outcome) {
                is MoshPaneAttachResult.Attached -> {
                    state.startingPanes.remove(paneId)
                    installAttachedSessionLocked(state, outcome)
                    state.moshOnlyRetryPending = false
                }

                is MoshPaneAttachResult.InUseElsewhere -> {
                    state.startingPanes.remove(paneId)
                    state.inUsePanesOnScreen += paneId
                    state.paneMarks[paneId] = MoshPaneMarkInfo(
                        mark = MoshPaneMark.InUseElsewhere,
                        reason = outcome.reason,
                    )
                    if (state.transportMode != TransportMode.MoshOnly) {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                    refreshFallback = state.transportMode != TransportMode.MoshOnly
                }

                is MoshPaneAttachResult.OverLimit -> {
                    state.startingPanes.remove(paneId)
                    state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.OverLimit)
                    if (state.transportMode != TransportMode.MoshOnly) {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                    refreshFallback = state.transportMode != TransportMode.MoshOnly
                }

                is MoshPaneAttachResult.Failed,
                is MoshPaneAttachResult.UdpBlocked,
                null,
                -> {
                    val reason = when (outcome) {
                        is MoshPaneAttachResult.Failed -> outcome.reason
                        is MoshPaneAttachResult.UdpBlocked -> outcome.reason
                        else -> MoshBootstrap.MOSH_FAILED_REASON
                    }
                    val history = state.restartHistoryByPane.getOrPut(paneId) { PaneRestartHistory() }
                    history.recordFailure(timeSource.markNow(), restartFailureWindow)
                    if (history.hasReachedFailureLimit(restartFailureWindow, maxFailedStartsInWindow)) {
                        state.startingPanes.remove(paneId)
                        markPaneRestartExhaustedLocked(state, paneId, reason)
                        if (state.transportMode != TransportMode.MoshOnly) {
                            state.inputQueues[paneId]?.onFallbackToSsh()
                        }
                        refreshFallback = state.transportMode != TransportMode.MoshOnly
                    } else {
                        // Keep the pane in startingPanes until schedulePaneRestart replaces it with a restart job.
                        reschedule = true
                    }
                }
            }
            if (!reschedule && state.transportMode != TransportMode.MoshOnly && !isMoshActiveLocked(state)) {
                state.frozenScreensByPane.clear()
            }
        }

        if (reschedule) {
            schedulePaneRestart(state, paneId, target.terminalId, releaseStartingPane = true)
        }
        updateBackboneSessionCount(state)
        publishMachineState(state)
        state.frameSignal.trySend(Unit)

        if (!reschedule && refreshFallback) {
            refreshFallbackQuietly(state.machineId)
        }
    }

    private fun markPaneRestartExhaustedLocked(state: MachineMoshState, paneId: String, reason: String) {
        val prevUnconfirmed = state.paneMarks[paneId]?.unconfirmedCount ?: 0
        state.paneMarks[paneId] = MoshPaneMarkInfo(
            mark = MoshPaneMark.Failed,
            unconfirmedCount = prevUnconfirmed,
            reason = reason,
        )
        if (state.transportMode == TransportMode.MoshOnly) {
            state.moshOnlyRetryPending = true
        }
    }

    private suspend fun startAdditionalPanes(state: MachineMoshState, targets: List<MoshPaneTarget>) {
        val ops = hostOps ?: run {
            synchronized(state) {
                for (t in targets) state.startingPanes.remove(t.paneId)
            }
            return
        }
        val batch = try {
            ops.startPaneSessions(state.machineId, targets, stopAllExisting = false)
        } catch (cancelled: CancellationException) {
            synchronized(state) {
                for (t in targets) state.startingPanes.remove(t.paneId)
            }
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Could not start additional Mosh panes for ${state.machineId}." }
            null
        }
        synchronized(state) {
            for (t in targets) state.startingPanes.remove(t.paneId)
            if (machines[state.machineId] !== state || state.parked) {
                batch?.paneResults?.values
                    ?.filterIsInstance<MoshPaneAttachResult.Attached>()
                    ?.forEach { attached -> attached.connection.close() }
                return
            }
            if (batch != null) {
                applyBatchResultsLocked(state, batch)
            }
            if (state.transportMode != TransportMode.MoshOnly && !isMoshActiveLocked(state)) {
                state.frozenScreensByPane.clear()
            }
        }
        updateBackboneSessionCount(state)
        publishMachineState(state)
        state.frameSignal.trySend(Unit)
    }

    private fun startFreshSessionsAfterLifecycleEvent(state: MachineMoshState) {
        val existingJob: Job?
        synchronized(state) {
            if (machines[state.machineId] !== state || state.parked || !state.needsFreshSessionsOnLive) return
            existingJob = state.freshStartJob
            if (existingJob != null && existingJob.isActive) return
            state.freshStartJob = sessionScope.launch {
                runFreshSessionsStart(state)
            }
        }
    }

    private suspend fun runFreshSessionsStart(state: MachineMoshState) {
        val ops = hostOps ?: return
        val targets: List<MoshPaneTarget>
        val stopAllExisting: Boolean
        synchronized(state) {
            if (machines[state.machineId] !== state || state.parked) return
            state.needsFreshSessionsOnLive = false
            val onlyReplacePoisoned = state.sessions.isNotEmpty() && state.r10PoisonedPanes.isNotEmpty()
            stopAllExisting = !onlyReplacePoisoned
            val rects = MoshSurfaceComposer.paneRects(
                snapshot = state.snapshot,
                layout = state.layout,
                viewportCols = state.viewportCols,
                viewportRows = state.viewportRows,
            )
            targets = rects.mapNotNull { (paneId, rect) ->
                if (onlyReplacePoisoned && paneId !in state.r10PoisonedPanes) return@mapNotNull null
                if (!onlyReplacePoisoned && paneId in state.sessions) return@mapNotNull null
                val tid = state.snapshot.panes
                    .firstOrNull { pane -> pane.paneId == paneId }
                    ?.terminalId
                    ?.takeIf { id -> id.isNotBlank() }
                    ?: return@mapNotNull null
                MoshPaneTarget(
                    paneId = paneId,
                    terminalId = tid,
                    columns = rect.width.toInt().coerceAtLeast(1),
                    rows = rect.height.toInt().coerceAtLeast(1),
                )
            }
            for (t in targets) state.startingPanes += t.paneId
            if (targets.isEmpty() && state.transportMode != TransportMode.MoshOnly && !isMoshActiveLocked(state)) {
                state.frozenScreensByPane.clear()
            }
        }
        if (targets.isEmpty()) return

        val batch = try {
            ops.startPaneSessions(state.machineId, targets, stopAllExisting = stopAllExisting)
        } catch (cancelled: CancellationException) {
            synchronized(state) {
                for (t in targets) state.startingPanes.remove(t.paneId)
            }
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Fresh Mosh session start failed for ${state.machineId}." }
            null
        }

        var attachedAny = false
        var firstPort: Int? = null
        var firstRttMs: Int = ActiveBackbone.UNMEASURED_RTT_MS
        var sessionCount = 0
        var roamedCount = 0
        var wasD4Fallback = false
        synchronized(state) {
            for (t in targets) state.startingPanes.remove(t.paneId)
            if (machines[state.machineId] !== state || state.parked) {
                batch?.paneResults?.values
                    ?.filterIsInstance<MoshPaneAttachResult.Attached>()
                    ?.forEach { attached -> attached.connection.close() }
                return
            }
            wasD4Fallback = state.d4FallbackActive
            if (batch != null) {
                applyBatchResultsLocked(state, batch)
            }
            for (t in targets) {
                if (t.paneId in state.sessions) {
                    state.r10PoisonedPanes.remove(t.paneId)
                }
            }
            val firstSession = state.sessions.values.firstOrNull()
            attachedAny = firstSession != null
            if (firstSession != null) {
                state.d4FallbackActive = false
                state.moshOnlyRetryPending = false
                firstPort = firstSession.udpPort
                sessionCount = state.sessions.size
                roamedCount = state.roamedCount
                val sample = batch?.paneResults?.values
                    ?.filterIsInstance<MoshPaneAttachResult.Attached>()
                    ?.mapNotNull { it.firstRttMs }
                    ?.minOrNull()
                    ?.toInt()
                    ?.coerceAtLeast(1)
                if (sample != null) firstRttMs = sample
            } else if (state.transportMode != TransportMode.MoshOnly && !isMoshActiveLocked(state)) {
                state.frozenScreensByPane.clear()
            }
        }

        if (attachedAny && firstPort != null) {
            if (wasD4Fallback) {
                ops.resetRoundTrip(state.machineId)
            }
            sshStateManager.setBackbone(
                machineId = state.machineId,
                backbone = ActiveBackbone.MoshUdp(
                    udpPort = firstPort,
                    rttMs = firstRttMs,
                    localEchoEnabled = false,
                    roamedCount = roamedCount,
                    sessionCount = sessionCount,
                ),
            )
            if (!state.parked) {
                sshStateManager.setRoamingStatus(state.machineId, RoamingStatus.Healthy)
            }
        }
        publishMachineState(state)
        state.frameSignal.trySend(Unit)
    }

    private fun scheduleMoshOnlyRetries(state: MachineMoshState) {
        val panesToRetry = mutableListOf<Pair<String, String>>()
        synchronized(state) {
            if (machines[state.machineId] !== state || state.parked) return
            state.moshOnlyRetryPending = false
            state.moshOnlyRetryReady = false
            val rects = MoshSurfaceComposer.paneRects(
                snapshot = state.snapshot,
                layout = state.layout,
                viewportCols = state.viewportCols,
                viewportRows = state.viewportRows,
            )
            for (paneId in rects.keys) {
                if (paneId in state.sessions || paneId in state.restartJobs) continue
                val tid = state.snapshot.panes
                    .firstOrNull { pane -> pane.paneId == paneId }
                    ?.terminalId
                    ?.takeIf { id -> id.isNotBlank() }
                    ?: continue
                panesToRetry += paneId to tid
            }
        }
        for ((paneId, tid) in panesToRetry) {
            schedulePaneRestart(state, paneId, tid)
        }
    }

    private fun applyBatchResultsLocked(state: MachineMoshState, batch: MoshBootstrapBatchResult) {
        for ((paneId, outcome) in batch.paneResults) {
            when (outcome) {
                is MoshPaneAttachResult.Attached -> installAttachedSessionLocked(state, outcome)
                is MoshPaneAttachResult.InUseElsewhere -> {
                    state.inUsePanesOnScreen += paneId
                    state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.InUseElsewhere, reason = outcome.reason)
                    if (state.transportMode != TransportMode.MoshOnly) {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                }

                is MoshPaneAttachResult.OverLimit -> {
                    state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.OverLimit)
                    if (state.transportMode != TransportMode.MoshOnly) {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                }

                is MoshPaneAttachResult.UdpBlocked -> {
                    state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.UdpBlocked, reason = outcome.reason)
                    if (state.transportMode == TransportMode.MoshOnly) {
                        state.moshOnlyRetryPending = true
                    } else {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                }

                is MoshPaneAttachResult.Failed -> {
                    state.paneMarks[paneId] = MoshPaneMarkInfo(MoshPaneMark.Failed, reason = outcome.reason)
                    if (state.transportMode == TransportMode.MoshOnly) {
                        state.moshOnlyRetryPending = true
                    } else {
                        state.inputQueues[paneId]?.onFallbackToSsh()
                    }
                }
            }
        }
    }

    private fun installAttachedSessionLocked(state: MachineMoshState, attached: MoshPaneAttachResult.Attached) {
        val rects = MoshSurfaceComposer.paneRects(
            snapshot = state.snapshot,
            layout = state.layout,
            viewportCols = state.viewportCols,
            viewportRows = state.viewportRows,
        )
        val rect = rects[attached.paneId]
        val cols = rect?.width?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.columns
        val rows = rect?.height?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.rows
        val now = timeSource.markNow()
        val contactMark = attached.connection.lastContactMark.value ?: now
        val session = PaneSession(
            paneId = attached.paneId,
            terminalId = attached.terminalId,
            pid = attached.pid,
            udpPort = attached.udpPort,
            connection = attached.connection,
            sentCols = cols,
            sentRows = rows,
            lastReplyMark = contactMark,
        )
        state.sessions.remove(attached.paneId)?.let { previous ->
            previous.detaching = true
            previous.silenceJob?.cancel()
            previous.silenceJob = null
            previous.collectorJob?.cancel()
            previous.connection.close()
        }
        state.sessions[attached.paneId] = session
        state.paneMarks[attached.paneId] = MoshPaneMarkInfo(MoshPaneMark.Mosh)
        state.frozenScreensByPane.remove(attached.paneId)
        state.fallbackAnsiByPane.remove(attached.paneId)
        state.lastReplyByPane[attached.paneId] = contactMark
        val sink = createInputSink(state, session)
        val queue = getOrCreateQueueLocked(state, attached.paneId, initialSink = sink)
        queue.onAttached(sink)
        attached.firstRttMs?.let { sampleMs ->
            rttListener?.invoke(state.machineId, sampleMs.milliseconds)
        }
        session.collectorJob = startSessionCollector(state, session)
        session.silenceJob = startSilenceWatchdog(state, session)
    }

    private fun startD4Watch(
        state: MachineMoshState,
        baselineContacts: Map<String, Long>,
        roamedSessions: List<PaneSession>,
    ) {
        // Check if any session already got a reply before the watch starts.
        val alreadyReplied = roamedSessions.any { session ->
            val baseline = baselineContacts[session.paneId] ?: 0L
            session.connection.authenticDatagramCount.value > baseline
        }
        if (alreadyReplied) {
            synchronized(state) { cancelD4WatchLocked(state) }
            return
        }

        // The 3 s window starts at the first datagram sent from the new socket (decision 6, D4).
        val windowStart = roamedSessions
            .mapNotNull { session -> session.connection.lastRoamSendMark.value }
            .maxByOrNull { mark -> mark.elapsedNow() }
            ?: timeSource.markNow()

        val watch = D4Watch(
            id = nextWatchId.getAndIncrement(),
            windowStartMark = windowStart,
            baselineContacts = baselineContacts,
        )
        synchronized(state) {
            if (machines[state.machineId] !== state || state.parked) return
            cancelD4WatchLocked(state)
            state.d4Watch = watch
            state.d4Job = sessionScope.launch {
                val remaining = (d4Window - watch.windowStartMark.elapsedNow()).coerceAtLeast(Duration.ZERO)
                if (remaining > Duration.ZERO) {
                    delay(remaining)
                }
                onD4WindowElapsed(state, watch)
            }
        }
    }

    private suspend fun onD4WindowElapsed(state: MachineMoshState, watch: D4Watch) {
        val shouldEvaluateNow = synchronized(state) {
            if (machines[state.machineId] !== state || state.d4Watch !== watch || state.parked) {
                return
            }
            val anyReplied = state.sessions.any { (paneId, session) ->
                val baseline = watch.baselineContacts[paneId] ?: 0L
                session.connection.authenticDatagramCount.value > baseline
            }
            if (anyReplied || state.sessions.isEmpty()) {
                cancelD4WatchLocked(state)
                return
            }
            watch.windowExpired = true
            if (watch.sshVerifiedAfterChange && state.controlLane == MoshControlLaneState.Open && !watch.evaluating) {
                watch.evaluating = true
                true
            } else {
                false
            }
        }

        if (!state.parked && sshStateManager.isMachineConnected(state.machineId)) {
            sshStateManager.setRoamingStatus(state.machineId, RoamingStatus.RoamingReconnect)
        }

        if (shouldEvaluateNow) {
            executeD4Evaluation(state, watch)
        }
    }

    private suspend fun executeD4Evaluation(state: MachineMoshState, watch: D4Watch) {
        val ops = hostOps ?: return
        val sessionSnapshot: List<PaneSession> = synchronized(state) {
            if (machines[state.machineId] !== state || state.d4Watch !== watch || state.parked) {
                return
            }
            state.sessions.values.toList()
        }
        if (sessionSnapshot.isEmpty()) return

        // Decision 6, D4: check server PIDs with ps -p before marking UdpBlocked.
        val processes = sessionSnapshot.map { session -> MoshServerProcess(session.terminalId, session.pid) }
        val alivePids = try {
            ops.checkLiveServerPids(state.machineId, processes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "PID check before D4 failed for ${state.machineId}." }
            null
        }
        if (alivePids == null) {
            // SSH check failed; wait for next Live lane rather than falsely marking UdpBlocked.
            synchronized(state) {
                if (state.d4Watch === watch) watch.evaluating = false
            }
            return
        }

        val deadSessions = mutableListOf<PaneSession>()
        val aliveSessions = mutableListOf<PaneSession>()
        val isMoshOnly: Boolean
        synchronized(state) {
            if (machines[state.machineId] !== state || state.d4Watch !== watch || state.parked) {
                return
            }
            val anyReplied = state.sessions.any { (paneId, session) ->
                val baseline = watch.baselineContacts[paneId] ?: 0L
                session.connection.authenticDatagramCount.value > baseline
            }
            if (anyReplied) {
                clearD4WatchWithoutSelfCancelLocked(state, watch)
                return
            }
            clearD4WatchWithoutSelfCancelLocked(state, watch)
            isMoshOnly = state.transportMode == TransportMode.MoshOnly
            for (session in state.sessions.values) {
                if (session.pid in alivePids) {
                    aliveSessions += session
                } else {
                    deadSessions += session
                }
            }
        }

        // Dead server PIDs trigger the restart rule, NOT D4.
        if (aliveSessions.isEmpty()) {
            for (dead in deadSessions) {
                handleSilentSessionRestart(state, dead)
            }
            return
        }

        // Alive server PIDs with no UDP reply -> D4 steps 1 to 4.
        val allToClose = aliveSessions + deadSessions
        val aliveProcesses = aliveSessions.map { session -> MoshServerProcess(session.terminalId, session.pid) }
        val queuesToSwitch: List<OrderedInputQueue>
        synchronized(state) {
            for (session in allToClose) {
                session.detaching = true
                session.silenceJob?.cancel()
                session.silenceJob = null
                val unconfirmed = session.unconfirmedInputCount()
                if (isMoshOnly) {
                    state.frozenScreensByPane[session.paneId] = session.connection.hostState.value
                }
                state.paneMarks[session.paneId] = MoshPaneMarkInfo(
                    mark = MoshPaneMark.UdpBlocked,
                    unconfirmedCount = unconfirmed,
                    reason = D4_UDP_BLOCKED_REASON,
                )
            }
            state.sessions.clear()
            state.lastReplyByPane.clear()
            queuesToSwitch = state.inputQueues.values.toList()
            if (isMoshOnly) {
                state.moshOnlyRetryPending = true
            } else {
                state.d4FallbackActive = true
                state.frozenScreensByPane.clear()
            }
        }

        for (session in allToClose) {
            session.collectorJob?.cancel()
            session.connection.close()
        }
        for (queue in queuesToSwitch) {
            if (isMoshOnly) {
                queue.onSessionRestarting()
            } else {
                queue.onD4Switch()
            }
        }

        // Step 1: Stop alive servers by PID over SSH; if stop fails, repeat at next Live.
        stopProcessesOrQueue(state, aliveProcesses)

        // Step 2 & 3: Record UDP failure, update state/backbone, move AutoPreferMosh panes to pane.read.
        ops.recordUdpFailure(state.machineId, D4_UDP_BLOCKED_REASON)
        publishMachineState(state)

        if (isMoshOnly) {
            updateBackboneSessionCount(state)
            state.frameSignal.trySend(Unit)
        } else {
            ops.resetRoundTrip(state.machineId)
            sshStateManager.setBackbone(
                machineId = state.machineId,
                backbone = ActiveBackbone.SshEndpoint(
                    rttMs = ActiveBackbone.UNMEASURED_RTT_MS,
                    fallbackReason = D4_UDP_BLOCKED_REASON,
                ),
            )
            sshStateManager.setRoamingStatus(state.machineId, RoamingStatus.Healthy)
            refreshFallbackQuietly(state.machineId)
        }

        sshDebugLog.record(
            machineId = state.machineId,
            tag = LOG_TAG,
            message = "D4 UDP loss: $D4_UDP_BLOCKED_REASON (stopped ${aliveProcesses.size} server(s), moshOnly=$isMoshOnly).",
            isError = true,
        )
    }

    private fun cancelD4WatchLocked(state: MachineMoshState) {
        state.d4Job?.cancel()
        state.d4Job = null
        state.d4Watch = null
    }

    private fun clearD4WatchWithoutSelfCancelLocked(state: MachineMoshState, watch: D4Watch) {
        if (state.d4Watch === watch) {
            state.d4Watch = null
            state.d4Job = null
        }
    }

    private fun updateBackboneSessionCount(state: MachineMoshState) {
        val current = sshStateManager.activeTransportBackbone.value[state.machineId] as? ActiveBackbone.MoshUdp
            ?: return
        val count = synchronized(state) { state.sessions.size }
        if (current.sessionCount != count) {
            sshStateManager.setBackbone(state.machineId, current.copy(sessionCount = count))
        }
    }

    private fun startFramePublisher(state: MachineMoshState): Job = sessionScope.launch {
        for (trigger in state.frameSignal) {
            val waitMs = synchronized(state) {
                val last = state.lastPublishMark
                if (last == null) {
                    0L
                } else {
                    (frameThrottleInterval - last.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0L)
                }
            }
            if (waitMs > 0L) delay(waitMs)
            publishLatestFrameNow(state)
        }
    }

    private fun publishLatestFrameNow(state: MachineMoshState) {
        val inputs = snapshotComposeInputs(state) ?: return
        val composed = MoshSurfaceComposer.compose(
            snapshot = inputs.snapshot,
            layout = inputs.layout,
            revision = inputs.revision,
            moshScreens = inputs.moshScreens,
            fallbackAnsiByPane = inputs.fallbackAnsiByPane,
            paneMarks = inputs.paneMarks,
            paneScrolls = inputs.paneScrolls,
            viewportCols = inputs.viewportCols,
            viewportRows = inputs.viewportRows,
            focusedPaneIdOverride = inputs.focusedPaneIdOverride,
        )
        val machineState = MoshMachineState(
            controlLane = inputs.controlLane,
            controlLaneCause = inputs.controlLaneCause,
            paneStates = inputs.paneMarks.mapValues { (_, info) -> info.toSshPaneState() },
            lastReplyByPane = inputs.lastReplyByPane,
        )
        sshStateManager.setMoshMachineState(state.machineId, machineState)
        frameLock(state.machineId) {
            onEngineFramePublished?.invoke(state.machineId, composed.frame)
            paneSurfaceBus.publish(state.machineId, composed.frame)
        }
        synchronized(state) {
            state.lastPublishMark = timeSource.markNow()
        }
    }

    private fun publishMachineState(state: MachineMoshState) {
        val moshState = synchronized(state) {
            if (machines[state.machineId] !== state) return
            MoshMachineState(
                controlLane = state.controlLane,
                controlLaneCause = state.controlLaneCause,
                paneStates = state.paneMarks.mapValues { (_, info) -> info.toSshPaneState() },
                lastReplyByPane = state.lastReplyByPane.toMap(),
            )
        }
        sshStateManager.setMoshMachineState(state.machineId, moshState)
    }

    private fun buildComposeSignatureLocked(state: MachineMoshState): ComposeSignature {
        val visiblePaneIds = state.layout?.panes?.takeIf { it.isNotEmpty() }?.map { pane -> pane.paneId }
            ?: listOf(
                state.snapshot.focusedPaneId
                    ?: state.snapshot.panes.firstOrNull()?.paneId
                    ?: DEFAULT_FALLBACK_PANE_ID,
            )
        val visiblePanes = ArrayList<VisiblePaneMetadata>(visiblePaneIds.size)
        val screens = LinkedHashMap<String, MoshScreen>(visiblePaneIds.size)
        val fallbackAnsi = LinkedHashMap<String, String>()
        val visibleScrolls = LinkedHashMap<String, PaneSurfaceScroll>()
        val allowFallback = state.transportMode != TransportMode.MoshOnly

        for (paneId in visiblePaneIds) {
            val paneMeta = state.snapshot.panes.firstOrNull { pane -> pane.paneId == paneId }
            val agentMeta = state.snapshot.agents.firstOrNull { agent -> agent.paneId == paneId }
            visiblePanes.add(
                VisiblePaneMetadata(
                    paneId = paneId,
                    label = paneMeta?.label,
                    agentDisplay = agentMeta?.displayAgent,
                    agentStatus = agentMeta?.agentStatus,
                ),
            )
            val screen = state.sessions[paneId]?.connection?.hostState?.value ?: state.frozenScreensByPane[paneId]
            if (screen != null) {
                screens[paneId] = screen
            } else if (allowFallback) {
                fallbackAnsi[paneId] = state.fallbackAnsiByPane[paneId].orEmpty()
            }
            state.paneScrolls[paneId]?.let { scroll -> visibleScrolls[paneId] = scroll }
        }

        return ComposeSignature(
            bootId = state.snapshot.bootId,
            focusedPaneId = state.snapshot.focusedPaneId,
            focusedPaneIdOverride = state.focusedPaneIdOverride,
            layout = state.layout,
            visiblePanes = visiblePanes,
            moshScreens = screens,
            fallbackAnsiByPane = fallbackAnsi,
            paneMarks = state.paneMarks.toMap(),
            paneScrolls = visibleScrolls,
            viewportCols = state.viewportCols,
            viewportRows = state.viewportRows,
        )
    }

    private fun snapshotComposeInputs(state: MachineMoshState): ComposeInputs? = synchronized(state) {
        if (machines[state.machineId] !== state) return@synchronized null
        if (!isMoshActiveLocked(state)) return@synchronized null
        val signature = buildComposeSignatureLocked(state)
        if (signature == state.lastPublishedSignature) return@synchronized null
        state.lastPublishedSignature = signature
        ComposeInputs(
            snapshot = state.snapshot,
            layout = state.layout,
            revision = state.revision.getAndIncrement().toULong(),
            moshScreens = signature.moshScreens,
            fallbackAnsiByPane = signature.fallbackAnsiByPane,
            paneMarks = signature.paneMarks,
            paneScrolls = signature.paneScrolls,
            viewportCols = state.viewportCols,
            viewportRows = state.viewportRows,
            focusedPaneIdOverride = state.focusedPaneIdOverride,
            lastReplyByPane = state.lastReplyByPane.toMap(),
            controlLane = state.controlLane,
            controlLaneCause = state.controlLaneCause,
        )
    }

    private fun computeViewportResizeActions(
        state: MachineMoshState,
        targetCols: Int,
        targetRows: Int,
    ): List<Triple<MoshConnection<MoshScreen>, Int, Int>>? = synchronized(state) {
        if (state.viewportCols == targetCols && state.viewportRows == targetRows) return@synchronized null
        state.viewportCols = targetCols
        state.viewportRows = targetRows
        collectPendingSessionResizesLocked(state)
    }

    private fun collectPendingSessionResizesLocked(
        state: MachineMoshState,
    ): List<Triple<MoshConnection<MoshScreen>, Int, Int>> {
        if (state.sessions.isEmpty()) return emptyList()
        val rects = MoshSurfaceComposer.paneRects(
            snapshot = state.snapshot,
            layout = state.layout,
            viewportCols = state.viewportCols,
            viewportRows = state.viewportRows,
        )
        val actions = mutableListOf<Triple<MoshConnection<MoshScreen>, Int, Int>>()
        for ((paneId, session) in state.sessions) {
            val rect = rects[paneId] ?: continue
            val cols = rect.width.toInt().coerceAtLeast(1)
            val rows = rect.height.toInt().coerceAtLeast(1)
            if (cols != session.sentCols || rows != session.sentRows) {
                session.sentCols = cols
                session.sentRows = rows
                actions += Triple(session.connection, cols, rows)
            }
        }
        return actions
    }

    private suspend fun stopProcessesOrQueue(state: MachineMoshState, processes: List<MoshServerProcess>) {
        if (processes.isEmpty()) return
        val stopped = stopHostProcessesChecked(state.machineId, processes)
        if (!stopped) {
            synchronized(state) {
                if (machines[state.machineId] === state) {
                    state.pendingStopProcesses.addAll(processes)
                }
            }
        }
    }

    private suspend fun stopHostProcessesChecked(machineId: String, processes: List<MoshServerProcess>): Boolean {
        if (processes.isEmpty()) return true
        val ops = hostOps
        if (ops != null) {
            return try {
                ops.stopServers(machineId, processes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log.w(error) { "Could not stop host Mosh servers for $machineId." }
                false
            }
        }
        val stopper = serverStopper ?: return true
        return try {
            stopper(machineId, processes)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Could not stop host Mosh servers for $machineId." }
            false
        }
    }

    private suspend fun refreshFallbackQuietly(machineId: String) {
        val ops = hostOps ?: return
        try {
            ops.refreshFallbackSurface(machineId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Could not refresh fallback surface for $machineId." }
        }
    }

    companion object {
        /** The debug log tag of the engine. */
        const val LOG_TAG: String = "MoshUDP"

        /** The minimum interval between two published engine frames for one machine (decision 6). */
        val FRAME_THROTTLE_INTERVAL: Duration = 16.milliseconds

        /** The delay before a pane that left the screen detaches its Mosh session (decision 6). */
        val HIDDEN_PANE_DETACH_DELAY: Duration = 15.seconds

        /** The delay before all parked sessions detach in the background (decision 6). */
        val BACKGROUND_DETACH_DELAY: Duration = 3.minutes

        /** The elapsed-realtime threshold in the background that skips unpark and starts fresh sessions (decision 6). */
        val LONG_BACKGROUND_THRESHOLD: Duration = 3.minutes

        /** The maximum wait for the end state after sending `0x02 q` to detach an attach client (decision 6). */
        val DETACH_WAIT_TIMEOUT: Duration = 2.seconds

        /** The silence duration with no authentic reply before a new socket opens for the restart rule (decision 6). */
        val SILENCE_RESTART_TIMEOUT: Duration = 10.seconds

        /** The grace period after opening a new socket during silence before stopping and restarting the server. */
        val SILENCE_POST_ROAM_TIMEOUT: Duration = 3.seconds

        /** The window after a network change during which D4 takes precedence over the silence restart rule. */
        val NETWORK_CHANGE_SILENCE_SUPPRESSION: Duration = 10.seconds

        /** The D4 UDP loss window starting at the first datagram sent from the new socket (decision 6). */
        val D4_WINDOW: Duration = 3.seconds

        /** The restart backoff delays for a pane session: 5 s, then 30 s, then 120 s (decision 6). */
        val RESTART_BACKOFF_DELAYS: List<Duration> = listOf(5.seconds, 30.seconds, 120.seconds)

        /** The sliding window for counting failed starts of a pane before falling back (decision 6). */
        val RESTART_FAILURE_WINDOW: Duration = 10.minutes

        /** The number of failed starts within [RESTART_FAILURE_WINDOW] that triggers fallback (decision 6). */
        const val MAX_FAILED_STARTS_IN_WINDOW: Int = 2

        /** The reason text reported on D4 UDP loss after a network change (decision 6). */
        const val D4_UDP_BLOCKED_REASON: String = "No UDP reply after the network change"

        /** The reason text recorded on a pane when a parked wake passes its 10 s limit (decision 6, R10). */
        const val WAKE_NOT_CONFIRMED_REASON: String = "Open the app to answer"

        /** The reason text recorded when a held composer Enter drops (decision 5, R9). */
        const val PROMPT_NOT_SENT_REASON: String = "The prompt was not sent"

        /** The attach-client detach prefix sequence (`Ctrl+B q`, decision 6). */
        internal val DETACH_BYTES: ByteArray = byteArrayOf(0x02, 'q'.code.toByte())

        private const val DEFAULT_FALLBACK_PANE_ID = "w1:p1"
        private const val MIN_VIEWPORT_COLS = 20
        private const val MAX_VIEWPORT_COLS = 300
        private const val MIN_VIEWPORT_ROWS = 8
        private const val MAX_VIEWPORT_ROWS = 150
        private val log = Arbor.tag("MoshUdpEngine")
    }
}

internal fun MoshPaneMarkInfo.toSshPaneState(): MoshPaneState = MoshPaneState(
    mark = when (mark) {
        MoshPaneMark.Mosh -> MoshPaneStatusMark.Mosh
        MoshPaneMark.InUseElsewhere -> MoshPaneStatusMark.InUseElsewhere
        MoshPaneMark.OverLimit -> MoshPaneStatusMark.OverLimit
        MoshPaneMark.UdpBlocked -> MoshPaneStatusMark.UdpBlocked
        MoshPaneMark.Failed -> MoshPaneStatusMark.Failed
        MoshPaneMark.NotConfirmed -> MoshPaneStatusMark.NotConfirmed
    },
    unconfirmedCount = unconfirmedCount,
    reason = reason,
)
