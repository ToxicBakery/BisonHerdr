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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
import com.toxicbakery.app.bison.common.screen.machine.MOSH_STALE_REPLY_THRESHOLD_SECONDS
import com.toxicbakery.app.bison.common.screen.machine.moshHudStatus
import com.toxicbakery.app.bison.common.screen.machine.staleReplyAgeSeconds
import com.toxicbakery.app.bison.common.screen.machine.transportFeedbackResource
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
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.ssh.MoshMachineState
import com.toxicbakery.app.bison.version.AppVersion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.getString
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
    onShownMachineChanged: (String?) -> Unit = {},
) {
    val viewModel: WorkspaceTerminalViewModel by rememberViewModel(arg = machineId)
    val pendingTerminalFocus by navigationController.pendingTerminalFocus.collectAsState()

    LaunchedEffect(viewModel, onShownMachineChanged) {
        viewModel.state
            .map { state -> state.activeMachineId }
            .distinctUntilChanged()
            .collect { activeId -> onShownMachineChanged(activeId) }
    }

    LaunchedEffect(machineId, workspaceId) {
        if (workspaceId != null) {
            viewModel.onEvent(
                WorkspaceTerminalViewModel.Event.NavigateToTarget(
                    machineId = machineId,
                    workspaceId = workspaceId,
                    paneId = null,
                )
            )
        }
    }

    LaunchedEffect(viewModel, machineId, pendingTerminalFocus) {
        val target = pendingTerminalFocus ?: return@LaunchedEffect
        if (target.machineId != machineId) return@LaunchedEffect
        if (navigationController.consumeTerminalFocus(target)) {
            viewModel.onEvent(
                WorkspaceTerminalViewModel.Event.NavigateToTarget(
                    machineId = target.machineId,
                    workspaceId = target.workspaceId,
                    paneId = target.paneId,
                )
            )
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

    val onOpenMachineFederation = remember(navigationController) {
        { navigationController.goTo(ScreenKeyMachineFederation) }
    }

    WorkspaceTerminalContent(
        viewModel = viewModel,
        onOpenMachineFederation = onOpenMachineFederation,
    )
}

/**
 * Isolates each high-frequency state stream of [WorkspaceTerminalViewModel] into its own slot.
 *
 * Terminal frame updates recompose only the canvas slot. RTT updates recompose only the wide HUD slot.
 * Prompt draft edits recompose only the composer and bottom bar slots.
 */
@Composable
internal fun WorkspaceTerminalContent(
    viewModel: WorkspaceTerminalViewModel,
    onOpenMachineFederation: () -> Unit,
    modifier: Modifier = Modifier,
    topHudSlot: @Composable (
        layout: TerminalHudLayout,
        showStrip: Boolean,
        onOpenHostSheet: () -> Unit,
        onRequestKeyboard: () -> Unit,
    ) -> Unit = { layout, showStrip, onOpenHostSheet, onRequestKeyboard ->
        WorkspaceTopHudSlot(
            viewModel = viewModel,
            layout = layout,
            showStrip = showStrip,
            onOpenMachineFederation = onOpenMachineFederation,
            onOpenHostSheet = onOpenHostSheet,
            onRequestKeyboard = onRequestKeyboard,
        )
    },
    terminalSurfaceSlot: @Composable (
        keyboardTriggerCountState: IntState,
        hasHardwareKeyboard: Boolean,
    ) -> Unit = { keyboardTriggerCountState, hasHardwareKeyboard ->
        WorkspaceTerminalSurfaceSlot(
            viewModel = viewModel,
            keyboardTriggerCountState = keyboardTriggerCountState,
            hasHardwareKeyboard = hasHardwareKeyboard,
        )
    },
    bottomBarSlot: @Composable (
        layoutSpec: TerminalLayoutSpec,
        onHeightChanged: (Int) -> Unit,
    ) -> Unit = { layoutSpec, onHeightChanged ->
        WorkspaceBottomBarSlot(
            viewModel = viewModel,
            layoutSpec = layoutSpec,
            onHeightChanged = onHeightChanged,
        )
    },
    promptComposerSlot: @Composable BoxScope.(
        layoutSpec: TerminalLayoutSpec,
        showBottomBar: Boolean,
        bottomBarHeightPxState: IntState,
    ) -> Unit = { layoutSpec, showBottomBar, bottomBarHeightPxState ->
        WorkspacePromptComposerSlot(
            viewModel = viewModel,
            layoutSpec = layoutSpec,
            showBottomBar = showBottomBar,
            bottomBarHeightPxState = bottomBarHeightPxState,
        )
    },
) {
    val themePalette by viewModel.resolvedThemePalette.collectAsState()
    val showBottomBar by remember(viewModel) {
        viewModel.appSettings.map { it.splitThumbLayoutEnabled }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.appSettings.readNow { it.splitThumbLayoutEnabled } })

    WorkspaceTerminalBackHandler(viewModel = viewModel)

    BisonTheme(palette = themePalette) {
        val palette = LocalBisonPalette.current
        val keyboardTriggerCountState = remember { mutableIntStateOf(0) }
        val hasHardwareKeyboard = hasHardwareKeyboard()
        // The screen holds this state, and not the HUD: the sheet must stay open while the HUD is hidden. A text
        // field of the sheet opens the software keyboard, and the keyboard can hide the HUD.
        val showHostSheetState = remember { mutableStateOf(false) }
        // The height of the bottom bar. The composer card sits above the bar, and the inline composer covers it.
        val bottomBarHeightPxState = remember { mutableIntStateOf(0) }

        val onOpenHostSheet: () -> Unit = remember { { showHostSheetState.value = true } }
        val onRequestKeyboard: () -> Unit = remember { { keyboardTriggerCountState.intValue += 1 } }
        val onBottomBarHeightChanged: (Int) -> Unit = remember {
            { heightPx -> bottomBarHeightPxState.intValue = heightPx }
        }

        BoxWithConstraints(
            modifier = modifier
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
                    topHudSlot(
                        layoutSpec.hud,
                        layoutSpec.showsHudStrip,
                        onOpenHostSheet,
                        onRequestKeyboard,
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
                            terminalSurfaceSlot(keyboardTriggerCountState, hasHardwareKeyboard)

                            // Slide-Over Floating Agent Command Center Drawer (Right Edge)
                            WorkspaceAgentDrawerSlot(
                                viewModel = viewModel,
                                isCompactWidth = layoutSpec.isCompactWidth,
                            )
                        },
                        bottomBar = {
                            // 3. Non-Overlapping Ergonomic Split-Thumb Bottom Controls & Prompt Composer Pill
                            if (showBottomBar) {
                                bottomBarSlot(layoutSpec, onBottomBarHeightChanged)
                            }
                        },
                    )

                    // 4. The open prompt composer. It is an overlay, so the terminal keeps its size. The card sits
                    // above the bottom bar. The inline row covers the bottom bar and has at least its height.
                    promptComposerSlot(layoutSpec, showBottomBar, bottomBarHeightPxState)

                    // 5. Transient transport feedback (paste refusal, paste failure, prompt not sent).
                    WorkspaceTransportFeedbackSlot(
                        viewModel = viewModel,
                        showBottomBar = showBottomBar,
                        bottomBarHeightPxState = bottomBarHeightPxState,
                    )
                }
            }
        }

        WorkspaceNameDialogSlot(viewModel = viewModel)

        // The host sheet is a dialog. It is not in the HUD, so it stays open while the HUD is hidden.
        WorkspaceHostSheetSlot(
            viewModel = viewModel,
            showHostSheetState = showHostSheetState,
            onOpenMachineFederation = onOpenMachineFederation,
        )
    }
}

