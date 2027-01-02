package com.toxicbakery.app.bison.ssh

import android.security.keystore.UserNotAuthenticatedException
import com.jcraft.jsch.JSchException
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KnownHost
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.input.SshCallResult
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMark
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMarkInfo
import com.toxicbakery.app.bison.mosh.surface.MoshSurfaceComposer
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.store.KnownHostsStore
import com.toxicbakery.app.bison.store.MachineStore
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The [SshBackend] that connects to a real Herdr host over JSch through [RealHerdrSshClient].
 *
 * Release builds use only this backend. Debug builds use it for all machines that the fake server did not make.
 *
 * Each session checks the host key against the [KnownHostsStore] before it sends credentials. [authenticate]
 * returns [SshAuthResult.HostKeyUnknown] or [SshAuthResult.HostKeyChanged] when the check stops the session.
 *
 * A password login reads the password from the [SecretStore]. When the store has no password, the client asks the
 * user for it through [SshStateManager.requestKeyboardInteractive], and can save it in the [SecretStore] and the
 * [MachineStore]. When no UI is open, [authenticate] returns [SshAuthResult.Failed] with a
 * [MissingSecretException], and the client opens no connection.
 *
 * The `keyboard-interactive` questions of a host also go to the user through
 * [SshStateManager.requestKeyboardInteractive], with the time limit [keyboardInteractiveTimeout]. When no activity
 * runs [SshStateManager.hostUserAuthPrompts], the login stops at once with [SshAuthResult.InputRequired]. A cancel,
 * also from [SshStateManager.cancelUserAuth] at a disconnect, gives [SshAuthResult.InputCancelled].
 *
 * After a connect, the client reconnects on its own when the session closes, and sends the events of the loop to
 * the receiver of [setSessionEvents]. See [SessionSupervisor].
 *
 * Before the login with a stored key that needs a user authentication, [authenticate] asks the user to unlock
 * the key through [SshStateManager.requestUserAuth]. The stored key decides, not the `requireBiometric` setting
 * of the machine, because machines can share a key alias. [authenticate] waits for the answer for
 * [USER_AUTH_TIMEOUT_MS] at most. The bastion of a ProxyJump machine logs in with the same key, so the one
 * prompt also unlocks the bastion login.
 *
 * Before all other steps, [authenticate] checks the local network permission of Android 17 for the first host of the
 * route ([LocalNetworkGuard.needsPermission]). When Android stops that connection, [authenticate] asks the user
 * through [LocalNetworkAccess.request]. With no UI or with no permission, it returns
 * [SshAuthResult.LocalNetworkBlocked] and opens no socket. When the connect to a private address times out with no
 * permission, [authenticate] also asks. After a grant, it does all steps one more time, also the key prompt. A
 * reconnect does not call [authenticate], so it never asks. The socket of the client throws a
 * [LocalNetworkPermissionException], and the reconnect loop stops for the user.
 *
 * A machine with a FIDO2 security key logs in through [HardwareKeySigner]. The signer asks the user to touch the key
 * for each new session, also for a reconnect. In the background, the signer cannot ask, so the login fails with a
 * [HardwareKeyException] and the reconnect loop stops for the user. Without a signer, [authenticate] refuses such a
 * machine before the network connection.
 *
 * With [FeatureFlags.moshTransport] on, [negotiateBackbone] selects [ActiveBackbone.MoshUdp] for a direct Unix host
 * with `mosh-server` and Herdr 0.9.0 or later after at least one pane decrypts a UDP reply and passes its attach
 * check, and uses measured Mosh SSP round trips for [SshStateManager.setRoundTripTime]. Otherwise the backbone is
 * [ActiveBackbone.SshEndpoint], and the client reports its measured poll time. See
 * [RealHerdrSshClient.refreshSnapshotAndSurface].
 */
