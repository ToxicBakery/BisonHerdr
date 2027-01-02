package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.runtime.Immutable
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace

/**
 * The part of a shell snapshot that the top HUD and the host sheet show: the active workspace, its tabs, the active
 * tab, and the panes of that tab.
 */
@Immutable
data class HudSelection(
    val activeWorkspace: ClientShellWorkspace? = null,
    val workspaceTabs: List<ClientShellTab> = emptyList(),
    val activeTab: ClientShellTab? = null,
    val activeTabPanes: List<ClientShellPane> = emptyList(),
) {
    /** The position of [activeTab] in [workspaceTabs], from 1. It is 0 when no tab is active. */
    val activeTabPosition: Int
        get() = workspaceTabs.indexOfFirst { it.tabId == activeTab?.tabId } + 1
}

/**
 * Returns the [HudSelection] of a shell snapshot.
 *
 * The active workspace is the workspace with [focusedWorkspaceId], then the workspace that has the focus flag, then
 * the first workspace. The active tab follows the same order in the tabs of the active workspace. When the active
 * workspace has no tab in [tabs], the selection shows all the tabs.
 */
fun hudSelection(
    workspaces: List<ClientShellWorkspace>,
    tabs: List<ClientShellTab>,
    panes: List<ClientShellPane>,
    focusedWorkspaceId: String?,
    focusedTabId: String?,
): HudSelection {
    val activeWorkspace = workspaces.firstOrNull { it.workspaceId == focusedWorkspaceId }
        ?: workspaces.firstOrNull { it.focused }
        ?: workspaces.firstOrNull()
    val workspaceTabs = tabs
        .filter { activeWorkspace == null || it.workspaceId == activeWorkspace.workspaceId }
        .ifEmpty { tabs }
    val activeTab = workspaceTabs.firstOrNull { it.tabId == focusedTabId }
        ?: workspaceTabs.firstOrNull { it.focused }
        ?: workspaceTabs.firstOrNull()
    val activeTabPanes = panes.filter { activeTab == null || it.tabId == activeTab.tabId }
    return HudSelection(
        activeWorkspace = activeWorkspace,
        workspaceTabs = workspaceTabs,
        activeTab = activeTab,
        activeTabPanes = activeTabPanes,
    )
}