/**
 * Registers the back handler in an isolated scope so overlay changes do not recompose the full screen.
 *
 * System Back closes the top overlay first. With no open overlay, this handler is off, and the back handler of
 * NavDisplay removes the screen. This handler is in the content of NavDisplay, so it gets the event first.
 */
@Composable
private fun WorkspaceTerminalBackHandler(viewModel: WorkspaceTerminalViewModel) {
    val hasTopOverlay by remember(viewModel) {
        viewModel.state.map { it.topOverlay != null }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.topOverlay != null } })

    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = hasTopOverlay,
        onBackCompleted = { viewModel.onEvent(WorkspaceTerminalViewModel.Event.DismissTopOverlay) },
    )
}

/** Collects only the state streams needed by [ZenCanvasTopHud]. */
@Composable
internal fun WorkspaceTopHudSlot(
    viewModel: WorkspaceTerminalViewModel,
    layout: TerminalHudLayout,
    showStrip: Boolean,
    onOpenMachineFederation: () -> Unit,
    onOpenHostSheet: () -> Unit,
    onRequestKeyboard: () -> Unit,
) {
    val hudMachine = rememberHudMachine(viewModel)
    val activeBackbone by remember(viewModel, layout) {
        if (layout == TerminalHudLayout.Wide) {
            viewModel.activeBackbone
        } else {
            // Compact HUD does not show RTT, so strip rttMs to keep RTT ticks from recomposing it.
            viewModel.activeBackbone.map(::withoutLatencyMs).distinctUntilChanged()
        }
    }.collectAsState(
        initial = remember(viewModel, layout) {
            viewModel.activeBackbone.readNow { bb ->
                if (layout == TerminalHudLayout.Wide) bb else withoutLatencyMs(bb)
            }
        },
    )
    val roamingStatus by viewModel.roamingStatus.collectAsState()
    val activeMoshState by viewModel.activeMoshState.collectAsState()
    val workspaces by remember(viewModel) {
        viewModel.activeSnapshot.map { it?.workspaces.orEmpty() }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow { it?.workspaces.orEmpty() } })
    val shellSelection by remember(viewModel) {
        viewModel.activeSnapshot.map(::shellHudSelection).distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow(::shellHudSelection) })
    val focusedPaneId by remember(viewModel) {
        viewModel.activeSnapshot.map { it?.focusedPaneId }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow { it?.focusedPaneId } })
    val staleReplySeconds = rememberMoshStaleReplySeconds(
        activeBackbone = activeBackbone,
        roamingStatus = roamingStatus,
        moshState = activeMoshState,
    )
    val moshStatus = remember(activeBackbone, activeMoshState, focusedPaneId, staleReplySeconds) {
        moshHudStatus(
            backbone = activeBackbone,
            moshState = activeMoshState,
            focusedPaneId = focusedPaneId,
            staleReplySeconds = staleReplySeconds,
        )
    }
    val federatedAgents by viewModel.federatedAgents.collectAsState()
    val hudOpacity by remember(viewModel) {
        viewModel.hudOpacityFlow()
    }.collectAsState(initial = remember(viewModel) { viewModel.currentHudOpacity() })
    val availableUpdateVersion by remember(viewModel) {
        viewModel.appSettings
            .map { VersionCheck.unseenReleaseVersion(it, AppVersion.CODE) }
            .distinctUntilChanged()
    }.collectAsState(
        initial = remember(viewModel) {
            viewModel.appSettings.readNow { VersionCheck.unseenReleaseVersion(it, AppVersion.CODE) }
        },
    )

    ZenCanvasTopHud(
        layout = layout,
        showStrip = showStrip,
        activeMachine = hudMachine,
        activeBackbone = activeBackbone,
        roamingStatus = roamingStatus,
        workspaces = workspaces,
        selection = shellSelection,
        focusedPaneId = focusedPaneId,
        federatedAgents = federatedAgents,
        hudOpacity = hudOpacity,
        onOpenMachineFederation = onOpenMachineFederation,
        onOpenHostSheet = onOpenHostSheet,
        onFocusWorkspace = { id ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusWorkspace(id))
        },
        onNewWorkspace = {
            val currentWorkspaces = viewModel.activeSnapshot.value?.workspaces.orEmpty()
            viewModel.onEvent(
                WorkspaceTerminalViewModel.Event.OpenNameDialog(
                    NameTarget.NewGroup(automaticGroupName(currentWorkspaces))
                )
            )
        },
        onRenameWorkspace = { ws ->
            viewModel.onEvent(
                WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.Group(ws.workspaceId, ws.label))
            )
        },
        onFocusTab = { id ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
        },
        onNewTab = {
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.NewTab))
        },
        onRenameTab = { tab ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.Tab(tab.tabId, tab.label)))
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
        onRequestKeyboard = onRequestKeyboard,
        availableUpdateVersion = availableUpdateVersion,
        onAcknowledgeUpdate = {
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.AcknowledgeReleaseUpdate)
            onOpenMachineFederation()
        },
        moshStatus = moshStatus,
        onRefreshPane = {
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.RefreshPane())
        },
        onRetryControlLane = {
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.RetryControlLane)
        },
    )
}

