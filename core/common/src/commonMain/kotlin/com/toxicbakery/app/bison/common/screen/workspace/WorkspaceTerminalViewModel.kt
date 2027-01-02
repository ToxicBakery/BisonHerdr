package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.toxicbakery.app.bison.common.screen.delegate.AgentActionDelegate
import com.toxicbakery.app.bison.common.screen.delegate.FederatedAgentItem
import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegate
import com.toxicbakery.app.bison.common.screen.workspace.composable.PromptTarget
import com.toxicbakery.app.bison.common.terminal.HeldModifiers
import com.toxicbakery.app.bison.common.terminal.ModifierKeyState
import com.toxicbakery.app.bison.common.terminal.TerminalModifierKey
import com.toxicbakery.app.bison.common.terminal.TerminalSelectionRange
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.common.theme.resolveTheme
import com.toxicbakery.app.bison.common.version.VersionCheck
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.AppSettings
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.ssh.MoshMachineState
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.QueuedPrompt
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.ssh.TransportFeedback
import com.toxicbakery.app.bison.store.AppSettingsStore
import com.toxicbakery.app.bison.store.MachineStore
import com.toxicbakery.app.bison.util.BaseViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

class WorkspaceTerminalViewModel(
    val machineId: String,
    private val machineStore: MachineStore,
    private val sshStateManager: SshStateManager,
    private val paneSurfaceBus: PaneSurfaceBus,
    private val machineViewModelDelegate: MachineViewModelDelegate,
    private val agentActionDelegate: AgentActionDelegate,
    private val appSettingsStore: AppSettingsStore? = null,
) : BaseViewModel<WorkspaceTerminalViewModel.State, WorkspaceTerminalViewModel.Event, WorkspaceTerminalViewModel.Action>(
    initialState = State(activeMachineId = machineId),
), MachineViewModelDelegate by machineViewModelDelegate, AgentActionDelegate by agentActionDelegate {

    @Immutable
    data class State(
        val activeMachineId: String,
        val modifierKeyState: ModifierKeyState = ModifierKeyState(),
        val isAgentDrawerOpen: Boolean = false,
        val isTypingHudFaded: Boolean = false,
        /** The selected text of the terminal. An input to a pane removes it, so that the terminal shows new output. */
        val selectionRange: TerminalSelectionRange? = null,
        /**
         * True while the expanded card of the prompt composer shows. The card is a part of the split-thumb bottom
         * bar. Thus the value is always false while `AppSettings.splitThumbLayoutEnabled` is false.
         */
        val isComposerExpanded: Boolean = false,
        /** The text in the prompt composer. It stays when the card closes, and a sent prompt removes it. */
        val composerDraft: String = "",
        /** The destination of the next prompt from the composer. */
        val composerTarget: PromptTarget = PromptTarget.FocusedPane,
        /** The group or the tab that the open name dialog names, or null while the dialog is closed. */
        val nameTarget: NameTarget? = null,
    ) {
        /** The overlay that system Back closes, or null when no overlay is open. */
        val topOverlay: TerminalOverlay?
            get() = topTerminalOverlay(
                hasSelection = selectionRange != null,
                isComposerExpanded = isComposerExpanded,
                isAgentDrawerOpen = isAgentDrawerOpen,
            )

        /**
         * Returns this state with [topOverlay] closed. The composer keeps its text. With no open overlay, the state
         * does not change.
         */
        fun dismissTopOverlay(): State = when (topOverlay) {
            TerminalOverlay.Selection -> copy(selectionRange = null)
            TerminalOverlay.Composer -> copy(isComposerExpanded = false)
            TerminalOverlay.AgentDrawer -> copy(isAgentDrawerOpen = false)
            null -> this
        }

        /**
         * Returns this state with [machineId] as the active machine. The selection, a composer target of one agent,
         * and the name dialog hold IDs of the machine that was active. Thus a change of the machine removes the
         * selection, sets the composer target to its default, and closes the name dialog. The composer text stays,
         * so that the user does not lose it.
         */
        fun withActiveMachine(machineId: String): State = if (machineId == activeMachineId) {
            this
        } else {
            copy(
                activeMachineId = machineId,
                selectionRange = null,
                composerTarget = PromptTarget.FocusedPane,
                nameTarget = null,
            )
        }
    }

    sealed interface Event {
        data class SwitchMachine(val targetMachineId: String) : Event

        /** Moves to [machineId] and focuses optional [workspaceId] and [paneId] once the snapshot loads. */
        data class NavigateToTarget(
            val machineId: String,
            val workspaceId: String? = null,
            val paneId: String? = null,
        ) : Event
        data object ToggleAgentDrawer : Event
        data class SetAgentDrawerOpen(val open: Boolean) : Event
        data class SetComposerExpanded(val expanded: Boolean) : Event
        data class UpdateComposerDraft(val text: String) : Event
        data class SelectComposerTarget(val target: PromptTarget) : Event

        /**
         * Sends the composer text to the composer target. Then the text goes away and the card closes. A blank text
         * sends nothing and changes nothing.
         */
        data object SubmitComposerDraft : Event

        /**
         * System Back. Closes the top overlay only: a text selection, then the composer card, then the agent drawer.
         * See [TerminalOverlay].
         */
        data object DismissTopOverlay : Event
        data class SingleTapModifier(val key: TerminalModifierKey) : Event
        data class DoubleTapModifier(val key: TerminalModifierKey) : Event
        data class TapModifierWithTimestamp(val key: TerminalModifierKey, val timestampMs: Long) : Event
        data class PressQuickKey(val keyLabel: String) : Event
        data class PressArrowKey(val keyCode: ClientKeyCode) : Event
        data class PressSpecialKey(val keyCode: ClientKeyCode, val held: HeldModifiers = HeldModifiers()) : Event

        /** A press of the key [character] on a hardware keyboard with the keys [held], for example Ctrl and `c`. */
        data class PressKeyChord(val character: String, val held: HeldModifiers) : Event
        data class TypeText(val text: String) : Event
        data object PressEnterKey : Event
        data object ApproveFocusedAgent : Event
        data object RejectFocusedAgent : Event
        data class ApproveFederatedAgent(val item: FederatedAgentItem) : Event
        data class RejectFederatedAgent(val item: FederatedAgentItem) : Event
        data class JumpToFederatedAgent(val item: FederatedAgentItem) : Event
        data class RefreshAgentSnippet(val item: FederatedAgentItem) : Event
        data class FocusWorkspace(val workspaceId: String) : Event
        data class CreateWorkspace(val label: String, val cwd: String? = null) : Event
        data class CreateWorktree(val branch: String) : Event

        /** Opens the name dialog for [target]. */
        data class OpenNameDialog(val target: NameTarget) : Event

        /**
         * Makes or renames the target of the name dialog with [name], and closes the dialog. When the target does
         * not accept [name], the dialog stays open. See [NameTarget.accepts].
         */
        data class SubmitName(val name: String) : Event
        data object DismissNameDialog : Event
        data class FocusTab(val tabId: String) : Event
        data class CreateTab(val label: String? = null) : Event
        data class CloseTab(val tabId: String) : Event
        data class FocusPane(val paneId: String) : Event
        data class SplitPane(val direction: String) : Event
        data class TogglePaneZoom(val paneId: String? = null) : Event
        data object CloseFocusedPane : Event

        /** Sends a Mosh recovery resize to [paneId], or to the focused pane when [paneId] is null. */
        data class RefreshPane(val paneId: String? = null) : Event

        /** Requests a reconnect of the SSH control lane of the active machine. */
        data object RetryControlLane : Event
        data class UpdateSplitRatio(val path: List<Boolean>, val ratio: Float) : Event
        data class ScrollPane(val paneId: String, val offsetFromBottom: Int) : Event
        data class UpdateFontSize(val fontSizeSp: Float) : Event
        data class ResizeViewport(
            val cols: UShort,
            val rows: UShort,
            val cellWidthPx: Int,
            val cellHeightPx: Int,
        ) : Event
        data class SelectionChanged(val selection: TerminalSelectionRange?) : Event

        /** Pastes [text] into the pane [paneId], or into the pane with the focus when [paneId] is null. */
        data class PasteText(val text: String, val paneId: String? = null) : Event
        data object AcknowledgeReleaseUpdate : Event
    }

    sealed interface Action {
        data object OpenMachineFederation : Action

        /**
         * Opens the connecting screen of [machineId]. The connection of the machine stopped for a host key decision
         * or for a different cause that needs the user, and that screen shows it.
         */
        data class OpenConnectingMachine(val machineId: String) : Action
    }

    private data class PendingFocusTarget(
        val machineId: String,
        val workspaceId: String?,
        val paneId: String?,
        val requestId: Long,
    )

    private val defaultSettingsFlow = MutableStateFlow(AppSettings())
    val appSettings: StateFlow<AppSettings> = appSettingsStore?.settings ?: defaultSettingsFlow

    private val nextFocusRequestId = MutableStateFlow(0L)
    private val pendingFocusTargetFlow = MutableStateFlow<PendingFocusTarget?>(null)

    private val activeMachineIdFlow = state.map { it.activeMachineId }.distinctUntilChanged()

    val activeMachine: StateFlow<HostMachine?> = combine(
        machineStore.knownMachines,
        activeMachineIdFlow,
    ) { machines, activeId ->
        machines.firstOrNull { it.id == activeId } ?: machines.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, machineStore.getMachine(machineId))

    val activeBackbone: StateFlow<ActiveBackbone?> = combine(
        sshStateManager.activeTransportBackbone,
        activeMachineIdFlow,
    ) { backbones, activeId ->
        backbones[activeId]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, sshStateManager.activeTransportBackbone.value[machineId])

    val roamingStatus: StateFlow<RoamingStatus> = combine(
        sshStateManager.roamingState,
        activeMachineIdFlow,
    ) { states, activeId ->
        states[activeId] ?: RoamingStatus.Healthy
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RoamingStatus.Healthy)

    val activeMoshState: StateFlow<MoshMachineState?> = combine(
        sshStateManager.moshMachineStates,
        activeMachineIdFlow,
    ) { states, activeId ->
        states[activeId]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, sshStateManager.moshMachineStates.value[machineId])

    /** Transient paste and prompt failure feedback for the currently active machine (decision 5, R7, R9). */
    val transportFeedback: Flow<TransportFeedback> = sshStateManager.transportFeedback
        .filter { feedback -> feedback.machineId == state.value.activeMachineId }

    val activeSnapshot: StateFlow<ClientShellSnapshot?> = combine(
        snapshots,
        activeMachineIdFlow,
    ) { snapshotMap, activeId ->
        snapshotMap[activeId]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, snapshots.value[machineId])

    val activeSurfaceFrame: StateFlow<PaneSurfaceFrame?> = combine(
        paneSurfaceBus.surfaces,
        activeMachineIdFlow,
    ) { surfaceMap, activeId ->
        surfaceMap[activeId]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, paneSurfaceBus.surfaces.value[machineId])

    val federatedAgents: StateFlow<List<FederatedAgentItem>> = combine(
        snapshots,
        machineStore.knownMachines,
        agentSnippets,
    ) { snapshotMap, machines, snippetMap ->
        val nameMap = machines.associate { it.id to it.name }
        aggregateFederatedAgents(snapshotMap, nameMap, snippetMap)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val queuedPromptsForActiveMachine: StateFlow<List<QueuedPrompt>> = combine(
        sshStateManager.queuedPrompts,
        activeMachineIdFlow,
    ) { _, activeId ->
        sshStateManager.queuedPromptsForMachine(activeId)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val resolvedThemePalette: StateFlow<BisonThemePalette> = combine(
        appSettings,
        activeMachine,
    ) { settings, machine ->
        resolveTheme(
            globalThemeId = settings.themeId,
            hostOverrideThemeId = machine?.themeOverrideId,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BisonThemes.GruvboxDark)

    init {
        // The active machine needs a host key decision or a different action from the user. Show the connecting
        // screen, because the terminal screen cannot show the cause. This occurs after a switch to the machine,
        // and when the reconnect loop of the machine stops for the user.
        viewModelScope.launch {
            combine(
                activeMachineIdFlow,
                sshStateManager.hostKeyPrompts,
                sshStateManager.needsUser,
            ) { activeId, prompts, needsUser ->
                activeId.takeIf { it in prompts || it in needsUser }
            }
                .distinctUntilChanged()
                .collect { machineId ->
                    if (machineId != null) sendAction(Action.OpenConnectingMachine(machineId))
                }
        }
        // The composer card is a part of the bottom bar. When the setting of the bar goes off, close the card.
        // If not, system Back closes a card that does not show, and the user sees no change.
        viewModelScope.launch {
            appSettings
                .map { it.splitThumbLayoutEnabled }
                .distinctUntilChanged()
                .collect { enabled ->
                    if (!enabled) updateState { it.copy(isComposerExpanded = false) }
                }
        }
        // Apply a notification target as soon as the snapshot for that machine is ready.
        viewModelScope.launch {
            combine(
                activeMachineIdFlow,
                activeSnapshot,
                pendingFocusTargetFlow,
            ) { activeId, snapshot, pending ->
                if (pending != null && pending.machineId == activeId && snapshot != null) {
                    pending to snapshot
                } else {
                    null
                }
            }
                .distinctUntilChanged()
                .collect { match ->
                    val (pending, snapshot) = match ?: return@collect
                    if (pendingFocusTargetFlow.compareAndSet(pending, null)) {
                        applyFocusTarget(pending, snapshot)
                    }
                }
        }
    }

    fun focusedPaneId(): String {
        val snapshotFocused = activeSnapshot.value?.focusedPaneId
        if (!snapshotFocused.isNullOrBlank()) return snapshotFocused
        val surfaceFocused = activeSurfaceFrame.value?.panes?.firstOrNull { it.focused }?.paneId
        if (!surfaceFocused.isNullOrBlank()) return surfaceFocused
        return activeSurfaceFrame.value?.panes?.firstOrNull()?.paneId ?: "w1:p1"
    }

    fun focusedPaneAgent(): ClientShellAgent? {
        val paneId = focusedPaneId()
        val snapshot = activeSnapshot.value ?: return null
        return snapshot.agents.firstOrNull { it.paneId == paneId }
            ?: snapshot.agents.firstOrNull { it.focused }
    }

    override fun onEvent(event: Event) {
        when (event) {
            is Event.SwitchMachine -> {
                pendingFocusTargetFlow.value = null
                val targetId = event.targetMachineId
                updateState { it.withActiveMachine(targetId).copy(isTypingHudFaded = false) }
                // A machine that needs the user does not connect again on its own. The init block opens its
                // connecting screen, and the user decides there.
                val needsUser = targetId in sshStateManager.hostKeyPrompts.value ||
                    targetId in sshStateManager.needsUser.value
                if (!needsUser) {
                    viewModelScope.launch {
                        if (!sshStateManager.isMachineConnected(targetId)) {
                            connect(targetId)
                        }
                        setSurfaceLease(targetId, active = true)
                    }
                }
            }

            is Event.NavigateToTarget -> {
                val targetMachineId = event.machineId
                val machineChanged = targetMachineId != state.value.activeMachineId
                updateState {
                    it.withActiveMachine(targetMachineId).copy(
                        isAgentDrawerOpen = false,
                        isTypingHudFaded = false,
                    )
                }
                val cleanWorkspaceId = event.workspaceId?.takeIf { it.isNotBlank() }
                val cleanPaneId = event.paneId?.takeIf { it.isNotBlank() }
                if (cleanWorkspaceId != null || cleanPaneId != null) {
                    val requestId = nextFocusRequestId.updateAndGet { it + 1L }
                    pendingFocusTargetFlow.value = PendingFocusTarget(
                        machineId = targetMachineId,
                        workspaceId = cleanWorkspaceId,
                        paneId = cleanPaneId,
                        requestId = requestId,
                    )
                } else {
                    pendingFocusTargetFlow.value = null
                }
                if (machineChanged) {
                    val needsUser = targetMachineId in sshStateManager.hostKeyPrompts.value ||
                        targetMachineId in sshStateManager.needsUser.value
                    if (!needsUser) {
                        viewModelScope.launch {
                            if (!sshStateManager.isMachineConnected(targetMachineId)) {
                                connect(targetMachineId)
                            }
                            setSurfaceLease(targetMachineId, active = true)
                        }
                    }
                }
            }

            Event.ToggleAgentDrawer -> {
                updateState { it.copy(isAgentDrawerOpen = !it.isAgentDrawerOpen) }
            }

            is Event.SetAgentDrawerOpen -> {
                updateState { it.copy(isAgentDrawerOpen = event.open) }
            }

            is Event.SetComposerExpanded -> {
                // The card opens only while the bottom bar shows.
                val expanded = event.expanded && appSettings.value.splitThumbLayoutEnabled
                updateState { it.copy(isComposerExpanded = expanded) }
            }

            is Event.UpdateComposerDraft -> {
                updateState { it.copy(composerDraft = event.text) }
            }

            is Event.SelectComposerTarget -> {
                updateState { it.copy(composerTarget = event.target) }
            }

            Event.SubmitComposerDraft -> {
                val current = state.value
                if (current.composerDraft.isNotBlank()) {
                    updateState { it.copy(composerDraft = "", isComposerExpanded = false) }
                    handleSubmitPrompt(current.composerDraft.trim(), current.composerTarget)
                }
            }

            Event.DismissTopOverlay -> {
                updateState { it.dismissTopOverlay() }
            }

            is Event.SingleTapModifier -> {
                updateState { it.copy(modifierKeyState = it.modifierKeyState.onSingleTap(event.key)) }
            }

            is Event.DoubleTapModifier -> {
                updateState { it.copy(modifierKeyState = it.modifierKeyState.onDoubleTap(event.key)) }
            }

            is Event.TapModifierWithTimestamp -> {
                updateState {
                    it.copy(
                        modifierKeyState = it.modifierKeyState.onTap(
                            key = event.key,
                            timestampMs = event.timestampMs,
                        )
                    )
                }
            }

            is Event.PressQuickKey -> {
                handleQuickKeyPress(event.keyLabel)
            }

            is Event.PressArrowKey -> {
                handleArrowKeyPress(event.keyCode)
            }

            is Event.PressSpecialKey -> {
                handleArrowKeyPress(event.keyCode, event.held)
            }

            is Event.PressKeyChord -> {
                handleKeyChord(event.character, event.held)
            }

            is Event.TypeText -> {
                handleTypeText(event.text)
            }

            Event.PressEnterKey -> {
                handleEnterKeyPress()
            }

            Event.ApproveFocusedAgent -> {
                val targetMachineId = state.value.activeMachineId
                val agent = focusedPaneAgent()
                val paneId = agent?.paneId ?: focusedPaneId()
                viewModelScope.launch {
                    approveAgent(targetMachineId, paneId, agent?.name)
                }
            }

            Event.RejectFocusedAgent -> {
                val targetMachineId = state.value.activeMachineId
                val agent = focusedPaneAgent()
                val paneId = agent?.paneId ?: focusedPaneId()
                viewModelScope.launch {
                    rejectAgent(targetMachineId, paneId, agent?.name)
                }
            }

            is Event.ApproveFederatedAgent -> {
                viewModelScope.launch {
                    approveAgent(
                        machineId = event.item.machineId,
                        paneId = event.item.agent.paneId,
                        agentName = event.item.agent.name,
                    )
                }
            }

            is Event.RejectFederatedAgent -> {
                viewModelScope.launch {
                    rejectAgent(
                        machineId = event.item.machineId,
                        paneId = event.item.agent.paneId,
                        agentName = event.item.agent.name,
                    )
                }
            }

            is Event.JumpToFederatedAgent -> {
                pendingFocusTargetFlow.value = null
                val item = event.item
                updateState { it.withActiveMachine(item.machineId).copy(isAgentDrawerOpen = false) }
                viewModelScope.launch {
                    focusAgentPane(
                        machineId = item.machineId,
                        paneId = item.agent.paneId,
                        agentName = item.agent.name,
                    )
                }
            }

            is Event.RefreshAgentSnippet -> {
                val item = event.item
                viewModelScope.launch {
                    requestAgentSnippet(
                        machineId = item.machineId,
                        paneId = item.agent.paneId,
                        agentName = item.agent.name,
                        agentStatus = item.agent.agentStatus,
                    )
                }
            }

            is Event.FocusWorkspace -> {
                pendingFocusTargetFlow.value = null
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    focusWorkspace(targetMachineId, event.workspaceId)
                }
            }

            is Event.CreateWorkspace -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    createWorkspace(targetMachineId, event.label, event.cwd)
                }
            }

            is Event.CreateWorktree -> {
                val targetMachineId = state.value.activeMachineId
                val wsId = activeSnapshot.value?.focusedWorkspaceId
                viewModelScope.launch {
                    createWorktree(targetMachineId, event.branch, wsId)
                }
            }

            is Event.OpenNameDialog -> {
                updateState { it.copy(nameTarget = event.target) }
            }

            is Event.SubmitName -> {
                handleSubmitName(event.name.trim())
            }

            Event.DismissNameDialog -> {
                updateState { it.copy(nameTarget = null) }
            }

            is Event.FocusTab -> {
                pendingFocusTargetFlow.value = null
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    focusTab(targetMachineId, event.tabId)
                }
            }

            is Event.CreateTab -> {
                val targetMachineId = state.value.activeMachineId
                val wsId = activeSnapshot.value?.focusedWorkspaceId
                viewModelScope.launch {
                    createTab(targetMachineId, wsId, event.label)
                }
            }

            is Event.CloseTab -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    closeTab(targetMachineId, event.tabId)
                }
            }

            is Event.FocusPane -> {
                pendingFocusTargetFlow.value = null
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    focusPane(targetMachineId, event.paneId)
                }
            }

            is Event.SplitPane -> {
                val targetMachineId = state.value.activeMachineId
                val paneId = focusedPaneId()
                viewModelScope.launch {
                    splitPane(targetMachineId, paneId = paneId, direction = event.direction)
                }
            }

            is Event.TogglePaneZoom -> {
                val targetMachineId = state.value.activeMachineId
                val paneId = event.paneId ?: focusedPaneId()
                viewModelScope.launch {
                    zoomPane(targetMachineId, paneId = paneId, mode = "toggle")
                }
            }

            Event.CloseFocusedPane -> {
                val targetMachineId = state.value.activeMachineId
                val paneId = focusedPaneId()
                viewModelScope.launch {
                    closePane(targetMachineId, paneId)
                }
            }

            is Event.RefreshPane -> {
                val targetMachineId = state.value.activeMachineId
                val paneId = event.paneId?.takeIf { it.isNotBlank() } ?: focusedPaneId()
                viewModelScope.launch {
                    refreshPane(targetMachineId, paneId)
                }
            }

            Event.RetryControlLane -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    triggerNetworkRoam(targetMachineId)
                }
            }

            is Event.UpdateSplitRatio -> {
                val targetMachineId = state.value.activeMachineId
                val tabId = activeSnapshot.value?.focusedTabId
                viewModelScope.launch {
                    setSplitRatio(
                        machineId = targetMachineId,
                        path = event.path,
                        ratio = event.ratio,
                        tabId = tabId,
                    )
                }
            }

            is Event.ScrollPane -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    scrollPane(targetMachineId, event.paneId, event.offsetFromBottom)
                }
            }

            is Event.UpdateFontSize -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    updateFontSize(targetMachineId, event.fontSizeSp)
                }
            }

            is Event.ResizeViewport -> {
                val targetMachineId = state.value.activeMachineId
                viewModelScope.launch {
                    resizeShell(
                        machineId = targetMachineId,
                        cols = event.cols,
                        rows = event.rows,
                        cellWidthPx = event.cellWidthPx,
                        cellHeightPx = event.cellHeightPx,
                    )
                }
            }

            is Event.SelectionChanged -> {
                updateState { it.copy(selectionRange = event.selection) }
            }

            is Event.PasteText -> {
                handlePasteText(event.text, event.paneId ?: focusedPaneId())
            }

            Event.AcknowledgeReleaseUpdate -> {
                acknowledgeReleaseUpdate()
            }
        }
    }

    fun acknowledgeReleaseUpdate() {
        viewModelScope.launch {
            appSettingsStore?.updateSettings(VersionCheck::acknowledgeRelease)
        }
    }

    /**
     * Focuses the pane or workspace of [target] against [snapshot].
     *
     * `pane.focus` selects the pane together with its workspace and tab on Herdr. When the pane is
     * absent from [snapshot], the function falls back to the target workspace.
     */
    private suspend fun applyFocusTarget(
        target: PendingFocusTarget,
        snapshot: ClientShellSnapshot,
    ) {
        val targetPaneId = target.paneId?.takeIf { it.isNotBlank() }
        val targetWorkspaceId = target.workspaceId?.takeIf { it.isNotBlank() }
        if (targetPaneId != null && snapshot.panes.any { it.paneId == targetPaneId }) {
            focusPane(target.machineId, targetPaneId)
            return
        }
        val matchedWorkspaceId = targetWorkspaceId?.let { id ->
            snapshot.workspaces.firstOrNull { it.workspaceId == id || it.label == id }?.workspaceId
        }
        if (matchedWorkspaceId != null) {
            focusWorkspace(target.machineId, matchedWorkspaceId)
            return
        }
        if (targetPaneId != null) {
            focusPane(target.machineId, targetPaneId)
        } else if (targetWorkspaceId != null) {
            focusWorkspace(target.machineId, targetWorkspaceId)
        }
    }

    private fun handleSubmitName(name: String) {
        val target = state.value.nameTarget?.takeIf { it.accepts(name) } ?: return
        updateState { it.copy(nameTarget = null) }
        val machineId = state.value.activeMachineId
        when (target) {
            is NameTarget.NewGroup -> onEvent(Event.CreateWorkspace(name.ifEmpty { target.automaticName }))
            NameTarget.NewTab -> onEvent(Event.CreateTab(name.ifEmpty { null }))
            is NameTarget.Group -> if (name != target.currentName) {
                viewModelScope.launch { renameWorkspace(machineId, target.workspaceId, name) }
            }
            is NameTarget.Tab -> if (name != target.currentName) {
                viewModelScope.launch { renameTab(machineId, target.tabId, name) }
            }
        }
    }

    private fun handleQuickKeyPress(keyLabel: String) {
        val currentState = state.value
        val targetMachineId = currentState.activeMachineId
        val paneId = focusedPaneId()
        val mods = currentState.modifierKeyState
        val keyEvent = quickKeyEvent(keyLabel, mods)
        updateState {
            it.copy(
                modifierKeyState = mods.consumeOneShot(),
                selectionRange = null,
                isTypingHudFaded = appSettings.value.autoFadeHudWhileTyping,
            )
        }
        viewModelScope.launch {
            if (keyEvent != null) {
                sendKeyEvent(targetMachineId, paneId, keyEvent)
            } else {
                sendLiteralText(targetMachineId, paneId, keyLabel)
            }
        }
    }

    private fun handleArrowKeyPress(keyCode: ClientKeyCode, held: HeldModifiers = HeldModifiers()) {
        val currentState = state.value
        val targetMachineId = currentState.activeMachineId
        val paneId = focusedPaneId()
        val mods = currentState.modifierKeyState
        updateState { it.copy(modifierKeyState = mods.consumeOneShot(), selectionRange = null) }
        val active = mods.with(held)
        viewModelScope.launch {
            sendKeyEvent(targetMachineId, paneId, active.keyEvent(keyCode))
        }
    }

    private fun handleKeyChord(character: String, held: HeldModifiers) {
        if (!character.isSingleCodePoint()) return
        val currentState = state.value
        val targetMachineId = currentState.activeMachineId
        val paneId = focusedPaneId()
        val mods = currentState.modifierKeyState
        updateState {
            it.copy(
                modifierKeyState = mods.consumeOneShot(),
                selectionRange = null,
                isTypingHudFaded = appSettings.value.autoFadeHudWhileTyping,
            )
        }
        val active = mods.with(held)
        viewModelScope.launch {
            sendKeyEvent(targetMachineId, paneId, active.keyEventForCharacter(character))
        }
    }

    private fun handleEnterKeyPress() {
        val currentState = state.value
        val targetMachineId = currentState.activeMachineId
        val paneId = focusedPaneId()
        val mods = currentState.modifierKeyState
        updateState { it.copy(modifierKeyState = mods.consumeOneShot(), selectionRange = null) }
        viewModelScope.launch {
            sendKeyEvent(targetMachineId, paneId, mods.keyEvent(ClientKeyCode.Enter))
        }
    }

    private fun handleTypeText(text: String) {
        if (text.isEmpty()) return
        val currentState = state.value
        val targetMachineId = currentState.activeMachineId
        val paneId = focusedPaneId()
        val mods = currentState.modifierKeyState
        updateState {
            it.copy(
                modifierKeyState = mods.consumeOneShot(),
                selectionRange = null,
                isTypingHudFaded = appSettings.value.autoFadeHudWhileTyping,
            )
        }
        viewModelScope.launch {
            if (text == "\n" || text == "\r") {
                sendKeyEvent(targetMachineId, paneId, mods.keyEvent(ClientKeyCode.Enter))
            } else if (mods.hasActiveModifiers && text.isSingleCodePoint()) {
                sendKeyEvent(targetMachineId, paneId, mods.keyEventForCharacter(text))
            } else {
                sendLiteralText(targetMachineId, paneId, text)
            }
        }
    }

    /** The active modifier keys stay for the next key: they have no function in a paste. */
    private fun handlePasteText(text: String, paneId: String) {
        if (text.isEmpty()) return
        val targetMachineId = state.value.activeMachineId
        updateState { it.copy(selectionRange = null) }
        viewModelScope.launch {
            pasteText(targetMachineId, paneId, text)
        }
    }

    private fun handleSubmitPrompt(prompt: String, target: PromptTarget) {
        if (prompt.isBlank()) return
        val targetMachineId = state.value.activeMachineId
        val isRoaming = sshStateManager.roamingState.value[targetMachineId] == RoamingStatus.RoamingReconnect ||
            !sshStateManager.isMachineConnected(targetMachineId)

        viewModelScope.launch {
            when (target) {
                PromptTarget.FocusedPane -> {
                    val agent = focusedPaneAgent()
                    queueOrSubmit(
                        isRoaming = isRoaming,
                        machineId = targetMachineId,
                        paneId = agent?.paneId ?: focusedPaneId(),
                        agentName = agent?.name,
                        prompt = prompt,
                    )
                }

                is PromptTarget.SpecificAgent -> {
                    queueOrSubmit(
                        isRoaming = isRoaming,
                        machineId = targetMachineId,
                        paneId = target.paneId,
                        agentName = target.agentName,
                        prompt = prompt,
                    )
                }

                PromptTarget.BroadcastAllPanes -> {
                    val panes = activeSnapshot.value?.panes?.map { it.paneId }
                        ?.takeIf { it.isNotEmpty() }
                        ?: listOf(focusedPaneId())
                    panes.forEach { paneId ->
                        val paneAgent = activeSnapshot.value?.agents?.firstOrNull { it.paneId == paneId }
                        queueOrSubmit(
                            isRoaming = isRoaming,
                            machineId = targetMachineId,
                            paneId = paneId,
                            agentName = paneAgent?.name,
                            prompt = prompt,
                        )
                    }
                }
            }
        }
    }

    /**
     * Puts [prompt] in the queue while [isRoaming] is true, and sends it in all other cases. The transport sends
     * the queue after the connect or the reconnect.
     *
     * Do not queue the prompt and also send it. The transport also puts a prompt in the queue while it reconnects,
     * so the prompt then goes out two times.
     */
    private suspend fun queueOrSubmit(
        isRoaming: Boolean,
        machineId: String,
        paneId: String,
        agentName: String?,
        prompt: String,
    ) {
        if (isRoaming) {
            sshStateManager.enqueuePrompt(
                machineId = machineId,
                paneId = paneId,
                prompt = prompt,
                agentName = agentName,
            )
        } else {
            submitPrompt(
                machineId = machineId,
                paneId = paneId,
                agentName = agentName,
                prompt = prompt,
            )
        }
    }
}

