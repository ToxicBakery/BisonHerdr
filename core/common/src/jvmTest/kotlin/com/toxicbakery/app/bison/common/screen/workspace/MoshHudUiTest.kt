package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.machine.MoshControlLaneDisplay
import com.toxicbakery.app.bison.common.screen.machine.MoshHudStatus
import com.toxicbakery.app.bison.common.screen.machine.MoshPaneMarkDisplay
import com.toxicbakery.app.bison.common.screen.workspace.composable.ZenCanvasTopHud
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.ssh.MoshPaneStatusMark
import kotlin.test.Test
import kotlin.test.assertEquals

/** Compose UI tests for Mosh latency text, contact age, marks, size lock, and Refresh pane in [ZenCanvasTopHud]. */
@OptIn(ExperimentalTestApi::class)
class MoshHudUiTest {

    private val machine = HostMachine(
        id = "epyc",
        name = "epyc",
        hostname = "127.0.0.1",
        username = "ian",
    )

    @Test
    fun wideHudShowsMoshRttAndSshPollText() = runComposeUiTest {
        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 160.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 24),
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("hudHostSwitcherPill").assertTextContains("RTT 24 ms", substring = true)
    }

    @Test
    fun wideHudShowsSshPollTextForSshEndpoint() = runComposeUiTest {
        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 160.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.SshEndpoint(rttMs = 12),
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("hudHostSwitcherPill").assertTextContains("poll 12 ms", substring = true)
    }

    @Test
    fun moshPaneHeaderShowsSizeLockLastReplyControlLaneAndRefreshAction() = runComposeUiTest {
        var refreshClicks = 0
        var retryClicks = 0
        val moshStatus = MoshHudStatus(
            controlLane = MoshControlLaneDisplay.NeedsLogin,
            staleReplySeconds = 7L,
            focusedPaneMarks = listOf(MoshPaneMarkDisplay.SizeLock),
            paneMarks = mapOf("w1:p1" to MoshPaneStatusMark.Mosh),
            canRefreshFocusedPane = true,
        )

        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 200.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 18),
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = emptyList(),
                        selection = HudSelection(),
                        federatedAgents = emptyList(),
                        moshStatus = moshStatus,
                        onRefreshPane = { refreshClicks += 1 },
                        onRetryControlLane = { retryClicks += 1 },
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("moshControlLaneMark")
            .assertIsDisplayed()
            .assertTextContains("control lane needs login")
            .performClick()
        onNodeWithTag("moshLastReplyMark")
            .assertIsDisplayed()
            .assertTextContains("Last reply 7 s ago")
        onNodeWithTag("moshPaneSizeLockMark")
            .assertIsDisplayed()
            .assertTextContains("size set by this tablet", substring = true)
        onNodeWithTag("moshRefreshPaneButton")
            .assertIsDisplayed()
            .assertTextContains("Refresh pane", substring = true)
            .performClick()

        // Splits menu also exposes "Refresh pane".
        onNodeWithTag("hudSplitPill").performClick()
        waitForIdle()
        onNodeWithTag("hudRefreshPaneItem")
            .assertIsDisplayed()
            .performClick()

        assertEquals(1, retryClicks)
        assertEquals(2, refreshClicks)
    }

    @Test
    fun moshPaneHeaderShowsUdpLossReasonUnconfirmedKeysAndControlLaneOffline() = runComposeUiTest {
        val moshStatus = MoshHudStatus(
            controlLane = MoshControlLaneDisplay.Offline,
            focusedPaneMarks = listOf(
                MoshPaneMarkDisplay.UdpBlocked("No UDP reply after the network change"),
                MoshPaneMarkDisplay.NotConfirmed(3),
            ),
            canRefreshFocusedPane = false,
        )

        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 200.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.SshEndpoint(
                            rttMs = 15,
                            fallbackReason = "No UDP reply after the network change",
                        ),
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = emptyList(),
                        selection = HudSelection(),
                        federatedAgents = emptyList(),
                        moshStatus = moshStatus,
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("moshControlLaneMark").assertTextContains("control lane offline")
        onNodeWithTag("moshPaneStatusMark").assertTextContains("No UDP reply after the network change")
        onNodeWithTag("moshPaneNotConfirmedMark").assertTextContains("3 keys were not confirmed")
    }

    @Test
    fun moshPaneHeaderShowsInUseElsewhereAndMoshFailedMarks() = runComposeUiTest {
        val moshStatus = MoshHudStatus(
            focusedPaneMarks = listOf(
                MoshPaneMarkDisplay.InUseElsewhere,
                MoshPaneMarkDisplay.Failed(null),
            ),
        )

        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 200.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 0),
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = emptyList(),
                        selection = HudSelection(),
                        federatedAgents = emptyList(),
                        moshStatus = moshStatus,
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("hudHostSwitcherPill").assertTextContains("RTT –", substring = true)
        onNodeWithText("pane in use on another device").assertIsDisplayed()
        onNodeWithText("Mosh failed").assertIsDisplayed()
    }

    @Test
    fun moshPaneHeaderShowsCauseReasonAndSingleUnconfirmedKey() = runComposeUiTest {
        val moshStatus = MoshHudStatus(
            controlLane = MoshControlLaneDisplay.OfflineWithCause("timeout"),
            focusedPaneMarks = listOf(
                MoshPaneMarkDisplay.Failed("exit 1"),
                MoshPaneMarkDisplay.NotConfirmed(1),
            ),
        )

        setContent {
            BisonTheme {
                Box(modifier = Modifier.size(960.dp, 200.dp)) {
                    ZenCanvasTopHud(
                        layout = TerminalHudLayout.Wide,
                        showStrip = false,
                        activeMachine = machine,
                        activeBackbone = ActiveBackbone.SshEndpoint(rttMs = 0),
                        roamingStatus = RoamingStatus.Healthy,
                        workspaces = emptyList(),
                        selection = HudSelection(),
                        federatedAgents = emptyList(),
                        moshStatus = moshStatus,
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
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("hudHostSwitcherPill").assertTextContains("poll –", substring = true)
        onNodeWithTag("moshControlLaneMark").assertTextContains("control lane offline: timeout")
        onNodeWithTag("moshPaneStatusMark").assertTextContains("Mosh failed: exit 1")
        onNodeWithTag("moshPaneNotConfirmedMark").assertTextContains("1 key was not confirmed")
    }
}