/** Collects [WorkspaceTerminalViewModel.activeSurfaceFrame] in isolation so terminal frames only recompose the canvas. */
@Composable
internal fun WorkspaceTerminalSurfaceSlot(
    viewModel: WorkspaceTerminalViewModel,
    keyboardTriggerCountState: IntState,
    hasHardwareKeyboard: Boolean,
) {
    val activeSurfaceFrame by viewModel.activeSurfaceFrame.collectAsState()
    val selectionRange by remember(viewModel) {
        viewModel.state.map { it.selectionRange }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.selectionRange } })
    val isComposerExpanded by remember(viewModel) {
        viewModel.state.map { it.isComposerExpanded }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.isComposerExpanded } })
    val fontSizeSp by remember(viewModel) {
        combine(
            viewModel.activeMachine.map { it?.fontSizeSp }.distinctUntilChanged(),
            viewModel.appSettings.map { it.defaultFontSizeSp }.distinctUntilChanged(),
        ) { machineFontSize, defaultFontSize ->
            machineFontSize ?: defaultFontSize
        }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.currentFontSizeSp() })
    val predictiveEchoUnderlines by remember(viewModel) {
        viewModel.appSettings.map { it.predictiveEchoUnderlines }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.appSettings.readNow { it.predictiveEchoUnderlines } })

    TerminalSurfaceCanvas(
        surfaceFrame = rememberSelectionFrame(
            liveFrame = activeSurfaceFrame,
            selection = selectionRange,
            onSelectionLost = {
                viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectionChanged(null))
            },
        ),
        fontSizeSp = fontSizeSp,
        predictiveEchoUnderlines = predictiveEchoUnderlines,
        keyboardTriggerCount = keyboardTriggerCountState.intValue,
        // The dialogs have their own window, so only the composer needs the focus here.
        holdsKeyboardFocus = hasHardwareKeyboard && !isComposerExpanded,
        selection = selectionRange,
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
}

