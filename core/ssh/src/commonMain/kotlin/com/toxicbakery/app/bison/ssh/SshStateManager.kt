package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.RoamingStatus
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/**
 * Optimistically queued prompt waiting to be flushed once a roaming SSH stream acknowledges.
 */
@Serializable
data class QueuedPrompt(
    val id: String,
    val machineId: String,
    val paneId: String,
    val agentName: String? = null,
    val prompt: String,
    val enqueuedAtEpochMs: Long = 0L,
)

/**
 * Reactive transport state holder for all configured/connected Herdr machines.
 *
 * All state mutations use thread-safe [MutableStateFlow.update] CAS blocks.
 */
class SshStateManager {

    private val _connectedMachines = MutableStateFlow<Set<String>>(emptySet())
    val connectedMachines: StateFlow<Set<String>> = _connectedMachines.asStateFlow()

    private val _activeTransportBackbone = MutableStateFlow<Map<String, ActiveBackbone>>(emptyMap())
    val activeTransportBackbone: StateFlow<Map<String, ActiveBackbone>> = _activeTransportBackbone.asStateFlow()

    private val _connectionProgress = MutableStateFlow<Map<String, ConnectionProgress>>(emptyMap())
    val connectionProgress: StateFlow<Map<String, ConnectionProgress>> = _connectionProgress.asStateFlow()

    private val _failedConnectSteps = MutableStateFlow<Map<String, ConnectionProgress>>(emptyMap())

    /**
     * The connect step that failed, by machine id, for each machine whose [connectionProgress] is
     * [ConnectionProgress.Failed]. A machine has no entry when its connect stopped before the first step. The next
     * connect step, a connection, or a disconnect removes the entry.
     */
    val failedConnectSteps: StateFlow<Map<String, ConnectionProgress>> = _failedConnectSteps.asStateFlow()

    /** The last connect step of the connect attempt of each machine. See [recordConnectStep]. */
    private val lastConnectSteps = MutableStateFlow<Map<String, ConnectionProgress>>(emptyMap())

    private val _roamingState = MutableStateFlow<Map<String, RoamingStatus>>(emptyMap())
    val roamingState: StateFlow<Map<String, RoamingStatus>> = _roamingState.asStateFlow()

    private val _hardwareKeyTouchPrompt = MutableStateFlow<SshRequest.PromptHardwareKeyTouch?>(null)
    val hardwareKeyTouchPrompt: StateFlow<SshRequest.PromptHardwareKeyTouch?> = _hardwareKeyTouchPrompt.asStateFlow()

    private val _userAuthCancelCounts = MutableStateFlow(UserAuthCancelCounts())

    /**
     * The number of [cancelUserAuth] calls of each machine and of [cancelAllUserAuth] calls. A login takes the count
     * of its machine ([UserAuthCancelCounts.of]) at its start. When the count changes later, the user cancelled the
     * login, also when the login did not ask anything yet. A [HardwareKeySigner] call then stops.
     */
    val userAuthCancelCounts: StateFlow<UserAuthCancelCounts> = _userAuthCancelCounts.asStateFlow()

    /** The cancel marks of the connect requests that wait for their login. See [markConnectRequest]. */
    private val _connectCancelMarks = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val _hostKeyPrompts = MutableStateFlow<Map<String, HostKeyPrompt>>(emptyMap())

    /** The open host key decisions, by machine id. See [HostKeyPrompt]. */
    val hostKeyPrompts: StateFlow<Map<String, HostKeyPrompt>> = _hostKeyPrompts.asStateFlow()

    private val _needsUser = MutableStateFlow<Map<String, NeedsUserCause>>(emptyMap())

    /**
     * The machines whose connection stopped until the user does an action, with the cause, by machine id.
     * See [NeedsUserCause].
     */
    val needsUser: StateFlow<Map<String, NeedsUserCause>> = _needsUser.asStateFlow()

    private val _userAuthPrompts = MutableStateFlow<List<UserAuthPrompt>>(emptyList())

    /** The open user authentication prompts, the oldest first. See [UserAuthPrompt] and [requestUserAuth]. */
    val userAuthPrompts: StateFlow<List<UserAuthPrompt>> = _userAuthPrompts.asStateFlow()

