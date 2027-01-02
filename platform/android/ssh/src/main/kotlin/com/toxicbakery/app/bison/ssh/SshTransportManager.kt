package com.toxicbakery.app.bison.ssh

import android.net.Network
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.HerdrLimits
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.SurfaceDeltaAssembler
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Outcome of a notification action (Approve, Reject, or inline Reply) dispatched through [SshTransportManager]
 * (decision 5, decision 6, R9, R10).
 */
sealed interface NotificationInputResult {
    /** The key or reply was delivered (and confirmed by Mosh if parked, or accepted by Herdr over SSH). */
    data object Sent : NotificationInputResult

    /**
     * The action could not complete in the background (Mosh wake hit its 10 s limit or SSH control lane needs login).
     * The notification shows "Open the app to answer".
     */
    data object OpenAppToAnswer : NotificationInputResult

    /** The reply exceeded the Herdr limit or its held Enter was dropped. Shows "The prompt was not sent". */
    data object PromptNotSent : NotificationInputResult

    /** Another failure with an optional Herdr error [cause], or null when the machine gave no answer. */
    data class Failed(val cause: String? = null) : NotificationInputResult
}

/**
 * Android transport coordinator for Herdr hosts.
 *
 * Runs the connect steps of a machine:
 * 1. `AuthenticatingSsh`: logs in over SSH through [AndroidKeystoreKeyManager], `Password`, or a FIDO2 security
 *    key, optionally over [ProxyJumpTunnel]. A machine with an [SshAuthMethod] that [featureFlags] does not support
 *    fails before this phase (issue #23).
 * 2. `BootstrappingMoshOrBridge` and `VerifyingUdpOrHello`: the backend selects the backbone
 *    ([SshBackend.negotiateBackbone]). With [FeatureFlags.moshTransport] on, a direct Unix host with `mosh-server`
 *    and Herdr 0.9.0 or later starts one `mosh-server` for each visible pane (`herdr terminal attach` after a UDP
 *    gate) and returns [ActiveBackbone.MoshUdp] only after a decrypted reply and a passed attach check. When UDP is
 *    blocked, the host lacks `mosh-server`, or a ProxyJump bastion is active, the backend selects
 *    [ActiveBackbone.SshEndpoint] and records the reason.
 * 3. `SyncingHerdrSnapshot`: the backend reads the Herdr snapshot and starts its poll. On [ActiveBackbone.MoshUdp],
 *    the control poll runs each 1 s and skips `pane.read` for Mosh panes, while [moshUdpEngine] publishes frames in
 *    the frame lock of the machine. On [ActiveBackbone.SshEndpoint], the real backend polls `herdr api snapshot` and
 *    `pane.read` each 400 ms on persistent `sh` channels. This version does not run `herdr remote-client-bridge`.
 * 4. Background park ([setSurfaceLease]) and network changes ([onNetworkAvailable] and [onNetworkLost]). When the
 *    surface lease turns off, Mosh sessions park (and detach after 3 minutes), the SSH poll pauses, and the agent
 *    watch monitors agent status changes (issue #53). On a network change, Mosh sockets bind to the new `Network`,
 *    and the SSH control lane of a Mosh machine uses lazy reconnect states (`NetworkSettle`, `LossHold`, `Dormant`).
 *
 * The manager keeps the connection state. [backend] does the work that uses the connection to the machine.
 *
 * After a connect, the backend reconnects on its own when the session closes, and sends the events of its loop to
 * the manager ([SessionEvents]). On [ActiveBackbone.SshEndpoint], the manager shows [RoamingStatus.RoamingReconnect]
 * during the loop, restores the surface lease after a reconnect, reads the surface again while the lease is on, and
 * sends the queued prompts. On [ActiveBackbone.MoshUdp], Mosh sessions continue while the SSH control lane is
 * offline, and `NeedsUser` releases only the control lane.
 *
 * [timeSource] measures the interval between two network checks of a machine. A test gives a source with virtual
 * time. [promptScope] sends the queued prompts after a network check, so that a slow prompt does not stop the next
 * network event. A test gives a scope with virtual time.
 *
 * [foregroundState] tells if the app is in the foreground. The surface lease of a machine is on only while the app
 * is in the foreground. [setSurfaceLease] gives the order rule. A test gives [ForegroundState.ALWAYS] or a state that
 * it can change.
 */