/** Collects [WorkspaceTerminalViewModel.federatedAgents] for the drawer only while the drawer is open. */
@Composable
private fun BoxScope.WorkspaceAgentDrawerSlot(
    viewModel: WorkspaceTerminalViewModel,
    isCompactWidth: Boolean,
) {
    val isAgentDrawerOpen by remember(viewModel) {
        viewModel.state.map { it.isAgentDrawerOpen }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.isAgentDrawerOpen } })
    if (!isAgentDrawerOpen) return

    val federatedAgents by viewModel.federatedAgents.collectAsState()
    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
        AgentCommandCenterDrawer(
            agents = federatedAgents,
            fillsWidth = isCompactWidth,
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

/** Collects only the state streams needed by [SplitThumbBottomBar]. */
@Composable
internal fun WorkspaceBottomBarSlot(
    viewModel: WorkspaceTerminalViewModel,
    layoutSpec: TerminalLayoutSpec,
    onHeightChanged: (Int) -> Unit,
) {
    val modifierKeyState by remember(viewModel) {
        viewModel.state.map { it.modifierKeyState }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.modifierKeyState } })
    val composerExpanded by remember(viewModel) {
        viewModel.state.map { it.isComposerExpanded }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.isComposerExpanded } })
    val composerDraft by remember(viewModel) {
        viewModel.state.map { it.composerDraft }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.composerDraft } })
    val leftThumbKeys by remember(viewModel) {
        viewModel.appSettings.map { it.leftThumbKeys }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.appSettings.readNow { it.leftThumbKeys } })
    val focusedAgent by remember(viewModel) {
        viewModel.focusedAgentFlow()
    }.collectAsState(initial = remember(viewModel) { viewModel.currentFocusedAgent() })
    val hudOpacity by remember(viewModel) {
        viewModel.hudOpacityFlow()
    }.collectAsState(initial = remember(viewModel) { viewModel.currentHudOpacity() })

    val isComposerInline = layoutSpec.composer == TerminalComposerLayout.InlineRow
    SplitThumbBottomBar(
        layout = layoutSpec.bar,
        isDense = layoutSpec.isBarDense,
        modifierKeyState = modifierKeyState,
        leftThumbKeys = leftThumbKeys,
        focusedPaneAgent = focusedAgent,
        composerExpanded = composerExpanded,
        composerDraft = composerDraft,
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
            .onSizeChanged { onHeightChanged(it.height) }
            // The inline composer covers the bar. Then a screen reader must not find
            // the controls of the bar.
            .then(
                if (composerExpanded && isComposerInline) {
                    Modifier.clearAndSetSemantics { }
                } else {
                    Modifier
                }
            ),
    )
}