    private val _keyboardInteractivePrompts = MutableStateFlow<List<KeyboardInteractivePrompt>>(emptyList())

    /**
     * The open keyboard-interactive prompts, the oldest first. See [KeyboardInteractivePrompt] and
     * [requestKeyboardInteractive]. The UI shows them while [hostUserAuthPrompts] runs.
     */
    val keyboardInteractivePrompts: StateFlow<List<KeyboardInteractivePrompt>> =
        _keyboardInteractivePrompts.asStateFlow()

    /**
     * The number of callers that run [hostUserAuthPrompts] now. [requestUserAuth] and [requestKeyboardInteractive]
     * ask the user only while it is more than zero.
     */
    private val userAuthHosts = MutableStateFlow(0)

    private val _queuedPrompts = MutableStateFlow<Map<String, List<QueuedPrompt>>>(emptyMap())
    val queuedPrompts: StateFlow<Map<String, List<QueuedPrompt>>> = _queuedPrompts.asStateFlow()

    private val _moshMachineStates = MutableStateFlow<Map<String, MoshMachineState>>(emptyMap())

    /**
     * Per-machine Mosh transport state (control lane state, pane marks, and last authentic reply times), by machine ID.
     */
    val moshMachineStates: StateFlow<Map<String, MoshMachineState>> = _moshMachineStates.asStateFlow()

    private val _shownMachineId = MutableStateFlow<String?>(null)

    /**
     * The ID of the machine that the screen currently shows, or null when no machine terminal or connect screen is
     * visible. Only the shown machine starts and holds Mosh sessions (decision 1).
     */
    val shownMachineId: StateFlow<String?> = _shownMachineId.asStateFlow()

