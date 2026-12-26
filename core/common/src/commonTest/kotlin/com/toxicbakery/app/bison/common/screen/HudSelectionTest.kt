package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.workspace.HudSelection
import com.toxicbakery.app.bison.common.screen.workspace.hudSelection
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Tests the selection of the workspace, the tabs, and the panes that the HUD and the host sheet show. */
class HudSelectionTest {

    private val workspaces = listOf(
        ClientShellWorkspace(workspaceId = "w1", label = "core"),
        ClientShellWorkspace(workspaceId = "w2", label = "mosh", focused = true),
    )
    private val tabs = listOf(
        ClientShellTab(tabId = "w1:t1", workspaceId = "w1", number = 1, label = "a"),
        ClientShellTab(tabId = "w2:t1", workspaceId = "w2", number = 1, label = "b"),
        ClientShellTab(tabId = "w2:t2", workspaceId = "w2", number = 2, label = "c", focused = true),
    )
    private val panes = listOf(
        ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1"),
        ClientShellPane(paneId = "w2:p1", workspaceId = "w2", tabId = "w2:t1"),
        ClientShellPane(paneId = "w2:p2", workspaceId = "w2", tabId = "w2:t2"),
        ClientShellPane(paneId = "w2:p3", workspaceId = "w2", tabId = "w2:t2"),
    )

    @Test
    fun theFocusedIdsSelectTheWorkspaceAndTheTab() {
        val selection = hudSelection(workspaces, tabs, panes, focusedWorkspaceId = "w2", focusedTabId = "w2:t1")
        assertEquals("w2", selection.activeWorkspace?.workspaceId)
        assertEquals(listOf("w2:t1", "w2:t2"), selection.workspaceTabs.map { it.tabId })
        assertEquals("w2:t1", selection.activeTab?.tabId)
        assertEquals(listOf("w2:p1"), selection.activeTabPanes.map { it.paneId })
        assertEquals(1, selection.activeTabPosition)
    }

    @Test
    fun withNoFocusedIdsTheFocusFlagsSelectTheWorkspaceAndTheTab() {
        val selection = hudSelection(workspaces, tabs, panes, focusedWorkspaceId = null, focusedTabId = null)
        assertEquals("w2", selection.activeWorkspace?.workspaceId)
        assertEquals("w2:t2", selection.activeTab?.tabId)
        assertEquals(listOf("w2:p2", "w2:p3"), selection.activeTabPanes.map { it.paneId })
        assertEquals(2, selection.activeTabPosition)
    }

    @Test
    fun withNoFocusTheFirstWorkspaceAndItsFirstTabAreActive() {
        val selection = hudSelection(
            workspaces = workspaces.map { it.copy(focused = false) },
            tabs = tabs.map { it.copy(focused = false) },
            panes = panes,
            focusedWorkspaceId = "unknown",
            focusedTabId = "unknown",
        )
        assertEquals("w1", selection.activeWorkspace?.workspaceId)
        assertEquals("w1:t1", selection.activeTab?.tabId)
        assertEquals(listOf("w1:p1"), selection.activeTabPanes.map { it.paneId })
    }

    @Test
    fun aWorkspaceWithNoTabShowsAllTheTabs() {
        val selection = hudSelection(
            workspaces = listOf(ClientShellWorkspace(workspaceId = "w9", label = "empty")),
            tabs = tabs,
            panes = panes,
            focusedWorkspaceId = "w9",
            focusedTabId = null,
        )
        assertEquals(3, selection.workspaceTabs.size)
        assertEquals("w2:t2", selection.activeTab?.tabId)
    }

    @Test
    fun anEmptySnapshotGivesAnEmptySelection() {
        val selection = hudSelection(emptyList(), emptyList(), emptyList(), focusedWorkspaceId = null, focusedTabId = null)
        assertEquals(HudSelection(), selection)
        assertNull(selection.activeTab)
        assertEquals(0, selection.activeTabPosition)
    }
}
