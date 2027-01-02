package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.delegate.AgentActionDelegateImpl
import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.workspace.composable.ZenCanvasTopHud
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.SemanticNotificationBus
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.AppSettingsStore
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import com.toxicbakery.app.bison.store.appJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Recomposition isolation tests for [WorkspaceTerminalContent] and [ZenCanvasTopHud]. */
@OptIn(ExperimentalTestApi::class)
class WorkspaceRecompositionStabilityTest {

    @Test
    fun surfaceFrameUpdatesDoNotRecomposeHudBottomBarOrComposer() = runComposeUiTest {
        val harness = createHarness()
        var hudSlotCompositions = 0
        var bottomBarSlotCompositions = 0
        var composerSlotCompositions = 0
        var surfaceSlotCompositions = 0

        setContent {
            Box(modifier = Modifier.size(960.dp, 600.dp)) {
                WorkspaceTerminalContent(
                    viewModel = harness.viewModel,
                    onOpenMachineFederation = {},
                    topHudSlot = { layout, showStrip, onOpenHostSheet, onRequestKeyboard ->
                        SideEffect { hudSlotCompositions++ }
                        WorkspaceTopHudSlot(
                            viewModel = harness.viewModel,
                            layout = layout,
                            showStrip = showStrip,
                            onOpenMachineFederation = {},
                            onOpenHostSheet = onOpenHostSheet,
                            onRequestKeyboard = onRequestKeyboard,
                        )
                    },
                    terminalSurfaceSlot = { keyboardTriggerCountState, hasHardwareKeyboard ->
                        SideEffect { surfaceSlotCompositions++ }
                        WorkspaceTerminalSurfaceSlot(
                            viewModel = harness.viewModel,
                            keyboardTriggerCountState = keyboardTriggerCountState,
                            hasHardwareKeyboard = hasHardwareKeyboard,
                        )
                    },
                    bottomBarSlot = { layoutSpec, onHeightChanged ->
                        SideEffect { bottomBarSlotCompositions++ }
                        WorkspaceBottomBarSlot(
                            viewModel = harness.viewModel,
                            layoutSpec = layoutSpec,
                            onHeightChanged = onHeightChanged,
                        )
                    },
                    promptComposerSlot = { layoutSpec, showBottomBar, bottomBarHeightPxState ->
                        SideEffect { composerSlotCompositions++ }
                        WorkspacePromptComposerSlot(
                            viewModel = harness.viewModel,
                            layoutSpec = layoutSpec,
                            showBottomBar = showBottomBar,
                            bottomBarHeightPxState = bottomBarHeightPxState,
                        )
                    },
                )
            }
        }

        waitForIdle()
        val hudBefore = hudSlotCompositions
        val bottomBarBefore = bottomBarSlotCompositions
        val composerBefore = composerSlotCompositions

        repeat(10) { step ->
            harness.paneSurfaceBus.publish(MACHINE_ID, sampleFrame("frame-$step"))
            waitForIdle()
        }

        assertEquals(hudBefore, hudSlotCompositions, "Top HUD slot must not recompose on surface frames")
        assertEquals(bottomBarBefore, bottomBarSlotCompositions, "Bottom bar slot must not recompose on surface frames")
        assertEquals(composerBefore, composerSlotCompositions, "Composer slot must not recompose on surface frames")
        assertTrue(surfaceSlotCompositions >= 1, "Surface slot must compose")
    }

