package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.toxicbakery.app.bison.common.composable.ScreenInsets
import com.toxicbakery.app.bison.common.navigation.NavigationController
import com.toxicbakery.app.bison.common.navigation.ScreenKeyConnectingMachine
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineFederation
import com.toxicbakery.app.bison.common.screen.workspace.composable.AgentCommandCenterDrawer
import com.toxicbakery.app.bison.common.screen.workspace.composable.HostWorkspaceSheet
import com.toxicbakery.app.bison.common.screen.workspace.composable.SplitThumbBottomBar
import com.toxicbakery.app.bison.common.screen.workspace.composable.ZenCanvasTopHud
import com.toxicbakery.app.bison.common.terminal.TerminalSurfaceCanvas
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.common.version.VersionCheck
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.version.AppVersion
import org.kodein.di.compose.viewmodel.rememberViewModel

/**
 * Design 2 ("Zen Canvas") workspace terminal screen.
 *
 * A column holds the top HUD and the [TerminalSurfaceCanvas] with the slide-over Federated Agent Command Center
 * drawer. When `AppSettings.splitThumbLayoutEnabled` is true, the column also holds the split-thumb bottom key
 * clusters with the Native Prompt Composer pill. The Settings label of this setting is "Split-Thumb Left/Right
 * Ergonomic Bottom Bar", and the setting is on by default.
 * The HUD sits above the canvas and the bottom bar sits below it, so they do not cover it. The canvas uses all of
 * the area between them. The design target is 96%+ of the screen for the canvas, and no code measures it.
 *
 * The layout follows the size of the terminal area. The root measures the area after the window insets, so the
 * height decreases when the software keyboard opens. [terminalLayoutSpec] then gives the form of the HUD. On a
 * small height, the HUD becomes smaller or goes away, so that the terminal keeps its rows.
 *
 * System Back closes the top overlay before it leaves the screen. See [TerminalOverlay] for the order.
 */