/** Collects composer state streams only while the prompt composer is open. */
@Composable
internal fun BoxScope.WorkspacePromptComposerSlot(
    viewModel: WorkspaceTerminalViewModel,
    layoutSpec: TerminalLayoutSpec,
    showBottomBar: Boolean,
    bottomBarHeightPxState: IntState,
) {
    val isComposerExpanded by remember(viewModel) {
        viewModel.state.map { it.isComposerExpanded }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.isComposerExpanded } })
    if (!isComposerExpanded) return

    val draft by remember(viewModel) {
        viewModel.state.map { it.composerDraft }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.composerDraft } })
    val target by remember(viewModel) {
        viewModel.state.map { it.composerTarget }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.composerTarget } })
    val availableAgents by remember(viewModel) {
        viewModel.activeSnapshot.map { it?.agents.orEmpty() }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow { it?.agents.orEmpty() } })
    val queuedPromptCount by remember(viewModel) {
        viewModel.queuedPromptsForActiveMachine.map { it.size }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.queuedPromptsForActiveMachine.readNow { it.size } })
    val isFocusedAgentBlocked by remember(viewModel) {
        viewModel.focusedAgentFlow()
            .map { it?.agentStatus == AgentStatus.Blocked }
            .distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.currentFocusedAgent()?.agentStatus == AgentStatus.Blocked })

    val isComposerInline = layoutSpec.composer == TerminalComposerLayout.InlineRow
    val bottomBarHeight = if (showBottomBar) {
        with(LocalDensity.current) { bottomBarHeightPxState.intValue.toDp() }
    } else {
        0.dp
    }

    PromptComposer(
        layout = layoutSpec.composer,
        isCompactWidth = layoutSpec.isCompactWidth,
        draft = draft,
        target = target,
        availableAgents = availableAgents,
        queuedPromptCount = queuedPromptCount,
        isFocusedAgentBlocked = isFocusedAgentBlocked,
        onDraftChange = { text ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateComposerDraft(text))
        },
        onTargetChange = { nextTarget ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.SelectComposerTarget(nextTarget))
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

/** Collects [WorkspaceTerminalViewModel.transportFeedback] in an isolated slot without recomposing the canvas. */
@Composable
private fun BoxScope.WorkspaceTransportFeedbackSlot(
    viewModel: WorkspaceTerminalViewModel,
    showBottomBar: Boolean,
    bottomBarHeightPxState: IntState,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.transportFeedback.collect { feedback ->
            val message = getString(transportFeedbackResource(feedback))
            snackbarHostState.showSnackbar(message)
        }
    }
    val bottomPadding = if (showBottomBar) {
        with(LocalDensity.current) { bottomBarHeightPxState.intValue.toDp() }
    } else {
        0.dp
    }
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = bottomPadding + ComposerCardMargin)
            .testTag("workspaceTransportFeedbackHost"),
    )
}

/** Collects [WorkspaceTerminalViewModel.State.nameTarget] only for [NameDialog]. */
@Composable
private fun WorkspaceNameDialogSlot(viewModel: WorkspaceTerminalViewModel) {
    val nameTarget by remember(viewModel) {
        viewModel.state.map { it.nameTarget }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.nameTarget } })

    nameTarget?.let { target ->
        NameDialog(
            target = target,
            onSubmit = { name -> viewModel.onEvent(WorkspaceTerminalViewModel.Event.SubmitName(name)) },
            onDismiss = { viewModel.onEvent(WorkspaceTerminalViewModel.Event.DismissNameDialog) },
        )
    }
}

