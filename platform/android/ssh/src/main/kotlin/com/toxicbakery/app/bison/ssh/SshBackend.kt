package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import kotlin.time.Duration
import kotlinx.coroutines.delay

/**
 * Does the work of [SshTransportManager] that uses the connection to a machine.
 *
 * [SshTransportManager] keeps the connection state, the surface lease, and the prompt queue. It calls the
 * backend for each connection step. [RealSshBackend] is the only backend in release builds. Debug builds
 * also have a simulated backend for the machines that the fake server made.
 *
 * A backend with sessions that can close, such as [RealSshBackend], reconnects on its own. It sends the events of
 * its reconnect loop to the [SessionEvents] of [setSessionEvents]. The default functions of the reconnect part
 * apply to a backend with no network connection: it has no loop, and its session is always live.
 */
interface SshBackend {

    /**
     * Logs in to [machine] over [route]. Returns [SshAuthResult.Success], or the kind of the failure.
     */
    suspend fun authenticate(machine: HostMachine, route: ResolvedSshRoute): SshAuthResult

    /**
     * Selects the backbone for [machine]. Returns [ActiveBackbone.MoshUdp] when Mosh is enabled and at least one pane
     * passes the UDP handshake and attach check, or [ActiveBackbone.SshEndpoint] otherwise. Returns null when no
     * backbone that [HostMachine.transportMode] permits is available.
     */
    suspend fun negotiateBackbone(machine: HostMachine, route: ResolvedSshRoute): ActiveBackbone?

    /**
     * Attaches Mosh sessions again for a connected [machine] that becomes the shown machine.
     *
     * This method checks feature flags, transport mode, bastion rules, local network access, and UDP failure memory.
     * It returns [ActiveBackbone.MoshUdp] when Mosh attaches. It returns [ActiveBackbone.SshEndpoint] with the
     * fallback reason when Mosh cannot start. It returns null when no backbone change applies.
     */
    suspend fun attachMoshForShownMachine(
        machine: HostMachine,
        route: ResolvedSshRoute,
        isSurfaceActive: () -> Boolean,
    ): ActiveBackbone? = null

    /**
     * Returns the failure reason from the last [negotiateBackbone] call of [machineId] that returned null, or null.
     */
    fun lastBackboneFailureReason(machineId: String): String? = null

    /**
     * Publishes the first snapshot and surface of [machine] and starts the updates that follow.
     * The backend sends surface updates only while [isSurfaceActive] returns true.
     */
    suspend fun openSurface(
        machine: HostMachine,
        route: ResolvedSshRoute,
        backbone: ActiveBackbone,
        isSurfaceActive: () -> Boolean,
    )

    /**
     * Sends the Herdr RPC [request] to [machine]. [isMoshActive] is true when the backbone is Mosh UDP.
     * Returns the response from the machine, or null when the backend has no response. A backend that returns null
     * after an error writes the cause to the debug log.
     */
    suspend fun sendEndpointCommand(
        machine: HostMachine,
        route: ResolvedSshRoute,
        request: ClientShellEndpointRequest,
        isMoshActive: Boolean,
    ): String?

    /**
     * Sends [text] to [paneId] on [machine] as one paste, and then sends `Enter` in a separate request (issue #68).
     * The `Enter` request goes at least [PromptSubmission.ENTER_DELAY] after Herdr accepted the paste. No `Enter`
     * request goes out after a refused paste or no answer. Returns the last answer, or null when the backend gave no
     * answer.
     *
     * The default implementation sends both requests with [sendEndpointCommand] and waits on the client. A backend
     * with an input lane overrides this function to keep the input order.
     */
    suspend fun submitPrompt(
        machine: HostMachine,
        route: ResolvedSshRoute,
        paneId: String,
        text: String,
        isMoshActive: Boolean,
    ): String? {
        val pasteRequest = PromptSubmission.pasteRequest(paneId = paneId, text = text)
        val pasteAnswer = sendEndpointCommand(
            machine = machine,
            route = route,
            request = pasteRequest,
            isMoshActive = isMoshActive,
        )
        if (!PromptSubmission.accepted(pasteRequest, pasteAnswer)) return pasteAnswer
        delay(PromptSubmission.ENTER_DELAY)
        return sendEndpointCommand(
            machine = machine,
            route = route,
            request = PromptSubmission.enterRequest(paneId = paneId),
            isMoshActive = isMoshActive,
        )
    }

