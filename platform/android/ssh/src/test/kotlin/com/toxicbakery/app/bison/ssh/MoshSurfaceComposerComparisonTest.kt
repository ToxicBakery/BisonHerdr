package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.mosh.surface.MoshSurfaceComposer
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.PaneLayoutPane
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneLayoutSplit
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Compares [MoshSurfaceComposer.compose] and [RealHerdrSshClient.buildCompositeSurfaceFrame] on one scaled multi-pane
 * layout (PR 8 test requirement).
 */
class MoshSurfaceComposerComparisonTest {

    @Test
    fun moshSurfaceComposerMatchesBuildCompositeSurfaceFrameForAScaledLayout() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val client = RealHerdrSshClient(
                sshDebugLog = SshDebugLog(),
                endpointSnapshotBus = EndpointSnapshotBus(),
                paneSurfaceBus = PaneSurfaceBus(),
                semanticNotificationBus = SemanticNotificationBus(),
                knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()),
                secretStore = InMemorySecretStore(),
                reconnectScope = scope,
                localNetworkGuard = permittedLocalNetwork(),
            )
            client.resizeViewport("box", cols = 80u, rows = 20u)

            val snapshot = ClientShellSnapshot(
                bootId = "boot-cmp",
                focusedPaneId = "w1:p2",
                panes = listOf(
                    ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1", label = "left"),
                    ClientShellPane(paneId = "w1:p2", workspaceId = "w1", tabId = "w1:t1", label = "right-top"),
                    ClientShellPane(paneId = "w1:p3", workspaceId = "w1", tabId = "w1:t1", label = "right-bottom"),
                ),
                agents = listOf(
                    ClientShellAgent(
                        paneId = "w1:p2",
                        displayAgent = "Codex",
                        agentStatus = AgentStatus.Working,
                        focused = true,
                    ),
                ),
            )
            val layout = PaneLayoutSnapshot(
                workspaceId = "w1",
                tabId = "w1:t1",
                zoomed = false,
                panes = listOf(
                    PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 60u, 40u), focused = false),
                    PaneLayoutPane("w1:p2", SurfaceRect(60u, 0u, 60u, 20u), focused = true),
                    PaneLayoutPane("w1:p3", SurfaceRect(60u, 20u, 60u, 20u), focused = false),
                ),
                splits = listOf(
                    PaneLayoutSplit(
                        id = "s0:root",
                        direction = PaneSurfaceSplitDirection.Vertical,
                        ratio = 0.5f,
                        rect = SurfaceRect(0u, 0u, 120u, 40u),
                    ),
                    PaneLayoutSplit(
                        id = "s1:r",
                        direction = PaneSurfaceSplitDirection.Horizontal,
                        ratio = 0.5f,
                        rect = SurfaceRect(60u, 0u, 60u, 40u),
                    ),
                ),
            )
            val ansiByPane = mapOf(
                "w1:p1" to "\u001b[1;34mLEFT-PANE\u001b[0m\nline two",
                "w1:p2" to "\u001b[38;2;12;34;56mAGENT-TOP\u001b[0m",
                "w1:p3" to "BOTTOM-TEXT",
            )

            val sshFrame = client.buildCompositeSurfaceFrame(
                machineId = "box",
                snapshot = snapshot,
                layout = layout,
                ansiByPane = ansiByPane,
            )
            val moshFrame = MoshSurfaceComposer.compose(
                snapshot = snapshot,
                layout = layout,
                revision = sshFrame.revision,
                fallbackAnsiByPane = ansiByPane,
                viewportCols = 80,
                viewportRows = 20,
            ).frame

            assertEquals(sshFrame.bootId, moshFrame.bootId)
            assertEquals(sshFrame.cols, moshFrame.cols)
            assertEquals(sshFrame.rows, moshFrame.rows)
            assertEquals(sshFrame.panes, moshFrame.panes)
            assertEquals(sshFrame.splits, moshFrame.splits)
            assertEquals(sshFrame.frame.cursor, moshFrame.frame.cursor)
            assertEquals(sshFrame.frame.cells, moshFrame.frame.cells)
        } finally {
            scope.cancel()
        }
    }
}