/** Collects host-sheet state streams only while the host sheet is open. */
@Composable
private fun WorkspaceHostSheetSlot(
    viewModel: WorkspaceTerminalViewModel,
    showHostSheetState: MutableState<Boolean>,
    onOpenMachineFederation: () -> Unit,
) {
    if (!showHostSheetState.value) return

    val hudMachine = rememberHudMachine(viewModel)
    val knownMachines by viewModel.knownMachines.collectAsState()
    val activeBackbone by viewModel.activeBackbone.collectAsState()
    val activeMoshState by viewModel.activeMoshState.collectAsState()
    val workspaces by remember(viewModel) {
        viewModel.activeSnapshot.map { it?.workspaces.orEmpty() }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow { it?.workspaces.orEmpty() } })
    val shellSelection by remember(viewModel) {
        viewModel.activeSnapshot.map(::shellHudSelection).distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow(::shellHudSelection) })
    val focusedPaneId by remember(viewModel) {
        viewModel.activeSnapshot.map { it?.focusedPaneId }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.activeSnapshot.readNow { it?.focusedPaneId } })
    val moshStatus = remember(activeBackbone, activeMoshState, focusedPaneId) {
        moshHudStatus(
            backbone = activeBackbone,
            moshState = activeMoshState,
            focusedPaneId = focusedPaneId,
            staleReplySeconds = null,
        )
    }

    HostWorkspaceSheet(
        activeMachine = hudMachine,
        knownMachines = knownMachines,
        workspaces = workspaces,
        selection = shellSelection,
        focusedPaneId = focusedPaneId,
        activeBackbone = activeBackbone,
        moshStatus = moshStatus,
        onDismiss = { showHostSheetState.value = false },
        onSelectMachine = { id ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.SwitchMachine(id))
        },
        onOpenMachineFederation = {
            showHostSheetState.value = false
            onOpenMachineFederation()
        },
        onFocusWorkspace = { id ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusWorkspace(id))
        },
        onCreateWorkspace = { label ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorkspace(label))
        },
        onRenameWorkspace = { ws ->
            showHostSheetState.value = false
            viewModel.onEvent(
                WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.Group(ws.workspaceId, ws.label))
            )
        },
        onCreateWorktree = { branch ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CreateWorktree(branch))
        },
        onFocusTab = { id ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusTab(id))
        },
        onNewTab = {
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.NewTab))
        },
        onRenameTab = { tab ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.OpenNameDialog(NameTarget.Tab(tab.tabId, tab.label)))
        },
        onCloseTab = { id ->
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.CloseTab(id))
        },
        onFocusPane = { id ->
            showHostSheetState.value = false
            viewModel.onEvent(WorkspaceTerminalViewModel.Event.FocusPane(id))
        },
    )
}

@Composable
private fun rememberHudMachine(viewModel: WorkspaceTerminalViewModel): HostMachine {
    val activeMachine by viewModel.activeMachine.collectAsState()
    val activeMachineId by remember(viewModel) {
        viewModel.state.map { it.activeMachineId }.distinctUntilChanged()
    }.collectAsState(initial = remember(viewModel) { viewModel.state.readNow { it.activeMachineId } })
    return remember(activeMachine, activeMachineId) {
        activeMachine ?: HostMachine(
            id = activeMachineId,
            name = activeMachineId,
            hostname = "127.0.0.1",
            username = "user",
        )
    }
}

private fun shellHudSelection(snapshot: ClientShellSnapshot?): HudSelection =
    hudSelection(
        workspaces = snapshot?.workspaces.orEmpty(),
        tabs = snapshot?.tabs.orEmpty(),
        panes = snapshot?.panes.orEmpty(),
        focusedWorkspaceId = snapshot?.focusedWorkspaceId,
        focusedTabId = snapshot?.focusedTabId,
    )

