package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.toxicbakery.app.bison.common.composable.ScreenInsets
import com.toxicbakery.app.bison.common.navigation.NavigationController
import com.toxicbakery.app.bison.common.navigation.ScreenKeyConnectingMachine
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineFederation
import com.toxicbakery.app.bison.common.platform.hasHardwareKeyboard
import com.toxicbakery.app.bison.common.screen.workspace.composable.AgentCommandCenterDrawer
import com.toxicbakery.app.bison.common.screen.workspace.composable.HostWorkspaceSheet
import com.toxicbakery.app.bison.common.screen.workspace.composable.NameDialog
import com.toxicbakery.app.bison.common.screen.workspace.composable.PromptComposer
import com.toxicbakery.app.bison.common.screen.workspace.composable.SplitThumbBottomBar
import com.toxicbakery.app.bison.common.screen.workspace.composable.ZenCanvasTopHud
import com.toxicbakery.app.bison.common.terminal.TerminalSurfaceCanvas
import com.toxicbakery.app.bison.common.terminal.rememberSelectionFrame
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.common.version.VersionCheck
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.version.AppVersion
import org.kodein.di.compose.viewmodel.rememberViewModel

/** The space between the composer card and the edges of the terminal area. */
private val ComposerCardMargin = 8.dp

internal const val TERMINAL_TOP_DIVIDER_TAG = "terminalTopDivider"
internal const val TERMINAL_BOTTOM_DIVIDER_TAG = "terminalBottomDivider"
internal const val TERMINAL_VIEWPORT_TAG = "terminalViewport"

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
 * height decreases when the software keyboard opens. [terminalLayoutSpec] then gives the form of the HUD, of the
 * bottom bar, and of the prompt composer. On a small height, the HUD and the bar become smaller or go away, so
 * that the terminal keeps its rows.
 *
 * The open prompt composer and the agent drawer are overlays. They cover a part of the canvas, and the canvas keeps
 * its size. System Back closes the top overlay before it leaves the screen. See [TerminalOverlay] for the order.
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
        val hasHardwareKeyboard = hasHardwareKeyboard()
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
        val openNameDialog = { target: NameTarget ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.OpenNameDialog(target))
        }
        // The height of the bottom bar. The composer card sits above the bar, and the inline composer covers it.
        var bottomBarHeightPx by remember { mutableIntStateOf(0) }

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
            val showBottomBar = appSettings.splitThumbLayoutEnabled
            val isComposerInline = layoutSpec.composer == TerminalComposerLayout.InlineRow
            val bottomBarHeight = if (showBottomBar) {
                with(LocalDensity.current) { bottomBarHeightPx.toDp() }
            } else {
                0.dp
            }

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
                        onNewWorkspace = {
                            openNameDialog(
                                NameTarget.NewGroup(automaticGroupName(activeSnapshot?.workspaces.orEmpty()))
                            )
                        },
                        onRenameWorkspace = { ws -> openNameDialog(NameTarget.Group(ws.workspaceId, ws.label)) },
                        onFocusTab = { id ->
                            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
                        },
                        onNewTab = { openNameDialog(NameTarget.NewTab) },
                        onRenameTab = { tab -> openNameDialog(NameTarget.Tab(tab.tabId, tab.label)) },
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

                // The terminal, the bottom bar, and the composer overlay. The terminal has the weight, so it gets
                // all of the height that the HUD and the bar do not use.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    TerminalViewportFrame(
                        terminalContent = {
                            // 2. Unobstructed Hardware-Accelerated Terminal Surface Canvas + Slide-Over Agent Drawer
                            TerminalSurfaceCanvas(
                                surfaceFrame = rememberSelectionFrame(
                                    liveFrame = activeSurfaceFrame,
                                    selection = state.selectionRange,
                                    onSelectionLost = {
                                        viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectionChanged(null))
                                    },
                                ),
                                fontSizeSp = fontSizeSp,
                                predictiveEchoUnderlines = appSettings.predictiveEchoUnderlines,
                                keyboardTriggerCount = keyboardTriggerCount,
                                // The dialogs have their own window, so only the composer needs the focus here.
                                holdsKeyboardFocus = hasHardwareKeyboard && !state.isComposerExpanded,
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
                                onPasteText = { text, paneId ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PasteText(text, paneId))
                                },
                                onTextInput = { typedText ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.TypeText(typedText))
                                },
                                onSpecialKey = { keyCode, held ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressSpecialKey(keyCode, held))
                                },
                                onKeyChord = { character, held ->
                                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.PressKeyChord(character, held))
                                },
                                modifier = Modifier.fillMaxSize(),
                            )

                            // Slide-Over Floating Agent Command Center Drawer (Right Edge)
                            if (state.isAgentDrawerOpen) {
                                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                                    AgentCommandCenterDrawer(
                                        agents = federatedAgents,
                                        fillsWidth = layoutSpec.isCompactWidth,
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
                        },
                        bottomBar = {
                            // 3. Non-Overlapping Ergonomic Split-Thumb Bottom Controls & Prompt Composer Pill
                            if (showBottomBar) {
                                SplitThumbBottomBar(
                                    layout = layoutSpec.bar,
                                    isDense = layoutSpec.isBarDense,
                                    modifierKeyState = state.modifierKeyState,
                                    leftThumbKeys = appSettings.leftThumbKeys,
                                    focusedPaneAgent = focusedAgent,
                                    composerExpanded = state.isComposerExpanded,
                                    composerDraft = state.composerDraft,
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
                                        viewModel.onEvent(
                                            WorkspaceTerminalViewModel.Event.SetComposerExpanded(expanded)
                                        )
                                    },
                                    modifier = Modifier
                                        .onSizeChanged { bottomBarHeightPx = it.height }
                                        // The inline composer covers the bar. Then a screen reader must not find
                                        // the controls of the bar.
                                        .then(
                                            if (state.isComposerExpanded && isComposerInline) {
                                                Modifier.clearAndSetSemantics { }
                                            } else {
                                                Modifier
                                            }
                                        ),
                                )
                            }
                        },
                    )

                    // 4. The open prompt composer. It is an overlay, so the terminal keeps its size. The card sits
                    // above the bottom bar. The inline row covers the bottom bar and has at least its height.
                    if (state.isComposerExpanded) {
                        PromptComposer(
                            layout = layoutSpec.composer,
                            isCompactWidth = layoutSpec.isCompactWidth,
                            draft = state.composerDraft,
                            target = state.composerTarget,
                            availableAgents = activeSnapshot?.agents.orEmpty(),
                            queuedPromptCount = queuedPrompts.size,
                            isFocusedAgentBlocked = focusedAgent?.agentStatus == AgentStatus.Blocked,
                            onDraftChange = { text ->
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateComposerDraft(text))
                            },
                            onTargetChange = { target ->
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectComposerTarget(target))
                            },
                            onSubmit = {
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.SubmitComposerDraft)
                            },
                            onClose = {
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.SetComposerExpanded(false))
                            },
                            onApproveFocusedAgent = {
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.ApproveFocusedAgent)
                            },
                            onRejectFocusedAgent = {
                                viewModel.onEvent(WorkspaceTerminalViewModel.Event.RejectFocusedAgent)
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .then(
                                    if (isComposerInline) {
                                        Modifier.heightIn(min = bottomBarHeight)
                                    } else {
                                        Modifier.padding(
                                            start = ComposerCardMargin,
                                            top = ComposerCardMargin,
                                            end = ComposerCardMargin,
                                            bottom = bottomBarHeight + ComposerCardMargin,
                                        )
                                    }
                                ),
                        )
                    }
                }
            }
        }

        state.nameTarget?.let { target ->
            NameDialog(
                target = target,
                onSubmit = { name -> viewModel.onEvent(WorkspaceTerminalViewModel.Event.SubmitName(name)) },
                onDismiss = { viewModel.onEvent(WorkspaceTerminalViewModel.Event.DismissNameDialog) },
            )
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
                onRenameWorkspace = { ws ->
                    showHostSheet = false
                    openNameDialog(NameTarget.Group(ws.workspaceId, ws.label))
                },
                onCreateWorktree = { branch ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorktree(branch))
                },
                onFocusTab = { id ->
                    showHostSheet = false
                    viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
                },
                onNewTab = {
                    showHostSheet = false
                    openNameDialog(NameTarget.NewTab)
                },
                onRenameTab = { tab ->
                    showHostSheet = false
                    openNameDialog(NameTarget.Tab(tab.tabId, tab.label))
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

/**
 * Places horizontal divider lines above and below the terminal area, with the bottom bar below the bottom divider.
 * The terminal area uses the weight, so the dividers stay outside it and do not clip terminal text.
 */
@Composable
internal fun TerminalViewportFrame(
    terminalContent: @Composable BoxScope.() -> Unit,
    bottomBar: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val dividerColor = palette.text.copy(alpha = 0.14f)
    Column(modifier = modifier.fillMaxSize()) {
        HorizontalDivider(
            color = dividerColor,
            thickness = 1.dp,
            modifier = Modifier.testTag(TERMINAL_TOP_DIVIDER_TAG),
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag(TERMINAL_VIEWPORT_TAG),
            content = terminalContent,
        )

        HorizontalDivider(
            color = dividerColor,
            thickness = 1.dp,
            modifier = Modifier.testTag(TERMINAL_BOTTOM_DIVIDER_TAG),
        )

        bottomBar()
    }
}