@Composable
fun WorkspaceTerminalScreen(
    navigationController: NavigationController,
    machineId: String,
    workspaceId: String? = null,
) {
    val viewModel: WorkspaceTerminalViewModel by rememberViewModel(arg = machineId)

    val state by viewModel.state.collectAsState()
    val knownMachines by viewModel.knownMachines.collectAsState()
    val activeMachine by viewModel.activeMachine.collectAsState()
    val activeBackbone by viewModel.activeBackbone.collectAsState()
    val roamingStatus by viewModel.roamingStatus.collectAsState()
    val activeSnapshot by viewModel.activeSnapshot.collectAsState()
    val activeSurfaceFrame by viewModel.activeSurfaceFrame.collectAsState()
    val federatedAgents by viewModel.federatedAgents.collectAsState()
    val queuedPrompts by viewModel.queuedPromptsForActiveMachine.collectAsState()
    val appSettings by viewModel.appSettings.collectAsState()
    val themePalette by viewModel.resolvedThemePalette.collectAsState()

    LaunchedEffect(machineId, workspaceId) {
        if (workspaceId != null) {
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusWorkspace(workspaceId))
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.actions.collect { action ->
            when (action) {
                WorkspaceTerminalViewModel.Action.OpenMachineFederation ->
                    navigationController.goTo(ScreenKeyMachineFederation)

                // The connecting screen replaces this screen. After the connect, it opens the terminal again.
                is WorkspaceTerminalViewModel.Action.OpenConnectingMachine ->
                    navigationController.replaceWith(ScreenKeyConnectingMachine(action.machineId))
            }
        }
    }

    // System Back closes the top overlay first. With no open overlay, this handler is off, and the back handler of
    // NavDisplay removes the screen. This handler is in the content of NavDisplay, so it gets the event first.
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = state.topOverlay != null,
        onBackCompleted = { viewModel.onEvent(WorkspaceTerminalViewModel.Event.DismissTopOverlay) },
    )

    BisonTheme(palette = themePalette) {
        val palette = LocalBisonPalette.current
        val fontSizeSp = activeMachine?.fontSizeSp ?: appSettings.defaultFontSizeSp
        val hudOpacity = if (state.isTypingHudFaded && appSettings.autoFadeHudWhileTyping) 0.85f else 1f
        var keyboardTriggerCount by remember { mutableIntStateOf(0) }
        val surfaceFocusedPaneId = activeSurfaceFrame?.panes?.firstOrNull { it.focused }?.paneId
        val focusedAgent = remember(activeSnapshot, surfaceFocusedPaneId) {
            activeSnapshot?.let { snap ->
                val fPaneId = snap.focusedPaneId ?: surfaceFocusedPaneId
                snap.agents.firstOrNull { it.paneId == fPaneId } ?: snap.agents.firstOrNull { it.focused }
            }
        }

        val shellSelection = remember(activeSnapshot) {
            hudSelection(
                workspaces = activeSnapshot?.workspaces.orEmpty(),
                tabs = activeSnapshot?.tabs.orEmpty(),
                panes = activeSnapshot?.panes.orEmpty(),
                focusedWorkspaceId = activeSnapshot?.focusedWorkspaceId,
                focusedTabId = activeSnapshot?.focusedTabId,
            )
        }
        val hudMachine = activeMachine ?: HostMachine(
            id = state.activeMachineId,
            name = state.activeMachineId,
            hostname = "127.0.0.1",
            username = "user",
        )
        // The screen holds this state, and not the HUD: the sheet must stay open while the HUD is hidden. A text
        // field of the sheet opens the software keyboard, and the keyboard can hide the HUD.
        var showHostSheet by remember { mutableStateOf(false) }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                // The background fills the full window, so the theme color shows behind the system bars.
                .background(palette.terminalBg)
                // The only place where this screen applies the window insets. See ScreenInsets.
                .windowInsetsPadding(ScreenInsets.content)
                .testTag("workspaceTerminalScreen"),
        ) {
            // The constraints are the terminal area after the insets, with the software keyboard.
            val layoutSpec = terminalLayoutSpec(width = maxWidth, height = maxHeight)

            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Non-Overlapping Top Workspace ("Terminal Group") & Tab Bar
                if (layoutSpec.hud != TerminalHudLayout.Hidden) {
                    ZenCanvasTopHud(
                        layout = layoutSpec.hud,
                        showStrip = layoutSpec.showsHudStrip,
                        activeMachine = hudMachine,
                        activeBackbone = activeBackbone,
                        roamingStatus = roamingStatus,
                        workspaces = activeSnapshot?.workspaces.orEmpty(),
                        selection = shellSelection,
                        focusedPaneId = activeSnapshot?.focusedPaneId,
                        federatedAgents = federatedAgents,
                        hudOpacity = hudOpacity,
                        onOpenMachineFederation = {
                            navigationController.goTo(ScreenKeyMachineFederation)
                        },
                        onOpenHostSheet = { showHostSheet = true },
                        onFocusWorkspace = { id ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusWorkspace(id))
                        },
                        onCreateWorkspace = { label ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorkspace(label))
                        },
                        onFocusTab = { id ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
                        },
                        onCreateTab = { label ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateTab(label))
                        },
                        onCloseTab = { id ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CloseTab(id))
                        },
                        onFocusPane = { id ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusPane(id))
                        },
                        onSplitRight = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.SplitPane("right"))
                        },
                        onSplitDown = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.SplitPane("down"))
                        },
                        onTogglePaneZoom = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.TogglePaneZoom(null))
                        },
                        onClosePane = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CloseFocusedPane)
                        },
                        onToggleAgentDrawer = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.ToggleAgentDrawer)
                        },
                        onRequestKeyboard = {
                            keyboardTriggerCount++
                        },
                        availableUpdateVersion = VersionCheck.unseenReleaseVersion(appSettings, AppVersion.CODE),
                        onAcknowledgeUpdate = {
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.AcknowledgeReleaseUpdate)
                            navigationController.goTo(ScreenKeyMachineFederation)
                        },
                    )
                }

                // The terminal and the bottom bar. The terminal has the weight, so it gets all of the height that
                // the HUD and the bar do not use.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // 2. Unobstructed Hardware-Accelerated Terminal Surface Canvas + Slide-Over Agent Drawer
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            TerminalSurfaceCanvas(
                                surfaceFrame = activeSurfaceFrame,
                                fontSizeSp = fontSizeSp,
                                predictiveEchoUnderlines = appSettings.predictiveEchoUnderlines,
                                keyboardTriggerCount = keyboardTriggerCount,
                                selection = state.selectionRange,
                                onPaneFocus = { paneId ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusPane(paneId))
                                },
                                onPaneZoomToggle = { paneId ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.TogglePaneZoom(paneId))
                                },
                                onSplitRatioChanged = { path, ratio ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateSplitRatio(path, ratio))
                                },
                                onFontSizeChange = { newFontSize ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateFontSize(newFontSize))
                                },
                                onSurfaceResize = { cols, rows, cellW, cellH ->
                                    viewModel.onEvent(
                                        WorkspaceTerminalViewModel.Event.ResizeViewport(
                                            cols = cols,
                                            rows = rows,
                                            cellWidthPx = cellW,
                                            cellHeightPx = cellH,
                                        )
                                    )
                                },
                                onPaneScroll = { paneId, offsetFromBottom ->
                                    viewModel.onEvent(
                                        WorkspaceTerminalViewModel.Event.ScrollPane(paneId, offsetFromBottom)
                                    )
                                },
                                onSelectionChanged = { selection ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectionChanged(selection))
                                },
                                onCopySelectionRequest = { selection ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CopySelection(selection))
                                },
                                onTextInput = { typedText ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.TypeText(typedText))
                                },
                                onSpecialKey = { keyCode ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressSpecialKey(keyCode))
                                },
                                modifier = Modifier.fillMaxSize(),
                            )

                            // Slide-Over Floating Agent Command Center Drawer (Right Edge)
                            if (state.isAgentDrawerOpen) {
                                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                                    AgentCommandCenterDrawer(
                                        agents = federatedAgents,
                                        onApproveAgent = { item ->
                                            viewModel.onEvent(
                                                WorkspaceTerminalViewModel.Event.ApproveFederatedAgent(item)
                                            )
                                        },
                                        onRejectAgent = { item ->
                                            viewModel.onEvent(
                                                WorkspaceTerminalViewModel.Event.RejectFederatedAgent(item)
                                            )
                                        },
                                        onJumpToAgentPane = { item ->
                                            viewModel.onEvent(
                                                WorkspaceTerminalViewModel.Event.JumpToFederatedAgent(item)
                                            )
                                        },
                                        onRefreshAgentSnippet = { item ->
                                            viewModel.onEvent(
                                                WorkspaceTerminalViewModel.Event.RefreshAgentSnippet(item)
                                            )
                                        },
                                        onCloseDrawer = {
                                            viewModel.onEvent(
                                                WorkspaceTerminalViewModel.Event.SetAgentDrawerOpen(false)
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        // 3. Non-Overlapping Ergonomic Split-Thumb Bottom Controls & Prompt Composer Bar
                        if (appSettings.splitThumbLayoutEnabled) {
                            SplitThumbBottomBar(
                                modifierKeyState = state.modifierKeyState,
                                leftThumbKeys = appSettings.leftThumbKeys,
                                focusedPaneAgent = focusedAgent,
                                availableAgents = activeSnapshot?.agents.orEmpty(),
                                queuedPromptCount = queuedPrompts.size,
                                composerExpanded = state.isComposerExpanded,
                                composerDraft = state.composerDraft,
                                composerTarget = state.composerTarget,
                                hudOpacity = hudOpacity,
                                onSingleTapModifier = { modKey ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SingleTapModifier(modKey))
                                },
                                onDoubleTapModifier = { modKey ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.DoubleTapModifier(modKey))
                                },
                                onQuickKeyPress = { keyLabel ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressQuickKey(keyLabel))
                                },
                                onArrowKeyPress = { arrowCode ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressArrowKey(arrowCode))
                                },
                                onEnterPress = {
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressEnterKey)
                                },
                                onApproveFocusedAgent = {
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.ApproveFocusedAgent)
                                },
                                onRejectFocusedAgent = {
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.RejectFocusedAgent)
                                },
                                onComposerExpandedChange = { expanded ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SetComposerExpanded(expanded))
                                },
                                onComposerDraftChange = { text ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateComposerDraft(text))
                                },
                                onComposerTargetChange = { target ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectComposerTarget(target))
                                },
                                onSubmitComposerDraft = {
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SubmitComposerDraft)
                                },
                            )
                        }
                    }
                }
            }
        }

        // The host sheet is a dialog. It is not in the HUD, so it stays open while the HUD is hidden.
        if (showHostSheet) {
            HostWorkspaceSheet(
                activeMachine = hudMachine,
                knownMachines = knownMachines,
                workspaces = activeSnapshot?.workspaces.orEmpty(),
                selection = shellSelection,
                focusedPaneId = activeSnapshot?.focusedPaneId,
                onDismiss = { showHostSheet = false },
                onSelectMachine = { id ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.SwitchMachine(id))
                },
                onOpenMachineFederation = {
                    showHostSheet = false
                    navigationController.goTo(ScreenKeyMachineFederation)
                },
                onFocusWorkspace = { id ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusWorkspace(id))
                },
                onCreateWorkspace = { label ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorkspace(label))
                },
                onCreateWorktree = { branch ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorktree(branch))
                },
                onFocusTab = { id ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
                },
                onCreateTab = { label ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateTab(label))
                },
                onCloseTab = { id ->
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CloseTab(id))
                },
                onFocusPane = { id ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusPane(id))
                },
            )
        }
    }
}