private fun WorkspaceTerminalViewModel.focusedAgentFlow(): Flow<ClientShellAgent?> {
    val surfaceFocusedPaneId = activeSurfaceFrame
        .map { frame -> frame?.panes?.firstOrNull { it.focused }?.paneId }
        .distinctUntilChanged()
    return combine(activeSnapshot, surfaceFocusedPaneId) { snap, surfacePaneId ->
        resolveFocusedAgent(snap, surfacePaneId)
    }.distinctUntilChanged()
}

private fun WorkspaceTerminalViewModel.currentFocusedAgent(): ClientShellAgent? =
    resolveFocusedAgent(
        snapshot = activeSnapshot.value,
        surfaceFocusedPaneId = activeSurfaceFrame.value?.panes?.firstOrNull { it.focused }?.paneId,
    )

private fun resolveFocusedAgent(
    snapshot: ClientShellSnapshot?,
    surfaceFocusedPaneId: String?,
): ClientShellAgent? = snapshot?.let { snap ->
    val fPaneId = snap.focusedPaneId ?: surfaceFocusedPaneId
    snap.agents.firstOrNull { it.paneId == fPaneId } ?: snap.agents.firstOrNull { it.focused }
}

private fun WorkspaceTerminalViewModel.hudOpacityFlow(): Flow<Float> =
    combine(
        state.map { it.isTypingHudFaded }.distinctUntilChanged(),
        appSettings.map { it.autoFadeHudWhileTyping }.distinctUntilChanged(),
    ) { isTypingHudFaded, autoFadeHudWhileTyping ->
        if (isTypingHudFaded && autoFadeHudWhileTyping) 0.85f else 1f
    }.distinctUntilChanged()

private fun WorkspaceTerminalViewModel.currentHudOpacity(): Float =
    if (state.value.isTypingHudFaded && appSettings.value.autoFadeHudWhileTyping) 0.85f else 1f

private fun WorkspaceTerminalViewModel.currentFontSizeSp(): Float =
    activeMachine.value?.fontSizeSp ?: appSettings.value.defaultFontSizeSp

private inline fun <T, R> StateFlow<T>.readNow(transform: (T) -> R): R = transform(value)

private fun withoutLatencyMs(backbone: ActiveBackbone?): ActiveBackbone? = when (backbone) {
    is ActiveBackbone.MoshUdp -> backbone.copy(rttMs = ActiveBackbone.UNMEASURED_RTT_MS)
    is ActiveBackbone.SshEndpoint -> backbone.copy(rttMs = ActiveBackbone.UNMEASURED_RTT_MS)
    null -> null
}

/**
 * Tracks the elapsed seconds since the newest authentic Mosh reply once silence reaches
 * [MOSH_STALE_REPLY_THRESHOLD_SECONDS] while the session is not parked. Starts no timer for SSH sessions or parked
 * Mosh sessions.
 */
@Composable
private fun rememberMoshStaleReplySeconds(
    activeBackbone: ActiveBackbone?,
    roamingStatus: RoamingStatus,
    moshState: MoshMachineState?,
): Long? {
    val newestReplyMark = moshState?.newestReplyMark
    val isActiveMosh = activeBackbone is ActiveBackbone.MoshUdp &&
        roamingStatus != RoamingStatus.SurfaceParked &&
        newestReplyMark != null
    val state by produceState<Long?>(
        initialValue = if (isActiveMosh) staleReplyAgeSeconds(newestReplyMark, isParked = false) else null,
        isActiveMosh,
        newestReplyMark,
    ) {
        if (!isActiveMosh) {
            value = null
            return@produceState
        }
        val thresholdMs = MOSH_STALE_REPLY_THRESHOLD_SECONDS * 1_000L
        while (true) {
            val elapsedMs = newestReplyMark.elapsedNow().inWholeMilliseconds
            val staleSeconds = (elapsedMs / 1_000L).takeIf { it >= MOSH_STALE_REPLY_THRESHOLD_SECONDS }
            value = staleSeconds
            val waitMs = if (elapsedMs < thresholdMs) {
                (thresholdMs - elapsedMs).coerceAtLeast(100L)
            } else {
                (1_000L - (elapsedMs % 1_000L)).coerceAtLeast(100L)
            }
            delay(waitMs)
        }
    }
    return state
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
