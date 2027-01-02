package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.toxicbakery.app.bison.common.screen.machine.MoshHudStatus
import com.toxicbakery.app.bison.common.screen.machine.backboneLatencyText
import com.toxicbakery.app.bison.common.screen.machine.moshControlLaneText
import com.toxicbakery.app.bison.common.screen.workspace.HudSelection
import com.toxicbakery.app.bison.common.screen.workspace.automaticGroupName
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.common_close
import com.toxicbakery.app.bison.resources.hud_rename_description
import com.toxicbakery.app.bison.resources.hud_sheet_panes_title
import com.toxicbakery.app.bison.resources.hud_tab_create
import com.toxicbakery.app.bison.resources.hud_workspace_create
import com.toxicbakery.app.bison.resources.hud_worktree_create
import org.jetbrains.compose.resources.stringResource

/** The maximum width of the host sheet. On a narrower screen, the sheet uses the width of the screen. */
private val HostSheetMaxWidth = 560.dp

/**
 * The host sheet of the terminal screen: a dialog that changes the host, the workspace, the tab, and the pane, and
 * that makes or renames a workspace or a tab, and makes a Git worktree. [onNewTab], [onRenameWorkspace], and
 * [onRenameTab] only ask the caller for the name dialog.
 *
 * The sheet has no fixed width. It uses the width of the screen up to [HostSheetMaxWidth], and its content scrolls.
 * Each section is one composable call in the column, so a new section is one line.
 */
@Composable
fun HostWorkspaceSheet(
    activeMachine: HostMachine?,
    knownMachines: List<HostMachine>,
    workspaces: List<ClientShellWorkspace>,
    selection: HudSelection,
    focusedPaneId: String?,
    onDismiss: () -> Unit,
    onSelectMachine: (machineId: String) -> Unit,
    onOpenMachineFederation: () -> Unit,
    onFocusWorkspace: (workspaceId: String) -> Unit,
    onCreateWorkspace: (label: String) -> Unit,
    onRenameWorkspace: (workspace: ClientShellWorkspace) -> Unit,
    onCreateWorktree: (branch: String) -> Unit,
    onFocusTab: (tabId: String) -> Unit,
    onNewTab: () -> Unit,
    onRenameTab: (tab: ClientShellTab) -> Unit,
    onCloseTab: (tabId: String) -> Unit,
    onFocusPane: (paneId: String) -> Unit,
    activeBackbone: ActiveBackbone? = null,
    moshStatus: MoshHudStatus = MoshHudStatus(),
) {
    val palette = LocalBisonPalette.current

    // The platform default width is narrower than the content on a phone. The sheet sets its own width.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = HostSheetMaxWidth)
                .fillMaxWidth()
                .border(1.dp, palette.accent.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .testTag("hostWorkspaceSheet"),
            shape = RoundedCornerShape(20.dp),
            color = palette.panelBg,
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SheetHeader(onOpenMachineFederation = onOpenMachineFederation)
                HostSection(
                    activeMachine = activeMachine,
                    knownMachines = knownMachines,
                    onSelectMachine = onSelectMachine,
                )
                if (activeBackbone != null) {
                    TransportSummarySection(
                        activeBackbone = activeBackbone,
                        moshStatus = moshStatus,
                    )
                }
                SheetDivider()
                WorkspaceSection(
                    workspaces = workspaces,
                    activeWorkspaceId = selection.activeWorkspace?.workspaceId,
                    onFocusWorkspace = onFocusWorkspace,
                    onCreateWorkspace = onCreateWorkspace,
                    onRenameWorkspace = onRenameWorkspace,
                    onCreateWorktree = onCreateWorktree,
                )
                SheetDivider()
                TabSection(
                    tabs = selection.workspaceTabs,
                    activeTabId = selection.activeTab?.tabId,
                    onFocusTab = onFocusTab,
                    onNewTab = onNewTab,
                    onRenameTab = onRenameTab,
                    onCloseTab = onCloseTab,
                )
                if (selection.activeTabPanes.size > 1) {
                    SheetDivider()
                    PaneSection(
                        panes = selection.activeTabPanes,
                        focusedPaneId = focusedPaneId,
                        onFocusPane = onFocusPane,
                    )
                }
                SheetFooter(onDismiss = onDismiss)
            }
        }
    }
}

