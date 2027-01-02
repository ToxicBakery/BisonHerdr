package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.mosh.ssp.MoshConnectResult
import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.mosh.wire.MoshKey
import com.toxicbakery.app.bison.protocol.MoshBootstrapConfig
import com.toxicbakery.logging.Arbor
import java.net.DatagramSocket
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** One pane to start a `mosh-server` for. */
internal data class MoshPaneTarget(
    val paneId: String,
    val terminalId: String,
    val columns: Int,
    val rows: Int,
) {
    init {
        require(paneId.isNotBlank()) { "The pane ID is blank." }
        require(terminalId.isNotBlank()) { "The terminal ID is blank." }
        require(columns >= 1 && rows >= 1) { "The pane size ${columns}x$rows is not valid." }
    }
}

/** One `mosh-server` process entry tracked by the host PID file or a stop request. */
internal data class MoshServerProcess(
    val terminalId: String,
    val pid: Long,
)

/** Semantic version `major.minor.patch` from `herdr --version`. */
internal data class HerdrVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<HerdrVersion> {

    override fun compareTo(other: HerdrVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val SEMVER_REGEX = Regex("""(\d+)\.(\d+)\.(\d+)""")

        /** Extracts the first `major.minor.patch` version from [text], or returns null. */
        fun parse(text: String): HerdrVersion? {
            val match = SEMVER_REGEX.find(text) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            return HerdrVersion(major, minor, patch)
        }
    }
}

/** The result of the pre-flight check (bastion rule, Unix host, `mosh-server` path, and Herdr version). */
internal sealed interface MoshPreflightResult {
    /** The host satisfies all requirements for Mosh terminal attach. */
    data class Ready(
        val herdrVersion: HerdrVersion,
        val moshServerPath: String,
    ) : MoshPreflightResult

    /** The host or route cannot use Mosh, with a user-visible [reason]. */
    data class Unsupported(val reason: String) : MoshPreflightResult
}

/** The result of the start of `mosh-server` for one pane. */
internal sealed interface MoshPaneStartResult {
    /** `mosh-server` detached and printed a valid connect banner and PID. */
    data class Launched(
        val paneId: String,
        val terminalId: String,
        val udpPort: Int,
        val key: MoshKey,
        val pid: Long,
    ) : MoshPaneStartResult

    /** `mosh-server` did not start for this pane. */
    data class Failed(
        val paneId: String,
        val terminalId: String,
        val reason: String,
        val isLocaleError: Boolean = false,
    ) : MoshPaneStartResult
}

/** The result of one start script run for a batch of panes. */
internal data class MoshBatchStartResult(
    val panes: Map<String, MoshPaneStartResult>,
    val stoppedStaleTerminalIds: Set<String>,
    val locale: String,
    val rawOutput: String,
)

/** The outcome of the UDP handshake, gate, and attach check for one pane. */
internal sealed interface MoshPaneAttachResult {
    /** The pane passed the attach check and has a live [connection]. */
    data class Attached(
        val paneId: String,
        val terminalId: String,
        val pid: Long,
        val udpPort: Int,
        val firstRttMs: Long?,
        val connection: MoshConnection<MoshScreen>,
    ) : MoshPaneAttachResult

    /** Another attach client owns this terminal ("pane in use on another device"). */
    data class InUseElsewhere(
        val paneId: String,
        val terminalId: String,
        val reason: String = MoshBootstrap.PANE_IN_USE_REASON,
    ) : MoshPaneAttachResult

    /** No authentic UDP reply arrived within the 3 s budget. */
    data class UdpBlocked(
        val paneId: String,
        val terminalId: String,
        val reason: String,
    ) : MoshPaneAttachResult

    /** The pane exceeds [MoshBootstrap.MAX_SESSIONS_PER_MACHINE]. */
    data class OverLimit(
        val paneId: String,
        val terminalId: String,
    ) : MoshPaneAttachResult

    /** The start or attach check failed for this pane ("Mosh failed"). */
    data class Failed(
        val paneId: String,
        val terminalId: String,
        val reason: String,
    ) : MoshPaneAttachResult
}

/** The result of the bootstrap of a batch of panes over SSH and UDP. */
internal data class MoshBootstrapBatchResult(
    val paneResults: Map<String, MoshPaneAttachResult>,
    val udpBlockedReason: String?,
)

/**
 * The classification of the last screen when a session ends after a successful attach (decision 1 step 7).
 */
internal enum class EndedSessionCause {
    /** The screen showed "already has an attached client". */
    InUseElsewhere,

    /** The screen showed "has a read in progress". */
    ReadInProgress,

    /** The screen showed "terminal attach failed" or "failed to connect to server". */
    Failed,

    /** No attach error text matched: the session ended normally and uses the restart backoff. */
    SessionEnded,
}

/** Lock strategy for the host PID file script. Production code uses [Auto]; tests can force [LockDir]. */
internal enum class MoshPidLockStrategy {
    /** Use `flock` when the host has it; otherwise use an atomic `mkdir` lock directory. */
    Auto,

    /** Force the atomic `mkdir` lock directory path (for tests on hosts that have `flock`). */
    LockDir,
}

/** The result of a host stop-by-PID script, including whether the script ran cleanly. */
internal data class MoshStopServersResult(
    val succeeded: Boolean,
    val stoppedTerminalIds: Set<String>,
)

/**
 * Starts, verifies, and stops per-pane `mosh-server` processes over one-shot SSH `exec` channels (decision 1).
 *
 * Each server runs a gate (`sh -c 'IFS= read -r _ && exec herdr [--session <name>] terminal attach <terminal_id>'`)
 * so no terminal attach occurs before UDP replies work. A locked per-install PID file
 * (`$HOME/.cache/bison-herdr/mosh-<installId>-<machineKey>.pids`) tracks server PIDs of this tablet install.
 *
 * Each stop by PID sends SIGKILL only after `ps -ww -p <pid> -o args=` shows `mosh-server` and
 * `terminal attach <terminal_id>`, and waits up to 6 s until the server and its attach child exit.
 */