    /**
     * Sends one input [event] to [paneId] on [machine]. Returns false when the backend did not send it.
     */
    suspend fun sendInput(
        machine: HostMachine,
        route: ResolvedSshRoute,
        paneId: String,
        event: ClientPaneInputEvent,
    ): Boolean

    /**
     * Changes the terminal viewport of [machineId] to [cols] x [rows].
     */
    fun resize(machineId: String, cols: UShort, rows: UShort)

    /**
     * Closes the session of [machineId] and releases its resources.
     */
    fun disconnect(machineId: String)

    /** Sets the receiver of the events of the reconnect loop. The default backend has no loop and sends no events. */
    fun setSessionEvents(events: SessionEvents) = Unit

    /**
     * Returns [LivenessResult.Live] when the session of [machineId] replies in [timeout]. Returns
     * [LivenessResult.Dead] when it does not reply, or when the machine has no open session. The default backend has
     * no network connection, so its session is always live.
     */
    suspend fun checkLiveness(machineId: String, timeout: Duration): LivenessResult = LivenessResult.Live

    /**
     * Starts a reconnect attempt for [machineId] now, with no delay. [deadSessionId] is the session of a failed
     * liveness check ([LivenessResult.Dead.sessionId]). When a different session is live, the reconnect loop opened
     * it after the check, and the backend keeps it. The default backend does nothing.
     */
    fun reconnectNow(machineId: String, deadSessionId: Long?) = Unit

    /**
     * Closes the network sockets of [machineId] after the device lost its network. Thus no attempt waits for a TCP
     * timeout on the old network. The reconnect loop then makes no attempt until [reconnectNow], because an attempt
     * with no network fails. The default backend does nothing.
     */
    fun closeSockets(machineId: String) = Unit

    /** Reads the snapshot and the surface of [machine] again, for example after a reconnect. */
    suspend fun refreshSurface(machine: HostMachine, route: ResolvedSshRoute) = Unit

    /**
     * Runs [block] in the frame lock of [machineId]. In [block], the caller reads the frame of the machine from the
     * surface bus and publishes a changed copy. Thus a frame of the backend cannot occur between these two steps. The
     * default backend has no lock, and runs [block] at once. Returns the result of [block].
     */
    fun <T> withFrameLock(machineId: String, block: () -> T): T = block()

    /**
     * Releases only the SSH control lane of [machineId], and keeps its Mosh sessions open (decision 6). When
     * [stopSupervisor] is true (for example on a `Stopped`-class cause), this also stops the supervisor and poll
     * loop. When false (for `NeedsLogin` or `Failed`), the supervisor stays so a tap on the mark or a foreground move
     * can start an attempt.
     */
    fun releaseControlLane(machineId: String, stopSupervisor: Boolean = false) = Unit

    /**
     * Tells a lazy control-lane supervisor of [machineId] that the default network became available or changed its
     * properties. Returns true when a lazy supervisor owns the machine (so the caller does not run an immediate
     * liveness check), and false otherwise.
     */
    fun onControlLaneNetworkChanged(machineId: String): Boolean = false

    /**
     * Tells a lazy control-lane supervisor of [machineId] that the app moved to the foreground ([active] = true) or
     * to the background ([active] = false). Returns true when [active] is true and the caller must run the foreground
     * liveness check once (state is `Live`, or no lazy supervisor exists).
     */
    fun onControlLaneForegroundChanged(machineId: String, active: Boolean): Boolean = active

    /**
     * Tells a lazy control-lane supervisor of [machineId] that a foreground liveness check failed in `Live`. Moves
     * the supervisor to `LossHold` in the foreground, or `Dormant` in the background.
     */
    fun onControlLaneLivenessFailed(machineId: String, deadSessionId: Long?) = reconnectNow(machineId, deadSessionId)

    /**
     * Starts a control-lane reconnect for [machineId] on a tap on the mark. Starts an attempt from `Dormant`,
     * `LossHold`, `NetworkSettle`, `NeedsLogin`, or `Failed`. Does nothing in `Stopped`.
     */
    fun retryControlLane(machineId: String) = Unit

    /**
     * Triggers a control-lane reconnect for [machineId] for an SSH-only operation (from `Dormant`, `LossHold`, or
     * `NetworkSettle`; does nothing in `NeedsLogin`, `Failed`, or `Stopped`).
     */
    fun triggerControlLaneForOperation(machineId: String) = Unit

    /**
     * Returns the current [SshLaneState] of the control lane of [machineId], or null when this backend has no
     * control-lane supervisor for it.
     */
    fun controlLaneSshState(machineId: String): SshLaneState? = null
}