@Composable
private fun SheetDivider() {
    HorizontalDivider(color = LocalBisonPalette.current.text.copy(alpha = 0.14f))
}

@Composable
private fun TransportSummarySection(
    activeBackbone: ActiveBackbone,
    moshStatus: MoshHudStatus,
) {
    val palette = LocalBisonPalette.current
    val summary = when (activeBackbone) {
        is ActiveBackbone.MoshUdp -> "MOSH UDP · ${backboneLatencyText(activeBackbone)}"
        is ActiveBackbone.SshEndpoint -> "SSH · ${backboneLatencyText(activeBackbone)}"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = summary,
            style = MaterialTheme.typography.labelMedium,
            color = palette.text.copy(alpha = 0.78f),
        )
        moshStatus.controlLane?.let { lane ->
            Text(
                text = moshControlLaneText(lane),
                style = MaterialTheme.typography.labelSmall,
                color = palette.accent,
            )
        }
        val fallbackReason = (activeBackbone as? ActiveBackbone.SshEndpoint)
            ?.fallbackReason
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (fallbackReason != null) {
            Text(
                text = fallbackReason,
                style = MaterialTheme.typography.bodySmall,
                color = palette.text.copy(alpha = 0.65f),
            )
        }
    }
}

/** The title has the weight, so the button keeps its width and its label stays on one line. */
@Composable
private fun SheetHeader(onOpenMachineFederation: () -> Unit) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Hosts, Workspaces & Tabs",
            style = MaterialTheme.typography.titleLarge,
            color = palette.text,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onOpenMachineFederation) {
            Text("All Machines ›", color = palette.accent, maxLines = 1, softWrap = false)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HostSection(
    activeMachine: HostMachine?,
    knownMachines: List<HostMachine>,
    onSelectMachine: (machineId: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        knownMachines.forEach { machine ->
            val isSelected = machine.id == activeMachine?.id
            OutlinedButton(
                onClick = { onSelectMachine(machine.id) },
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (isSelected) palette.accent.copy(alpha = 0.20f) else palette.terminalBg,
                    contentColor = if (isSelected) palette.accent else palette.text,
                ),
            ) {
                Text(
                    text = machine.name,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceSection(
    workspaces: List<ClientShellWorkspace>,
    activeWorkspaceId: String?,
    onFocusWorkspace: (workspaceId: String) -> Unit,
    onCreateWorkspace: (label: String) -> Unit,
    onRenameWorkspace: (workspace: ClientShellWorkspace) -> Unit,
    onCreateWorktree: (branch: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    var newWorkspaceName by remember { mutableStateOf("") }
    var newWorktreeBranch by remember { mutableStateOf("") }

    Text(
        text = "Workspaces & Git Worktrees",
        style = MaterialTheme.typography.titleMedium,
        color = palette.text,
    )
    workspaces.forEach { ws ->
        val isFocused = ws.workspaceId == activeWorkspaceId || ws.focused
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (isFocused) palette.accent.copy(alpha = 0.16f) else palette.terminalBg.copy(alpha = 0.6f)
                )
                .clickable { onFocusWorkspace(ws.workspaceId) }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = ws.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (isFocused) palette.accent else palette.text,
                    fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val branchText = ws.branch ?: ws.worktree?.label
                if (!branchText.isNullOrBlank()) {
                    Text(
                        text = "⎇ $branchText",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.mauve,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (ws.agentStatus != AgentStatus.Unknown) {
                Text(
                    text = ws.agentStatus.wireName.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = when (ws.agentStatus) {
                        AgentStatus.Blocked -> palette.red
                        AgentStatus.Working -> palette.accent
                        AgentStatus.Done -> palette.green
                        else -> palette.text.copy(alpha = 0.6f)
                    },
                    maxLines = 1,
                    softWrap = false,
                )
            }
            RenameButton(name = ws.label, onClick = { onRenameWorkspace(ws) })
        }
    }

    // Quick Create Workspace / Git Worktree
    CreateRow(
        value = newWorkspaceName,
        onValueChange = { newWorkspaceName = it },
        placeholder = stringResource(Res.string.hud_workspace_create),
        buttonLabel = "+ Space",
        buttonColor = palette.accent,
        onCreate = {
            onCreateWorkspace(newWorkspaceName.trim().ifEmpty { automaticGroupName(workspaces) })
            newWorkspaceName = ""
        },
    )
    CreateRow(
        value = newWorktreeBranch,
        onValueChange = { newWorktreeBranch = it },
        placeholder = stringResource(Res.string.hud_worktree_create) + " (branch)",
        buttonLabel = "+ Worktree",
        buttonColor = palette.mauve,
        onCreate = {
            if (newWorktreeBranch.isNotBlank()) {
                onCreateWorktree(newWorktreeBranch.trim())
                newWorktreeBranch = ""
            }
        },
    )
}

/** The pencil button that asks for a new name of the workspace or the tab with the name [name]. */
@Composable
private fun RenameButton(name: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(32.dp)) {
        Icon(
            imageVector = Icons.Default.Edit,
            contentDescription = stringResource(Res.string.hud_rename_description, name),
            tint = LocalBisonPalette.current.text.copy(alpha = 0.7f),
            modifier = Modifier.size(16.dp),
        )
    }
}

/** A text field and a button. The button keeps its width, and the text field has the weight. */
@Composable
private fun CreateRow(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    buttonLabel: String,
    buttonColor: Color,
    onCreate: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(placeholder, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = onCreate,
            colors = ButtonDefaults.buttonColors(containerColor = buttonColor, contentColor = palette.terminalBg),
        ) {
            Text(buttonLabel, maxLines = 1, softWrap = false)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TabSection(
    tabs: List<ClientShellTab>,
    activeTabId: String?,
    onFocusTab: (tabId: String) -> Unit,
    onNewTab: () -> Unit,
    onRenameTab: (tab: ClientShellTab) -> Unit,
    onCloseTab: (tabId: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Tabs (${tabs.size})",
            style = MaterialTheme.typography.titleMedium,
            color = palette.text,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onNewTab) {
            Text(
                text = "+ " + stringResource(Res.string.hud_tab_create),
                color = palette.accent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEach { tab ->
            val isFocused = tab.tabId == activeTabId || tab.focused
            SheetChip(
                selected = isFocused,
                onClick = { onFocusTab(tab.tabId) },
            ) {
                Text(
                    text = "${tab.number}: ${tab.label}",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFocused) palette.accent else palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                RenameButton(name = tab.label, onClick = { onRenameTab(tab) })
                if (tabs.size > 1) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "✕",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.red,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.clickable { onCloseTab(tab.tabId) },
                    )
                }
            }
        }
    }
}

/** The panes of the active tab. This list is the path to a pane while the HUD does not show its strip. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaneSection(
    panes: List<ClientShellPane>,
    focusedPaneId: String?,
    onFocusPane: (paneId: String) -> Unit,
    activeBackbone: ActiveBackbone? = null,
    moshStatus: MoshHudStatus = MoshHudStatus(),
) {
    val palette = LocalBisonPalette.current
    Text(
        text = stringResource(Res.string.hud_sheet_panes_title, panes.size),
        style = MaterialTheme.typography.titleMedium,
        color = palette.text,
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        panes.forEachIndexed { idx, pane ->
            val isFocused = pane.paneId == focusedPaneId || pane.focused
            SheetChip(
                selected = isFocused,
                onClick = { onFocusPane(pane.paneId) },
                modifier = Modifier.testTag("hostSheetPane_${pane.paneId}"),
            ) {
                Text(
                    text = "#${idx + 1} ${pane.label.ifBlank { pane.paneId }}",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFocused) palette.accent else palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A chip of the sheet. Its content is a row, and a long label gets an ellipsis. */
@Composable
private fun SheetChip(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalBisonPalette.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) palette.accent.copy(alpha = 0.22f) else palette.terminalBg,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
private fun SheetFooter(onDismiss: () -> Unit) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(onClick = onDismiss) {
            Text(stringResource(Res.string.common_close), color = palette.text)
        }
    }
}