    private val _transportFeedback = MutableSharedFlow<TransportFeedback>(
        extraBufferCapacity = TRANSPORT_FEEDBACK_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Transient user-visible transport feedback from input queues and paste or prompt paths (decision 5, R7, R9).
     */
    val transportFeedback: SharedFlow<TransportFeedback> = _transportFeedback.asSharedFlow()

    fun isMachineConnected(machineId: String): Boolean =
        machineId in _connectedMachines.value

    fun markMachineConnected(
        machineId: String,
        backbone: ActiveBackbone,
    ) {
        _connectedMachines.update { it + machineId }
        _activeTransportBackbone.update { it + (machineId to backbone) }
        recordConnectStep(machineId, ConnectionProgress.Connected)
        _connectionProgress.update { it + (machineId to ConnectionProgress.Connected) }
        _roamingState.update { it + (machineId to RoamingStatus.Healthy) }
        _needsUser.update { it - machineId }
    }

    fun onMachineConnected(machineId: String, backbone: ActiveBackbone) {
        markMachineConnected(machineId, backbone)
    }

    fun markMachineDisconnected(machineId: String) {
        _connectedMachines.update { it - machineId }
        _activeTransportBackbone.update { it - machineId }
        recordConnectStep(machineId, ConnectionProgress.Idle)
        _connectionProgress.update { it + (machineId to ConnectionProgress.Idle) }
        _roamingState.update { it - machineId }
        _moshMachineStates.update { it - machineId }
    }

    /** Sets the Mosh transport state of [machineId] in [moshMachineStates]. */
    fun setMoshMachineState(machineId: String, state: MoshMachineState) {
        _moshMachineStates.update { it + (machineId to state) }
    }

    /** Updates the Mosh transport state of [machineId] atomically using [transform]. */
    fun updateMoshMachineState(machineId: String, transform: (MoshMachineState) -> MoshMachineState) {
        _moshMachineStates.update { current ->
            val existing = current[machineId] ?: MoshMachineState()
            current + (machineId to transform(existing))
        }
    }

    /** Removes the Mosh transport state of [machineId] from [moshMachineStates]. */
    fun clearMoshMachineState(machineId: String) {
        _moshMachineStates.update { it - machineId }
    }

    /** Sets [shownMachineId] to [machineId], or null when no machine screen is visible. */
    fun setShownMachine(machineId: String?) {
        _shownMachineId.value = machineId
    }

    /** Emits one transient [feedback] message for the terminal UI. */
    fun emitTransportFeedback(feedback: TransportFeedback) {
        _transportFeedback.tryEmit(feedback)
    }

    fun onMachineDisconnected(machineId: String) {
        markMachineDisconnected(machineId)
    }

    fun setBackbone(machineId: String, backbone: ActiveBackbone) {
        _activeTransportBackbone.update { it + (machineId to backbone) }
    }

    fun updateBackbone(machineId: String, backbone: ActiveBackbone) {
        setBackbone(machineId, backbone)
    }

    /**
     * Sets the round trip time of the backbone of [machineId] to [rttMs]. Returns true when the value changed.
     * Returns false when the machine has no backbone, or when its backbone has [rttMs] already. A machine that
     * disconnects at the same time does not get its backbone again.
     */
    fun setRoundTripTime(machineId: String, rttMs: Int): Boolean {
        while (true) {
            val current = _activeTransportBackbone.value
            val backbone = current[machineId] ?: return false
            if (backbone.rttMs == rttMs) return false
            val updated = when (backbone) {
                is ActiveBackbone.MoshUdp -> backbone.copy(rttMs = rttMs)
                is ActiveBackbone.SshEndpoint -> backbone.copy(rttMs = rttMs)
            }
            if (_activeTransportBackbone.compareAndSet(current, current + (machineId to updated))) return true
        }
    }

    fun setConnectionProgress(machineId: String, progress: ConnectionProgress) {
        // The failed step changes first, so that a reader of a failed progress finds its step.
        recordConnectStep(machineId, progress)
        _connectionProgress.update { it + (machineId to progress) }
    }

    /**
     * Keeps [failedConnectSteps] correct for the new [progress] of [machineId].
     *
     * A failed connect sets [ConnectionProgress.Idle] before [ConnectionProgress.Failed], because the transport
     * marks the machine disconnected first. Thus [connectionProgress] does not have the step that failed. This
     * function keeps the last connect step of the attempt, and a failure moves it into [failedConnectSteps].
     */
    private fun recordConnectStep(machineId: String, progress: ConnectionProgress) {
        when (progress) {
            ConnectionProgress.AuthenticatingSsh,
            ConnectionProgress.BootstrappingMoshOrBridge,
            ConnectionProgress.VerifyingUdpOrHello,
            ConnectionProgress.SyncingHerdrSnapshot,
            -> {
                lastConnectSteps.update { it + (machineId to progress) }
                _failedConnectSteps.update { it - machineId }
            }

            ConnectionProgress.Failed -> {
                var failedStep: ConnectionProgress? = null
                lastConnectSteps.update { steps ->
                    failedStep = steps[machineId]
                    steps - machineId
                }
                // A connect that stopped before its first step has no failed step.
                _failedConnectSteps.update { steps ->
                    failedStep?.let { steps + (machineId to it) } ?: (steps - machineId)
                }
            }

            ConnectionProgress.Connected -> {
                lastConnectSteps.update { it - machineId }
                _failedConnectSteps.update { it - machineId }
            }

            // The last connect step stays: a failed connect sets Idle before Failed.
            ConnectionProgress.Idle -> _failedConnectSteps.update { it - machineId }
        }
    }

    fun updateProgress(machineId: String, progress: ConnectionProgress) {
        setConnectionProgress(machineId, progress)
    }

    fun setRoamingStatus(machineId: String, status: RoamingStatus) {
        _roamingState.update { it + (machineId to status) }
    }

    fun updateRoamingStatus(machineId: String, status: RoamingStatus) {
        setRoamingStatus(machineId, status)
    }

    fun setHardwareKeyTouchPrompt(prompt: SshRequest.PromptHardwareKeyTouch?) {
        _hardwareKeyTouchPrompt.value = prompt
    }

    /**
     * Removes the open touch prompt. The UI calls it when the user closes the touch sheet. The [HardwareKeySigner]
     * call that put the prompt then stops with [HardwareKeyException.Reason.Cancelled].
     */
    fun dismissHardwareKeyTouchPrompt() {
        _hardwareKeyTouchPrompt.value = null
    }

    /**
     * Removes [prompt] when it is the open touch prompt. A different prompt stays. Two prompts are the same only
     * when they are the same instance.
     */
    fun dismissHardwareKeyTouchPrompt(prompt: SshRequest.PromptHardwareKeyTouch) {
        _hardwareKeyTouchPrompt.update { current -> if (current === prompt) null else current }
    }

    /** Puts [prompt] in [hostKeyPrompts]. It replaces the open prompt of the same machine. */
    fun setHostKeyPrompt(prompt: HostKeyPrompt) {
        _hostKeyPrompts.update { it + (prompt.machineId to prompt) }
    }

    /** Removes the open host key prompt of [machineId]. */
    fun clearHostKeyPrompt(machineId: String) {
        _hostKeyPrompts.update { it - machineId }
    }

    /** Puts [cause] in [needsUser] for [machineId]. It replaces the cause that the machine has. */
    fun setNeedsUser(machineId: String, cause: NeedsUserCause) {
        _needsUser.update { it + (machineId to cause) }
    }

    /** Removes the cause of [machineId] from [needsUser]. */
    fun clearNeedsUser(machineId: String) {
        _needsUser.update { it - machineId }
    }

    /**
     * Asks the user to confirm the identity for the key [keyAlias] of [machineId], and waits for the answer.
     * The UI shows [machineName].
     *
     * - When no UI runs [hostUserAuthPrompts], it returns [UserAuthOutcome.NoUi] at once and puts no prompt.
     * - When no answer comes in [timeoutMs], it returns [UserAuthOutcome.TimedOut] and removes the prompt.
     * - A new prompt for [machineId] cancels the open prompt of the same machine.
     */
    suspend fun requestUserAuth(
        machineId: String,
        machineName: String,
        keyAlias: String,
        timeoutMs: Long,
    ): UserAuthOutcome {
        if (userAuthHosts.value == 0) return UserAuthOutcome.NoUi
        val prompt = UserAuthPrompt(machineId = machineId, machineName = machineName, keyAlias = keyAlias)
        var replaced: List<UserAuthPrompt> = emptyList()
        _userAuthPrompts.update { current ->
            replaced = current.filter { it.machineId == machineId }
            current.filter { it.machineId != machineId } + prompt
        }
        replaced.forEach { answerUserAuth(it, UserAuthOutcome.Cancelled) }
        try {
            // The last UI can stop after the first check. Its stop cancels only the prompts that it can see.
            if (userAuthHosts.value == 0) return UserAuthOutcome.NoUi
            return withTimeoutOrNull(timeoutMs) { prompt.answer.await() } ?: UserAuthOutcome.TimedOut
        } finally {
            // A late answer from the UI has no effect.
            answerUserAuth(prompt, UserAuthOutcome.TimedOut)
        }
    }

    /**
     * Shows each open [UserAuthPrompt] with [show], one at a time, and gives the result of [show] as the answer.
     *
     * A UI calls this function only while it can show a prompt, for example while its activity is started.
     * [requestUserAuth] asks the user only while one or more callers run this function. The function runs until
     * the caller cancels it. When a prompt closes before [show] returns, for example after a time-out, it cancels
     * [show]. When the last caller stops, the open user authentication prompts get [UserAuthOutcome.Cancelled].
     *
     * While one or more callers run this function, [requestKeyboardInteractive] also asks the user. The UI shows
     * [keyboardInteractivePrompts] and answers them with [answerKeyboardInteractive]. When the last caller stops, the
     * open keyboard-interactive prompts stay open until their time limit. Thus the user can read a one-time code in a
     * different app, and then come back and answer.
     */
    suspend fun hostUserAuthPrompts(show: suspend (UserAuthPrompt) -> UserAuthOutcome) {
        userAuthHosts.update { it + 1 }
        try {
            _userAuthPrompts
                .map { prompts -> prompts.firstOrNull() }
                .distinctUntilChanged { old, new -> old === new }
                .collectLatest { prompt ->
                    if (prompt != null) answerUserAuth(prompt, showSafely(prompt, show))
                }
        } finally {
            // The system closes a biometric prompt in the background. A keyboard-interactive prompt stays open.
            if (userAuthHosts.updateAndGet { it - 1 } == 0) {
                _userAuthPrompts.value.forEach { answerUserAuth(it, UserAuthOutcome.Cancelled) }
            }
        }
    }

    /**
     * Cancels the open prompts of [machineId]: the user authentication prompt gets [UserAuthOutcome.Cancelled], and
     * each keyboard-interactive prompt gets [KeyboardInteractiveOutcome.Cancelled]. The wait of [requestUserAuth] and
     * [requestKeyboardInteractive] then ends at once. A disconnect calls it before its request goes into a queue,
     * because the connect that waits for the prompt can hold that queue.
     *
     * It also adds one to the count of [machineId] in [userAuthCancelCounts], and then removes the touch prompt of
     * [machineId]. Thus the [HardwareKeySigner] call of the connect stops, also when it did not start yet or waits for
     * its turn. The count changes first, so that a call that puts its prompt at the same time also sees the cancel.
     */
    fun cancelUserAuth(machineId: String) {
        _userAuthCancelCounts.update { counts -> counts.plusMachine(machineId) }
        _userAuthPrompts.value
            .filter { it.machineId == machineId }
            .forEach { answerUserAuth(it, UserAuthOutcome.Cancelled) }
        _keyboardInteractivePrompts.value
            .filter { it.machineId == machineId }
            .forEach { answerKeyboardInteractive(it, KeyboardInteractiveOutcome.Cancelled) }
        _hardwareKeyTouchPrompt.update { current -> if (current?.machineId == machineId) null else current }
    }

    /**
     * Keeps the count of [machineId] in [userAuthCancelCounts] now as the cancel mark of its next login. The app calls
     * it when a connect request arrives, before the request goes into a queue. The connect can wait in that queue
     * behind the login of a different machine. A cancel during that wait then also stops the login.
     */
    fun markConnectRequest(machineId: String) {
        _connectCancelMarks.update { marks -> marks + (machineId to _userAuthCancelCounts.value.of(machineId)) }
    }

    /**
     * Returns the cancel mark for a new login of [machineId], and removes the mark of [markConnectRequest]. Without
     * such a mark, for example for a reconnect, it returns the count of [machineId] in [userAuthCancelCounts] now.
     */
    fun takeLoginCancelMark(machineId: String): Long {
        var mark: Long? = null
        _connectCancelMarks.update { marks ->
            mark = marks[machineId]
            marks - machineId
        }
        return mark ?: _userAuthCancelCounts.value.of(machineId)
    }

    /**
     * Cancels all open prompts: the user authentication prompts, the keyboard-interactive prompts, and the touch
     * prompt. It also adds one to [UserAuthCancelCounts.all], so that each [HardwareKeySigner] call stops.
     */
    fun cancelAllUserAuth() {
        _userAuthCancelCounts.update { counts -> counts.copy(all = counts.all + 1) }
        _userAuthPrompts.value.forEach { answerUserAuth(it, UserAuthOutcome.Cancelled) }
        _keyboardInteractivePrompts.value.forEach { answerKeyboardInteractive(it, KeyboardInteractiveOutcome.Cancelled) }
        _hardwareKeyTouchPrompt.value = null
    }

    /** Returns the result of [show], or [UserAuthOutcome.Failed] when [show] throws an error. */
    private suspend fun showSafely(
        prompt: UserAuthPrompt,
        show: suspend (UserAuthPrompt) -> UserAuthOutcome,
    ): UserAuthOutcome =
        try {
            show(prompt)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            UserAuthOutcome.Failed(error.message ?: error::class.simpleName.orEmpty())
        }

    /** Gives [outcome] as the answer to [prompt] when [prompt] has no answer, and removes [prompt]. */
    private fun answerUserAuth(prompt: UserAuthPrompt, outcome: UserAuthOutcome) {
        prompt.answer.complete(outcome)
        _userAuthPrompts.update { current -> current.filter { it !== prompt } }
    }

    /**
     * Puts [prompt] in [keyboardInteractivePrompts] and waits for the answer of the user.
     *
     * - When no UI runs [hostUserAuthPrompts], it returns [KeyboardInteractiveOutcome.NoUi] at once and puts no
     *   prompt.
     * - When no answer comes in [timeout], it returns [KeyboardInteractiveOutcome.TimedOut].
     * - When the last UI stops, the prompt stays open until the time limit. See [hostUserAuthPrompts].
     * - [cancelUserAuth] and [cancelAllUserAuth] give [KeyboardInteractiveOutcome.Cancelled].
     * - At the end, the function removes the prompt. A late answer has no effect.
     */
    suspend fun requestKeyboardInteractive(
        prompt: KeyboardInteractivePrompt,
        timeout: Duration,
    ): KeyboardInteractiveOutcome {
        if (userAuthHosts.value == 0) return KeyboardInteractiveOutcome.NoUi
        _keyboardInteractivePrompts.update { it + prompt }
        try {
            // The last UI can stop after the first check. Then no UI saw the prompt.
            if (userAuthHosts.value == 0) return KeyboardInteractiveOutcome.NoUi
            return withTimeoutOrNull(timeout) { prompt.answer.await() } ?: KeyboardInteractiveOutcome.TimedOut
        } finally {
            // A late answer from the UI has no effect.
            answerKeyboardInteractive(prompt, KeyboardInteractiveOutcome.TimedOut)
        }
    }

    /**
     * Gives [outcome] as the answer to [prompt] when [prompt] has no answer, and removes [prompt] from
     * [keyboardInteractivePrompts].
     */
    fun answerKeyboardInteractive(prompt: KeyboardInteractivePrompt, outcome: KeyboardInteractiveOutcome) {
        prompt.answer.complete(outcome)
        _keyboardInteractivePrompts.update { current -> current.filter { it !== prompt } }
    }

    fun enqueuePrompt(prompt: QueuedPrompt) {
        val key = promptQueueKey(prompt.machineId, prompt.paneId)
        _queuedPrompts.update { current ->
            val existing = current[key].orEmpty()
            current + (key to (existing + prompt))
        }
    }

    fun enqueuePrompt(
        machineId: String,
        paneId: String,
        prompt: String,
        agentName: String? = null,
        id: String = "${machineId}_${paneId}_${(_queuedPrompts.value[promptQueueKey(machineId, paneId)]?.size ?: 0) + 1}",
        enqueuedAtEpochMs: Long = 0L,
    ): QueuedPrompt {
        val item = QueuedPrompt(
            id = id,
            machineId = machineId,
            paneId = paneId,
            agentName = agentName,
            prompt = prompt,
            enqueuedAtEpochMs = enqueuedAtEpochMs,
        )
        enqueuePrompt(item)
        return item
    }

    fun queuedPromptsForPane(machineId: String, paneId: String): List<QueuedPrompt> =
        _queuedPrompts.value[promptQueueKey(machineId, paneId)].orEmpty()

    fun queuedPromptsForMachine(machineId: String): List<QueuedPrompt> =
        _queuedPrompts.value.values.flatten().filter { it.machineId == machineId }

    /**
     * Atomically removes and returns queued prompts for [machineId] (and optionally a specific [paneId])
     * so they can be flushed when the stream reconnects.
     */
    fun flushQueuedPrompts(machineId: String, paneId: String? = null): List<QueuedPrompt> {
        var flushed: List<QueuedPrompt> = emptyList()
        _queuedPrompts.update { current ->
            if (paneId != null) {
                val key = promptQueueKey(machineId, paneId)
                flushed = current[key].orEmpty()
                current - key
            } else {
                val matchingKeys = current.filterValues { list ->
                    list.any { it.machineId == machineId }
                }.keys
                flushed = matchingKeys.flatMap { key -> current[key].orEmpty() }
                current - matchingKeys
            }
        }
        return flushed
    }

    companion object {
        private const val TRANSPORT_FEEDBACK_CAPACITY: Int = 32

        fun promptQueueKey(machineId: String, paneId: String): String = "$machineId:$paneId"
    }
}

/**
 * Transient user-visible feedback emitted when a paste or prompt cannot complete (decision 5, R7, R9, R10).
 */
sealed interface TransportFeedback {
    val machineId: String
    val paneId: String

