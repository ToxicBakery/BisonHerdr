package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMark
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMarkInfo
import com.toxicbakery.app.bison.mosh.surface.MoshSurfaceComposer
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.logging.Arbor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android engine for per-pane Mosh UDP sessions (issue #22, decision 6).
 *
 * Each visible pane of the shown machine holds one [MoshConnection] to a host `mosh-server` running
 * `herdr terminal attach <terminal_id>`. For a machine on the Mosh backbone, this engine is the only source of frame
 * content: it composes Mosh screens and fallback `pane.read` ANSI text through [MoshSurfaceComposer] and publishes
 * each [PaneSurfaceFrame] in the frame lock of the machine, at most once each [FRAME_THROTTLE_INTERVAL] (16 ms).
 *
 * Each session feeds measured RTT samples to the shared `RoundTripMeter` listener and updates per-pane marks and
 * last-reply times in [SshStateManager.moshMachineStates].
 */
class MoshUdpEngine(
    private val sshDebugLog: SshDebugLog,
    private val paneSurfaceBus: PaneSurfaceBus,
    private val sshStateManager: SshStateManager,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val frameThrottleInterval: Duration = FRAME_THROTTLE_INTERVAL,
    scope: CoroutineScope? = null,
) : MoshSessionEngine, RealHerdrSshClient.MoshControlSink {

    internal val sessionScope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var frameLock: (machineId: String, block: () -> Unit) -> Unit = { _, block -> block() }

    @Volatile
    private var rttListener: ((machineId: String, sample: Duration) -> Unit)? = null

    @Volatile
    private var serverStopper: (suspend (machineId: String, processes: List<MoshServerProcess>) -> Unit)? = null

    /** Optional test observer invoked inside the frame lock right before each engine frame publishes. */
    @Volatile
    internal var onEngineFramePublished: ((machineId: String, frame: PaneSurfaceFrame) -> Unit)? = null

    private val machines = ConcurrentHashMap<String, MachineMoshState>()

    private class PaneSession(
        val paneId: String,
        val terminalId: String,
        val pid: Long,
        val udpPort: Int,
        val connection: MoshConnection<MoshScreen>,
        var sentCols: Int,
        var sentRows: Int,
        val collectorJob: Job,
    )

    private class MachineMoshState(
        val machineId: String,
        var snapshot: ClientShellSnapshot,
        var layout: PaneLayoutSnapshot?,
        val sessions: MutableMap<String, PaneSession> = LinkedHashMap(),
        val paneMarks: MutableMap<String, MoshPaneMarkInfo> = LinkedHashMap(),
        val fallbackAnsiByPane: MutableMap<String, String> = LinkedHashMap(),
        var paneScrolls: Map<String, PaneSurfaceScroll> = emptyMap(),
        val lastReplyByPane: MutableMap<String, TimeMark> = LinkedHashMap(),
        var viewportCols: Int? = null,
        var viewportRows: Int? = null,
        var focusedPaneIdOverride: String? = null,
        var parked: Boolean = false,
        var roamedCount: Int = 0,
        var controlLane: MoshControlLaneState = MoshControlLaneState.Open,
        var controlLaneCause: String? = null,
        val revision: AtomicLong = AtomicLong(1L),
        var lastPublishMark: TimeMark? = null,
        val frameSignal: Channel<Unit> = Channel(Channel.CONFLATED),
        var framePublishJob: Job? = null,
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

    /**
     * Registers [attachedSessions] and non-Mosh [paneMarks] for [machineId], starts collecting each session's screen
     * and RTT updates, publishes the initial [MoshMachineState], and publishes the first composed [PaneSurfaceFrame]
     * inside the machine's frame lock.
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
    ) {
        closeLocalSessions(machineId)

        val state = MachineMoshState(
            machineId = machineId,
            snapshot = snapshot,
            layout = layout,
            paneScrolls = paneScrolls,
            viewportCols = viewportSize?.first,
            viewportRows = viewportSize?.second,
        )
        state.paneMarks.putAll(paneMarks)
        state.fallbackAnsiByPane.putAll(initialFallbackAnsi)

        val initialRects = MoshSurfaceComposer.paneRects(
            snapshot = snapshot,
            layout = layout,
            viewportCols = viewportSize?.first,
            viewportRows = viewportSize?.second,
        )

        for (attached in attachedSessions) {
            val rect = initialRects[attached.paneId]
            val cols = rect?.width?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.columns
            val rows = rect?.height?.toInt()?.coerceAtLeast(1) ?: attached.connection.hostState.value.rows
            state.paneMarks[attached.paneId] = MoshPaneMarkInfo(MoshPaneMark.Mosh)
            attached.connection.lastContactMark.value?.let { mark ->
                state.lastReplyByPane[attached.paneId] = mark
            }
            attached.firstRttMs?.let { sampleMs ->
                rttListener?.invoke(machineId, sampleMs.milliseconds)
            }
            val collectorJob = startSessionCollector(state, attached.paneId, attached.connection)
            state.sessions[attached.paneId] = PaneSession(
                paneId = attached.paneId,
                terminalId = attached.terminalId,
                pid = attached.pid,
                udpPort = attached.udpPort,
                connection = attached.connection,
                sentCols = cols,
                sentRows = rows,
                collectorJob = collectorJob,
            )
        }

        machines[machineId] = state
        publishLatestFrameNow(state)
        state.framePublishJob = startFramePublisher(state)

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

    override fun isMoshActive(machineId: String): Boolean = isSessionActive(machineId)

    override fun isPaneSessionActive(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.sessions.containsKey(paneId) }
    }

    override fun activePaneIds(machineId: String): Set<String> {
        val state = machines[machineId] ?: return emptySet()
        return synchronized(state) { state.sessions.keys.toSet() }
    }

    /** Returns the terminal modes of the active Mosh session for [paneId], or default modes. */
    fun paneModes(machineId: String, paneId: String): ScreenModes {
        val state = machines[machineId] ?: return ScreenModes()
        val connection = synchronized(state) { state.sessions[paneId]?.connection } ?: return ScreenModes()
        return connection.hostState.value.modes
    }

    override fun paneScreenText(machineId: String, paneId: String): String? {
        val state = machines[machineId] ?: return null
        val connection = synchronized(state) { state.sessions[paneId]?.connection } ?: return null
        return connection.hostState.value.text()
    }

    /** Returns the active server processes of [machineId] (for host PID cleanup). */
    internal fun activeServerProcesses(machineId: String): List<MoshServerProcess> {
        val state = machines[machineId] ?: return emptyList()
        return synchronized(state) {
            state.sessions.values.map { session -> MoshServerProcess(session.terminalId, session.pid) }
        }
    }

    override suspend fun sendInput(machineId: String, paneId: String, bytes: ByteArray): Boolean {
        val state = machines[machineId] ?: return false
        val connection = synchronized(state) { state.sessions[paneId]?.connection } ?: return false
        if (bytes.isEmpty()) return true
        return connection.sendKeys(bytes) != null
    }

    override suspend fun refresh(machineId: String, paneId: String): Boolean {
        val state = machines[machineId] ?: return false
        val connection = synchronized(state) { state.sessions[paneId]?.connection } ?: return false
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
        synchronized(state) {
            state.snapshot = snapshot
            state.layout = layout
            state.paneScrolls = paneScrolls
            if (state.focusedPaneIdOverride != null && snapshot.focusedPaneId == state.focusedPaneIdOverride) {
                state.focusedPaneIdOverride = null
            }
            for ((paneId, ansi) in fallbackAnsiByPane) {
                if (paneId !in state.sessions) {
                    state.fallbackAnsiByPane[paneId] = ansi
                }
            }
            resizeActions = collectPendingSessionResizesLocked(state)
        }
        if (resizeActions.isNotEmpty()) {
            sessionScope.launch {
                for ((connection, paneCols, paneRows) in resizeActions) {
                    connection.resize(paneCols, paneRows)
                }
            }
        }
        state.frameSignal.trySend(Unit)
    }

    override fun onFallbackPaneAnsi(machineId: String, paneId: String, paneAnsi: String) {
        val state = machines[machineId] ?: return
        val changed = synchronized(state) {
            if (paneId in state.sessions) return
            val prev = state.fallbackAnsiByPane.put(paneId, paneAnsi)
            prev != paneAnsi
        }
        if (changed) state.frameSignal.trySend(Unit)
    }

    override fun onFallbackSurfaceUpdated(
        machineId: String,
        fallbackAnsiByPane: Map<String, String>,
        paneScrolls: Map<String, PaneSurfaceScroll>,
    ) {
        val state = machines[machineId] ?: return
        synchronized(state) {
            state.paneScrolls = paneScrolls
            for ((paneId, ansi) in fallbackAnsiByPane) {
                if (paneId !in state.sessions) {
                    state.fallbackAnsiByPane[paneId] = ansi
                }
            }
        }
        state.frameSignal.trySend(Unit)
    }

    override fun onPaneFocused(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        synchronized(state) {
            state.focusedPaneIdOverride = paneId
        }
        state.frameSignal.trySend(Unit)
    }

    override suspend fun setSuspended(machineId: String, suspended: Boolean) {
        val state = machines[machineId] ?: return
        val connections = synchronized(state) {
            if (state.parked == suspended) return
            state.parked = suspended
            state.sessions.values.map { session -> session.connection }
        }
        for (connection in connections) {
            connection.park(suspended)
        }
        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = if (suspended) "Parked ${connections.size} Mosh session(s)." else "Unparked ${connections.size} Mosh session(s).",
        )
    }

    override suspend fun notifyNetworkRoamed(machineId: String): Int {
        val state = machines[machineId] ?: return 0
        val (connections, newCount) = synchronized(state) {
            state.roamedCount += 1
            state.sessions.values.map { session -> session.connection } to state.roamedCount
        }
        for (connection in connections) {
            connection.roam()
        }
        sshDebugLog.record(
            machineId = machineId,
            tag = LOG_TAG,
            message = "Network change $newCount for ${connections.size} Mosh session(s).",
        )
        return newCount
    }

    override suspend fun setShownMachine(machineId: String?) {
        sshStateManager.setShownMachine(machineId)
        val hiddenMachineIds = machines.keys.filter { id -> id != machineId }
        for (hiddenId in hiddenMachineIds) {
            stopSession(hiddenId)
        }
    }

    override suspend fun stopPaneSession(machineId: String, paneId: String) {
        val state = machines[machineId] ?: return
        val removed = synchronized(state) {
            val session = state.sessions.remove(paneId) ?: return@synchronized null
            state.lastReplyByPane.remove(paneId)
            state.paneMarks.remove(paneId)
            session
        } ?: return
        removed.collectorJob.cancel()
        removed.connection.close()
        stopHostProcessesQuietly(machineId, listOf(MoshServerProcess(removed.terminalId, removed.pid)))
        val remainingEmpty = synchronized(state) { state.sessions.isEmpty() }
        if (remainingEmpty) {
            closeLocalSessions(machineId)
        } else {
            publishMachineState(state)
            state.frameSignal.trySend(Unit)
        }
    }

    override suspend fun stopSession(machineId: String) {
        val processes = closeLocalSessions(machineId)
        if (processes.isEmpty()) return
        stopHostProcessesQuietly(machineId, processes)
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
        synchronized(state) {
            state.framePublishJob?.cancel()
            state.framePublishJob = null
            state.frameSignal.close()
            sessions = state.sessions.values.toList()
            state.sessions.clear()
            state.lastReplyByPane.clear()
        }
        val processes = ArrayList<MoshServerProcess>(sessions.size)
        for (session in sessions) {
            session.collectorJob.cancel()
            session.connection.close()
            processes += MoshServerProcess(session.terminalId, session.pid)
        }
        sshStateManager.clearMoshMachineState(machineId)
        return processes
    }

    /** Returns true when the machine's Mosh sessions are parked. */
    fun isParked(machineId: String): Boolean {
        val state = machines[machineId] ?: return false
        return synchronized(state) { state.parked }
    }

    private fun startSessionCollector(
        state: MachineMoshState,
        paneId: String,
        connection: MoshConnection<MoshScreen>,
    ): Job = sessionScope.launch {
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
            connection.lastContactMark.collect { mark ->
                if (mark != null) {
                    synchronized(state) {
                        if (paneId in state.sessions) {
                            state.lastReplyByPane[paneId] = mark
                        }
                    }
                    publishMachineState(state)
                }
            }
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
            paneStates = composed.paneMarks.mapValues { (_, info) -> info.toSshPaneState() },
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

    private fun snapshotComposeInputs(state: MachineMoshState): ComposeInputs? = synchronized(state) {
        if (machines[state.machineId] !== state) return@synchronized null
        val screens = LinkedHashMap<String, MoshScreen>(state.sessions.size)
        for ((paneId, session) in state.sessions) {
            screens[paneId] = session.connection.hostState.value
        }
        ComposeInputs(
            snapshot = state.snapshot,
            layout = state.layout,
            revision = state.revision.getAndIncrement().toULong(),
            moshScreens = screens,
            fallbackAnsiByPane = state.fallbackAnsiByPane.toMap(),
            paneMarks = state.paneMarks.toMap(),
            paneScrolls = state.paneScrolls,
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

    private suspend fun stopHostProcessesQuietly(machineId: String, processes: List<MoshServerProcess>) {
        if (processes.isEmpty()) return
        val stopper = serverStopper ?: return
        try {
            stopper(machineId, processes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Could not stop host Mosh servers for $machineId." }
        }
    }

    companion object {
        /** The debug log tag of the engine. */
        const val LOG_TAG: String = "MoshUDP"

        /** The minimum interval between two published engine frames for one machine (decision 6). */
        val FRAME_THROTTLE_INTERVAL: Duration = 16.milliseconds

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