    @Test
    fun backboneRttAndComposerDraftUpdatesStayIsolatedFromOtherSlots() = runComposeUiTest {
        val harness = createHarness()
        var hudSlotCompositions = 0
        var bottomBarSlotCompositions = 0
        var surfaceSlotCompositions = 0

        setContent {
            Box(modifier = Modifier.size(960.dp, 600.dp)) {
                WorkspaceTerminalContent(
                    viewModel = harness.viewModel,
                    onOpenMachineFederation = {},
                    topHudSlot = { layout, showStrip, onOpenHostSheet, onRequestKeyboard ->
                        SideEffect { hudSlotCompositions++ }
                        WorkspaceTopHudSlot(
                            viewModel = harness.viewModel,
                            layout = layout,
                            showStrip = showStrip,
                            onOpenMachineFederation = {},
                            onOpenHostSheet = onOpenHostSheet,
                            onRequestKeyboard = onRequestKeyboard,
                        )
                    },
                    terminalSurfaceSlot = { keyboardTriggerCountState, hasHardwareKeyboard ->
                        SideEffect { surfaceSlotCompositions++ }
                        WorkspaceTerminalSurfaceSlot(
                            viewModel = harness.viewModel,
                            keyboardTriggerCountState = keyboardTriggerCountState,
                            hasHardwareKeyboard = hasHardwareKeyboard,
                        )
                    },
                    bottomBarSlot = { layoutSpec, onHeightChanged ->
                        SideEffect { bottomBarSlotCompositions++ }
                        WorkspaceBottomBarSlot(
                            viewModel = harness.viewModel,
                            layoutSpec = layoutSpec,
                            onHeightChanged = onHeightChanged,
                        )
                    },
                )
            }
        }

        waitForIdle()
        val hudBeforeRtt = hudSlotCompositions
        val surfaceBeforeRtt = surfaceSlotCompositions
        val bottomBarBeforeRtt = bottomBarSlotCompositions

        repeat(5) { step ->
            harness.sshStateManager.setBackbone(
                MACHINE_ID,
                ActiveBackbone.SshEndpoint(rttMs = 10 + step),
            )
            waitForIdle()
        }

        assertEquals(surfaceBeforeRtt, surfaceSlotCompositions, "RTT updates must not recompose surface slot")
        assertEquals(bottomBarBeforeRtt, bottomBarSlotCompositions, "RTT updates must not recompose bottom bar slot")
        assertEquals(hudBeforeRtt, hudSlotCompositions, "RTT updates must stay inside WorkspaceTopHudSlot")

        // Equal snapshots from steady-state polls must not invalidate the root slots.
        repeat(5) {
            harness.endpointSnapshotBus.publish(MACHINE_ID, sampleSnapshot())
            waitForIdle()
        }

        assertEquals(hudBeforeRtt, hudSlotCompositions, "Equal snapshots must not recompose top HUD parent")
        assertEquals(surfaceBeforeRtt, surfaceSlotCompositions, "Equal snapshots must not recompose surface slot")
        assertEquals(bottomBarBeforeRtt, bottomBarSlotCompositions, "Equal snapshots must not recompose bottom bar slot")

        // Draft edits in the prompt composer must not recompose the HUD or the surface slot.
        harness.viewModel.onEvent(WorkspaceTerminalViewModel.Event.SetComposerExpanded(true))
        waitForIdle()
        val hudBeforeDraft = hudSlotCompositions
        val surfaceBeforeDraft = surfaceSlotCompositions

        repeat(5) { step ->
            harness.viewModel.onEvent(WorkspaceTerminalViewModel.Event.UpdateComposerDraft("draft $step"))
            waitForIdle()
        }

        assertEquals(hudBeforeDraft, hudSlotCompositions, "Draft edits must not recompose HUD slot")
        assertEquals(surfaceBeforeDraft, surfaceSlotCompositions, "Draft edits must not recompose surface slot")
    }

    @Test
    fun zenCanvasTopHudSkipsWithNewEqualModelInstances() = runComposeUiTest {
        var tick by mutableIntStateOf(0)
        var hudRecompositionTriggerCount = 0
        val workspaces = listOf(
            ClientShellWorkspace(workspaceId = "w1", label = "main", focused = true),
        )
        val selection = HudSelection(
            activeWorkspace = workspaces.first(),
            workspaceTabs = listOf(ClientShellTab(tabId = "t1", workspaceId = "w1", label = "shell", focused = true)),
            activeTab = ClientShellTab(tabId = "t1", workspaceId = "w1", label = "shell", focused = true),
            activeTabPanes = listOf(ClientShellPane(paneId = "p1", workspaceId = "w1", tabId = "t1", focused = true)),
        )
        val onNoOp: () -> Unit = {}
        val onStringNoOp: (String) -> Unit = {}
        val onWsNoOp: (ClientShellWorkspace) -> Unit = {}
        val onTabNoOp: (ClientShellTab) -> Unit = {}

        setContent {
            BisonTheme {
                // Read tick to force this parent scope to recompose.
                val currentTick = tick
                val machine = HostMachine(
                    id = MACHINE_ID,
                    name = "epyc",
                    hostname = "127.0.0.1",
                    username = "user",
                )
                val backbone = ActiveBackbone.SshEndpoint(rttMs = 12)
                val selectionCopy = selection.copy()
                Box(modifier = Modifier.size(960.dp, 120.dp)) {
                    if (currentTick >= 0) {
                        hudRecompositionTriggerCount++
                    }
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = true,
                        activeMachine = machine,
                        activeBackbone = backbone,
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = workspaces,
                        selection = selectionCopy,
                        focusedPaneId = "p1",
                        federatedAgents = emptyList(),
                        onOpenMachineFederation = onNoOp,
                        onOpenHostSheet = onNoOp,
                        onFocusWorkspace = onStringNoOp,
                        onNewWorkspace = onNoOp,
                        onRenameWorkspace = onWsNoOp,
                        onFocusTab = onStringNoOp,
                        onNewTab = onNoOp,
                        onRenameTab = onTabNoOp,
                        onCloseTab = onStringNoOp,
                        onFocusPane = onStringNoOp,
                        onSplitRight = onNoOp,
                        onSplitDown = onNoOp,
                        onTogglePaneZoom = onNoOp,
                        onClosePane = onNoOp,
                        onToggleAgentDrawer = onNoOp,
                        onRequestKeyboard = onNoOp,
                        onAcknowledgeUpdate = onNoOp,
                    )
                }
            }
        }