internal class MoshBootstrap(
    private val executeScript: suspend (HostMachine, ResolvedSshRoute, String) -> RealHerdrSshClient.OneShotExecResult,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val connectTimeout: Duration = MoshConnection.CONNECT_TIMEOUT,
    private val wakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
    private val gateAckTimeout: Duration = GATE_ACK_TIMEOUT,
    private val gateFrameWaitTimeout: Duration = GATE_FRAME_WAIT_TIMEOUT,
    private val attachCheckWindow: Duration = ATTACH_CHECK_WINDOW,
    private val staleAttachRetryBudget: Duration = STALE_ATTACH_RETRY_BUDGET,
    private val staleAttachRetryDelay: Duration = STALE_ATTACH_RETRY_DELAY,
    private val readInProgressRetryDelay: Duration = READ_IN_PROGRESS_RETRY_DELAY,
    private val lockStrategy: MoshPidLockStrategy = MoshPidLockStrategy.Auto,
) {

    constructor(
        client: RealHerdrSshClient,
        timeSource: TimeSource = TimeSource.Monotonic,
        connectTimeout: Duration = MoshConnection.CONNECT_TIMEOUT,
        wakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
        attachCheckWindow: Duration = ATTACH_CHECK_WINDOW,
        lockStrategy: MoshPidLockStrategy = MoshPidLockStrategy.Auto,
    ) : this(
        executeScript = { machine, route, script -> client.execOneShot(machine, route, script) },
        timeSource = timeSource,
        connectTimeout = connectTimeout,
        wakeTimeout = wakeTimeout,
        attachCheckWindow = attachCheckWindow,
        lockStrategy = lockStrategy,
    )

    /**
     * Checks the bastion rule, Unix OS, `mosh-server` path, and `herdr --version` (>= 0.9.0) in one batch.
     */
    suspend fun checkHostSupport(
        machine: HostMachine,
        route: ResolvedSshRoute,
    ): MoshPreflightResult {
        if (route.viaBastion) {
            return MoshPreflightResult.Unsupported(BASTION_UNSUPPORTED_REASON)
        }
        val script = buildPreflightScript(machine)
        val result = executeScript(machine, route, script)
        return parsePreflightOutput(machine, result.stdout)
    }

    /**
     * Starts `mosh-server` for each pane in [panes] in one locked script, with automatic fallback from
     * `LANG=C.UTF-8` to `LANG=en_US.UTF-8` when `mosh-server` reports a locale error.
     */
    suspend fun startServers(
        machine: HostMachine,
        route: ResolvedSshRoute,
        panes: List<MoshPaneTarget>,
        installId: String,
        stopAllExisting: Boolean,
    ): MoshBatchStartResult {
        if (panes.isEmpty()) {
            return MoshBatchStartResult(
                panes = emptyMap(),
                stoppedStaleTerminalIds = emptySet(),
                locale = DEFAULT_LOCALE,
                rawOutput = "",
            )
        }
        val firstScript = buildStartScript(
            machine = machine,
            panes = panes,
            installId = installId,
            stopAllExisting = stopAllExisting,
            locale = DEFAULT_LOCALE,
            lockStrategy = lockStrategy,
        )
        val firstExec = executeScript(machine, route, firstScript)
        val firstParsed = parseBatchStartOutput(panes, firstExec.stdout, DEFAULT_LOCALE)
        val localeFailedPanes = panes.filter { pane ->
            val outcome = firstParsed.panes[pane.paneId]
            outcome is MoshPaneStartResult.Failed && outcome.isLocaleError
        }
        if (localeFailedPanes.isEmpty()) return firstParsed

        val retryScript = buildStartScript(
            machine = machine,
            panes = localeFailedPanes,
            installId = installId,
            stopAllExisting = false,
            locale = FALLBACK_LOCALE,
            lockStrategy = lockStrategy,
        )
        val retryExec = executeScript(machine, route, retryScript)
        val retryParsed = parseBatchStartOutput(localeFailedPanes, retryExec.stdout, FALLBACK_LOCALE)
        val mergedPanes = LinkedHashMap<String, MoshPaneStartResult>(firstParsed.panes)
        mergedPanes.putAll(retryParsed.panes)
        return MoshBatchStartResult(
            panes = mergedPanes,
            stoppedStaleTerminalIds = firstParsed.stoppedStaleTerminalIds + retryParsed.stoppedStaleTerminalIds,
            locale = FALLBACK_LOCALE,
            rawOutput = firstParsed.rawOutput + "\n" + retryParsed.rawOutput,
        )
    }

    /**
     * Stops the specified [processes] (or all PIDs in the PID file when [stopAll] is true) by PID with SIGKILL,
     * after the `ps` check, and waits up to 6 s for each server and its attach child to exit.
     */
    suspend fun stopServers(
        machine: HostMachine,
        route: ResolvedSshRoute,
        processes: List<MoshServerProcess>,
        installId: String,
        stopAll: Boolean = false,
    ): Set<String> = stopServersChecked(machine, route, processes, installId, stopAll).stoppedTerminalIds

    /**
     * Stops the specified [processes] and returns both the stopped terminal IDs and whether the SSH script succeeded.
     *
     * When the stop fails (non-zero exit status or lock error), [MoshStopServersResult.succeeded] is false so the
     * caller can repeat the stop at the next `Live` control lane state (decision 6, D4).
     */
    suspend fun stopServersChecked(
        machine: HostMachine,
        route: ResolvedSshRoute,
        processes: List<MoshServerProcess>,
        installId: String,
        stopAll: Boolean = false,
    ): MoshStopServersResult {
        if (!stopAll && processes.isEmpty()) {
            return MoshStopServersResult(succeeded = true, stoppedTerminalIds = emptySet())
        }
        val script = buildStopScript(
            machine = machine,
            processes = processes,
            installId = installId,
            stopAll = stopAll,
            lockStrategy = lockStrategy,
        )
        val exec = executeScript(machine, route, script)
        val hasLockError = exec.stdout.lineSequence().any { line -> line.trimEnd('\r').startsWith("$LOCK_ERROR_TAG\t") }
        return MoshStopServersResult(
            succeeded = exec.exitStatus == 0 && !hasLockError,
            stoppedTerminalIds = parseStoppedTerminalIds(exec.stdout),
        )
    }

    /**
     * Checks with `ps -ww -p <pid> -o args=` which [processes] still run `mosh-server` for their terminal ID
     * (decision 6, D4).
     *
     * Returns the set of alive PIDs, or null when the SSH check did not complete cleanly.
     */
    suspend fun checkLivePids(
        machine: HostMachine,
        route: ResolvedSshRoute,
        processes: List<MoshServerProcess>,
    ): Set<Long>? {
        if (processes.isEmpty()) return emptySet()
        val script = buildCheckLivePidsScript(processes)
        val exec = executeScript(machine, route, script)
        if (exec.exitStatus != 0) return null
        return parseLivePidsOutput(exec.stdout)
    }

    /**
     * Runs the full bootstrap flow for [panes]: enforces [MAX_SESSIONS_PER_MACHINE], starts `mosh-server` processes,
     * opens UDP connections to [peerIp], verifies the first authentic reply within 3 s, sends the gate key `\n`, and
     * runs the attach check with retries (decision 1 steps 1 to 7).
     *
     * When no pane gets an authentic UDP reply in 3 s, stops all started servers by PID and reports [MoshBootstrapBatchResult.udpBlockedReason].
     */
    suspend fun bootstrapPanes(
        machine: HostMachine,
        route: ResolvedSshRoute,
        peerIp: String,
        panes: List<MoshPaneTarget>,
        installId: String,
        stopAllExisting: Boolean,
        scope: CoroutineScope,
        socketBinder: (DatagramSocket) -> Unit = {},
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort = { host, port, binder ->
            JvmDatagramPort(host = host, port = port, socketBinder = binder)
        },
    ): MoshBootstrapBatchResult {
        val results = LinkedHashMap<String, MoshPaneAttachResult>()
        val panesToStart = panes.take(MAX_SESSIONS_PER_MACHINE)
        for (overLimit in panes.drop(MAX_SESSIONS_PER_MACHINE)) {
            results[overLimit.paneId] = MoshPaneAttachResult.OverLimit(
                paneId = overLimit.paneId,
                terminalId = overLimit.terminalId,
            )
        }
        if (panesToStart.isEmpty()) {
            return MoshBootstrapBatchResult(paneResults = results, udpBlockedReason = null)
        }

        val targetByPaneId = panesToStart.associateBy { pane -> pane.paneId }
        val startResult = startServers(
            machine = machine,
            route = route,
            panes = panesToStart,
            installId = installId,
            stopAllExisting = stopAllExisting,
        )

        val launched = mutableListOf<MoshPaneStartResult.Launched>()
        for (pane in panesToStart) {
            when (val outcome = startResult.panes[pane.paneId]) {
                is MoshPaneStartResult.Launched -> launched += outcome
                is MoshPaneStartResult.Failed -> results[pane.paneId] = MoshPaneAttachResult.Failed(
                    paneId = pane.paneId,
                    terminalId = pane.terminalId,
                    reason = outcome.reason,
                )
                null -> results[pane.paneId] = MoshPaneAttachResult.Failed(
                    paneId = pane.paneId,
                    terminalId = pane.terminalId,
                    reason = "mosh-server produced no output for pane ${pane.paneId}.",
                )
            }
        }
        if (launched.isEmpty()) {
            return MoshBootstrapBatchResult(paneResults = results, udpBlockedReason = null)
        }

        val handshakes = openAndAwaitHandshakes(
            launched = launched,
            targetByPaneId = targetByPaneId,
            peerIp = peerIp,
            scope = scope,
            socketBinder = socketBinder,
            portFactory = portFactory,
        )

        val connectedHandshakes = handshakes.filter { handshake -> handshake.connectResult is MoshConnectResult.Connected }
        if (connectedHandshakes.isEmpty()) {
            val blockedReason = handshakes
                .mapNotNull { handshake -> (handshake.connectResult as? MoshConnectResult.TimedOut)?.reason }
                .firstOrNull()
                ?: formatUdpTimeoutReason(peerIp, launched.first().udpPort, connectTimeout)
            stopServersQuietly(
                machine = machine,
                route = route,
                processes = launched.map { item -> MoshServerProcess(item.terminalId, item.pid) },
                installId = installId,
            )
            for (item in launched) {
                results[item.paneId] = MoshPaneAttachResult.UdpBlocked(
                    paneId = item.paneId,
                    terminalId = item.terminalId,
                    reason = blockedReason,
                )
            }
            return MoshBootstrapBatchResult(paneResults = results, udpBlockedReason = blockedReason)
        }

        val failedHandshakes = handshakes.filter { handshake -> handshake.connectResult !is MoshConnectResult.Connected }
        if (failedHandshakes.isNotEmpty()) {
            stopServersQuietly(
                machine = machine,
                route = route,
                processes = failedHandshakes.map { item -> MoshServerProcess(item.launched.terminalId, item.launched.pid) },
                installId = installId,
            )
            for (failed in failedHandshakes) {
                val reason = when (val r = failed.connectResult) {
                    is MoshConnectResult.TimedOut -> r.reason
                    MoshConnectResult.Closed -> "The UDP connection closed before a reply came."
                    is MoshConnectResult.Connected -> ""
                }
                results[failed.launched.paneId] = MoshPaneAttachResult.Failed(
                    paneId = failed.launched.paneId,
                    terminalId = failed.launched.terminalId,
                    reason = reason,
                )
            }
        }

        val attachResults = try {
            coroutineScope {
                connectedHandshakes.map { handshake ->
                    async {
                        val pane = checkNotNull(targetByPaneId[handshake.launched.paneId])
                        val firstRttMs = (handshake.connectResult as MoshConnectResult.Connected).firstRttMs
                        val stoppedStale = pane.terminalId in startResult.stoppedStaleTerminalIds
                        completeAttachWithRetries(
                            machine = machine,
                            route = route,
                            peerIp = peerIp,
                            pane = pane,
                            installId = installId,
                            initialLaunch = handshake.launched,
                            initialConnection = handshake.connection,
                            initialRttMs = firstRttMs,
                            stoppedStalePidForTerminal = stoppedStale,
                            scope = scope,
                            socketBinder = socketBinder,
                            portFactory = portFactory,
                        )
                    }
                }.awaitAll()
            }
        } catch (cancelled: CancellationException) {
            for (handshake in connectedHandshakes) {
                handshake.connection.close()
            }
            throw cancelled
        }

        for (attachResult in attachResults) {
            results[attachResult.paneId()] = attachResult
        }
        return MoshBootstrapBatchResult(paneResults = results, udpBlockedReason = null)
    }

    private data class HandshakeAttempt(
        val launched: MoshPaneStartResult.Launched,
        val connection: MoshConnection<MoshScreen>,
        val connectResult: MoshConnectResult,
    )

    private suspend fun openAndAwaitHandshakes(
        launched: List<MoshPaneStartResult.Launched>,
        targetByPaneId: Map<String, MoshPaneTarget>,
        peerIp: String,
        scope: CoroutineScope,
        socketBinder: (DatagramSocket) -> Unit,
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort,
    ): List<HandshakeAttempt> {
        val opened = mutableListOf<Pair<MoshPaneStartResult.Launched, MoshConnection<MoshScreen>>>()
        try {
            for (item in launched) {
                val target = checkNotNull(targetByPaneId[item.paneId])
                val port = portFactory(peerIp, item.udpPort, socketBinder)
                val connection = MoshConnection.open(
                    port = port,
                    key = item.key,
                    initialColumns = target.columns,
                    initialRows = target.rows,
                    scope = scope,
                    terminal = MoshTerminal(),
                    timeSource = timeSource,
                    wakeTimeout = wakeTimeout,
                )
                opened += item to connection
            }
            return coroutineScope {
                opened.map { (item, connection) ->
                    async {
                        val connectResult = connection.awaitConnected(connectTimeout)
                        HandshakeAttempt(item, connection, connectResult)
                    }
                }.awaitAll()
            }
        } catch (cancelled: CancellationException) {
            for ((_, connection) in opened) {
                connection.close()
            }
            throw cancelled
        }
    }

    private suspend fun completeAttachWithRetries(
        machine: HostMachine,
        route: ResolvedSshRoute,
        peerIp: String,
        pane: MoshPaneTarget,
        installId: String,
        initialLaunch: MoshPaneStartResult.Launched,
        initialConnection: MoshConnection<MoshScreen>,
        initialRttMs: Long?,
        stoppedStalePidForTerminal: Boolean,
        scope: CoroutineScope,
        socketBinder: (DatagramSocket) -> Unit,
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort,
    ): MoshPaneAttachResult {
        var currentLaunch = initialLaunch
        var currentConnection = initialConnection
        var currentRttMs = initialRttMs
        var staleRetriesUsed = 0
        var readInProgressRetriesUsed = 0
        var staleDeadline = timeSource.markNow() + staleAttachRetryBudget
        var staleDeadlineStarted = false

        try {
            while (true) {
                val outcome = verifyGateAndAttach(currentConnection)
                when (outcome) {
                    AttachCheckOutcome.Attached -> {
                        return MoshPaneAttachResult.Attached(
                            paneId = pane.paneId,
                            terminalId = pane.terminalId,
                            pid = currentLaunch.pid,
                            udpPort = currentLaunch.udpPort,
                            firstRttMs = currentRttMs,
                            connection = currentConnection,
                        )
                    }

                    AttachCheckOutcome.InUseElsewhere -> {
                        currentConnection.close()
                        stopServersQuietly(
                            machine = machine,
                            route = route,
                            processes = listOf(MoshServerProcess(pane.terminalId, currentLaunch.pid)),
                            installId = installId,
                        )
                        if (!staleDeadlineStarted) {
                            staleDeadline = timeSource.markNow() + staleAttachRetryBudget
                            staleDeadlineStarted = true
                        }
                        val canRetryStale = stoppedStalePidForTerminal &&
                            staleRetriesUsed < MAX_STALE_ATTACH_RETRIES &&
                            staleDeadline.hasNotPassedNow()
                        if (!canRetryStale) {
                            return MoshPaneAttachResult.InUseElsewhere(
                                paneId = pane.paneId,
                                terminalId = pane.terminalId,
                                reason = PANE_IN_USE_REASON,
                            )
                        }
                        staleRetriesUsed++
                        val remaining = (-staleDeadline.elapsedNow()).coerceAtLeast(Duration.ZERO)
                        val waitTime = minOf(staleAttachRetryDelay, remaining)
                        if (waitTime > Duration.ZERO) delay(waitTime)
                        if (staleDeadline.hasPassedNow()) {
                            return MoshPaneAttachResult.InUseElsewhere(
                                paneId = pane.paneId,
                                terminalId = pane.terminalId,
                                reason = PANE_IN_USE_REASON,
                            )
                        }
                        val restarted = restartSinglePane(
                            machine = machine,
                            route = route,
                            peerIp = peerIp,
                            pane = pane,
                            installId = installId,
                            scope = scope,
                            socketBinder = socketBinder,
                            portFactory = portFactory,
                        ) ?: return MoshPaneAttachResult.Failed(
                            paneId = pane.paneId,
                            terminalId = pane.terminalId,
                            reason = MOSH_FAILED_REASON,
                        )
                        currentLaunch = restarted.launch
                        currentConnection = restarted.connection
                        currentRttMs = restarted.firstRttMs
                    }

                    AttachCheckOutcome.ReadInProgress -> {
                        currentConnection.close()
                        stopServersQuietly(
                            machine = machine,
                            route = route,
                            processes = listOf(MoshServerProcess(pane.terminalId, currentLaunch.pid)),
                            installId = installId,
                        )
                        if (readInProgressRetriesUsed >= MAX_READ_IN_PROGRESS_RETRIES) {
                            return MoshPaneAttachResult.Failed(
                                paneId = pane.paneId,
                                terminalId = pane.terminalId,
                                reason = "$MOSH_FAILED_REASON: pane has a read in progress",
                            )
                        }
                        readInProgressRetriesUsed++
                        if (readInProgressRetryDelay > Duration.ZERO) delay(readInProgressRetryDelay)
                        val restarted = restartSinglePane(
                            machine = machine,
                            route = route,
                            peerIp = peerIp,
                            pane = pane,
                            installId = installId,
                            scope = scope,
                            socketBinder = socketBinder,
                            portFactory = portFactory,
                        ) ?: return MoshPaneAttachResult.Failed(
                            paneId = pane.paneId,
                            terminalId = pane.terminalId,
                            reason = MOSH_FAILED_REASON,
                        )
                        currentLaunch = restarted.launch
                        currentConnection = restarted.connection
                        currentRttMs = restarted.firstRttMs
                    }

                    is AttachCheckOutcome.Failed -> {
                        currentConnection.close()
                        stopServersQuietly(
                            machine = machine,
                            route = route,
                            processes = listOf(MoshServerProcess(pane.terminalId, currentLaunch.pid)),
                            installId = installId,
                        )
                        return MoshPaneAttachResult.Failed(
                            paneId = pane.paneId,
                            terminalId = pane.terminalId,
                            reason = outcome.reason,
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            currentConnection.close()
            throw cancelled
        }
    }

    private data class RestartedPane(
        val launch: MoshPaneStartResult.Launched,
        val connection: MoshConnection<MoshScreen>,
        val firstRttMs: Long?,
    )

    private suspend fun restartSinglePane(
        machine: HostMachine,
        route: ResolvedSshRoute,
        peerIp: String,
        pane: MoshPaneTarget,
        installId: String,
        scope: CoroutineScope,
        socketBinder: (DatagramSocket) -> Unit,
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort,
    ): RestartedPane? {
        val batch = startServers(
            machine = machine,
            route = route,
            panes = listOf(pane),
            installId = installId,
            stopAllExisting = false,
        )
        val launched = batch.panes[pane.paneId] as? MoshPaneStartResult.Launched ?: return null
        val port = portFactory(peerIp, launched.udpPort, socketBinder)
        val connection = MoshConnection.open(
            port = port,
            key = launched.key,
            initialColumns = pane.columns,
            initialRows = pane.rows,
            scope = scope,
            terminal = MoshTerminal(),
            timeSource = timeSource,
            wakeTimeout = wakeTimeout,
        )
        return when (val result = connection.awaitConnected(connectTimeout)) {
            is MoshConnectResult.Connected -> RestartedPane(launched, connection, result.firstRttMs)
            MoshConnectResult.Closed, is MoshConnectResult.TimedOut -> {
                connection.close()
                stopServersQuietly(
                    machine = machine,
                    route = route,
                    processes = listOf(MoshServerProcess(pane.terminalId, launched.pid)),
                    installId = installId,
                )
                null
            }
        }
    }

    /**
     * Runs steps 2 to 7 of the attach check on a connected [connection]: sends `\n`, waits for the first host frame
     * that carries or follows the server acknowledgment of the gate key, waits [attachCheckWindow] (500 ms) or until
     * an end state, and classifies the soft-wrapped screen text.
     */
    internal suspend fun verifyGateAndAttach(connection: MoshConnection<MoshScreen>): AttachCheckOutcome {
        val hostStateBeforeGate = connection.hostStateNumber.value
        val gateEventIndex = connection.sendKeys(GATE_KEY_BYTES)
            ?: return classifyAttachScreen(connection.hostState.value, ended = true)

        val acked = withTimeoutOrNull(gateAckTimeout) {
            combine(connection.acknowledgedEventCount, connection.isEnded) { ackCount, ended ->
                ackCount >= gateEventIndex || ended
            }.first { ready -> ready }
        }
        if (acked == null) {
            return AttachCheckOutcome.Failed("No UDP acknowledgment for the attach gate.")
        }

        // Wait for the first host frame that carries or follows the server acknowledgment of the gate key.
        if (connection.hostStateNumber.value <= hostStateBeforeGate && !connection.isEnded.value) {
            withTimeoutOrNull(gateFrameWaitTimeout) {
                combine(connection.hostStateNumber, connection.isEnded) { stateNumber, ended ->
                    stateNumber > hostStateBeforeGate || ended
                }.first { ready -> ready }
            }
        }

        if (!connection.isEnded.value && attachCheckWindow > Duration.ZERO) {
            withTimeoutOrNull(attachCheckWindow) {
                connection.isEnded.first { ended -> ended }
            }
        }

        return classifyAttachScreen(
            screen = connection.hostState.value,
            ended = connection.isEnded.value || connection.isClosed,
        )
    }

    private suspend fun stopServersQuietly(
        machine: HostMachine,
        route: ResolvedSshRoute,
        processes: List<MoshServerProcess>,
        installId: String,
    ) {
        if (processes.isEmpty()) return
        try {
            stopServers(machine, route, processes, installId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Could not stop Mosh server PIDs for ${machine.id}." }
        }
    }

    private fun MoshPaneAttachResult.paneId(): String = when (this) {
        is MoshPaneAttachResult.Attached -> paneId
        is MoshPaneAttachResult.InUseElsewhere -> paneId
        is MoshPaneAttachResult.UdpBlocked -> paneId
        is MoshPaneAttachResult.OverLimit -> paneId
        is MoshPaneAttachResult.Failed -> paneId
    }

    internal sealed interface AttachCheckOutcome {
        data object Attached : AttachCheckOutcome
        data object InUseElsewhere : AttachCheckOutcome
        data object ReadInProgress : AttachCheckOutcome
        data class Failed(val reason: String) : AttachCheckOutcome
    }

    companion object {
        /** The maximum number of active Mosh sessions for one machine (decision 6). */
        const val MAX_SESSIONS_PER_MACHINE: Int = 8

        /** The minimum Herdr version required for `herdr terminal attach` (decision 1). */
        val MIN_HERDR_VERSION: HerdrVersion = HerdrVersion(0, 9, 0)

        /** The default server binary name when [HostMachine.moshServerPath] is null or blank. */
        const val DEFAULT_MOSH_SERVER_BINARY: String = "mosh-server"

        /** The first locale passed to `mosh-server -l`. */
        const val DEFAULT_LOCALE: String = "C.UTF-8"

        /** The fallback locale used when the host reports a locale error for [DEFAULT_LOCALE]. */
        const val FALLBACK_LOCALE: String = "en_US.UTF-8"

        /** The `MOSH_SERVER_NETWORK_TMOUT` value in seconds (15 minutes, decision 1). */
        const val SERVER_NETWORK_TIMEOUT_SECONDS: Int = 900

        /** The reason text when a machine uses a ProxyJump bastion (decision 1). */
        const val BASTION_UNSUPPORTED_REASON: String = "Mosh cannot pass a ProxyJump bastion"

        /** The reason text when another attach client owns the pane (decision 1 step 4). */
        const val PANE_IN_USE_REASON: String = "pane in use on another device"

        /** The reason prefix when attach fails (decision 1 step 6). */
        const val MOSH_FAILED_REASON: String = "Mosh failed"

        /** The default attach check window after the first host frame that carries or follows the gate acknowledgment. */
        val ATTACH_CHECK_WINDOW: Duration = 500.milliseconds

        /** The default wait for the server acknowledgment of the gate key. */
        val GATE_ACK_TIMEOUT: Duration = 3.seconds

        /** The maximum extra wait for a host frame after an ack-only gate acknowledgment. */
        val GATE_FRAME_WAIT_TIMEOUT: Duration = 1.seconds

        /** The maximum number of retries for "already has an attached client" after a stop of this install. */
        const val MAX_STALE_ATTACH_RETRIES: Int = 3

        /** The total budget for retries of "already has an attached client" after a stop of this install. */
        val STALE_ATTACH_RETRY_BUDGET: Duration = 5.seconds

        /** The pause between stale-attach retries within [STALE_ATTACH_RETRY_BUDGET]. */
        val STALE_ATTACH_RETRY_DELAY: Duration = 1_200.milliseconds

        /** The maximum number of retries for "has a read in progress" (decision 1 step 5). */
        const val MAX_READ_IN_PROGRESS_RETRIES: Int = 3

        /** The pause between retries for "has a read in progress" (decision 1 step 5). */
        val READ_IN_PROGRESS_RETRY_DELAY: Duration = 200.milliseconds

        private const val PREFLIGHT_OS_TAG = "BISON_OS"
        private const val PREFLIGHT_MOSH_TAG = "BISON_MOSH"
        private const val PREFLIGHT_HERDR_TAG = "BISON_HERDR"
        private const val STOPPED_TAG = "BISON_STOPPED"
        private const val ALIVE_TAG = "BISON_ALIVE"
        private const val CHECK_DONE_TAG = "BISON_CHECK_DONE"
        private const val LOCK_ERROR_TAG = "BISON_LOCK_ERROR"
        private const val CACHE_DIR_RELATIVE = ".cache/bison-herdr"
        private const val LOCK_STALE_AGE_SECONDS = 60
        private const val STOP_WAIT_TICKS = 60
        private const val LOCK_WAIT_TICKS = 300
        private const val EMPTY_LOCK_POLL_THRESHOLD = 20
        private const val SAFE_ID_HASH_HEX_LENGTH = 32
        private const val MOSH_COLOR_COUNT = 256

        private val GATE_KEY_BYTES = byteArrayOf('\n'.code.toByte())
        private val SAFE_INSTALL_ID_REGEX = Regex("""^[A-Za-z0-9_-]{1,64}$""")
        private val SAFE_TERMINAL_ARG_REGEX = Regex("""^[A-Za-z0-9._:@/-]+$""")
        private val WINDOWS_OS_PREFIXES = listOf("mingw", "msys", "cygwin", "windows")

        private const val TEXT_ALREADY_ATTACHED = "already has an attached client"
        private const val TEXT_READ_IN_PROGRESS = "has a read in progress"
        private const val TEXT_ATTACH_FAILED = "terminal attach failed"
        private const val TEXT_CONNECT_FAILED = "failed to connect to server"

        private val log = Arbor.tag("MoshBootstrap")

        /** Returns the `mosh-server` binary path of [machine], or [DEFAULT_MOSH_SERVER_BINARY]. */
        fun resolveMoshServerPath(machine: HostMachine): String =
            machine.moshServerPath?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MOSH_SERVER_BINARY

        /** Returns the validated `start:end` UDP port range string of [machine]. */
        fun resolvePortRange(machine: HostMachine): String {
            val range = machine.parsedMoshPortRange()
            return "${range.first}:${range.last}"
        }

        /** Returns the safe install identifier component used in the host PID filename. */
        fun sanitizeInstallId(installId: String): String {
            val trimmed = installId.trim()
            return if (SAFE_INSTALL_ID_REGEX.matches(trimmed)) trimmed else sha256Hex(trimmed).take(SAFE_ID_HASH_HEX_LENGTH)
        }

        /** Returns the hex hash of [machineId] used in the host PID filename. */
        fun machineKeyOf(machineId: String): String = sha256Hex(machineId).take(SAFE_ID_HASH_HEX_LENGTH)

        /**
         * Returns the host PID file path expression (`$HOME/.cache/bison-herdr/mosh-<installId>-<machineKey>.pids`).
         */
        fun pidFileExpression(installId: String, machineId: String): String =
            "\$HOME/$CACHE_DIR_RELATIVE/mosh-${sanitizeInstallId(installId)}-${machineKeyOf(machineId)}.pids"

        /**
         * Formats [terminalId] as a shell argument inside the `sh -c` attach command. Plain Herdr terminal IDs stay
         * unquoted so `ps -ww -p <pid> -o args=` shows `terminal attach <terminal_id>` directly.
         */
        internal fun formatTerminalIdArg(terminalId: String): String =
            if (SAFE_TERMINAL_ARG_REGEX.matches(terminalId)) terminalId else HerdrCommand.shellQuote(terminalId)

        /** Builds the one-shot pre-flight script that checks OS, `mosh-server`, and `herdr --version`. */
        fun buildPreflightScript(machine: HostMachine): String {
            val moshBin = HerdrCommand.shellQuote(resolveMoshServerPath(machine))
            val herdr = HerdrCommand.of(machine)
            return buildString {
                append(RealHerdrSshClient.REMOTE_PATH_EXPORT).append('\n')
                append("printf '").append(PREFLIGHT_OS_TAG).append("\\t%s\\n' \"$(uname -s 2>/dev/null || echo unknown)\"\n")
                append("printf '").append(PREFLIGHT_MOSH_TAG).append("\\t%s\\n' \"$(command -v ").append(moshBin).append(" 2>/dev/null || true)\"\n")
                append("printf '").append(PREFLIGHT_HERDR_TAG).append("\\t%s\\n' \"$(").append(herdr).append(" --version 2>&1 | head -n 1 || true)\"\n")
            }
        }

        /** Parses the output of [buildPreflightScript] into a [MoshPreflightResult]. */
        fun parsePreflightOutput(machine: HostMachine, output: String): MoshPreflightResult {
            var osName = ""
            var moshPath = ""
            var herdrLine = ""
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trimEnd('\r')
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val tag = line.substring(0, tab)
                val value = line.substring(tab + 1).trim()
                when (tag) {
                    PREFLIGHT_OS_TAG -> osName = value
                    PREFLIGHT_MOSH_TAG -> moshPath = value
                    PREFLIGHT_HERDR_TAG -> herdrLine = value
                }
            }
            val normalizedOs = osName.lowercase()
            if (WINDOWS_OS_PREFIXES.any { prefix -> normalizedOs.startsWith(prefix) }) {
                return MoshPreflightResult.Unsupported("Mosh terminal attach requires a Unix host")
            }
            if (moshPath.isEmpty()) {
                val configured = machine.moshServerPath?.trim()?.takeIf { it.isNotEmpty() }
                val reason = if (configured != null) {
                    "mosh-server ($configured) was not found on the host"
                } else {
                    "mosh-server was not found on the host"
                }
                return MoshPreflightResult.Unsupported(reason)
            }
            val version = HerdrVersion.parse(herdrLine)
                ?: return MoshPreflightResult.Unsupported("Herdr was not found on the host (needs $MIN_HERDR_VERSION or later)")
            if (version < MIN_HERDR_VERSION) {
                return MoshPreflightResult.Unsupported("Herdr $version is too old for Mosh (needs $MIN_HERDR_VERSION)")
            }
            return MoshPreflightResult.Ready(herdrVersion = version, moshServerPath = moshPath)
        }

        /**
         * Builds the POSIX `sh` start script for [panes] (decision 1).
         *
         * The script exports the worker `PATH`, acquires the PID file lock (`flock` or atomic `mkdir` lock directory),
         * stops stale PIDs of this install (all PIDs on a full connect, or only the target terminals on an incremental
         * start), starts each `mosh-server` with the gate command, records new PIDs in the PID file, and prints each
         * server output line prefixed with `BISON_PANE\t<paneId>\t`.
         */
        fun buildStartScript(
            machine: HostMachine,
            panes: List<MoshPaneTarget>,
            installId: String,
            stopAllExisting: Boolean,
            locale: String = DEFAULT_LOCALE,
            lockStrategy: MoshPidLockStrategy = MoshPidLockStrategy.Auto,
        ): String {
            val moshBin = HerdrCommand.shellQuote(resolveMoshServerPath(machine))
            val portRange = HerdrCommand.shellQuote(resolvePortRange(machine))
            val localeArg = HerdrCommand.shellQuote("LANG=$locale")
            val herdr = HerdrCommand.of(machine)
            val safeInstallId = sanitizeInstallId(installId)
            val machineKey = machineKeyOf(machine.id)
            val targetTerminalIds = panes.map { pane -> pane.terminalId }.distinct()

            return buildString {
                append(RealHerdrSshClient.REMOTE_PATH_EXPORT).append('\n')
                appendLockAndStopPreamble(
                    safeInstallId = safeInstallId,
                    machineKey = machineKey,
                    lockStrategy = lockStrategy,
                )
                append("BIND_FLAG=\"\"\n")
                append("if [ -n \"\${SSH_CONNECTION:-}\" ]; then\n")
                append("  BIND_FLAG=\"-s\"\n")
                append("fi\n")
                append(": > \"\$TMP_PIDS\"\n")
                append("if [ -f \"\$PID_FILE\" ]; then\n")
                append("  while IFS=\"\$TAB\" read -r old_tid old_pid || [ -n \"\$old_tid\" ]; do\n")
                append("    [ -z \"\$old_tid\" ] && continue\n")
                if (stopAllExisting) {
                    append("    stop_verified_pid \"\$old_pid\" \"\$old_tid\" \"\$old_tid\" || true\n")
                } else {
                    append("    match_target=0\n")
                    for (tid in targetTerminalIds) {
                        append("    if [ \"\$old_tid\" = ").append(HerdrCommand.shellQuote(tid)).append(" ]; then match_target=1; fi\n")
                    }
                    append("    if [ \"\$match_target\" -eq 1 ]; then\n")
                    append("      stop_verified_pid \"\$old_pid\" \"\$old_tid\" \"\$old_tid\" || true\n")
                    append("    else\n")
                    append("      printf '%s\\t%s\\n' \"\$old_tid\" \"\$old_pid\" >> \"\$TMP_PIDS\"\n")
                    append("    fi\n")
                }
                append("  done < \"\$PID_FILE\"\n")
                append("fi\n")

                for (pane in panes) {
                    val quotedPaneId = HerdrCommand.shellQuote(pane.paneId)
                    val quotedTid = HerdrCommand.shellQuote(pane.terminalId)
                    val tidArg = formatTerminalIdArg(pane.terminalId)
                    val gateCommand = HerdrCommand.shellQuote("IFS= read -r _ && exec $herdr terminal attach $tidArg")
                    append("mosh_out=$(MOSH_SERVER_NETWORK_TMOUT=").append(SERVER_NETWORK_TIMEOUT_SECONDS)
                        .append(' ').append(moshBin)
                        .append(" new \$BIND_FLAG -c ").append(MOSH_COLOR_COUNT)
                        .append(" -l ").append(localeArg)
                        .append(" -p ").append(portRange)
                        .append(" -- sh -c ").append(gateCommand)
                        .append(" 9>&- 2>&1 || true)\n")
                    append("new_pid=$(printf '%s\\n' \"\$mosh_out\" | sed -n 's/^\\[mosh-server detached, pid = \\([0-9][0-9]*\\)\\].*/\\1/p' | head -n 1)\n")
                    append("if [ -n \"\$new_pid\" ]; then\n")
                    append("  printf '%s\\t%s\\n' ").append(quotedTid).append(" \"\$new_pid\" >> \"\$TMP_PIDS\"\n")
                    append("fi\n")
                    append("printf '%s\\n' \"\$mosh_out\" | while IFS= read -r out_line; do\n")
                    append("  printf '").append(MoshBootstrapConfig.PANE_TAG_PREFIX).append("\\t%s\\t%s\\n' ")
                        .append(quotedPaneId).append(" \"\$out_line\"\n")
                    append("done\n")
                }
                append("mv \"\$TMP_PIDS\" \"\$PID_FILE\"\n")
            }
        }

        /**
         * Builds the POSIX `sh` stop script that verifies each PID with `ps`, sends SIGKILL, waits up to 6 s for the
         * server and its attach child to exit, and updates the locked PID file.
         */
        fun buildStopScript(
            machine: HostMachine,
            processes: List<MoshServerProcess>,
            installId: String,
            stopAll: Boolean = false,
            lockStrategy: MoshPidLockStrategy = MoshPidLockStrategy.Auto,
        ): String {
            val safeInstallId = sanitizeInstallId(installId)
            val machineKey = machineKeyOf(machine.id)
            return buildString {
                append(RealHerdrSshClient.REMOTE_PATH_EXPORT).append('\n')
                appendLockAndStopPreamble(
                    safeInstallId = safeInstallId,
                    machineKey = machineKey,
                    lockStrategy = lockStrategy,
                )
                append(": > \"\$TMP_PIDS\"\n")
                if (stopAll) {
                    append("if [ -f \"\$PID_FILE\" ]; then\n")
                    append("  while IFS=\"\$TAB\" read -r old_tid old_pid || [ -n \"\$old_tid\" ]; do\n")
                    append("    [ -z \"\$old_tid\" ] && continue\n")
                    append("    stop_verified_pid \"\$old_pid\" \"\$old_tid\" \"\$old_tid\" || true\n")
                    append("  done < \"\$PID_FILE\"\n")
                    append("fi\n")
                }
                for (process in processes) {
                    val tidArg = formatTerminalIdArg(process.terminalId)
                    append("stop_verified_pid ").append(process.pid).append(' ')
                        .append(HerdrCommand.shellQuote(process.terminalId)).append(' ')
                        .append(HerdrCommand.shellQuote(tidArg)).append(" || true\n")
                }
                if (!stopAll) {
                    append("if [ -f \"\$PID_FILE\" ]; then\n")
                    append("  while IFS=\"\$TAB\" read -r old_tid old_pid || [ -n \"\$old_tid\" ]; do\n")
                    append("    [ -z \"\$old_tid\" ] && continue\n")
                    append("    drop_entry=0\n")
                    for (process in processes) {
                        append("    if [ \"\$old_tid\" = ").append(HerdrCommand.shellQuote(process.terminalId))
                            .append(" ] && [ \"\$old_pid\" = ").append(HerdrCommand.shellQuote(process.pid.toString()))
                            .append(" ]; then drop_entry=1; fi\n")
                    }
                    append("    if [ \"\$drop_entry\" -eq 0 ]; then\n")
                    append("      printf '%s\\t%s\\n' \"\$old_tid\" \"\$old_pid\" >> \"\$TMP_PIDS\"\n")
                    append("    fi\n")
                    append("  done < \"\$PID_FILE\"\n")
                    append("fi\n")
                }
                append("mv \"\$TMP_PIDS\" \"\$PID_FILE\"\n")
            }
        }

        /** Parses the output of [buildStartScript] into per-pane launch results and stopped stale terminal IDs. */
        fun parseBatchStartOutput(
            panes: List<MoshPaneTarget>,
            output: String,
            locale: String,
        ): MoshBatchStartResult {
            val stoppedStale = parseStoppedTerminalIds(output)
            val lockError = output.lineSequence()
                .map { line -> line.trimEnd('\r') }
                .firstOrNull { line -> line.startsWith("$LOCK_ERROR_TAG\t") }
                ?.substringAfter('\t')
                ?.trim()

            val groupedLines = MoshBootstrapConfig.splitTaggedPaneLines(output)
            val results = LinkedHashMap<String, MoshPaneStartResult>(panes.size)
            for (pane in panes) {
                if (lockError != null) {
                    results[pane.paneId] = MoshPaneStartResult.Failed(
                        paneId = pane.paneId,
                        terminalId = pane.terminalId,
                        reason = lockError,
                    )
                    continue
                }
                val lines = groupedLines[pane.paneId].orEmpty()
                val joined = lines.joinToString("\n")
                val parsed = MoshBootstrapConfig.parseMoshConnectLine(output, paneTag = pane.paneId)
                val key = parsed?.sessionKey?.let(MoshKey::parse)
                val pid = parsed?.pid
                if (parsed != null && key != null && pid != null) {
                    results[pane.paneId] = MoshPaneStartResult.Launched(
                        paneId = pane.paneId,
                        terminalId = pane.terminalId,
                        udpPort = parsed.udpPort,
                        key = key,
                        pid = pid,
                    )
                } else {
                    val localeError = isLocaleError(joined)
                    val reason = when {
                        localeError -> "mosh-server rejected locale $locale"
                        parsed != null && key == null -> "mosh-server printed an invalid session key"
                        parsed != null && pid == null -> "mosh-server did not print its PID"
                        else -> firstErrorLine(lines) ?: "mosh-server did not print a connect line"
                    }
                    results[pane.paneId] = MoshPaneStartResult.Failed(
                        paneId = pane.paneId,
                        terminalId = pane.terminalId,
                        reason = reason,
                        isLocaleError = localeError,
                    )
                }
            }
            return MoshBatchStartResult(
                panes = results,
                stoppedStaleTerminalIds = stoppedStale,
                locale = locale,
                rawOutput = output,
            )
        }

        /** Parses `BISON_STOPPED\t<terminalId>\t<pid>` lines from start or stop script output. */
        fun parseStoppedTerminalIds(output: String): Set<String> {
            val stopped = LinkedHashSet<String>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trimEnd('\r')
                if (!line.startsWith("$STOPPED_TAG\t")) continue
                val rest = line.substring(STOPPED_TAG.length + 1)
                val tab = rest.indexOf('\t')
                if (tab > 0) stopped += rest.substring(0, tab)
            }
            return stopped
        }

        /**
         * Builds the POSIX `sh` script that checks each process in [processes] with `ps -ww -p <pid> -o args=` and
         * prints `BISON_ALIVE\t<pid>` for each verified live `mosh-server` attached to its terminal ID.
         */
        fun buildCheckLivePidsScript(processes: List<MoshServerProcess>): String = buildString {
            append(
                """
                check_verified_pid() {
                  cp_pid="${'$'}1"
                  cp_tid="${'$'}2"
                  cp_tid_arg="${'$'}3"
                  case "${'$'}cp_pid" in
                    ''|*[!0-9]*) return 1 ;;
                  esac
                  cp_args=$(ps -ww -p "${'$'}cp_pid" -o args= 2>/dev/null | sed 's/[[:space:]]*${'$'}//' || true)
                  if [ -z "${'$'}cp_args" ]; then
                    return 1
                  fi
                  case "${'$'}cp_args" in
                    *mosh-server*) ;;
                    *) return 1 ;;
                  esac
                  cp_tail="${'$'}{cp_args##*terminal attach }"
                  if [ "${'$'}cp_tail" = "${'$'}cp_args" ]; then
                    return 1
                  fi
                  cp_quoted="'${'$'}cp_tid'"
                  cp_match=0
                  if [ "${'$'}cp_tail" = "${'$'}cp_tid" ] || [ "${'$'}cp_tail" = "${'$'}cp_tid_arg" ] || [ "${'$'}cp_tail" = "${'$'}cp_quoted" ]; then
                    cp_match=1
                  else
                    case "${'$'}cp_tail" in
                      "${'$'}cp_tid "*|"${'$'}cp_tid_arg "*|"${'$'}cp_quoted "*) cp_match=1 ;;
                    esac
                  fi
                  if [ "${'$'}cp_match" -eq 1 ]; then
                    printf '$ALIVE_TAG\t%s\n' "${'$'}cp_pid"
                    return 0
                  fi
                  return 1
                }
                """.trimIndent(),
            )
            append('\n')
            for (process in processes) {
                val tidArg = formatTerminalIdArg(process.terminalId)
                append("check_verified_pid ").append(process.pid).append(' ')
                    .append(HerdrCommand.shellQuote(process.terminalId)).append(' ')
                    .append(HerdrCommand.shellQuote(tidArg)).append(" || true\n")
            }
            append("printf '").append(CHECK_DONE_TAG).append("\\n'\n")
        }

        /**
         * Parses [buildCheckLivePidsScript] output. Returns the set of alive PIDs, or null when the output lacks
         * [CHECK_DONE_TAG].
         */
        fun parseLivePidsOutput(output: String): Set<Long>? {
            var completed = false
            val alive = LinkedHashSet<Long>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trimEnd('\r')
                if (line == CHECK_DONE_TAG) {
                    completed = true
                    continue
                }
                if (line.startsWith("$ALIVE_TAG\t")) {
                    val pid = line.substring(ALIVE_TAG.length + 1).trim().toLongOrNull()
                    if (pid != null) alive += pid
                }
            }
            return if (completed) alive else null
        }

        /** Returns true when [output] contains the UTF-8 locale error of `mosh-server`. */
        fun isLocaleError(output: String): Boolean {
            val lower = output.lowercase()
            return "mosh-server needs a utf-8 native locale" in lower || "locale requested by" in lower
        }

        /**
         * Classifies [screen] and [ended] in the initial attach check (decision 1 steps 4 to 7).
         *
         * Joins soft-wrapped rows with [MoshScreen.text] before each match. Matches "already has an attached client"
         * before "has a read in progress", because the first text also contains the word "retry".
         */
        internal fun classifyAttachScreen(screen: MoshScreen, ended: Boolean): AttachCheckOutcome {
            val text = screen.text()
            return classifyAttachText(text, ended)
        }

        /** Classifies soft-wrap-joined [screenText] and [ended] in the initial attach check. */
        internal fun classifyAttachText(screenText: String, ended: Boolean): AttachCheckOutcome {
            val lower = screenText.lowercase()
            return when {
                TEXT_ALREADY_ATTACHED in lower -> AttachCheckOutcome.InUseElsewhere
                TEXT_READ_IN_PROGRESS in lower -> AttachCheckOutcome.ReadInProgress
                TEXT_ATTACH_FAILED in lower -> AttachCheckOutcome.Failed("$MOSH_FAILED_REASON: terminal attach failed")
                TEXT_CONNECT_FAILED in lower -> AttachCheckOutcome.Failed("$MOSH_FAILED_REASON: failed to connect to server")
                ended -> AttachCheckOutcome.Failed("$MOSH_FAILED_REASON: the attach session ended")
                else -> AttachCheckOutcome.Attached
            }
        }

        /**
         * Classifies the last [screen] when a previously attached session ends (decision 1 step 7).
         *
         * Matches the attach error texts first. When none match, returns [EndedSessionCause.SessionEnded].
         */
        fun classifyEndedScreen(screen: MoshScreen): EndedSessionCause = classifyEndedText(screen.text())

        /** Classifies soft-wrap-joined [screenText] when a previously attached session ends. */
        internal fun classifyEndedText(screenText: String): EndedSessionCause {
            val lower = screenText.lowercase()
            return when {
                TEXT_ALREADY_ATTACHED in lower -> EndedSessionCause.InUseElsewhere
                TEXT_READ_IN_PROGRESS in lower -> EndedSessionCause.ReadInProgress
                TEXT_ATTACH_FAILED in lower || TEXT_CONNECT_FAILED in lower -> EndedSessionCause.Failed
                else -> EndedSessionCause.SessionEnded
            }
        }

        private fun StringBuilder.appendLockAndStopPreamble(
            safeInstallId: String,
            machineKey: String,
            lockStrategy: MoshPidLockStrategy,
        ) {
            append("CACHE_DIR=\"\$HOME/").append(CACHE_DIR_RELATIVE).append("\"\n")
            append("mkdir -p \"\$CACHE_DIR\"\n")
            append("PID_FILE=\"\$CACHE_DIR/mosh-").append(safeInstallId).append('-').append(machineKey).append(".pids\"\n")
            append("LOCK_FILE=\"\$PID_FILE.flock\"\n")
            append("LOCK_DIR=\"\$PID_FILE.lockdir\"\n")
            append("TMP_PIDS=\"\$PID_FILE.tmp.\$\$\"\n")
            append("PS_TMP=\"\$PID_FILE.ps.\$\$\"\n")
            append("LOCK_MODE=\"\"\n")
            append("TAB=$(printf '\\t')\n")
            append(
                """
                cleanup() {
                  rm -f "${'$'}TMP_PIDS" "${'$'}PS_TMP"
                  if [ "${'$'}LOCK_MODE" = "dir" ]; then
                    holder=$(cat "${'$'}LOCK_DIR/pid" 2>/dev/null || true)
                    if [ "${'$'}holder" = "${'$'}${'$'}" ] || [ -z "${'$'}holder" ]; then
                      rm -rf "${'$'}LOCK_DIR"
                    fi
                  fi
                }
                trap cleanup EXIT HUP INT TERM
                sleep_brief() {
                  sleep 0.1 2>/dev/null || sleep 1
                }
                acquire_lockdir() {
                  tries=0
                  empty_polls=0
                  while [ "${'$'}tries" -lt $LOCK_WAIT_TICKS ]; do
                    if mkdir "${'$'}LOCK_DIR" 2>/dev/null; then
                      printf '%s\n' "${'$'}${'$'}" > "${'$'}LOCK_DIR/pid"
                      date +%s > "${'$'}LOCK_DIR/ts" 2>/dev/null || printf '0\n' > "${'$'}LOCK_DIR/ts"
                      LOCK_MODE="dir"
                      return 0
                    fi
                    holder_pid=$(cat "${'$'}LOCK_DIR/pid" 2>/dev/null || true)
                    holder_ts=$(cat "${'$'}LOCK_DIR/ts" 2>/dev/null || true)
                    now_ts=$(date +%s 2>/dev/null || echo 0)
                    stale=0
                    if [ -n "${'$'}holder_pid" ]; then
                      empty_polls=0
                      case "${'$'}holder_pid" in
                        *[!0-9]*) stale=1 ;;
                        *)
                          if ! kill -0 "${'$'}holder_pid" 2>/dev/null; then
                            stale=1
                          fi
                          ;;
                      esac
                    else
                      empty_polls=$((empty_polls + 1))
                      if [ "${'$'}empty_polls" -ge $EMPTY_LOCK_POLL_THRESHOLD ]; then
                        stale=1
                      fi
                    fi
                    if [ "${'$'}stale" -eq 0 ] && [ -n "${'$'}holder_ts" ]; then
                      case "${'$'}holder_ts" in
                        *[!0-9]*) stale=1 ;;
                        *)
                          if [ "${'$'}holder_ts" -gt 0 ] && [ "${'$'}now_ts" -gt 0 ] && [ $((now_ts - holder_ts)) -gt $LOCK_STALE_AGE_SECONDS ]; then
                            stale=1
                          fi
                          ;;
                      esac
                    fi
                    if [ "${'$'}stale" -eq 1 ]; then
                      stale_dir="${'$'}LOCK_DIR.stale.${'$'}${'$'}.${'$'}tries"
                      if mv "${'$'}LOCK_DIR" "${'$'}stale_dir" 2>/dev/null; then
                        rm -rf "${'$'}stale_dir"
                      fi
                      empty_polls=0
                      continue
                    fi
                    tries=$((tries + 1))
                    sleep_brief
                  done
                  printf '$LOCK_ERROR_TAG\tCould not acquire the PID file lock\n'
                  exit 1
                }
                stop_verified_pid() {
                  sp_pid="${'$'}1"
                  sp_tid="${'$'}2"
                  sp_tid_arg="${'$'}3"
                  case "${'$'}sp_pid" in
                    ''|*[!0-9]*) return 1 ;;
                  esac
                  sp_args=$(ps -ww -p "${'$'}sp_pid" -o args= 2>/dev/null | sed 's/[[:space:]]*${'$'}//' || true)
                  if [ -z "${'$'}sp_args" ]; then
                    return 1
                  fi
                  case "${'$'}sp_args" in
                    *mosh-server*) ;;
                    *) return 1 ;;
                  esac
                  sp_tail="${'$'}{sp_args##*terminal attach }"
                  if [ "${'$'}sp_tail" = "${'$'}sp_args" ]; then
                    return 1
                  fi
                  sp_quoted="'${'$'}sp_tid'"
                  sp_match=0
                  if [ "${'$'}sp_tail" = "${'$'}sp_tid" ] || [ "${'$'}sp_tail" = "${'$'}sp_tid_arg" ] || [ "${'$'}sp_tail" = "${'$'}sp_quoted" ]; then
                    sp_match=1
                  else
                    case "${'$'}sp_tail" in
                      "${'$'}sp_tid "*|"${'$'}sp_tid_arg "*|"${'$'}sp_quoted "*) sp_match=1 ;;
                    esac
                  fi
                  if [ "${'$'}sp_match" -ne 1 ]; then
                    return 1
                  fi
                  ps -eo pid=,ppid= > "${'$'}PS_TMP" 2>/dev/null || : > "${'$'}PS_TMP"
                  sp_children=""
                  while read -r sp_cpid sp_cppid; do
                    if [ "${'$'}sp_cppid" = "${'$'}sp_pid" ]; then
                      sp_children="${'$'}sp_children ${'$'}sp_cpid"
                    fi
                  done < "${'$'}PS_TMP"
                  sp_grandchildren=""
                  for sp_child in ${'$'}sp_children; do
                    while read -r sp_gpid sp_gppid; do
                      if [ "${'$'}sp_gppid" = "${'$'}sp_child" ]; then
                        sp_grandchildren="${'$'}sp_grandchildren ${'$'}sp_gpid"
                      fi
                    done < "${'$'}PS_TMP"
                  done
                  sp_all_children="${'$'}sp_children ${'$'}sp_grandchildren"
                  kill -9 "${'$'}sp_pid" 2>/dev/null || true
                  for sp_cpid in ${'$'}sp_all_children; do
                    kill -9 "${'$'}sp_cpid" 2>/dev/null || true
                  done
                  sp_wait=0
                  while [ "${'$'}sp_wait" -lt $STOP_WAIT_TICKS ]; do
                    sp_alive=0
                    if kill -0 "${'$'}sp_pid" 2>/dev/null; then
                      sp_alive=1
                    fi
                    for sp_cpid in ${'$'}sp_all_children; do
                      if kill -0 "${'$'}sp_cpid" 2>/dev/null; then
                        sp_alive=1
                      fi
                    done
                    if [ "${'$'}sp_alive" -eq 0 ]; then
                      break
                    fi
                    sp_wait=$((sp_wait + 1))
                    sleep_brief
                  done
                  printf '$STOPPED_TAG\t%s\t%s\n' "${'$'}sp_tid" "${'$'}sp_pid"
                  return 0
                }
                """.trimIndent(),
            )
            append('\n')
            when (lockStrategy) {
                MoshPidLockStrategy.Auto -> append(
                    """
                    if command -v flock >/dev/null 2>&1; then
                      exec 9>"${'$'}LOCK_FILE"
                      flock -w 30 9 || { printf '$LOCK_ERROR_TAG\tCould not acquire the PID file lock\n'; exit 1; }
                      LOCK_MODE="flock"
                    else
                      acquire_lockdir
                    fi
                    """.trimIndent(),
                )
                MoshPidLockStrategy.LockDir -> append("acquire_lockdir")
            }
            append('\n')
        }

        private fun formatUdpTimeoutReason(peerIp: String, port: Int, timeout: Duration): String {
            val hostPart = if (':' in peerIp && !peerIp.startsWith("[")) "[$peerIp]" else peerIp
            val seconds = timeout.inWholeSeconds
            val label = if (seconds > 0 && seconds * 1000L == timeout.inWholeMilliseconds) {
                "$seconds s"
            } else {
                "${timeout.inWholeMilliseconds} ms"
            }
            return "No UDP reply from $hostPart:$port in $label. The network can block UDP."
        }

        private fun firstErrorLine(lines: List<String>): String? =
            lines.map { line -> line.trim() }.firstOrNull { line -> line.isNotEmpty() }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
        }
    }
}