class RealSshBackend internal constructor(
    internal val client: RealHerdrSshClient,
    private val sshStateManager: SshStateManager,
    private val keystoreKeyManager: AndroidKeystoreKeyManager,
    private val localNetworkAccess: LocalNetworkAccess = LocalNetworkAccess(),
    private val moshUdpEngine: MoshUdpEngine? = null,
    private val featureFlags: FeatureFlags = FeatureFlags(),
    private val machineStore: MachineStore? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val networkKeyProvider: (() -> String)? = null,
    private val socketBinder: ((DatagramSocket) -> Unit)? = null,
    private val moshPortFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort = {
        host,
        port,
        binder,
        ->
        JvmDatagramPort(host = host, port = port, socketBinder = binder)
    },
    private val moshConnectTimeout: Duration = MoshConnection.CONNECT_TIMEOUT,
    private val moshWakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
    private val moshAttachCheckWindow: Duration = MoshBootstrap.ATTACH_CHECK_WINDOW,
    private val moshInstallIdProvider: (() -> String)? = null,
    private val lossHoldDelay: Duration = SessionSupervisor.DEFAULT_LOSS_HOLD_DELAY,
    private val networkSettleDelay: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_DELAY,
    private val networkSettleCap: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_CAP,
) : SshBackend {

    constructor(
        sshStateManager: SshStateManager,
        sshDebugLog: SshDebugLog,
        endpointSnapshotBus: EndpointSnapshotBus,
        paneSurfaceBus: PaneSurfaceBus,
        semanticNotificationBus: SemanticNotificationBus,
        keystoreKeyManager: AndroidKeystoreKeyManager,
        knownHostsStore: KnownHostsStore,
        secretStore: SecretStore,
        machineStore: MachineStore? = null,
        keyboardInteractiveTimeout: Duration = KEYBOARD_INTERACTIVE_TIMEOUT,
        localNetworkGuard: LocalNetworkGuard,
        localNetworkAccess: LocalNetworkAccess = LocalNetworkAccess(),
        hardwareKeySigner: HardwareKeySigner? = null,
        moshUdpEngine: MoshUdpEngine? = null,
        featureFlags: FeatureFlags = FeatureFlags(),
        timeSource: TimeSource = TimeSource.Monotonic,
        networkKeyProvider: (() -> String)? = null,
        socketBinder: ((DatagramSocket) -> Unit)? = null,
        moshPortFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort = {
            host,
            port,
            binder,
            ->
            JvmDatagramPort(host = host, port = port, socketBinder = binder)
        },
        moshConnectTimeout: Duration = MoshConnection.CONNECT_TIMEOUT,
        moshWakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
        moshAttachCheckWindow: Duration = MoshBootstrap.ATTACH_CHECK_WINDOW,
        moshInstallIdProvider: (() -> String)? = null,
        lossHoldDelay: Duration = SessionSupervisor.DEFAULT_LOSS_HOLD_DELAY,
        networkSettleDelay: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_DELAY,
        networkSettleCap: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_CAP,
    ) : this(
        client = RealHerdrSshClient(
            sshDebugLog = sshDebugLog,
            endpointSnapshotBus = endpointSnapshotBus,
            paneSurfaceBus = paneSurfaceBus,
            semanticNotificationBus = semanticNotificationBus,
            knownHostsStore = knownHostsStore,
            keystoreKeyManagerProvider = { keystoreKeyManager },
            secretStore = secretStore,
            userPrompter = { prompt -> sshStateManager.requestKeyboardInteractive(prompt, keyboardInteractiveTimeout) },
            machineStore = machineStore,
            localNetworkGuard = localNetworkGuard,
            hardwareKeySigner = hardwareKeySigner,
            timeSource = timeSource,
        ),
        sshStateManager = sshStateManager,
        keystoreKeyManager = keystoreKeyManager,
        localNetworkAccess = localNetworkAccess,
        moshUdpEngine = moshUdpEngine,
        featureFlags = featureFlags,
        machineStore = machineStore,
        timeSource = timeSource,
        networkKeyProvider = networkKeyProvider,
        socketBinder = socketBinder,
        moshPortFactory = moshPortFactory,
        moshConnectTimeout = moshConnectTimeout,
        moshWakeTimeout = moshWakeTimeout,
        moshAttachCheckWindow = moshAttachCheckWindow,
        moshInstallIdProvider = moshInstallIdProvider,
        lossHoldDelay = lossHoldDelay,
        networkSettleDelay = networkSettleDelay,
        networkSettleCap = networkSettleCap,
    )

    private data class UdpFailureKey(val networkKey: String, val hostIp: String)

    private data class UdpFailureEntry(val reason: String, val recordedAt: TimeMark)

    private val udpFailureMemory = ConcurrentHashMap<UdpFailureKey, UdpFailureEntry>()
    private val lastBackboneFailureReasons = ConcurrentHashMap<String, String>()
    private val machineRoutes = ConcurrentHashMap<String, Pair<HostMachine, ResolvedSshRoute>>()
    private val fallbackInstallId: String by lazy { UUID.randomUUID().toString().replace("-", "") }

    private val moshBootstrap: MoshBootstrap by lazy {
        MoshBootstrap(
            client = client,
            timeSource = timeSource,
            connectTimeout = moshConnectTimeout,
            wakeTimeout = moshWakeTimeout,
            attachCheckWindow = moshAttachCheckWindow,
        )
    }

    private val effectiveSocketBinder: (DatagramSocket) -> Unit = { socket ->
        val explicit = socketBinder
        if (explicit != null) {
            explicit(socket)
        } else {
            moshUdpEngine?.bindUdpSocket(socket)
        }
    }

    private fun resolveNetworkKey(): String =
        networkKeyProvider?.invoke()
            ?: moshUdpEngine?.currentNetworkKey()
            ?: DEFAULT_NETWORK_KEY

    private val moshHostOperations = object : MoshHostOperations {
        override suspend fun stopServers(machineId: String, processes: List<MoshServerProcess>): Boolean =
            stopMoshServersChecked(machineId, processes)

        override suspend fun checkLiveServerPids(machineId: String, processes: List<MoshServerProcess>): Set<Long>? {
            val (machine, route) = machineRoutes[machineId] ?: return null
            if (!client.hasLiveSession(machineId)) return null
            return withTimeoutOrNull(STOP_SERVERS_TIMEOUT) {
                moshBootstrap.checkLivePids(machine, route, processes)
            }
        }

        override suspend fun startPaneSessions(
            machineId: String,
            panes: List<MoshPaneTarget>,
            stopAllExisting: Boolean,
        ): MoshBootstrapBatchResult? {
            val engine = moshUdpEngine ?: return null
            val (machine, route) = machineRoutes[machineId] ?: return null
            if (!client.hasLiveSession(machineId)) return null
            val peerIp = client.peerIpAddress(machineId) ?: return null
            val installId = resolveInstallId()
            return moshBootstrap.bootstrapPanes(
                machine = machine,
                route = route,
                peerIp = peerIp,
                panes = panes,
                installId = installId,
                stopAllExisting = stopAllExisting,
                scope = engine.sessionScope,
                socketBinder = effectiveSocketBinder,
                portFactory = moshPortFactory,
            )
        }

        override fun recordUdpFailure(machineId: String, reason: String) {
            val peerIp = client.peerIpAddress(machineId) ?: return
            recordUdpFailure(resolveNetworkKey(), peerIp, reason)
        }

        override fun resetRoundTrip(machineId: String) {
            client.resetRoundTrip(machineId)
        }

        override suspend fun refreshFallbackSurface(machineId: String) {
            val (machine, route) = machineRoutes[machineId] ?: return
            if (!client.hasLiveSession(machineId)) return
            client.refreshSnapshotAndSurface(machine, route)
        }

        override fun isControlLaneLive(machineId: String): Boolean = client.hasLiveSession(machineId)

        override fun controlLaneSshState(machineId: String): SshLaneState = client.controlLaneSshState(machineId)

        override fun requestControlLaneReconnect(machineId: String) {
            client.triggerControlLaneReconnect(machineId, SessionSupervisor.ReconnectTrigger.SshKey)
        }

        override fun requestControlLaneReconnectForOperation(machineId: String) {
            client.triggerControlLaneReconnect(machineId, SessionSupervisor.ReconnectTrigger.SshOperation)
        }

        override fun onInputWriteDeadlineExceeded(machineId: String, inLiveState: Boolean) {
            client.closeInputWorker(machineId)
            val engine = moshUdpEngine ?: return
            if (!inLiveState) return
            engine.sessionScope.launch {
                when (val liveness = client.checkLiveness(machineId, SshTransportManager.LIVENESS_TIMEOUT)) {
                    LivenessResult.Live -> engine.onControlLaneLive(machineId, verifiedAfterChange = false)
                    is LivenessResult.Dead -> client.onControlLaneLivenessFailed(machineId, liveness.sessionId)
                }
            }
        }

        override suspend fun sendKeysSingleShot(
            machineId: String,
            paneId: String,
            keys: List<String>,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            val (machine, _) = machineRoutes[machineId]
                ?: return SshCallResult.FailedBeforeWrite("No active machine route for $machineId")
            return client.sendKeysSingleShot(
                machine = machine,
                paneId = paneId,
                keys = keys,
                lockWaitDeadlineMs = lockWaitDeadlineMs,
                replyDeadlineMs = replyDeadlineMs,
            )
        }

        override suspend fun sendLargePasteSingleShot(
            machineId: String,
            paneId: String,
            text: String,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            val (machine, _) = machineRoutes[machineId]
                ?: return SshCallResult.FailedBeforeWrite("No active machine route for $machineId")
            return client.sendLargePasteSingleShot(
                machine = machine,
                paneId = paneId,
                text = text,
                lockWaitDeadlineMs = lockWaitDeadlineMs,
                replyDeadlineMs = replyDeadlineMs,
            )
        }

        override suspend fun sendFallbackInputSingleShot(
            machineId: String,
            paneId: String,
            event: ClientPaneInputEvent,
        ): SshCallResult {
            val (machine, _) = machineRoutes[machineId]
                ?: return SshCallResult.FailedBeforeWrite("No active machine route for $machineId")
            return client.sendFallbackInputSingleShot(
                machine = machine,
                paneId = paneId,
                event = event,
            )
        }

        override suspend fun sendFallbackComposerPromptSingleShot(
            machineId: String,
            paneId: String,
            text: String,
        ): SshCallResult {
            val (machine, _) = machineRoutes[machineId]
                ?: return SshCallResult.FailedBeforeWrite("No active machine route for $machineId")
            return client.sendFallbackComposerPromptSingleShot(
                machine = machine,
                paneId = paneId,
                text = text,
            )
        }
    }

    init {
        client.roundTripListener = sshStateManager::setRoundTripTime
        if (moshUdpEngine != null) {
            moshUdpEngine.setFrameLock(client::withFrameLock)
            moshUdpEngine.setRttListener(client::recordMoshRoundTrip)
            moshUdpEngine.setServerStopper { id, processes -> stopMoshServersChecked(id, processes) }
            moshUdpEngine.setHostOperations(moshHostOperations)
            client.moshControlSink = moshUdpEngine
        }
    }

    override suspend fun authenticate(machine: HostMachine, route: ResolvedSshRoute): SshAuthResult =
        authenticate(machine, route, mayRetryAfterGrant = true)

    /**
     * Reconnects only the SSH control lane of a Mosh [machine] over [route] (decision 6).
     *
     * Runs the user-authentication step of [authenticate] (asking for biometric unlock in the foreground only) and
     * opens a new SSH session without running [negotiateBackbone] or stopping Mosh sessions. When [allowUserPrompt]
     * is false (in the background), shows no prompt and returns [SshAuthResult.UserAuthRequired] with
     * [UserAuthOutcome.NoUi] for keys that need a prompt.
     */
    internal suspend fun reconnectControlLane(
        machine: HostMachine,
        route: ResolvedSshRoute,
        allowUserPrompt: Boolean = true,
    ): SshAuthResult {
        val guard = client.localNetworkGuard
        if (withContext(Dispatchers.IO) { guard.needsPermission(route.entryHost) }) {
            val hostPort = KnownHost.formatHostPort(route.entryHost, route.entryPort)
            return SshAuthResult.LocalNetworkBlocked(hostPort)
        }
        val keyAuth = machine.authMethod as? SshAuthMethod.KeystoreKey
        var promptOutcome: UserAuthOutcome? = null
        if (keyAuth != null) {
            val keyUserAuth = withContext(Dispatchers.IO) { keystoreKeyManager.storedKeyUserAuth(keyAuth.keyAlias) }
            if (keyUserAuth == KeyUserAuth.EachSign) {
                return SshAuthResult.UserAuthRequired(keyAuth.keyAlias, keyNeedsUserForEachSign = true)
            }
            val needsPrompt = keyUserAuth == KeyUserAuth.TimeBound ||
                (keyUserAuth == KeyUserAuth.Unknown && keyAuth.requireBiometric)
            if (needsPrompt) {
                if (!allowUserPrompt) {
                    return SshAuthResult.UserAuthRequired(keyAuth.keyAlias, UserAuthOutcome.NoUi)
                }
                val outcome = sshStateManager.requestUserAuth(
                    machineId = machine.id,
                    machineName = machine.name.ifBlank { machine.displayAddress },
                    keyAlias = keyAuth.keyAlias,
                    timeoutMs = USER_AUTH_TIMEOUT_MS,
                )
                if (outcome != UserAuthOutcome.Confirmed) {
                    return SshAuthResult.UserAuthRequired(keyAuth.keyAlias, outcome)
                }
                promptOutcome = outcome
            }
        }
        return when (val result = client.reconnectAttempt(machine, route, allowUserPrompt = allowUserPrompt)) {
            is SshAuthResult.UserAuthRequired ->
                result.copy(
                    keyAlias = result.keyAlias ?: keyAuth?.keyAlias,
                    promptOutcome = result.promptOutcome ?: promptOutcome,
                )

            else -> result
        }
    }

    /**
     * Does the login steps of [authenticate]. When [mayRetryAfterGrant] is true and the connect to a private address
     * times out, the function asks for the local network permission. After a grant, it does all steps one more time.
     * This includes the key prompt, because a time-bound key signs only for a short time after its prompt.
     */
    private suspend fun authenticate(
        machine: HostMachine,
        route: ResolvedSshRoute,
        mayRetryAfterGrant: Boolean,
    ): SshAuthResult {
        // A connection that Android stops cannot use the key, so check the network before the key prompt.
        localNetworkBlock(machine, route)?.let { return it }
        val keyAuth = machine.authMethod as? SshAuthMethod.KeystoreKey
        var promptOutcome: UserAuthOutcome? = null
        if (keyAuth != null) {
            val keyUserAuth = withContext(Dispatchers.IO) { keystoreKeyManager.storedKeyUserAuth(keyAuth.keyAlias) }
            if (keyUserAuth == KeyUserAuth.EachSign) {
                // No prompt can unlock this key, so do not show one. The app opens no connection.
                return SshAuthResult.UserAuthRequired(keyAuth.keyAlias, keyNeedsUserForEachSign = true)
            }
            // The stored key decides. When the key store does not tell, the machine setting decides. A missing key
            // gets no prompt: the login then gives KeyMissing.
            val needsPrompt = keyUserAuth == KeyUserAuth.TimeBound ||
                (keyUserAuth == KeyUserAuth.Unknown && keyAuth.requireBiometric)
            if (needsPrompt) {
                val outcome = sshStateManager.requestUserAuth(
                    machineId = machine.id,
                    machineName = machine.name.ifBlank { machine.displayAddress },
                    keyAlias = keyAuth.keyAlias,
                    timeoutMs = USER_AUTH_TIMEOUT_MS,
                )
                if (outcome != UserAuthOutcome.Confirmed) {
                    // The key stays locked, so the login cannot sign. The app opens no connection.
                    return SshAuthResult.UserAuthRequired(keyAuth.keyAlias, outcome)
                }
                promptOutcome = outcome
            }
        }
        val result = connectAndVerify(machine, route, keyAuth, promptOutcome)
        // A connect to a private address can time out because Android stops it. Ask, and try one more time.
        if (mayRetryAfterGrant && result is SshAuthResult.LocalNetworkBlocked && result.timedOut) {
            return when (askForLocalNetwork(machine, result.hostPort, timedOut = true)) {
                LocalNetworkOutcome.Granted -> authenticate(machine, route, mayRetryAfterGrant = false)
                LocalNetworkOutcome.Disconnected -> result.copy(disconnected = true)
                else -> result
            }
        }
        return result
    }

    /** Opens the session of [machine] over [route], and returns the kind of the result. */
    private suspend fun connectAndVerify(
        machine: HostMachine,
        route: ResolvedSshRoute,
        keyAuth: SshAuthMethod.KeystoreKey?,
        promptOutcome: UserAuthOutcome?,
    ): SshAuthResult =
        client.connectAndVerify(machine, route).fold(
            onSuccess = { SshAuthResult.Success },
            onFailure = { error ->
                when (val result = toAuthResult(error)) {
                    is SshAuthResult.UserAuthRequired ->
                        result.copy(keyAlias = result.keyAlias ?: keyAuth?.keyAlias, promptOutcome = promptOutcome)
                    else -> result
                }
            },
        )

    /**
     * Asks the user for the local network permission when the first host of [route] needs it. Returns
     * [SshAuthResult.LocalNetworkBlocked] when the app does not get the permission, or null when the login can
     * continue.
     */
    private suspend fun localNetworkBlock(machine: HostMachine, route: ResolvedSshRoute): SshAuthResult? {
        val guard = client.localNetworkGuard
        if (!withContext(Dispatchers.IO) { guard.needsPermission(route.entryHost) }) return null
        val hostPort = KnownHost.formatHostPort(route.entryHost, route.entryPort)
        val outcome = askForLocalNetwork(machine, hostPort)
        return when (outcome) {
            LocalNetworkOutcome.Granted -> null
            LocalNetworkOutcome.Disconnected -> SshAuthResult.LocalNetworkBlocked(hostPort, disconnected = true)
            else -> SshAuthResult.LocalNetworkBlocked(hostPort)
        }
    }

    /**
     * Asks the user for the local network permission for [hostPort] of [machine], and writes the answer to the log.
     * [timedOut] is true after a connect timeout to a private address. See [LocalNetworkRequest.timedOut].
     */
    private suspend fun askForLocalNetwork(
        machine: HostMachine,
        hostPort: String,
        timedOut: Boolean = false,
    ): LocalNetworkOutcome {
        val outcome = localNetworkAccess.request(machine.id, hostPort, LOCAL_NETWORK_TIMEOUT, timedOut)
        client.recordTransport(machine.id, "The request for the local network permission for $hostPort: $outcome")
        return outcome
    }

    /**
     * Negotiates the transport backbone for [machine] over [route] (decision 6).
     *
     * When [FeatureFlags.moshTransport] is false, keeps the existing SSH endpoint path and fallback reason.
     * When [FeatureFlags.moshTransport] is true, runs steps 1 to 11 of decision 6:
     * - skips Mosh for [TransportMode.SshEndpointOnly] or when [machine] is not the shown machine;
     * - enforces the ProxyJump bastion rule, the Target SDK 37 local network check, and the 10-minute UDP failure
     *   memory keyed by network key and peer IP;
     * - checks Unix OS, `mosh-server`, and `herdr --version` (>= 0.9.0) in one batch;
     * - reads `herdr api snapshot`, starts per-pane `mosh-server` processes with the gate, connects to the SSH socket
     *   peer IP, and runs the attach check;
     * - returns [ActiveBackbone.MoshUdp] only when at least one pane decrypts a reply and passes the attach check;
     * - stops servers by PID and stores the UDP failure on a 3 s timeout, returning null for [TransportMode.MoshOnly].
     */
    private sealed interface MoshAttachAttempt {
        data class Attached(val backbone: ActiveBackbone.MoshUdp) : MoshAttachAttempt
        data class Fallback(val reason: String) : MoshAttachAttempt
        data object Aborted : MoshAttachAttempt
    }

    override suspend fun negotiateBackbone(machine: HostMachine, route: ResolvedSshRoute): ActiveBackbone? {
        lastBackboneFailureReasons.remove(machine.id)
        sshStateManager.setConnectionProgress(machine.id, ConnectionProgress.VerifyingUdpOrHello)

        if (!featureFlags.moshTransport) {
            val hasMoshServer = machine.transportMode != TransportMode.SshEndpointOnly &&
                client.checkMoshServerAvailable(machine, route)
            val reason = MoshSessionEngine.fallbackReasonFor(machine.transportMode, hasMoshServer)
            reason?.let { client.recordTransport(machine.id, it) }
            return ActiveBackbone.SshEndpoint(rttMs = ActiveBackbone.UNMEASURED_RTT_MS, fallbackReason = reason)
        }

        if (machine.transportMode == TransportMode.SshEndpointOnly) {
            return ActiveBackbone.SshEndpoint(rttMs = ActiveBackbone.UNMEASURED_RTT_MS, fallbackReason = null)
        }

        val engine = moshUdpEngine
            ?: return moshFallback(machine, MoshSessionEngine.NOT_AVAILABLE)

        // Decision 1: only the shown machine starts Mosh sessions and holds pane size locks.
        if (sshStateManager.shownMachineId.value != machine.id) {
            return ActiveBackbone.SshEndpoint(rttMs = ActiveBackbone.UNMEASURED_RTT_MS, fallbackReason = null)
        }

        return when (val attempt = attemptMoshAttach(machine, route, engine, requireConnected = false)) {
            is MoshAttachAttempt.Attached -> attempt.backbone
            is MoshAttachAttempt.Fallback -> moshFallback(machine, attempt.reason)
            MoshAttachAttempt.Aborted ->
                ActiveBackbone.SshEndpoint(rttMs = ActiveBackbone.UNMEASURED_RTT_MS, fallbackReason = null)
        }
    }

    override suspend fun attachMoshForShownMachine(
        machine: HostMachine,
        route: ResolvedSshRoute,
        isSurfaceActive: () -> Boolean,
    ): ActiveBackbone? {
        if (!featureFlags.moshTransport) return null
        if (machine.transportMode == TransportMode.SshEndpointOnly) return null
        val engine = moshUdpEngine ?: return null
        if (engine.hasMoshMachine(machine.id)) return null
        if (sshStateManager.shownMachineId.value != machine.id || !sshStateManager.isMachineConnected(machine.id)) {
            return null
        }
        if (!client.hasLiveSession(machine.id)) {
            client.triggerControlLaneReconnect(machine.id, SessionSupervisor.ReconnectTrigger.SshOperation)
            return null
        }
        return when (val attempt = attemptMoshAttach(machine, route, engine, requireConnected = true)) {
            is MoshAttachAttempt.Attached -> {
                if (!client.hasLazySupervisor(machine.id)) {
                    client.startLivePolling(
                        machine = machine,
                        route = route,
                        isSurfaceActive = isSurfaceActive,
                        lazyMode = true,
                        reconnectAttempt = { reconnectControlLane(machine, route, allowUserPrompt = isSurfaceActive()) },
                        lossHoldDelay = lossHoldDelay,
                        networkSettleDelay = networkSettleDelay,
                        networkSettleCap = networkSettleCap,
                    )
                }
                attempt.backbone
            }

            is MoshAttachAttempt.Fallback -> {
                client.recordTransport(machine.id, attempt.reason)
                ActiveBackbone.SshEndpoint(
                    rttMs = ActiveBackbone.UNMEASURED_RTT_MS,
                    fallbackReason = attempt.reason,
                )
            }

            MoshAttachAttempt.Aborted -> null
        }
    }

    private suspend fun attemptMoshAttach(
        machine: HostMachine,
        route: ResolvedSshRoute,
        engine: MoshUdpEngine,
        requireConnected: Boolean,
    ): MoshAttachAttempt {
        if (route.viaBastion) {
            return MoshAttachAttempt.Fallback(MoshBootstrap.BASTION_UNSUPPORTED_REASON)
        }

        val peerIp = client.peerIpAddress(machine.id)
            ?: return MoshAttachAttempt.Fallback("Could not resolve the SSH peer IP address for Mosh")

        val localNetworkBlocked = withContext(Dispatchers.IO) {
            try {
                client.localNetworkGuard.requireAccess(InetAddress.getByName(peerIp), peerIp)
                false
            } catch (_: LocalNetworkPermissionException) {
                true
            }
        }
        if (localNetworkBlocked) {
            return MoshAttachAttempt.Fallback(LOCAL_NETWORK_OFF_REASON)
        }

        val networkKey = resolveNetworkKey()
        lookupUdpFailure(networkKey, peerIp)?.let { storedReason ->
            return MoshAttachAttempt.Fallback(storedReason)
        }

        when (val preflight = moshBootstrap.checkHostSupport(machine, route)) {
            is MoshPreflightResult.Unsupported -> return MoshAttachAttempt.Fallback(preflight.reason)
            is MoshPreflightResult.Ready -> {
                client.setHostSupportsApiBridge(machine.id, preflight.herdrVersion > HerdrVersion(0, 9, 0))
            }
        }

        val snapshotInfo = client.fetchSnapshotForMosh(machine, route)
            ?: return MoshAttachAttempt.Fallback(MOSH_ATTACH_FAILED_REASON)

        val paneRects = MoshSurfaceComposer.paneRects(
            snapshot = snapshotInfo.snapshot,
            layout = snapshotInfo.layout,
            viewportCols = snapshotInfo.viewportSize?.first,
            viewportRows = snapshotInfo.viewportSize?.second,
        )
        val targets = paneRects.mapNotNull { (paneId, rect) ->
            val terminalId = snapshotInfo.snapshot.panes
                .firstOrNull { pane -> pane.paneId == paneId }
                ?.terminalId
                ?.takeIf { id -> id.isNotBlank() }
                ?: return@mapNotNull null
            MoshPaneTarget(
                paneId = paneId,
                terminalId = terminalId,
                columns = rect.width.toInt().coerceAtLeast(1),
                rows = rect.height.toInt().coerceAtLeast(1),
            )
        }
        if (targets.isEmpty()) {
            return MoshAttachAttempt.Fallback(MOSH_ATTACH_FAILED_REASON)
        }

        machineRoutes[machine.id] = machine to route
        val installId = resolveInstallId()
        val batch = moshBootstrap.bootstrapPanes(
            machine = machine,
            route = route,
            peerIp = peerIp,
            panes = targets,
            installId = installId,
            stopAllExisting = true,
            scope = engine.sessionScope,
            socketBinder = effectiveSocketBinder,
            portFactory = moshPortFactory,
        )

        if (batch.udpBlockedReason != null) {
            recordUdpFailure(networkKey, peerIp, batch.udpBlockedReason)
            return MoshAttachAttempt.Fallback(batch.udpBlockedReason)
        }

        val attached = batch.paneResults.values.filterIsInstance<MoshPaneAttachResult.Attached>()
        val paneMarks = LinkedHashMap<String, MoshPaneMarkInfo>(batch.paneResults.size)
        for ((paneId, outcome) in batch.paneResults) {
            paneMarks[paneId] = when (outcome) {
                is MoshPaneAttachResult.Attached -> MoshPaneMarkInfo(MoshPaneMark.Mosh)
                is MoshPaneAttachResult.InUseElsewhere ->
                    MoshPaneMarkInfo(MoshPaneMark.InUseElsewhere, reason = outcome.reason)
                is MoshPaneAttachResult.OverLimit -> MoshPaneMarkInfo(MoshPaneMark.OverLimit)
                is MoshPaneAttachResult.UdpBlocked ->
                    MoshPaneMarkInfo(MoshPaneMark.UdpBlocked, reason = outcome.reason)
                is MoshPaneAttachResult.Failed -> MoshPaneMarkInfo(MoshPaneMark.Failed, reason = outcome.reason)
            }
        }

        if (attached.isEmpty()) {
            return MoshAttachAttempt.Fallback(MOSH_ATTACH_FAILED_REASON)
        }

        if (sshStateManager.shownMachineId.value != machine.id ||
            (requireConnected && !sshStateManager.isMachineConnected(machine.id))
        ) {
            for (item in attached) {
                item.connection.close()
            }
            stopMoshServersChecked(
                machine.id,
                attached.map { item -> MoshServerProcess(item.terminalId, item.pid) },
            )
            return MoshAttachAttempt.Aborted
        }

        // Backbone changes to MoshUdp: reset the shared RTT meter before seeding Mosh RTT samples.
        client.resetRoundTrip(machine.id)
        val firstRttMs = attached
            .mapNotNull { item -> item.firstRttMs }
            .minOrNull()
            ?.toInt()
            ?.coerceAtLeast(1)
            ?: ActiveBackbone.UNMEASURED_RTT_MS

        engine.attachMachine(
            machineId = machine.id,
            snapshot = snapshotInfo.snapshot,
            layout = snapshotInfo.layout,
            paneScrolls = snapshotInfo.paneScrolls,
            viewportSize = snapshotInfo.viewportSize,
            attachedSessions = attached,
            paneMarks = paneMarks,
            transportMode = machine.transportMode,
        )

        return MoshAttachAttempt.Attached(
            ActiveBackbone.MoshUdp(
                udpPort = attached.first().udpPort,
                rttMs = firstRttMs,
                localEchoEnabled = false,
                roamedCount = 0,
                sessionCount = attached.size,
            ),
        )
    }

    override fun lastBackboneFailureReason(machineId: String): String? =
        lastBackboneFailureReasons[machineId]

    private fun moshFallback(machine: HostMachine, reason: String): ActiveBackbone? {
        client.recordTransport(machine.id, reason)
        if (machine.transportMode == TransportMode.MoshOnly) {
            lastBackboneFailureReasons[machine.id] = reason
            return null
        }
        return ActiveBackbone.SshEndpoint(
            rttMs = ActiveBackbone.UNMEASURED_RTT_MS,
            fallbackReason = reason,
        )
    }

    private fun lookupUdpFailure(networkKey: String, hostIp: String): String? {
        val key = UdpFailureKey(networkKey, hostIp)
        val entry = udpFailureMemory[key] ?: return null
        if (entry.recordedAt.elapsedNow() >= UDP_FAILURE_MEMORY_TTL) {
            udpFailureMemory.remove(key, entry)
            return null
        }
        return entry.reason
    }

    private fun recordUdpFailure(networkKey: String, hostIp: String, reason: String) {
        udpFailureMemory[UdpFailureKey(networkKey, hostIp)] = UdpFailureEntry(
            reason = reason,
            recordedAt = timeSource.markNow(),
        )
    }

    private suspend fun resolveInstallId(): String =
        moshInstallIdProvider?.invoke()
            ?: machineStore?.awaitInstallId()
            ?: fallbackInstallId

    private suspend fun stopMoshServersChecked(machineId: String, processes: List<MoshServerProcess>): Boolean {
        if (processes.isEmpty()) return true
        val (machine, route) = machineRoutes[machineId] ?: return false
        if (!client.hasLiveSession(machineId)) return false
        val installId = resolveInstallId()
        val result = withTimeoutOrNull(STOP_SERVERS_TIMEOUT) {
            moshBootstrap.stopServersChecked(
                machine = machine,
                route = route,
                processes = processes,
                installId = installId,
            )
        }
        return result?.succeeded == true
    }

    override suspend fun openSurface(
        machine: HostMachine,
        route: ResolvedSshRoute,
        backbone: ActiveBackbone,
        isSurfaceActive: () -> Boolean,
    ) {
        client.refreshSnapshotAndSurface(machine, route)
        val useLazyControl = backbone is ActiveBackbone.MoshUdp || moshUdpEngine?.hasMoshMachine(machine.id) == true
        if (useLazyControl) {
            client.startLivePolling(
                machine = machine,
                route = route,
                isSurfaceActive = isSurfaceActive,
                lazyMode = true,
                reconnectAttempt = { reconnectControlLane(machine, route, allowUserPrompt = isSurfaceActive()) },
                lossHoldDelay = lossHoldDelay,
                networkSettleDelay = networkSettleDelay,
                networkSettleCap = networkSettleCap,
            )
        } else {
            client.startLivePolling(machine, route, isSurfaceActive)
        }
    }

    override suspend fun sendEndpointCommand(
        machine: HostMachine,
        route: ResolvedSshRoute,
        request: ClientShellEndpointRequest,
        isMoshActive: Boolean,
    ): String? = client.executeEndpointRpc(machine, route, request)

    override suspend fun submitPrompt(
        machine: HostMachine,
        route: ResolvedSshRoute,
        paneId: String,
        text: String,
        isMoshActive: Boolean,
    ): String? = client.submitPrompt(machine, route, paneId, text)

    override suspend fun sendInput(
        machine: HostMachine,
        route: ResolvedSshRoute,
        paneId: String,
        event: ClientPaneInputEvent,
    ): Boolean = client.sendPaneInput(machine, route, paneId, event)

    override fun resize(machineId: String, cols: UShort, rows: UShort) {
        client.resizeViewport(machineId, cols, rows)
    }

    override fun <T> withFrameLock(machineId: String, block: () -> T): T = client.withFrameLock(machineId, block)

    override fun disconnect(machineId: String) {
        moshUdpEngine?.closeLocalSessions(machineId)
        machineRoutes.remove(machineId)
        lastBackboneFailureReasons.remove(machineId)
        client.disconnect(machineId)
    }

    override fun setSessionEvents(events: SessionEvents) {
        client.sessionEvents = events
    }

    override suspend fun checkLiveness(machineId: String, timeout: Duration): LivenessResult =
        client.checkLiveness(machineId, timeout)

    override fun reconnectNow(machineId: String, deadSessionId: Long?) {
        client.reconnectNow(machineId, deadSessionId)
    }

    override fun closeSockets(machineId: String) {
        client.closeSockets(machineId)
    }

    override suspend fun refreshSurface(machine: HostMachine, route: ResolvedSshRoute) {
        client.refreshSnapshotAndSurface(machine, route)
    }

    override fun releaseControlLane(machineId: String, stopSupervisor: Boolean) {
        client.releaseControlLane(machineId, stopSupervisor = stopSupervisor)
    }

    override fun onControlLaneNetworkChanged(machineId: String): Boolean {
        if (client.onControlLaneNetworkChanged(machineId)) return true
        return moshUdpEngine?.hasMoshMachine(machineId) == true
    }

    override fun onControlLaneForegroundChanged(machineId: String, active: Boolean): Boolean {
        if (client.hasLazySupervisor(machineId)) {
            return client.onControlLaneForegroundChanged(machineId, active)
        }
        if (moshUdpEngine?.hasMoshMachine(machineId) == true) {
            // A Stopped control lane does not start an attempt or liveness check on a foreground move.
            return false
        }
        return active
    }

    override fun onControlLaneLivenessFailed(machineId: String, deadSessionId: Long?) {
        client.onControlLaneLivenessFailed(machineId, deadSessionId)
    }

    override fun retryControlLane(machineId: String) {
        client.triggerControlLaneReconnect(machineId, SessionSupervisor.ReconnectTrigger.UserOrForeground)
    }

    override fun triggerControlLaneForOperation(machineId: String) {
        client.triggerControlLaneReconnect(machineId, SessionSupervisor.ReconnectTrigger.SshOperation)
    }

    override fun controlLaneSshState(machineId: String): SshLaneState =
        client.controlLaneSshState(machineId)

    internal companion object {
        /** The default network key when no Android network handle is provided. */
        const val DEFAULT_NETWORK_KEY: String = "default"

        /** The duration that UDP failure memory suppresses Mosh retries for a network and host IP (decision 6). */
        val UDP_FAILURE_MEMORY_TTL: Duration = 10.minutes

        /** The reason text when UDP works but no pane passes the attach check (decision 6 step 9). */
        const val MOSH_ATTACH_FAILED_REASON: String = "Mosh attach failed"

        /** The reason text when Target SDK 37 local network permission is off for the Mosh UDP socket (decision 6). */
        const val LOCAL_NETWORK_OFF_REASON: String = "Local network access is off"

        private val STOP_SERVERS_TIMEOUT: Duration = 8.seconds

        /** The maximum time that [authenticate] waits for the answer of the user to a user authentication prompt. */
        const val USER_AUTH_TIMEOUT_MS: Long = 60_000L

        /** The maximum time that [authenticate] waits for the answer of the user to the local network request. */
        val LOCAL_NETWORK_TIMEOUT: Duration = 60.seconds

        /**
         * The default time limit for the answers of the user to one prompt. It is shorter than the login time limit
         * of common SSH servers (120 seconds for OpenSSH), so that the server has not closed the connection yet.
         */
        val KEYBOARD_INTERACTIVE_TIMEOUT: Duration = 90.seconds

        /** JSch starts the message of a refused login with one of these texts. */
        private val AUTH_FAILURE_PREFIXES = listOf("Auth fail", "Auth cancel")

        /**
         * JSch starts the message of these errors with one of these texts. The connection or the session closed, but
         * the error has no [IOException] cause.
         */
        private val CLOSED_CONNECTION_PREFIXES = listOf(
            "connection is closed by foreign host",
            "channel is not opened.",
            "session is down",
        )

        /** The maximum number of causes that [toAuthResult] examines. */
        private const val MAX_CAUSE_DEPTH = 16

        /**
         * Maps a login [error] from JSch to its [SshAuthResult] kind. A rejected host key is its
         * [SshAuthResult.HostKeyRejected] kind. A [MissingKeyException] at any level of the cause chain is
         * [SshAuthResult.KeyMissing]. A [UserAuthRequiredException] or a [UserNotAuthenticatedException] at any
         * level of the cause chain is [SshAuthResult.UserAuthRequired]. A [UserInputException] at any level of the
         * cause chain gives its [UserInputException.result]. A [LocalNetworkPermissionException] at any level of the
         * cause chain is [SshAuthResult.LocalNetworkBlocked]. A [HardwareKeyException] at any level of the cause
         * chain is [SshAuthResult.Failed] with that exception. A refused login is [SshAuthResult.AuthFailed]. An
         * [IOException] at any level of the cause chain is [SshAuthResult.NetworkError]. A [JSchException] with a
         * message that starts with a text of [CLOSED_CONNECTION_PREFIXES] is also [SshAuthResult.NetworkError]. Only
         * the message of [error] counts, because a cause with that text can be in an error that tells a different
         * kind, for example a channel that the bastion refuses ([BastionChannelProxy.openFailure]). All other errors
         * are [SshAuthResult.Failed].
         */
        fun toAuthResult(error: Throwable): SshAuthResult {
            val message = error.message.orEmpty()
            val causes = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
            val missingKey = causes.filterIsInstance<MissingKeyException>().firstOrNull()
            val userAuth = causes.firstOrNull { it is UserAuthRequiredException || it is UserNotAuthenticatedException }
            val userInput = causes.filterIsInstance<UserInputException>().firstOrNull()
            val localNetwork = causes.filterIsInstance<LocalNetworkPermissionException>().firstOrNull()
            val hardwareKey = causes.filterIsInstance<HardwareKeyException>().firstOrNull()
            return when {
                error is HostKeyRejectedException -> error.rejection

                missingKey != null -> SshAuthResult.KeyMissing(missingKey.keyAlias)

                userAuth != null -> SshAuthResult.UserAuthRequired((userAuth as? UserAuthRequiredException)?.keyAlias)

                userInput != null -> userInput.result

                localNetwork != null -> SshAuthResult.LocalNetworkBlocked(localNetwork.hostPort, localNetwork.timedOut)

                // Only the user can fix a security key error, so it is not a NetworkError, also with an IOException.
                hardwareKey != null -> SshAuthResult.Failed(hardwareKey)

                error is JSchException && AUTH_FAILURE_PREFIXES.any { message.startsWith(it) } ->
                    SshAuthResult.AuthFailed(message)

                error is JSchException && CLOSED_CONNECTION_PREFIXES.any { message.startsWith(it) } ->
                    SshAuthResult.NetworkError(error)

                causes.any { it is IOException } -> SshAuthResult.NetworkError(error)

                else -> SshAuthResult.Failed(error)
            }
        }
    }
}