        waitForIdle()
        assertEquals(1, hudRecompositionTriggerCount)

        tick = 1
        waitForIdle()
        assertEquals(2, hudRecompositionTriggerCount)
    }

    private data class Harness(
        val viewModel: WorkspaceTerminalViewModel,
        val sshStateManager: SshStateManager,
        val endpointSnapshotBus: EndpointSnapshotBus,
        val paneSurfaceBus: PaneSurfaceBus,
    )

    private fun createHarness(): Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val machine = HostMachine(
            id = MACHINE_ID,
            name = "epyc",
            hostname = "127.0.0.1",
            username = "user",
        )
        val io = InMemoryStoreIOProvider(
            mapOf(MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(machine))),
        )
        val machineStore = MachineStore(storeIOProvider = io, json = appJson, scope = scope)
        val appSettingsStore = AppSettingsStore(storeIOProvider = io, json = appJson, scope = scope)
        val sshStateManager = SshStateManager()
        val sshRequestManager = SshRequestManager()
        val endpointSnapshotBus = EndpointSnapshotBus()
        val paneSurfaceBus = PaneSurfaceBus()
        val semanticNotificationBus = SemanticNotificationBus()

        endpointSnapshotBus.publish(MACHINE_ID, sampleSnapshot())
        paneSurfaceBus.publish(MACHINE_ID, sampleFrame("initial"))
        sshStateManager.setBackbone(MACHINE_ID, ActiveBackbone.SshEndpoint(rttMs = 10))

        val machineDelegate = MachineViewModelDelegateImpl(
            machineStore = machineStore,
            sshRequestManager = sshRequestManager,
            endpointSnapshotBus = endpointSnapshotBus,
        )
        val agentDelegate = AgentActionDelegateImpl(
            sshRequestManager = sshRequestManager,
            semanticNotificationBus = semanticNotificationBus,
            endpointSnapshotBus = endpointSnapshotBus,
        )
        val viewModel = WorkspaceTerminalViewModel(
            machineId = MACHINE_ID,
            machineStore = machineStore,
            sshStateManager = sshStateManager,
            paneSurfaceBus = paneSurfaceBus,
            machineViewModelDelegate = machineDelegate,
            agentActionDelegate = agentDelegate,
            appSettingsStore = appSettingsStore,
        )
        return Harness(
            viewModel = viewModel,
            sshStateManager = sshStateManager,
            endpointSnapshotBus = endpointSnapshotBus,
            paneSurfaceBus = paneSurfaceBus,
        )
    }

    private fun sampleSnapshot(): ClientShellSnapshot = ClientShellSnapshot(
        focusedWorkspaceId = "w1",
        focusedTabId = "t1",
        focusedPaneId = "p1",
        workspaces = listOf(ClientShellWorkspace(workspaceId = "w1", label = "main", focused = true)),
        tabs = listOf(ClientShellTab(tabId = "t1", workspaceId = "w1", label = "shell", focused = true)),
        panes = listOf(ClientShellPane(paneId = "p1", workspaceId = "w1", tabId = "t1", focused = true)),
        agents = listOf(
            ClientShellAgent(
                paneId = "p1",
                workspaceId = "w1",
                tabId = "t1",
                name = "claude",
                agentStatus = AgentStatus.Working,
                focused = true,
            ),
        ),
    )

    private fun sampleFrame(text: String): PaneSurfaceFrame {
        val cols = 40
        val rows = 12
        val cells = List(cols * rows) { idx ->
            val ch = if (idx < text.length) text[idx] else ' '
            CellData(symbol = ch.toString())
        }
        return PaneSurfaceFrame(
            frame = FrameData(
                width = cols.toUShort(),
                height = rows.toUShort(),
                cells = cells,
            ),
            panes = listOf(
                PaneSurfacePane(
                    paneId = "p1",
                    rect = SurfaceRect(x = 0u, y = 0u, width = cols.toUShort(), height = rows.toUShort()),
                    focused = true,
                ),
            ),
        )
    }

    private companion object {
        const val MACHINE_ID = "epyc"
    }
}