class SshTransportManager(
    private val backend: SshBackend,
    private val moshUdpEngine: MoshUdpEngine,
    private val sshStateManager: SshStateManager,
    private val sshDebugLog: SshDebugLog,
    private val paneSurfaceBus: PaneSurfaceBus,
    /** Has no default, so that a missing binding cannot turn the foreground rule off. A test gives one. */
    private val foregroundState: ForegroundState,
    var proxyJumpTunnel: ProxyJumpTunnel = ProxyJumpTunnel(sshDebugLog = sshDebugLog),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val promptScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Decides which [SshAuthMethod] values the manager connects. See [SshAuthMethod.isSupported]. */
    private val featureFlags: FeatureFlags = FeatureFlags(),
) {
    private val surfaceDeltaAssembler = SurfaceDeltaAssembler()
    private val activeMachines = ConcurrentHashMap<String, HostMachine>()
    private val surfaceLeaseActive = ConcurrentHashMap<String, Boolean>()
    private val connectLocks = ConcurrentHashMap<String, Mutex>()
    private val moshReattachLocks = ConcurrentHashMap<String, Mutex>()
    private val presentationEpochCounter = AtomicLong(1L)

    /** The time and network key of the last network check of each machine. See [onNetworkAvailable]. */
    private data class NetworkCheckMark(val mark: TimeMark, val networkKey: String?)

    private val lastNetworkChecks = ConcurrentHashMap<String, NetworkCheckMark>()

    /** Lets one prompt flush at a time run for each machine, so that the prompts go out in order. */
    private val flushLocks = ConcurrentHashMap<String, Mutex>()

    /** Receives the events of the reconnect loop of [backend]. */
    private val reconnectEvents = object : SessionEvents {
        override fun onReconnecting(machineId: String, cause: Throwable?) {
            if (!sshStateManager.isMachineConnected(machineId)) return
            if (moshUdpEngine.hasMoshMachine(machineId)) {
                moshUdpEngine.onControlLaneOffline(
                    machineId = machineId,
                    laneState = MoshControlLaneState.Offline,
                    sshLaneState = SshLaneState.Reconnecting,
                )
                if (!moshUdpEngine.isSessionActive(machineId)) {
                    sshStateManager.setRoamingStatus(
                        machineId,
                        if (isLeaseOn(machineId)) RoamingStatus.RoamingReconnect else RoamingStatus.SurfaceParked,
                    )
                }
            } else {
                sshStateManager.setRoamingStatus(machineId, RoamingStatus.RoamingReconnect)
            }
            val reason = cause?.let { ": ${detailOf(it)}" }.orEmpty()
            sshDebugLog.record(
                machineId = machineId,
                tag = RECONNECT_LOG_TAG,
                message = "The session closed$reason. The app connects again.",
                isError = true,
            )
        }

        override fun onReconnectFailed(
            machineId: String,
            failures: Int,
            result: SshAuthResult.NetworkError,
            nextDelay: Duration,
        ) {
            sshDebugLog.record(
                machineId = machineId,
                tag = RECONNECT_LOG_TAG,
                message = "Attempt $failures failed: ${describe(result)}. The next attempt starts in " +
                    "${nextDelay.inWholeMilliseconds} ms.",
                isError = true,
            )
        }

        override suspend fun onReconnected(machineId: String) {
            sshDebugLog.record(machineId = machineId, tag = RECONNECT_LOG_TAG, message = "The session is open again")
            restoreAfterReconnect(machineId)
        }

        override suspend fun onNeedsUser(machineId: String, result: SshAuthResult) {
            sshDebugLog.record(
                machineId = machineId,
                tag = RECONNECT_LOG_TAG,
                message = "The reconnect loop stopped: ${describe(result)}. The machine waits for the user.",
                isError = true,
            )
            if (moshUdpEngine.hasMoshMachine(machineId)) {
                handleMoshControlLaneFailure(machineId, result)
            } else {
                stopForUser(machineId, causeOf(result), hostKeyPromptFor(machineId, result))
            }
        }

        override fun onLazyStateChanged(
            machineId: String,
            laneState: MoshControlLaneState,
            sshLaneState: SshLaneState,
            cause: String?,
        ) {
            if (!moshUdpEngine.hasMoshMachine(machineId)) return
            if (laneState == MoshControlLaneState.Open) {
                moshUdpEngine.markControlLaneOpen(machineId)
            } else {
                moshUdpEngine.onControlLaneOffline(
                    machineId = machineId,
                    laneState = laneState,
                    cause = cause,
                    sshLaneState = sshLaneState,
                )
            }
        }

        override suspend fun onLivenessVerified(machineId: String, afterNetworkChange: Boolean) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "Roaming",
                message = "The session works on the new network",
            )
            if (moshUdpEngine.hasMoshMachine(machineId) && isControlLaneLive(machineId)) {
                moshUdpEngine.onControlLaneLive(machineId, verifiedAfterChange = afterNetworkChange)
            }
            if (sshStateManager.roamingState.value[machineId] == RoamingStatus.RoamingReconnect) {
                sshStateManager.setRoamingStatus(machineId, statusAfterRoam(machineId))
            }
            launchPromptFlush(machineId)
        }
    }

    init {
        backend.setSessionEvents(reconnectEvents)
    }

    /**
     * Dispatches a cross-layer [SshRequest] from `MainActivity` or `BisonSessionService`.
     */
    suspend fun handleRequest(
        request: SshRequest,
        machine: HostMachine? = null,
    ) {
        if (machine != null) {
            activeMachines[machine.id] = machine
        }
        when (request) {
            is SshRequest.Connect -> connect(request.machineId, machine)
            is SshRequest.Disconnect -> disconnect(request.machineId)
            is SshRequest.SetSurfaceLease -> setSurfaceLease(request.machineId, request.active)
            is SshRequest.SetShownMachine -> setShownMachine(request.machineId)
            is SshRequest.SendEndpointCommand -> sendEndpointCommand(request.machineId, request.request)
            is SshRequest.SendPaneInput -> sendPaneInput(request.machineId, request.paneId, request.event)
            is SshRequest.SubmitAgentPrompt -> submitAgentPrompt(
                machineId = request.machineId,
                paneId = request.paneId,
                agentName = request.agentName,
                prompt = request.prompt,
            )

            is SshRequest.ResizeShell -> resizeShell(
                machineId = request.machineId,
                cols = request.cols,
                rows = request.rows,
                cellWidthPx = request.cellWidthPx,
                cellHeightPx = request.cellHeightPx,
            )

            is SshRequest.RefreshPane -> refreshPane(request.machineId, request.paneId)

            is SshRequest.ScrollPane -> scrollPane(request.machineId, request.paneId, request.offsetFromBottom)

            is SshRequest.TriggerNetworkRoam -> triggerNetworkRoam(request.machineId)
            // Only a HardwareKeySigner call puts a touch prompt, because only the call can stop when the user closes
            // the prompt. A prompt from a request has no owner, so the manager ignores it.
            is SshRequest.PromptHardwareKeyTouch -> sshDebugLog.record(
                machineId = request.machineId,
                tag = "FIDO2",
                message = "Ignored a touch prompt request with no security key call",
            )
        }
    }

    suspend fun handle(
        request: SshRequest,
        machine: HostMachine? = null,
    ) {
        handleRequest(request, machine)
    }

    /**
     * Connects to [machineId] using [machine], or the last profile of [machineId] when [machine] is null.
     * Returns false and writes a debug log entry when no profile is available.
     */
    suspend fun connect(
        machineId: String,
        machine: HostMachine? = null,
    ): Boolean {
        val resolvedMachine = machine ?: activeMachines[machineId]
        if (resolvedMachine == null) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "Transport",
                message = "No machine profile for $machineId; did not connect",
                isError = true,
            )
            sshStateManager.setConnectionProgress(machineId, ConnectionProgress.Failed)
            return false
        }
        return connect(resolvedMachine)
    }

    /**
     * Executes the 4-phase Connection Lifecycle State Machine for [machine].
     */
    suspend fun connect(machine: HostMachine): Boolean =
        connectLocks.computeIfAbsent(machine.id) { Mutex() }.withLock {
            connectInternal(machine)
        }

    private suspend fun connectInternal(machine: HostMachine): Boolean {
        val machineId = machine.id
        // A connect from the user removes the cause of an earlier stop.
        sshStateManager.clearHostKeyPrompt(machineId)
        sshStateManager.clearNeedsUser(machineId)
        if (!machine.authMethod.isSupported(featureFlags)) {
            // The backend does not get the machine, so the app makes no network connection.
            sshDebugLog.record(
                machineId = machineId,
                tag = "SSHAuth",
                message = "Did not connect to ${machine.displayAddress}: $HARDWARE_KEY_NOT_SUPPORTED",
                isError = true,
            )
            failBeforeConnection(machineId, NeedsUserCause.Other(HARDWARE_KEY_NOT_SUPPORTED))
            return false
        }
        activeMachines[machineId] = machine
        // The lease follows the foreground state. runConnectSteps sets it again when the connect completes.
        surfaceLeaseActive[machineId] = foregroundState.isInForeground()

        // Phase 1: AuthenticatingSsh (optionally via ProxyJump / Tailscale)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.AuthenticatingSsh)
        val proxy = machine.proxyJump
        if (machine.hostname.isBlank() || !machine.isValidPort ||
            (proxy != null && (proxy.bastionHost.isBlank() || proxy.bastionPort !in 1..65535))
        ) {
            val message = "Invalid SSH or bastion endpoint for ${machine.displayAddress}"
            sshDebugLog.record(
                machineId = machineId,
                tag = "ProxyJump",
                message = message,
                isError = true,
            )
            failBeforeConnection(machineId, NeedsUserCause.Other(message))
            return false
        }
        return try {
            runConnectSteps(machine)
        } catch (error: Throwable) {
            if (error is CancellationException && !currentCoroutineContext().isActive) {
                // The caller stopped the connect. The progress must not stay at a connect step.
                stopForUser(machineId, cause = null)
                throw error
            }
            // A step that throws must not leave the progress at a connect step.
            sshDebugLog.record(
                machineId = machineId,
                tag = "Transport",
                message = "Connect to ${machine.displayAddress} failed: ${detailOf(error)}",
                isError = true,
            )
            stopForUser(machineId, causeOf(error))
            false
        }
    }

    /** Runs the connect steps after the checks of [connectInternal]. Returns false when a step fails. */
    private suspend fun runConnectSteps(machine: HostMachine): Boolean {
        val machineId = machine.id
        val route = proxyJumpTunnel.resolveRoute(machine)
        val authResult = backend.authenticate(machine, route)
        if (authResult != SshAuthResult.Success) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "SSHAuth",
                message = "Login to ${machine.displayAddress} failed: ${describe(authResult)}",
                isError = true,
            )
            // The UI asks the user about a host key. The connection does not wait: the user connects again later.
            // A disconnect that ended the wait for the local network permission leaves no cause.
            val cause = causeOf(authResult).takeUnless {
                authResult is SshAuthResult.LocalNetworkBlocked && authResult.disconnected
            }
            stopForUser(machineId, cause, hostKeyPromptFor(machineId, authResult))
            return false
        }

        // Phase 2: BootstrappingMoshOrBridge
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.BootstrappingMoshOrBridge)
        val backbone = backend.negotiateBackbone(machine, route)
        if (backbone == null) {
            val reason = backend.lastBackboneFailureReason(machineId) ?: NO_BACKBONE
            sshDebugLog.record(
                machineId = machineId,
                tag = "Transport",
                message = reason,
                isError = true,
            )
            stopForUser(machineId, NeedsUserCause.Other(reason))
            return false
        }

        // Phase 4: SyncingHerdrSnapshot -> Connected
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.SyncingHerdrSnapshot)
        startControlSideband(machine, route, backbone)

        sshStateManager.markMachineConnected(machineId, backbone)
        applyLeaseAfterConnect(machineId)
        flushOfflinePrompts(machineId)
        return true
    }

    /** Sets [cause] and [ConnectionProgress.Failed] for a connect that stopped before the backend got the machine. */
    private fun failBeforeConnection(machineId: String, cause: NeedsUserCause) {
        sshStateManager.setNeedsUser(machineId, cause)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.Failed)
    }

    /**
     * Stops the connection of [machineId] after a failure. It releases the session and its resources, marks the
     * machine disconnected, puts [cause] and [hostKeyPrompt] in the state, and sets [ConnectionProgress.Failed].
     *
     * The machine stays in [activeMachines], so that a connect with no profile can use it again. The steps cannot
     * be cancelled, because the release can cancel the reconnect loop that calls this function.
     */
    private suspend fun stopForUser(
        machineId: String,
        cause: NeedsUserCause?,
        hostKeyPrompt: HostKeyPrompt? = null,
    ) = withContext(NonCancellable) {
        releaseConnection(machineId)
        sshStateManager.markMachineDisconnected(machineId)
        hostKeyPrompt?.let(sshStateManager::setHostKeyPrompt)
        cause?.let { sshStateManager.setNeedsUser(machineId, it) }
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.Failed)
    }

    /**
     * Handles a non-network failure on the SSH control lane of a Mosh machine (decision 6).
     *
     * Keeps all Mosh sessions open and keeps the machine in `connectedMachines`, releasing only the SSH control lane
     * ([releaseControlLane]). `Stopped` also sets `hostKeyPrompt` and `needsUser`, as [stopForUser] does.
     */
    private suspend fun handleMoshControlLaneFailure(
        machineId: String,
        result: SshAuthResult,
    ) = withContext(NonCancellable) {
        when (SessionSupervisor.classifyLazyFailure(result)) {
            SessionSupervisor.LazyFailureClass.NeedsLogin -> {
                val currentLane = backend.controlLaneSshState(machineId)
                if (currentLane == null || currentLane == SshLaneState.NeedsLogin) {
                    releaseControlLane(machineId, stopSupervisor = false)
                    moshUdpEngine.onControlLaneOffline(
                        machineId = machineId,
                        laneState = MoshControlLaneState.NeedsLogin,
                        sshLaneState = SshLaneState.NeedsLogin,
                    )
                }
            }

            SessionSupervisor.LazyFailureClass.Failed -> {
                val currentLane = backend.controlLaneSshState(machineId)
                if (currentLane == null || currentLane == SshLaneState.Failed) {
                    releaseControlLane(machineId, stopSupervisor = false)
                    moshUdpEngine.onControlLaneOffline(
                        machineId = machineId,
                        laneState = MoshControlLaneState.Offline,
                        cause = failureCauseText(result),
                        sshLaneState = SshLaneState.Failed,
                    )
                }
            }

            SessionSupervisor.LazyFailureClass.Stopped -> {
                releaseControlLane(machineId, stopSupervisor = true)
                hostKeyPromptFor(machineId, result)?.let(sshStateManager::setHostKeyPrompt)
                sshStateManager.setNeedsUser(machineId, causeOf(result))
                moshUdpEngine.onControlLaneOffline(
                    machineId = machineId,
                    laneState = MoshControlLaneState.Stopped,
                    sshLaneState = SshLaneState.Stopped,
                )
            }
        }
    }

    /** Releases only the SSH control lane of [machineId], keeping Mosh sessions open (decision 6). */
    private fun releaseControlLane(machineId: String, stopSupervisor: Boolean) {
        backend.releaseControlLane(machineId, stopSupervisor = stopSupervisor)
    }

    /** Closes the Mosh sessions and host servers of [machineId], then closes SSH and releases the surface state. */
    private suspend fun releaseConnection(machineId: String) {
        moshUdpEngine.stopSession(machineId)
        backend.disconnect(machineId)
        surfaceDeltaAssembler.clear(machineId)
        surfaceLeaseActive.remove(machineId)
    }

    /**
     * Updates the machine that the screen shows (decision 1).
     *
     * Each hidden machine stops its Mosh sessions and resets a stale Mosh backbone. No hidden machine holds a size
     * lock or shows a stale Mosh badge. When [machineId] is a connected machine that permits Mosh and has no Mosh
     * engine state, this method attaches Mosh again.
     */
    suspend fun setShownMachine(machineId: String?) {
        moshUdpEngine.setShownMachine(machineId)
        if (machineId != null) {
            reattachMoshIfEligible(machineId)
        }
    }

    private suspend fun reattachMoshIfEligible(machineId: String) {
        if (moshUdpEngine.hasMoshMachine(machineId)) return
        if (!sshStateManager.isMachineConnected(machineId)) return
        val initialMachine = activeMachines[machineId] ?: return
        if (initialMachine.transportMode == TransportMode.SshEndpointOnly) return

        moshReattachLocks.computeIfAbsent(machineId) { Mutex() }.withLock {
            if (sshStateManager.shownMachineId.value != machineId ||
                !sshStateManager.isMachineConnected(machineId) ||
                moshUdpEngine.hasMoshMachine(machineId)
            ) {
                return@withLock
            }
            val machine = activeMachines[machineId] ?: return@withLock
            if (machine.transportMode == TransportMode.SshEndpointOnly) return@withLock
            val route = proxyJumpTunnel.resolveRoute(machine)
            val backbone = try {
                backend.attachMoshForShownMachine(machine, route) { isLeaseOn(machineId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "Transport",
                    message = "Could not restore Mosh for $machineId: ${detailOf(error)}",
                    isError = true,
                )
                null
            } ?: return@withLock

            if (sshStateManager.shownMachineId.value != machineId ||
                !sshStateManager.isMachineConnected(machineId)
            ) {
                if (backbone is ActiveBackbone.MoshUdp) {
                    moshUdpEngine.stopSession(machineId)
                }
                return@withLock
            }

            val updatedBackbone = if (backbone is ActiveBackbone.SshEndpoint) {
                val current = sshStateManager.activeTransportBackbone.value[machineId] as? ActiveBackbone.SshEndpoint
                if (current != null) backbone.copy(rttMs = current.rttMs) else backbone
            } else {
                backbone
            }
            sshStateManager.setBackbone(machineId, updatedBackbone)
            if (updatedBackbone is ActiveBackbone.MoshUdp) {
                if (isLeaseOn(machineId)) {
                    sshStateManager.setRoamingStatus(machineId, RoamingStatus.Healthy)
                } else {
                    moshUdpEngine.setSuspended(machineId, suspended = true)
                    sshStateManager.setRoamingStatus(machineId, RoamingStatus.SurfaceParked)
                }
            }
        }
    }

    /**
     * Disconnects [machineId] and clears its session state in the manager. It also stops the Mosh session of the
     * machine, but this version starts no Mosh session (issue #22).
     */
    suspend fun disconnect(machineId: String) {
        releaseConnection(machineId)
        activeMachines.remove(machineId)
        sshStateManager.clearHostKeyPrompt(machineId)
        sshStateManager.clearNeedsUser(machineId)
        sshStateManager.cancelUserAuth(machineId)
        sshStateManager.markMachineDisconnected(machineId)
        sshDebugLog.record(
            machineId = machineId,
            tag = "Transport",
            message = "Disconnected session for $machineId",
        )
    }

    /**
     * Turns the surface lease of [machineId] on or off. The lease is on only while the app is in the foreground. Thus
     * a request for `active = true` turns the lease off when [foregroundState] tells that no activity is started.
     *
     * The order rule:
     * 1. `MainActivity` changes the foreground state first. Then it sends a [SshRequest.SetSurfaceLease] for each
     *    connected machine: `onStart()` -> `active = true`, `onStop()` -> `active = false`.
     * 2. A connect marks the machine connected first. Then it reads the foreground state and sets the lease
     *    ([applyLeaseAfterConnect]).
     * 3. Thus an `onStart()` or an `onStop()` during a connect finds the machine connected and sends a request for
     *    it, or it changes the state before the connect reads it. The control queue keeps the order of the
     *    requests. Thus the last `onStart()` or `onStop()` sets the lease, also when it comes after the connect.
     * 4. A reconnect and a network check keep the lease that is set ([isLeaseOn]).
     */
    suspend fun setSurfaceLease(machineId: String, active: Boolean) {
        val inForeground = foregroundState.isInForeground()
        if (active && !inForeground) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "SurfaceLease",
                message = "The app is in the background, so the surface lease stays off.",
            )
        }
        applySurfaceLease(machineId, active = active && inForeground)
    }

    /**
     * Sets the surface lease of [machineId] to [active]. [setSurfaceLease] applies the foreground rule before it.
     *
     * - Sets the parked state of the Mosh session. This version has no Mosh session (issue #22).
     * - While the lease is off, the poll of the backend reads no snapshot and no panes. Thus the SSH session stays
     *   open with no terminal traffic. The real backend keeps one `events.subscribe` stream open for the agent alerts,
     *   and this stream sends no data while no agent changes (issue #53). This version does not send
     *   `client_shell.surface.set` to the Herdr server.
     * - When the lease comes on (`active == true`), the manager publishes the last [PaneSurfaceFrame] again with a
     *   new presentation epoch, and the next poll reads the new state. The app does not send
     *   `endpoint.presentation.ready.v1` in this version.
     */
    private suspend fun applySurfaceLease(machineId: String, active: Boolean) {
        val wasLeaseActive = surfaceLeaseActive[machineId] == true
        val wasParked = moshUdpEngine.isParked(machineId)
        surfaceLeaseActive[machineId] = active
        moshUdpEngine.setSuspended(machineId, suspended = !active)
        val leaseRequest = HerdrRpcBuilder.clientShellSurfaceSet(active = active)
        val leaseText = if (active) {
            "on: the poll reads the snapshot and the panes"
        } else {
            "off: the poll reads no snapshot and no panes"
        }
        sshDebugLog.record(
            machineId = machineId,
            tag = "SurfaceLease",
            message = "Surface lease $leaseText. The app does not send ${leaseRequest.method} in this version.",
        )

        if (!active) {
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.SurfaceParked)
            if (moshUdpEngine.hasMoshMachine(machineId)) {
                backend.onControlLaneForegroundChanged(machineId, active = false)
            }
        } else {
            val epoch = presentationEpochCounter.getAndIncrement().toULong()
            surfaceDeltaAssembler.onPresentationSync(machineId, epoch)
            // In the frame lock, a frame of the backend cannot occur between the read and the publish of the copy.
            val readyControl = backend.withFrameLock(machineId) {
                val currentSurface = paneSurfaceBus.surfaceFor(machineId) ?: return@withFrameLock null
                val assembled = surfaceDeltaAssembler.commitFullFrame(
                    machineId = machineId,
                    frame = currentSurface.copy(presentationEpoch = epoch),
                )
                paneSurfaceBus.publish(machineId, assembled.frame)
                assembled.presentationReadyControl
            }
            if (readyControl != null) {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "PresentationFence",
                    message = "Resumed: published the last frame again with presentation epoch $epoch",
                )
            }
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.Healthy)
            if ((wasParked || !wasLeaseActive) && moshUdpEngine.hasMoshMachine(machineId)) {
                verifyMoshControlLaneOnForeground(machineId)
            }
        }
    }

    /**
     * Handles the move to the foreground for a Mosh machine (decision 6).
     *
     * Moves `Dormant`, `NeedsLogin`, and `Failed` directly to `Reconnecting` via [SshBackend.onControlLaneForegroundChanged].
     * Does nothing in `Stopped`. Only when the lane is currently `Live` does this run the one-shot foreground
     * liveness check (and on failure, moves to `LossHold` via [SshBackend.onControlLaneLivenessFailed]).
     */
    private suspend fun verifyMoshControlLaneOnForeground(machineId: String) {
        if (!backend.onControlLaneForegroundChanged(machineId, active = true)) return
        when (val liveness = backend.checkLiveness(machineId, LIVENESS_TIMEOUT)) {
            LivenessResult.Live -> {
                if (isControlLaneLive(machineId)) {
                    moshUdpEngine.onControlLaneLive(machineId, verifiedAfterChange = true)
                }
            }

            is LivenessResult.Dead -> {
                backend.onControlLaneLivenessFailed(machineId, liveness.sessionId)
            }
        }
    }

    /**
     * Sends a Herdr RPC to the backend of [machineId], and returns the response line of the backend. The real backend
     * sends each request as a `herdr remote-api-bridge` line.
     *
     * When the machine has no profile, or when the backend gives no response, the manager returns an error response
     * with the code [NO_RESPONSE_CODE]. Thus a caller cannot take a failed RPC for a success. A backend writes the
     * cause of its error to the debug log, so the manager writes an error only for a machine with no profile.
     */
    suspend fun sendEndpointCommand(
        machineId: String,
        request: ClientShellEndpointRequest,
    ): String {
        if (request.method == "pane.scroll") {
            val params = runCatching { rpcJson.parseToJsonElement(request.paramsJson).jsonObject }.getOrNull()
            val paneId = (params?.get("pane_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val offset = (params?.get("offset_from_bottom") as? JsonPrimitive)?.intOrNull
            if (paneId != null && offset != null && moshUdpEngine.tryScrollPane(machineId, paneId, offset)) {
                return buildJsonObject {
                    put("id", request.id)
                    putJsonObject("result") {
                        put("type", "ok")
                    }
                }.toString()
            }
        }
        val isMoshActive = sshStateManager.activeTransportBackbone.value[machineId] is ActiveBackbone.MoshUdp
        sshDebugLog.record(
            machineId = machineId,
            tag = "RPC",
            message = HerdrRpcBuilder.toNdjsonLine(request).trim(),
        )
        val machine = activeMachines[machineId]
        if (machine == null) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "RPC",
                message = "No machine profile for $machineId; did not send ${request.method}",
                isError = true,
            )
            return noResponseError(request, "The machine has no profile, so the app did not send ${request.method}")
        }
        return backend.sendEndpointCommand(machine, proxyJumpTunnel.resolveRoute(machine), request, isMoshActive)
            ?: noResponseError(request, "The backend gave no response for ${request.method}")
    }

    /**
     * Scrolls [paneId] on [machineId] to [offsetFromBottom].
     *
     * For a Mosh pane whose screen has a mouse mode and `?1006`, converts the delta into SGR mouse wheel events in
     * the pane's ordered input queue (3 lines per wheel event). Otherwise sends a `pane.scroll` SSH RPC (decision 5).
     */
    suspend fun scrollPane(
        machineId: String,
        paneId: String,
        offsetFromBottom: Int,
    ): Boolean {
        val resolvedPaneId = paneId.takeIf { it.isNotBlank() }
            ?: paneSurfaceBus.surfaceFor(machineId)?.panes?.firstOrNull { it.focused }?.paneId
            ?: paneId
        if (resolvedPaneId.isNotBlank() && moshUdpEngine.tryScrollPane(machineId, resolvedPaneId, offsetFromBottom)) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "PaneScroll",
                message = "Sent Mosh SGR wheel scroll to $resolvedPaneId (offset=$offsetFromBottom)",
            )
            return true
        }
        sendEndpointCommand(
            machineId = machineId,
            request = HerdrRpcBuilder.paneScroll(paneId = resolvedPaneId, offsetFromBottom = offsetFromBottom),
        )
        return true
    }

    suspend fun sendEndpointCommand(
        machineId: String,
        method: String,
        paramsJson: String = "{}",
    ): String = sendEndpointCommand(
        machineId = machineId,
        request = ClientShellEndpointRequest(
            id = "rpc_${presentationEpochCounter.getAndIncrement()}",
            method = method,
            paramsJson = paramsJson,
        ),
    )

    /**
     * Sends semantic pane input (`Key`, `TextCommit`, `Mouse`, `Paste`) to [paneId] on [machineId].
     *
     * For a pane managed by Mosh (active session, starting/restarting/attach check, detach in flight, or draining
     * queue), every event routes through the pane's [OrderedInputQueue] with the Mosh/SSH order barrier (decision 5).
     * A paste whose JSON request line exceeds [HerdrLimits.MAX_REQUEST_BYTES] is refused on both Mosh and SSH paths
     * (R7) and emits [TransportFeedback.PasteTooLarge].
     */
    suspend fun sendPaneInput(
        machineId: String,
        paneId: String,
        event: ClientPaneInputEvent,
    ): Boolean {
        val machine = activeMachines[machineId]
        if (machine == null) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "PaneInput",
                message = "No active machine $machineId; did not send input to $paneId",
                isError = true,
            )
            return false
        }
        val resolvedPaneId = paneId.takeIf { it.isNotBlank() }
            ?: paneSurfaceBus.surfaceFor(machineId)?.panes?.firstOrNull { it.focused }?.paneId
            ?: paneId
        if (resolvedPaneId.isNotBlank() && moshUdpEngine.handlesPaneInput(machineId, resolvedPaneId)) {
            val queued = moshUdpEngine.enqueuePaneInput(machineId, resolvedPaneId, event)
            sshDebugLog.record(
                machineId = machineId,
                tag = "PaneInput",
                message = "Queued Mosh-hybrid input to $resolvedPaneId: $event (ok=$queued)",
            )
            return queued
        }
        if (event is ClientPaneInputEvent.Paste) {
            val requestBytes = HerdrLimits.pasteRequestLineBytes(resolvedPaneId, event.text)
            if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
                sshStateManager.emitTransportFeedback(TransportFeedback.PasteTooLarge(machineId, resolvedPaneId))
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "PaneInput",
                    message = "Refused SSH paste to $resolvedPaneId ($requestBytes bytes > ${HerdrLimits.MAX_REQUEST_BYTES})",
                    isError = true,
                )
                return false
            }
        }
        val sent = backend.sendInput(machine, proxyJumpTunnel.resolveRoute(machine), resolvedPaneId, event)
        sshDebugLog.record(
            machineId = machineId,
            tag = "PaneInput",
            message = "Sent input to $resolvedPaneId: $event (ok=$sent)",
        )
        return sent
    }

    /**
     * Sends [prompt] to [paneId] on [machineId] as one paste and then `Enter` after 300 ms (issue #68, decision 5).
     *
     * For a pane managed by Mosh (also for a named agent), routes through the pane's [OrderedInputQueue] as a
     * composer submit (paste state + held `\r` state 300 ms after echo ack, or SSH paste + Mosh `\r` over 128 KiB).
     * Refuses any prompt whose JSON request line exceeds [HerdrLimits.MAX_REQUEST_BYTES] with
     * [TransportFeedback.PromptNotSent] on both Mosh and SSH paths (R7).
     *
     * When [machineId] is not connected or is in [RoamingStatus.RoamingReconnect] (and the pane has no Mosh session),
     * puts the prompt in the queue of [SshStateManager] and returns false.
     */
    suspend fun submitAgentPrompt(
        machineId: String,
        paneId: String,
        agentName: String?,
        prompt: String,
    ): Boolean {
        val resolvedPaneId = paneId.takeIf { it.isNotBlank() }
            ?: paneSurfaceBus.surfaceFor(machineId)?.panes?.firstOrNull { it.focused }?.paneId
            ?: paneId
        if (HerdrLimits.exceedsRequestLimit(HerdrLimits.pasteRequestLineBytes(resolvedPaneId, prompt))) {
            sshStateManager.emitTransportFeedback(TransportFeedback.PromptNotSent(machineId, resolvedPaneId))
            sshDebugLog.record(
                machineId = machineId,
                tag = "PromptSubmit",
                message = "Refused prompt to $resolvedPaneId: exceeds ${HerdrLimits.MAX_REQUEST_BYTES} bytes",
                isError = true,
            )
            return false
        }

        val connected = sshStateManager.isMachineConnected(machineId)
        if (connected && resolvedPaneId.isNotBlank() && moshUdpEngine.handlesPaneInput(machineId, resolvedPaneId)) {
            val queued = moshUdpEngine.enqueueComposerSubmit(machineId, resolvedPaneId, prompt)
            sshDebugLog.record(
                machineId = machineId,
                tag = "PromptSubmit",
                message = "Queued Mosh composer prompt (${prompt.length} chars) to $resolvedPaneId (ok=$queued)",
            )
            return queued
        }

        val roaming = sshStateManager.roamingState.value[machineId]
        val moshState = sshStateManager.moshMachineStates.value[machineId]
        val needsOfflineControlLane = moshState != null &&
            !agentName.isNullOrBlank() &&
            !moshUdpEngine.isPaneSessionActive(machineId, resolvedPaneId) &&
            moshState.controlLane != MoshControlLaneState.Open
        if (!connected || roaming == RoamingStatus.RoamingReconnect || needsOfflineControlLane) {
            sshStateManager.enqueuePrompt(
                machineId = machineId,
                paneId = resolvedPaneId,
                prompt = prompt,
                agentName = agentName,
            )
            if (needsOfflineControlLane) {
                backend.triggerControlLaneForOperation(machineId)
            }
            sshDebugLog.record(
                machineId = machineId,
                tag = "PromptQueue",
                message = "Queued offline prompt for $resolvedPaneId during roaming handoff",
            )
            return false
        }

        val machine = activeMachines[machineId]
        if (machine == null) {
            sshDebugLog.record(
                machineId = machineId,
                tag = "PromptSubmit",
                message = "No machine profile for $machineId; did not send prompt to $resolvedPaneId",
                isError = true,
            )
            return false
        }
        val isMoshActive = sshStateManager.activeTransportBackbone.value[machineId] is ActiveBackbone.MoshUdp
        val sent = backend.submitPrompt(
            machine = machine,
            route = proxyJumpTunnel.resolveRoute(machine),
            paneId = resolvedPaneId,
            text = prompt,
            isMoshActive = isMoshActive,
        ) != null
        sshDebugLog.record(
            machineId = machineId,
            tag = "PromptSubmit",
            message = "Sent prompt (${prompt.length} chars) to $resolvedPaneId as a paste and then Enter (ok=$sent)",
        )
        return sent
    }

    /**
     * Sends a notification Approve ([ClientKeyCode.Enter]) or Reject ([ClientKeyCode.Escape]) action to [paneId] on
     * [machineId] (decision 5, decision 6).
     *
     * Routes over Mosh (waking a parked session when in the background) when the pane has a Mosh session. Otherwise
     * uses SSH `pane.send_keys`, returning [NotificationInputResult.OpenAppToAnswer] without sending when the control
     * lane needs a login in the background.
     */
    suspend fun performNotificationKey(
        machineId: String,
        paneId: String,
        keyCode: ClientKeyCode,
    ): NotificationInputResult {
        moshUdpEngine.sendNotificationKey(machineId, paneId, keyCode)?.let { return it }
        if (needsBackgroundLogin(machineId)) return NotificationInputResult.OpenAppToAnswer
        val keySpec = when (keyCode) {
            ClientKeyCode.Enter -> "Enter"
            ClientKeyCode.Escape -> "Esc"
            else -> return NotificationInputResult.Failed("Unsupported notification key: $keyCode")
        }
        val requestId = if (keyCode == ClientKeyCode.Enter) "agent_alert_approve" else "agent_alert_reject"
        val request = HerdrRpcBuilder.paneSendKeys(paneId = paneId, keys = listOf(keySpec), requestId = requestId)
        return parseNotificationRpcResult(request, sendEndpointCommand(machineId, request))
    }

    /**
     * Sends a notification inline reply ([text]) to [paneId] on [machineId] (decision 5, decision 6, R2, R9, R10).
     *
     * Routes over Mosh as paste + held `\r` (waking a parked session when in the background) when the pane has a Mosh
     * session. Otherwise uses SSH [PasteThenEnter], returning [NotificationInputResult.OpenAppToAnswer] when the
     * control lane needs a login in the background.
     */
    suspend fun performNotificationReply(
        machineId: String,
        paneId: String,
        text: String,
    ): NotificationInputResult {
        if (HerdrLimits.exceedsRequestLimit(HerdrLimits.pasteRequestLineBytes(paneId, text))) {
            sshStateManager.emitTransportFeedback(TransportFeedback.PromptNotSent(machineId, paneId))
            return NotificationInputResult.PromptNotSent
        }
        moshUdpEngine.sendNotificationReply(machineId, paneId, text)?.let { return it }
        if (needsBackgroundLogin(machineId)) return NotificationInputResult.OpenAppToAnswer
        val steps = PasteThenEnter.send(
            paneId = paneId,
            text = text,
            requestId = "agent_alert_reply",
            transport = { request -> sendEndpointCommand(machineId, request) },
            accepted = { request, response -> parseNotificationRpcResult(request, response) == NotificationInputResult.Sent },
        )
        val last = steps.last()
        return parseNotificationRpcResult(last.request, last.response)
    }

    private fun needsBackgroundLogin(machineId: String): Boolean {
        if (isLeaseOn(machineId)) return false
        val moshLane = sshStateManager.moshMachineStates.value[machineId]?.controlLane
        if (moshLane == MoshControlLaneState.NeedsLogin) return true
        val cause = sshStateManager.needsUser.value[machineId]
        return cause is NeedsUserCause.UserAuthRequired ||
            cause is NeedsUserCause.InputRequired ||
            cause is NeedsUserCause.InputTimedOut ||
            cause is NeedsUserCause.InputCancelled ||
            cause is NeedsUserCause.PasswordMissing
    }

    private fun parseNotificationRpcResult(
        request: ClientShellEndpointRequest,
        response: String?,
    ): NotificationInputResult {
        val answers = response.orEmpty().lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("{")) return@mapNotNull null
            runCatching { rpcJson.parseToJsonElement(trimmed).jsonObject }
                .getOrNull()
                ?.takeIf { obj -> "result" in obj || "error" in obj }
        }.toList()
        val answer = answers.firstOrNull { obj ->
            (obj["id"] as? JsonPrimitive)?.contentOrNull == request.id
        } ?: answers.firstOrNull()
            ?: return NotificationInputResult.Failed(cause = null)
        val error = answer["error"] as? JsonObject ?: return NotificationInputResult.Sent
        val code = (error["code"] as? JsonPrimitive)?.contentOrNull
        if (code == NO_RESPONSE_CODE) return NotificationInputResult.Failed(cause = null)
        val message = (error["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        return NotificationInputResult.Failed(cause = message ?: code)
    }

    /**
     * Sets the viewport size of [machineId] in the backend, and in the Mosh engine when it has a session. The real
     * backend draws the frame again for the new size from the last pane reads. It does not resize a terminal on the
     * host. This version has no Mosh session (issue #22).
     */
    suspend fun resizeShell(
        machineId: String,
        cols: UShort,
        rows: UShort,
        cellWidthPx: Int = 18,
        cellHeightPx: Int = 36,
    ) {
        if (moshUdpEngine.isSessionActive(machineId)) {
            moshUdpEngine.resize(machineId, cols, rows)
        }
        backend.resize(machineId, cols, rows)
        sshDebugLog.record(
            machineId = machineId,
            tag = "Resize",
            message = "Set the viewport to ${cols}x$rows (cell=${cellWidthPx}x${cellHeightPx}px)",
        )
    }

    /** Sends a Mosh recovery resize to [paneId] on [machineId] so the server paints the screen again. */
    suspend fun refreshPane(machineId: String, paneId: String): Boolean {
        val resolvedPaneId = paneId.takeIf { it.isNotBlank() }
            ?: paneSurfaceBus.surfaceFor(machineId)?.panes?.firstOrNull { it.focused }?.paneId
            ?: return false
        return moshUdpEngine.refresh(machineId, resolvedPaneId)
    }

    /**
     * Checks the sessions after a network change. `BisonSessionService` calls it when a default network becomes
     * available or when its link properties change. A [SshRequest.TriggerNetworkRoam] calls it for one machine.
     *
     * For [machineId], or for each connected machine when it is null, the manager does these steps. It does them
     * one time in each [NETWORK_CHECK_INTERVAL] for each machine, and ignores the calls between. The machines get
     * their checks at the same time, and each check has its own timeout.
     * - On the Mosh backbone, it tells [MoshUdpEngine] about the network change. This version has no Mosh backbone
     *   (issue #22).
     * - It runs a liveness check with a timeout of [LIVENESS_TIMEOUT]: a keepalive message and one `exec true`.
     * - When the check fails, it sets [RoamingStatus.RoamingReconnect] and asks the backend to reconnect now, with
     *   no delay. It gives the session of the check, so that the backend keeps a newer session. After the
     *   reconnect, the reconnect events restore the status and send the queued prompts.
     * - When the check passes, it restores the status and sends the queued prompts in [promptScope]. A command can
     *   wait for a long time on a slow session, and the next network event must not wait for it.
     */
    suspend fun onNetworkAvailable(
        machineId: String? = null,
        networkBinding: NetworkBinding? = null,
    ) {
        moshUdpEngine.updateNetworkBinding(networkBinding)
        val targets = if (machineId != null) {
            setOf(machineId)
        } else {
            sshStateManager.connectedMachines.value
        }

        coroutineScope {
            for (id in targets) {
                if (takeNetworkCheck(id, networkBinding?.networkKey)) {
                    launch { checkAfterNetworkChange(id, networkBinding) }
                }
            }
        }
    }

    /** Overload for Android `ConnectivityManager.NetworkCallback` events carrying a [Network] handle. */
    suspend fun onNetworkAvailable(network: Network) {
        onNetworkAvailable(machineId = null, networkBinding = NetworkBinding.fromAndroidNetwork(network))
    }

    /** Does the steps of [onNetworkAvailable] for [machineId]. */
    private suspend fun checkAfterNetworkChange(machineId: String, networkBinding: NetworkBinding?) {
        val currentBackbone = sshStateManager.activeTransportBackbone.value[machineId]
        val isMoshMachine = currentBackbone is ActiveBackbone.MoshUdp || moshUdpEngine.hasMoshMachine(machineId)
        if (isMoshMachine) {
            val roamedCount = moshUdpEngine.onNetworkChanged(machineId, networkBinding)
            if (currentBackbone is ActiveBackbone.MoshUdp) {
                sshStateManager.setBackbone(
                    machineId = machineId,
                    backbone = currentBackbone.copy(roamedCount = roamedCount),
                )
            }
            // Decision 6: in the background, do not run the SSH liveness check or call reconnectNow for a Mosh machine.
            if (!isLeaseOn(machineId)) {
                backend.onControlLaneNetworkChanged(machineId)
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "Roaming",
                    message = "Mosh machine is parked in the background; skipped SSH liveness check.",
                )
                return
            }
            // Decision 6: in the foreground, a lazy supervisor enters NetworkSettle (5 s timer, 15 s cap) instead of
            // checking liveness immediately.
            if (backend.onControlLaneNetworkChanged(machineId)) {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "Roaming",
                    message = "Mosh control lane entered network settle after network change.",
                )
                return
            }
        }
        when (val liveness = backend.checkLiveness(machineId, LIVENESS_TIMEOUT)) {
            LivenessResult.Live -> {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "Roaming",
                    message = "The session works on the new network",
                )
                if (isMoshMachine && isControlLaneLive(machineId)) {
                    moshUdpEngine.onControlLaneLive(machineId, verifiedAfterChange = true)
                }
                if (sshStateManager.roamingState.value[machineId] == RoamingStatus.RoamingReconnect) {
                    sshStateManager.setRoamingStatus(machineId, statusAfterRoam(machineId))
                }
                launchPromptFlush(machineId)
            }

            is LivenessResult.Dead -> {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "Roaming",
                    message = "The session did not reply on the new network. The app connects again now.",
                    isError = true,
                )
                if (isMoshMachine) {
                    moshUdpEngine.onControlLaneOffline(machineId, MoshControlLaneState.Offline)
                } else if (sshStateManager.isMachineConnected(machineId)) {
                    sshStateManager.setRoamingStatus(machineId, RoamingStatus.RoamingReconnect)
                }
                backend.reconnectNow(machineId, liveness.sessionId)
            }
        }
    }

    /**
     * Closes the SSH sessions after the device lost its default network. `BisonSessionService` calls it from `onLost`.
     *
     * For a Mosh machine, the Mosh sessions stay open and their timers continue while the SSH sockets close.
     * For an SSH endpoint machine, sets [RoamingStatus.RoamingReconnect] and closes the sockets at once.
     */
    fun onNetworkLost(networkBinding: NetworkBinding? = null) {
        moshUdpEngine.onNetworkLost(networkBinding)
        for (id in sshStateManager.connectedMachines.value) {
            lastNetworkChecks.remove(id)
            if (moshUdpEngine.hasMoshMachine(id)) {
                val lane = sshStateManager.moshMachineStates.value[id]?.controlLane
                if (lane == null || lane == MoshControlLaneState.Open) {
                    moshUdpEngine.onControlLaneOffline(
                        machineId = id,
                        laneState = MoshControlLaneState.Offline,
                        sshLaneState = SshLaneState.Dormant,
                    )
                }
                if (!moshUdpEngine.isSessionActive(id)) {
                    sshStateManager.setRoamingStatus(
                        id,
                        if (isLeaseOn(id)) RoamingStatus.RoamingReconnect else RoamingStatus.SurfaceParked,
                    )
                }
            } else {
                sshStateManager.setRoamingStatus(id, RoamingStatus.RoamingReconnect)
            }
            sshDebugLog.record(
                machineId = id,
                tag = "Roaming",
                message = "The device lost its network. The app closed the sockets.",
                isError = true,
            )
            backend.closeSockets(id)
        }
    }

    /** Overload for Android `ConnectivityManager.NetworkCallback.onLost` events carrying a [Network] handle. */
    fun onNetworkLost(network: Network) {
        onNetworkLost(networkBinding = NetworkBinding.fromAndroidNetwork(network))
    }

    /**
     * Retries the SSH control lane of a Mosh machine after a tap on the control-lane mark (decision 6, R3).
     * Starts an attempt from `Dormant`, `LossHold`, `NetworkSettle`, `NeedsLogin`, or `Failed`. Does nothing in
     * `Stopped`.
     */
    fun retryControlLane(machineId: String) {
        backend.retryControlLane(machineId)
    }

    suspend fun triggerNetworkRoam(machineId: String? = null) {
        if (machineId != null && moshUdpEngine.hasMoshMachine(machineId)) {
            val lane = sshStateManager.moshMachineStates.value[machineId]?.controlLane
            if (lane != null && lane != MoshControlLaneState.Open) {
                retryControlLane(machineId)
                return
            }
        }
        onNetworkAvailable(machineId)
    }

    /**
     * Returns true and records the time when [machineId] had no network check in the last [NETWORK_CHECK_INTERVAL],
     * or when [networkKey] changed to a different network handle. Returns false when a check is too recent on the
     * same network.
     */
    private fun takeNetworkCheck(machineId: String, networkKey: String?): Boolean {
        var taken = false
        lastNetworkChecks.compute(machineId) { _, last ->
            val networkChanged = networkKey != null && last?.networkKey != null && last.networkKey != networkKey
            if (last == null || networkChanged || last.mark.elapsedNow() >= NETWORK_CHECK_INTERVAL) {
                taken = true
                NetworkCheckMark(timeSource.markNow(), networkKey)
            } else {
                last
            }
        }
        return taken
    }

    /** Returns the status of a session that works: [RoamingStatus.SurfaceParked] while the lease is off. */
    private fun statusAfterRoam(machineId: String): RoamingStatus =
        if (isLeaseOn(machineId)) RoamingStatus.Healthy else RoamingStatus.SurfaceParked

    /**
     * Returns true when the surface lease of [machineId] is on and the app is in the foreground. The poll reads the
     * snapshot and the panes only then. A machine with no lease value counts as on.
     */
    private fun isLeaseOn(machineId: String): Boolean =
        surfaceLeaseActive[machineId] != false && foregroundState.isInForeground()

    /**
     * Sets the surface lease of [machineId] at the end of a connect, after [SshStateManager.markMachineConnected].
     * `MainActivity` sends a lease request only for a connected machine. Thus an `onStart()` or an `onStop()` that
     * occurred during the connect did not set the lease of this machine. When the lease does not agree with the
     * foreground state, this function sets it. In the background, it also sets [RoamingStatus.SurfaceParked].
     */
    private suspend fun applyLeaseAfterConnect(machineId: String) {
        if (!isLeaseOn(machineId)) setSurfaceLease(machineId, active = true)
    }

    /**
     * Restores [machineId] after the reconnect loop opened a new session. When the surface lease is on, it publishes
     * the last frame again, sets [RoamingStatus.Healthy], and reads the surface again. When the lease is off, it
     * keeps [RoamingStatus.SurfaceParked] and reads no surface: the poll reads the new state when the lease comes on.
     * Then it sends the queued prompts.
     */
    /** Returns true when the backend has no control-lane supervisor or reports [SshLaneState.Live]. */
    private fun isControlLaneLive(machineId: String): Boolean {
        val state = backend.controlLaneSshState(machineId)
        return state == null || state == SshLaneState.Live
    }

    private suspend fun restoreAfterReconnect(machineId: String) {
        val machine = activeMachines[machineId] ?: return
        val isMoshMachine = moshUdpEngine.hasMoshMachine(machineId)
        if (!isLeaseOn(machineId)) {
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.SurfaceParked)
            if (isMoshMachine && isControlLaneLive(machineId)) {
                moshUdpEngine.onControlLaneLive(machineId, verifiedAfterChange = true)
            }
        } else {
            // This also sets RoamingStatus.Healthy, so that the queued prompts do not go back into the queue.
            setSurfaceLease(machineId, active = true)
            if (isMoshMachine && isControlLaneLive(machineId)) {
                moshUdpEngine.onControlLaneLive(machineId, verifiedAfterChange = true)
            }
            refreshSurfaceAfterReconnect(machine)
            if (!isMoshMachine && sshStateManager.shownMachineId.value == machineId) {
                reattachMoshIfEligible(machineId)
            }
        }
        flushOfflinePrompts(machineId)
    }

    /** Reads the surface of [machine] again after a reconnect. A failure goes to the debug log. */
    private suspend fun refreshSurfaceAfterReconnect(machine: HostMachine) {
        try {
            backend.refreshSurface(machine, proxyJumpTunnel.resolveRoute(machine))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            sshDebugLog.record(
                machineId = machine.id,
                tag = RECONNECT_LOG_TAG,
                message = "Could not read the surface after the reconnect: ${detailOf(error)}",
                isError = true,
            )
        }
    }

    private suspend fun startControlSideband(
        machine: HostMachine,
        route: ResolvedSshRoute,
        backbone: ActiveBackbone,
    ) {
        val machineId = machine.id
        sshDebugLog.record(
            machineId = machineId,
            tag = "Surface",
            message = "The backend reads the Herdr snapshot and the visible panes, and then polls them while the " +
                "surface lease is on. The real backend runs herdr api snapshot and ${buildSshApiBridgeCommand()}.",
        )
        backend.openSurface(machine, route, backbone) {
            isLeaseOn(machineId)
        }
    }

    private fun describe(result: SshAuthResult): String =
        when (result) {
            SshAuthResult.Success -> "Success"
            is SshAuthResult.AuthFailed -> "AuthFailed (${result.message})"
            is SshAuthResult.NetworkError -> "NetworkError (${detailOf(result.cause)})"
            is SshAuthResult.Failed -> "Failed (${detailOf(result.cause)})"
            is SshAuthResult.HostKeyUnknown ->
                "HostKeyUnknown (${result.presented.hostPort} ${result.presented.keyType} ${result.presented.fingerprint})"

            is SshAuthResult.HostKeyChanged ->
                "HostKeyChanged (${result.presented.hostPort} saved ${result.known.fingerprint}, " +
                    "sent ${result.presented.fingerprint})"

            is SshAuthResult.KeyMissing -> "KeyMissing (${result.message})"
            is SshAuthResult.UserAuthRequired -> "UserAuthRequired (${result.message})"
            is SshAuthResult.InputRequired ->
                "InputRequired (${result.hostPort}, ${if (result.timedOut) "time limit" else "no UI"})"

            is SshAuthResult.InputCancelled -> "InputCancelled (${result.hostPort})"
            is SshAuthResult.LocalNetworkBlocked ->
                "LocalNetworkBlocked (${result.hostPort}${if (result.timedOut) ", time limit" else ""}" +
                    "${if (result.disconnected) ", disconnected" else ""})"
        }

    /** Returns the host key prompt for [result], or null when [result] is not a host key rejection. */
    private fun hostKeyPromptFor(machineId: String, result: SshAuthResult): HostKeyPrompt? =
        when (result) {
            is SshAuthResult.HostKeyUnknown -> HostKeyPrompt.Unknown(machineId = machineId, presented = result.presented)
            is SshAuthResult.HostKeyChanged -> HostKeyPrompt.Changed(
                machineId = machineId,
                known = result.known,
                presented = result.presented,
            )

            else -> null
        }

    /** Returns the [NeedsUserCause] that the UI shows for the failed login [result]. */
    private fun causeOf(result: SshAuthResult): NeedsUserCause =
        when (result) {
            is SshAuthResult.AuthFailed -> NeedsUserCause.LoginRefused(result.message)
            is SshAuthResult.HostKeyUnknown -> NeedsUserCause.HostKeyUnknown(result.presented.hostPort)
            is SshAuthResult.HostKeyChanged -> NeedsUserCause.HostKeyChanged(result.presented.hostPort)
            is SshAuthResult.KeyMissing -> NeedsUserCause.KeyMissing(result.keyAlias)
            is SshAuthResult.UserAuthRequired -> {
                val keyAlias = result.keyAlias
                if (result.keyNeedsUserForEachSign && keyAlias != null) {
                    NeedsUserCause.KeyFromEarlierVersion(keyAlias)
                } else {
                    NeedsUserCause.UserAuthRequired(keyAlias)
                }
            }
            is SshAuthResult.InputRequired -> causeOf(result)
            is SshAuthResult.InputCancelled -> NeedsUserCause.InputCancelled(result.hostPort)
            is SshAuthResult.LocalNetworkBlocked ->
                NeedsUserCause.LocalNetworkPermission(result.hostPort, result.timedOut)
            is SshAuthResult.NetworkError -> NeedsUserCause.Unreachable(detailOf(result.cause))
            is SshAuthResult.Failed -> causeOf(result.cause)
            // A login that passed needs nothing. Only an error in the caller gets here.
            SshAuthResult.Success -> NeedsUserCause.Other(describe(result))
        }

    /** Returns the [NeedsUserCause] that the UI shows for a login that needs answers from the user. */
    private fun causeOf(result: SshAuthResult.InputRequired): NeedsUserCause =
        if (result.timedOut) {
            NeedsUserCause.InputTimedOut(result.hostPort)
        } else {
            NeedsUserCause.InputRequired(result.hostPort)
        }

    /** Returns the [NeedsUserCause] that the UI shows for a connect step that threw [error]. */
    private fun causeOf(error: Throwable): NeedsUserCause {
        val chain = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        val userInput = chain.filterIsInstance<UserInputException>().firstOrNull()
        val hardwareKey = chain.filterIsInstance<HardwareKeyException>().firstOrNull()
        return when {
            userInput != null -> causeOf(userInput.result)
            chain.any { it is MissingSecretException } -> NeedsUserCause.PasswordMissing
            // A security key error with an IOException cause is not a network error.
            hardwareKey != null -> NeedsUserCause.Other(detailOf(hardwareKey))
            chain.any { it is IOException } -> NeedsUserCause.Unreachable(detailOf(error))
            else -> NeedsUserCause.Other(detailOf(error))
        }
    }

    /** Returns a short user-visible cause string for a [SessionSupervisor.LazyFailureClass.Failed] result. */
    private fun failureCauseText(result: SshAuthResult): String =
        when (result) {
            is SshAuthResult.Failed -> detailOf(result.cause)
            else -> describe(result)
        }

    /** Returns the message of [error], or the name of its class when it has no message. */
    private fun detailOf(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName ?: "Unknown error"

    /** Sends the queued prompts of [machineId] in [promptScope], and does not wait for them. */
    private fun launchPromptFlush(machineId: String) {
        promptScope.launch {
            try {
                flushOfflinePrompts(machineId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                sshDebugLog.record(
                    machineId = machineId,
                    tag = "PromptQueue",
                    message = "Could not send the queued prompts: ${detailOf(error)}",
                    isError = true,
                )
            }
        }
    }

    /**
     * Sends the queued prompts of [machineId]. Only one flush runs at a time for a machine. Each flush removes its
     * prompts from the queue before it sends them, so two flushes cannot send the same prompt.
     */
    private suspend fun flushOfflinePrompts(machineId: String) =
        flushLocks.computeIfAbsent(machineId) { Mutex() }.withLock {
            val pending = sshStateManager.flushQueuedPrompts(machineId)
            for (item in pending) {
                submitAgentPrompt(
                    machineId = item.machineId,
                    paneId = item.paneId,
                    agentName = item.agentName,
                    prompt = item.prompt,
                )
            }
        }

    companion object {
        /**
         * The error code of the response of [sendEndpointCommand] when the machine has no profile, or when the backend
         * gives no response.
         */
        const val NO_RESPONSE_CODE: String = "no_response"
        internal val DEFAULT_COLS: UShort = 120u
        internal val DEFAULT_ROWS: UShort = 36u

        /** The maximum time of the liveness check of one session in [onNetworkAvailable]. */
        val LIVENESS_TIMEOUT: Duration = 3.seconds

        /** The minimum time between two network checks of one machine in [onNetworkAvailable]. */
        val NETWORK_CHECK_INTERVAL: Duration = 1.seconds

        /** The debug log tag of the reconnect loop. */
        internal const val RECONNECT_LOG_TAG: String = "Reconnect"

        /** The error text when no backbone that the transport mode of the machine permits is available. */
        internal const val NO_BACKBONE: String =
            "No transport that the transport mode of the machine permits is available"

        /** The maximum number of causes that the manager examines in an error. */
        private const val MAX_CAUSE_DEPTH = 16

        private val rpcJson = Json { ignoreUnknownKeys = true }

        /**
         * The error text for a machine that uses [SshAuthMethod.HardwareSecurityKey] when the build does not support
         * it: [FeatureFlags.hardwareSecurityKeys] is false, or the key type is not FIDO2. Issue #23
         * (https://github.com/ToxicBakery/BisonHerdr/issues/23) adds FIDO2 keys.
         */
        internal const val HARDWARE_KEY_NOT_SUPPORTED: String =
            "This version does not support hardware security keys (issue #23)"

        /** Returns the error response line of [request] with the code [NO_RESPONSE_CODE] and [message]. */
        internal fun noResponseError(request: ClientShellEndpointRequest, message: String): String =
            buildJsonObject {
                put("id", request.id)
                putJsonObject("error") {
                    put("code", NO_RESPONSE_CODE)
                    put("message", message)
                }
            }.toString()

        fun buildSshApiBridgeCommand(): String = "herdr remote-api-bridge"
    }
}