    /** A paste exceeded `HerdrLimits.MAX_REQUEST_BYTES` and was refused before send (R7). */
    data class PasteTooLarge(
        override val machineId: String,
        override val paneId: String,
    ) : TransportFeedback

    /** A large paste over SSH could not go out, got an empty reply, or passed its deadline. */
    data class PasteDidNotArrive(
        override val machineId: String,
        override val paneId: String,
    ) : TransportFeedback

    /** A composer prompt or inline reply was refused or its held Enter was dropped (R2, R9, R10). */
    data class PromptNotSent(
        override val machineId: String,
        override val paneId: String,
    ) : TransportFeedback
}

/**
 * The cancel counts of [SshStateManager.userAuthCancelCounts]: [all] counts the calls of
 * [SshStateManager.cancelAllUserAuth], and [machines] counts the calls of [SshStateManager.cancelUserAuth] for each
 * machine ID.
 */
data class UserAuthCancelCounts(
    val all: Long = 0,
    val machines: Map<String, Long> = emptyMap(),
) {
    /** Returns the cancel count that applies to [machineId]: its own cancels and the cancels of all machines. */
    fun of(machineId: String): Long = all + (machines[machineId] ?: 0)

    internal fun plusMachine(machineId: String): UserAuthCancelCounts =
        copy(machines = machines + (machineId to (machines[machineId] ?: 0) + 1))
}

/**
 * The state of the SSH control lane of a Mosh machine surfaced in [MoshMachineState] (decision 6).
 */
enum class MoshControlLaneState {
    /** The SSH control lane is open and polls the snapshot. */
    Open,