/**
 * Returns the [ClientKeyEvent] for a key bar button [keyLabel] with the modifiers [mods], or null when the button
 * sends literal text.
 */
internal fun quickKeyEvent(keyLabel: String, mods: ModifierKeyState): ClientKeyEvent? {
    namedQuickKeyCode(keyLabel)?.let { return mods.keyEvent(it) }
    if (keyLabel.startsWith("^") && keyLabel.length == 2) {
        return mods.with(HeldModifiers(ctrl = true)).keyEventForCharacter(keyLabel.substring(1))
    }
    if (mods.hasActiveModifiers && keyLabel.isSingleCodePoint()) {
        return mods.keyEventForCharacter(keyLabel)
    }
    return null
}

private fun namedQuickKeyCode(keyLabel: String): ClientKeyCode? = when (keyLabel.uppercase()) {
    "ESC", "ESCAPE" -> ClientKeyCode.Escape
    "TAB" -> ClientKeyCode.Tab
    "ENTER", "RETURN" -> ClientKeyCode.Enter
    "BACKSPACE", "BS" -> ClientKeyCode.Backspace
    "SPACE" -> ClientKeyCode.Space
    "UP" -> ClientKeyCode.Up
    "DOWN" -> ClientKeyCode.Down
    "LEFT" -> ClientKeyCode.Left
    "RIGHT" -> ClientKeyCode.Right
    "HOME" -> ClientKeyCode.Home
    "END" -> ClientKeyCode.End
    "PGUP", "PAGEUP", "PAGE_UP" -> ClientKeyCode.PageUp
    "PGDN", "PAGEDOWN", "PAGE_DOWN" -> ClientKeyCode.PageDown
    "DEL", "DELETE" -> ClientKeyCode.Delete
    "INS", "INSERT" -> ClientKeyCode.Insert
    "F1" -> ClientKeyCode.F1
    "F2" -> ClientKeyCode.F2
    "F3" -> ClientKeyCode.F3
    "F4" -> ClientKeyCode.F4
    "F5" -> ClientKeyCode.F5
    "F6" -> ClientKeyCode.F6
    "F7" -> ClientKeyCode.F7
    "F8" -> ClientKeyCode.F8
    "F9" -> ClientKeyCode.F9
    "F10" -> ClientKeyCode.F10
    "F11" -> ClientKeyCode.F11
    "F12" -> ClientKeyCode.F12
    else -> null
}

private fun String.isSingleCodePoint(): Boolean = when (length) {
    1 -> !this[0].isSurrogate()
    2 -> this[0].isHighSurrogate() && this[1].isLowSurrogate()
    else -> false
}
