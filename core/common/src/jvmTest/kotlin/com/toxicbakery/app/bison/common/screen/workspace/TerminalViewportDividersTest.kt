package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.workspace.composable.SplitThumbBottomBar
import com.toxicbakery.app.bison.common.screen.workspace.composable.ZenCanvasTopHud
import com.toxicbakery.app.bison.common.terminal.ModifierKeyState
import com.toxicbakery.app.bison.common.terminal.TerminalSurfaceCanvas
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.test.Test
import kotlin.test.assertTrue

/** Layout tests for [TerminalViewportFrame], [ZenCanvasTopHud], and [TerminalSurfaceCanvas]. */
@OptIn(ExperimentalTestApi::class)
class TerminalViewportDividersTest {

    @Test
    fun dividersSitAboveAndBelowTerminalViewportWithoutOverlap() = runComposeUiTest {
        val sampleFrame = sampleSurfaceFrame()

        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(640.dp, 360.dp)) {
                    TerminalViewportFrame(
                        terminalContent = {
                            TerminalSurfaceCanvas(
                                surfaceFrame = sampleFrame,
                                fontSizeSp = 12f,
                                modifier = Modifier.fillMaxSize(),
                            )
                        },
                        bottomBar = {
                            SplitThumbBottomBar(
                                layout = TerminalBarLayout.SplitRow,
                                isDense = false,
                                modifierKeyState = ModifierKeyState(),
                                leftThumbKeys = listOf("Esc", "Tab"),
                                focusedPaneAgent = null,
                                composerExpanded = false,
                                composerDraft = "",
                                onSingleTapModifier = {},
                                onDoubleTapModifier = {},
                                onQuickKeyPress = {},
                                onArrowKeyPress = {},
                                onEnterPress = {},
                                onApproveFocusedAgent = {},
                                onRejectFocusedAgent = {},
                                onComposerExpandedChange = {},
                                modifier = Modifier.testTag("testBottomBar"),
                            )
                        },
                    )
                }
            }
        }

        waitForIdle()

        val topDividerBounds = onNodeWithTag(TERMINAL_TOP_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot
        val viewportBounds = onNodeWithTag(TERMINAL_VIEWPORT_TAG).fetchSemanticsNode().boundsInRoot
        val bottomDividerBounds = onNodeWithTag(TERMINAL_BOTTOM_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot
        val bottomBarBounds = onNodeWithTag("testBottomBar").fetchSemanticsNode().boundsInRoot

        assertTrue(topDividerBounds.height > 0f, "Top divider height must be positive")
        assertTrue(viewportBounds.height > 0f, "Terminal viewport height must be positive")
        assertTrue(bottomDividerBounds.height > 0f, "Bottom divider height must be positive")
        assertTrue(
            topDividerBounds.bottom <= viewportBounds.top,
            "Top divider bottom (${topDividerBounds.bottom}) must not overlap viewport top (${viewportBounds.top})",
        )
        assertTrue(
            bottomDividerBounds.top >= viewportBounds.bottom,
            "Bottom divider top (${bottomDividerBounds.top}) must not overlap viewport bottom (${viewportBounds.bottom})",
        )
        assertTrue(
            bottomBarBounds.top >= bottomDividerBounds.bottom,
            "Bottom bar top (${bottomBarBounds.top}) must stay below bottom divider (${bottomDividerBounds.bottom})",
        )
    }

    @Test
    fun dividersStayOutsideTerminalViewportWhenBottomBarIsHidden() = runComposeUiTest {
        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(640.dp, 360.dp)) {
                    TerminalViewportFrame(
                        terminalContent = {
                            TerminalSurfaceCanvas(
                                surfaceFrame = sampleSurfaceFrame(),
                                fontSizeSp = 12f,
                                modifier = Modifier.fillMaxSize(),
                            )
                        },
                    )
                }
            }
        }

        waitForIdle()

        val topDividerBounds = onNodeWithTag(TERMINAL_TOP_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot
        val viewportBounds = onNodeWithTag(TERMINAL_VIEWPORT_TAG).fetchSemanticsNode().boundsInRoot
        val bottomDividerBounds = onNodeWithTag(TERMINAL_BOTTOM_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot

        assertTrue(topDividerBounds.height > 0f, "Top divider height must be positive")
        assertTrue(bottomDividerBounds.height > 0f, "Bottom divider height must be positive")
        assertTrue(
            topDividerBounds.bottom <= viewportBounds.top,
            "Top divider must sit strictly above the terminal viewport",
        )
        assertTrue(
            bottomDividerBounds.top >= viewportBounds.bottom,
            "Bottom divider must sit strictly below the terminal viewport",
        )
    }

    @Test
    fun topHudAndViewportFrameKeepSingleTopAndBottomDivider() = runComposeUiTest {
        val machine = HostMachine(
            id = "epyc",
            name = "epyc",
            hostname = "127.0.0.1",
            username = "user",
        )

        setContent {
            BisonTheme {
                Column(modifier = Modifier.size(800.dp, 400.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = true,
                        activeMachine = machine,
                        activeBackbone = null,
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = emptyList(),
                        selection = HudSelection(),
                        federatedAgents = emptyList(),
                        onOpenMachineFederation = {},
                        onOpenHostSheet = {},
                        onFocusWorkspace = {},
                        onNewWorkspace = {},
                        onRenameWorkspace = {},
                        onFocusTab = {},
                        onNewTab = {},
                        onRenameTab = {},
                        onCloseTab = {},
                        onSplitRight = {},
                        onSplitDown = {},
                        onTogglePaneZoom = {},
                        onClosePane = {},
                        onToggleAgentDrawer = {},
                        modifier = Modifier.testTag("testTopHud"),
                    )

                    TerminalViewportFrame(
                        terminalContent = {
                            TerminalSurfaceCanvas(
                                surfaceFrame = sampleSurfaceFrame(),
                                fontSizeSp = 12f,
                                modifier = Modifier.fillMaxSize(),
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }
        }

        waitForIdle()

        onAllNodesWithTag(TERMINAL_TOP_DIVIDER_TAG).assertCountEquals(1)
        onAllNodesWithTag(TERMINAL_BOTTOM_DIVIDER_TAG).assertCountEquals(1)

        val topHudBounds = onNodeWithTag("testTopHud").fetchSemanticsNode().boundsInRoot
        val topDividerBounds = onNodeWithTag(TERMINAL_TOP_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot
        val viewportBounds = onNodeWithTag(TERMINAL_VIEWPORT_TAG).fetchSemanticsNode().boundsInRoot
        val bottomDividerBounds = onNodeWithTag(TERMINAL_BOTTOM_DIVIDER_TAG).fetchSemanticsNode().boundsInRoot

        assertTrue(
            topHudBounds.bottom <= topDividerBounds.top,
            "Top HUD must sit above the top terminal divider",
        )
        assertTrue(
            topDividerBounds.bottom <= viewportBounds.top,
            "Top divider must sit strictly above the terminal viewport",
        )
        assertTrue(
            bottomDividerBounds.top >= viewportBounds.bottom,
            "Bottom divider must sit strictly below the terminal viewport",
        )
    }

    private fun sampleSurfaceFrame(): PaneSurfaceFrame {
        val cols = 40
        val rows = 12
        val cells = List(cols * rows) { idx ->
            val ch = if (idx < 5) "hello"[idx] else ' '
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
                    paneId = "pane-1",
                    rect = SurfaceRect(x = 0u, y = 0u, width = 20u, height = rows.toUShort()),
                    focused = true,
                    agentStatus = AgentStatus.Blocked,
                ),
                PaneSurfacePane(
                    paneId = "pane-2",
                    rect = SurfaceRect(x = 20u, y = 0u, width = 20u, height = rows.toUShort()),
                    scroll = PaneSurfaceScroll(
                        offsetFromBottom = 5u,
                        maxScrollback = 40u,
                        viewportRows = rows.toUShort(),
                    ),
                ),
            ),
        )
    }
}