    /** The SSH control lane is offline (dormant, settling, reconnecting, or failed). */
    Offline,

    /** The SSH control lane needs an interactive login or key unlock prompt from the user. */
    NeedsLogin,

    /** The SSH control lane stopped until the user takes an action (for example a host key change). */
    Stopped,
}

/**
 * The Mosh transport mark of one pane surfaced in [MoshMachineState] (decision 6).
 */
enum class MoshPaneStatusMark {
    /** The pane gets frames from a live Mosh session and locks the pane size on Herdr. */
    Mosh,

    /** Another attach client holds the pane, so the app uses `pane.read`. */
    InUseElsewhere,

    /** The machine reached its 8-session Mosh limit, so the app uses `pane.read`. */
    OverLimit,

    /** UDP replies stopped after a network change, so the app uses `pane.read`. */
    UdpBlocked,

    /** Mosh attach or restart failed, so the app uses `pane.read`. */
    Failed,

    /** The server did not acknowledge some Mosh keys before a session stop or switch. */
    NotConfirmed,
}

/**
 * The mark state of one pane in [MoshMachineState].
 */
data class MoshPaneState(
    val mark: MoshPaneStatusMark,
    val unconfirmedCount: Int = 0,
    val reason: String? = null,
)

/**
 * Per-machine Mosh transport state held in [SshStateManager.moshMachineStates] (decision 6).
 *
 * [controlLane] gives the UI state of the SSH control lane, with an optional [controlLaneCause] when the lane failed.
 * [paneStates] holds the mark of each pane. [lastReplyByPane] holds the [TimeMark] of the newest authentic datagram
 * of each active Mosh session for the contact text of the UI.
 */
data class MoshMachineState(
    val controlLane: MoshControlLaneState = MoshControlLaneState.Open,
    val controlLaneCause: String? = null,
    val paneStates: Map<String, MoshPaneState> = emptyMap(),
    val lastReplyByPane: Map<String, TimeMark> = emptyMap(),
) {
    /** Returns the most recent authentic reply mark across all active Mosh sessions of the machine, or null. */
    val newestReplyMark: TimeMark?
        get() = lastReplyByPane.values.minByOrNull { mark -> mark.elapsedNow() }

    /** True when the machine holds at least one active Mosh pane session. */
    val hasActiveSession: Boolean
        get() = paneStates.values.any { pane -> pane.mark == MoshPaneStatusMark.Mosh }
}
