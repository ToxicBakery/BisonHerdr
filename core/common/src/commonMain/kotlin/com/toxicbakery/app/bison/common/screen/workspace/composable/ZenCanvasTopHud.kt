package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.delegate.FederatedAgentItem
import com.toxicbakery.app.bison.common.screen.machine.MoshControlLaneDisplay
import com.toxicbakery.app.bison.common.screen.machine.MoshHudStatus
import com.toxicbakery.app.bison.common.screen.machine.MoshPaneMarkDisplay
import com.toxicbakery.app.bison.common.screen.machine.UPDATE_AVAILABLE_TAG
import com.toxicbakery.app.bison.common.screen.machine.backboneLatencyText
import com.toxicbakery.app.bison.common.screen.machine.lastReplyText
import com.toxicbakery.app.bison.common.screen.machine.moshControlLaneText
import com.toxicbakery.app.bison.common.screen.machine.moshPaneMarkText
import com.toxicbakery.app.bison.common.screen.workspace.HudSelection
import com.toxicbakery.app.bison.common.screen.workspace.TerminalHudLayout
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.frame_update_available
import com.toxicbakery.app.bison.resources.hud_agents_pill_label
import com.toxicbakery.app.bison.resources.hud_back_to_hosts_description
import com.toxicbakery.app.bison.resources.hud_host_switcher_description
import com.toxicbakery.app.bison.resources.hud_keyboard_description
import com.toxicbakery.app.bison.resources.hud_pane_close
import com.toxicbakery.app.bison.resources.hud_pane_refresh
import com.toxicbakery.app.bison.resources.hud_pane_zoom_toggle
import com.toxicbakery.app.bison.resources.hud_rename_description
import com.toxicbakery.app.bison.resources.hud_split_down
import com.toxicbakery.app.bison.resources.hud_split_right
import com.toxicbakery.app.bison.resources.hud_splits_pill_label
import com.toxicbakery.app.bison.resources.hud_switcher_host_workspace
import com.toxicbakery.app.bison.resources.hud_switcher_tab_position
import com.toxicbakery.app.bison.ssh.MoshPaneStatusMark
import org.jetbrains.compose.resources.stringResource

/** The corner radius of a pill in row 1 of the HUD. */
private val HudPillCorner = 10.dp

/** The corner radius of a pill in the strip of the HUD. */
private val HudStripPillCorner = 8.dp

private val HudPillShape = RoundedCornerShape(HudPillCorner)
private val HudStripPillShape = RoundedCornerShape(HudStripPillCorner)

/** The minimum size of a button of the compact HUD. A button with no text needs a larger touch area. */
private val CompactHudButtonMinWidth = 36.dp
private val CompactHudButtonMinHeight = 32.dp

/** The maximum width of the host pill of the wide HUD. A longer host name gets an ellipsis. */
private val WideHostPillMaxWidth = 220.dp

/**
 * Non-overlapping top HUD of the terminal screen. [layout] selects one of two forms, and
 * [com.toxicbakery.app.bison.common.screen.workspace.terminalLayoutSpec] gives it.
 *
 * - [TerminalHudLayout.Wide], row 1: Back to Hosts (`‹ Hosts`), the host pill (`● epyc · poll 11 ms ▾`), the
 *   workspace ("Terminal Group") pills in an area that scrolls, and the `⌨ Keybd`, `◫ Splits`, and `☰ Agents`
 *   actions.
 * - [TerminalHudLayout.Compact], row 1: a Back button, one switcher pill for the host and the workspace
 *   (`● epyc • herdr-core (1/2) ▾`), and the same actions as buttons with no text. Each such button has a content
 *   description.
 * - Row 2 (only when [showStrip] is true): one strip that scrolls, with the tab pills of the active workspace and
 *   the pane pills of the active tab.
 *
 * The contract of each `Row`: the children with a fixed size get their size first, one child has a `weight` and
 * gets the width that stays, and no label wraps. The host pill and the switcher pill call [onOpenHostSheet]. The
 * caller shows the host sheet, because the sheet must stay open while the HUD is hidden.
 *
 * `+ Group` and `+ Tab` call [onNewWorkspace] and [onNewTab], and a long press on a workspace pill or a tab pill
 * calls [onRenameWorkspace] or [onRenameTab]. The caller asks for the name.
 */
@Composable
fun ZenCanvasTopHud(
    layout: TerminalHudLayout,
    showStrip: Boolean,
    activeMachine: HostMachine?,
    activeBackbone: ActiveBackbone?,
    roamingStatus: RoamingStatus,
    workspaces: List<ClientShellWorkspace>,
    selection: HudSelection,
    focusedPaneId: String? = null,
    federatedAgents: List<FederatedAgentItem>,
    hudOpacity: Float = 1f,
    onOpenMachineFederation: () -> Unit,
    onOpenHostSheet: () -> Unit,
    onFocusWorkspace: (workspaceId: String) -> Unit,
    onNewWorkspace: () -> Unit,
    onRenameWorkspace: (workspace: ClientShellWorkspace) -> Unit,
    onFocusTab: (tabId: String) -> Unit,
    onNewTab: () -> Unit,
    onRenameTab: (tab: ClientShellTab) -> Unit,
    onCloseTab: (tabId: String) -> Unit,
    onFocusPane: (paneId: String) -> Unit = {},
    onSplitRight: () -> Unit,
    onSplitDown: () -> Unit,
    onTogglePaneZoom: () -> Unit,
    onClosePane: () -> Unit,
    onToggleAgentDrawer: () -> Unit,
    onRequestKeyboard: () -> Unit = {},
    availableUpdateVersion: String? = null,
    onAcknowledgeUpdate: () -> Unit = {},
    moshStatus: MoshHudStatus = MoshHudStatus(),
    onRefreshPane: () -> Unit = {},
    onRetryControlLane: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val isCompact = layout == TerminalHudLayout.Compact

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.panelBg)
            .alpha(hudOpacity),
    ) {
        // Row 1. The Back button and the actions have a fixed size. The host area has the weight.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BackToHostsButton(isCompact = isCompact, onClick = onOpenMachineFederation)

            if (isCompact) {
                HostWorkspaceSwitcherPill(
                    activeMachine = activeMachine,
                    roamingStatus = roamingStatus,
                    selection = selection,
                    onClick = onOpenHostSheet,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HostPill(
                        activeMachine = activeMachine,
                        activeBackbone = activeBackbone,
                        roamingStatus = roamingStatus,
                        onClick = onOpenHostSheet,
                        modifier = Modifier.widthIn(max = WideHostPillMaxWidth),
                    )
                    WorkspacePills(
                        workspaces = workspaces,
                        activeWorkspaceId = selection.activeWorkspace?.workspaceId,
                        onFocusWorkspace = onFocusWorkspace,
                        onNewWorkspace = onNewWorkspace,
                        onRenameWorkspace = onRenameWorkspace,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            HudActions(
                isCompact = isCompact,
                federatedAgents = federatedAgents,
                availableUpdateVersion = availableUpdateVersion,
                canRefreshFocusedPane = moshStatus.canRefreshFocusedPane,
                isControlLaneOffline = moshStatus.isControlLaneOffline,
                onAcknowledgeUpdate = onAcknowledgeUpdate,
                onRequestKeyboard = onRequestKeyboard,
                onSplitRight = onSplitRight,
                onSplitDown = onSplitDown,
                onTogglePaneZoom = onTogglePaneZoom,
                onRefreshPane = onRefreshPane,
                onClosePane = onClosePane,
                onToggleAgentDrawer = onToggleAgentDrawer,
            )
        }

        if (showStrip) {
            TabAndPaneStrip(
                selection = selection,
                focusedPaneId = focusedPaneId,
                paneMarks = moshStatus.paneMarks,
                shortPaneLabels = isCompact,
                onFocusTab = onFocusTab,
                onNewTab = onNewTab,
                onRenameTab = onRenameTab,
                onCloseTab = onCloseTab,
                onFocusPane = onFocusPane,
            )
        }

        if (moshStatus.hasBannerContent) {
            MoshPaneHeaderStrip(
                moshStatus = moshStatus,
                onRefreshPane = onRefreshPane,
                onRetryControlLane = onRetryControlLane,
            )
        }
    }
}

/** A clickable pill of the HUD. A long press calls [onLongClick], and [onLongClickLabel] tells a screen reader why. */
@Composable
private fun HudPillSurface(
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    color: Color = LocalBisonPalette.current.terminalBg,
    corner: Dp = HudPillCorner,
    content: @Composable () -> Unit,
) {
    val shape = when (corner) {
        HudPillCorner -> HudPillShape
        HudStripPillCorner -> HudStripPillShape
        else -> RoundedCornerShape(corner)
    }
    Surface(
        modifier = modifier
            .clip(shape)
            .combinedClickable(
                onLongClickLabel = onLongClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .testTag(tag),
        shape = shape,
        color = color,
        content = content,
    )
}

/**
 * A symbol that is the only content of a button. The symbol has no meaning for a screen reader, so the content
 * description gives the function of the button.
 */
@Composable
private fun HudGlyph(
    glyph: String,
    description: String,
    color: Color,
    fontWeight: FontWeight? = null,
) {
    Text(
        text = glyph,
        style = MaterialTheme.typography.labelLarge,
        color = color,
        fontWeight = fontWeight,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.semantics { contentDescription = description },
    )
}

/** The label of a HUD pill. The label stays on one line. */
@Composable
private fun HudLabel(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        fontWeight = fontWeight,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun BackToHostsButton(
    isCompact: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    HudPillSurface(tag = "hudBackToHostsButton", onClick = onClick) {
        if (isCompact) {
            Box(
                modifier = Modifier.sizeIn(
                    minWidth = CompactHudButtonMinWidth,
                    minHeight = CompactHudButtonMinHeight,
                ),
                contentAlignment = Alignment.Center,
            ) {
                HudGlyph(
                    glyph = "‹",
                    description = stringResource(Res.string.hud_back_to_hosts_description),
                    color = palette.accent,
                    fontWeight = FontWeight.Bold,
                )
            }
        } else {
            HudLabel(
                text = "‹ Hosts",
                color = palette.accent,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun RoamingDot(roamingStatus: RoamingStatus) {
    val palette = LocalBisonPalette.current
    val dotColor = when (roamingStatus) {
        RoamingStatus.Healthy -> palette.green
        RoamingStatus.SurfaceParked -> palette.accent
        RoamingStatus.RoamingReconnect -> palette.red
    }
    Box(
        modifier = Modifier
            .size(7.dp)
            .background(dotColor, CircleShape)
    )
}

/** The host pill of the wide HUD: status dot, host name, and poll time. The host name is the flexible child. */
@Composable
private fun HostPill(
    activeMachine: HostMachine?,
    activeBackbone: ActiveBackbone?,
    roamingStatus: RoamingStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    HudPillSurface(tag = "hudHostSwitcherPill", onClick = onClick, modifier = modifier) {
        Row(
            modifier = Modifier
                .border(1.dp, palette.text.copy(alpha = 0.16f), HudPillShape)
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoamingDot(roamingStatus)
            Spacer(Modifier.width(5.dp))
            HudLabel(
                text = activeMachine?.name ?: "host",
                color = palette.text,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (activeBackbone != null) {
                Text(
                    text = " · ${backboneLatencyText(activeBackbone)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.text.copy(alpha = 0.65f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = " ▾",
                style = MaterialTheme.typography.labelSmall,
                color = palette.accent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * The switcher pill of the compact HUD: status dot, then the host and the active workspace in one label, and the
 * position of the active tab. The label is the flexible child, and it gets an ellipsis.
 */
@Composable
private fun HostWorkspaceSwitcherPill(
    activeMachine: HostMachine?,
    roamingStatus: RoamingStatus,
    selection: HudSelection,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val hostName = activeMachine?.name ?: "host"
    val workspace = selection.activeWorkspace
    val label = if (workspace != null) {
        stringResource(Res.string.hud_switcher_host_workspace, hostName, workspace.label)
    } else {
        hostName
    }
    val tabPosition = if (selection.workspaceTabs.isNotEmpty()) {
        stringResource(
            Res.string.hud_switcher_tab_position,
            selection.activeTabPosition,
            selection.workspaceTabs.size,
        )
    } else {
        null
    }
    val switcherDescription = stringResource(Res.string.hud_host_switcher_description)
    HudPillSurface(
        tag = "hudHostSwitcherPill",
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = switcherDescription },
    ) {
        Row(
            modifier = Modifier
                .border(1.dp, palette.text.copy(alpha = 0.16f), HudPillShape)
                .heightIn(min = CompactHudButtonMinHeight)
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoamingDot(roamingStatus)
            Spacer(Modifier.width(5.dp))
            // The host and the workspace have the weight and get the ellipsis. The tab position keeps its width.
            HudLabel(
                text = label,
                color = palette.text,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (tabPosition != null) {
                Text(
                    text = " $tabPosition",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.text.copy(alpha = 0.65f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = " ▾",
                style = MaterialTheme.typography.labelSmall,
                color = palette.accent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** The workspace ("Terminal Group") pills of the wide HUD, with the `+ Group` button. The area scrolls. */
@Composable
private fun WorkspacePills(
    workspaces: List<ClientShellWorkspace>,
    activeWorkspaceId: String?,
    onFocusWorkspace: (workspaceId: String) -> Unit,
    onNewWorkspace: () -> Unit,
    onRenameWorkspace: (workspace: ClientShellWorkspace) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        workspaces.forEachIndexed { idx, ws ->
            key(ws.workspaceId) {
                val isFocused = ws.workspaceId == activeWorkspaceId
                val wsStatusColor = when (ws.agentStatus) {
                    AgentStatus.Blocked -> palette.red
                    AgentStatus.Working -> palette.accent
                    AgentStatus.Done -> palette.green
                    else -> null
                }
                HudPillSurface(
                    tag = "hudWorkspacePill_${ws.workspaceId}",
                    onClick = { onFocusWorkspace(ws.workspaceId) },
                    onLongClick = { onRenameWorkspace(ws) },
                    onLongClickLabel = stringResource(Res.string.hud_rename_description, ws.label),
                    color = if (isFocused) palette.accent else palette.terminalBg,
                ) {
                    Row(
                        modifier = Modifier
                            .border(
                                width = 1.dp,
                                color = if (isFocused) {
                                    palette.accent
                                } else {
                                    wsStatusColor ?: palette.text.copy(alpha = 0.16f)
                                },
                                shape = HudPillShape,
                            )
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (wsStatusColor != null) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .background(
                                        if (isFocused) palette.terminalBg else wsStatusColor,
                                        CircleShape,
                                    )
                            )
                        }
                        HudLabel(
                            text = "${idx + 1}: ${ws.label}",
                            color = if (isFocused) palette.terminalBg else palette.text,
                            fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // Quick + Workspace button
        HudPillSurface(
            tag = "hudNewWorkspacePill",
            onClick = onNewWorkspace,
        ) {
            HudLabel(
                text = "+ Group",
                color = palette.accent,
                modifier = Modifier
                    .border(1.dp, palette.accent.copy(alpha = 0.35f), HudPillShape)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}

/**
 * An action of the HUD. The wide HUD shows the symbol and the label. The compact HUD shows only the symbol, and
 * the label is then the content description.
 */
@Composable
private fun HudActionButton(
    glyph: String,
    label: String,
    isCompact: Boolean,
    tag: String,
    onClick: () -> Unit,
    fontWeight: FontWeight? = null,
) {
    val palette = LocalBisonPalette.current
    val border = Modifier.border(1.dp, palette.text.copy(alpha = 0.20f), HudPillShape)
    HudPillSurface(tag = tag, onClick = onClick) {
        if (isCompact) {
            Box(
                modifier = border.sizeIn(
                    minWidth = CompactHudButtonMinWidth,
                    minHeight = CompactHudButtonMinHeight,
                ),
                contentAlignment = Alignment.Center,
            ) {
                HudGlyph(glyph = glyph, description = label, color = palette.text, fontWeight = fontWeight)
            }
        } else {
            HudLabel(
                text = "$glyph $label",
                color = palette.text,
                fontWeight = fontWeight,
                modifier = border.padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}

/** The actions at the end of row 1: Update, Keyboard, Splits, and Agents. Each one has a fixed size. */
@Composable
private fun HudActions(
    isCompact: Boolean,
    federatedAgents: List<FederatedAgentItem>,
    availableUpdateVersion: String?,
    canRefreshFocusedPane: Boolean,
    isControlLaneOffline: Boolean,
    onAcknowledgeUpdate: () -> Unit,
    onRequestKeyboard: () -> Unit,
    onSplitRight: () -> Unit,
    onSplitDown: () -> Unit,
    onTogglePaneZoom: () -> Unit,
    onRefreshPane: () -> Unit,
    onClosePane: () -> Unit,
    onToggleAgentDrawer: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    var showSplitMenu by remember { mutableStateOf(false) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (availableUpdateVersion != null) {
            val updateLabel = stringResource(Res.string.frame_update_available, availableUpdateVersion)
            val updateBorder = Modifier.border(
                1.dp,
                palette.accent.copy(alpha = 0.50f),
                HudPillShape,
            )
            HudPillSurface(
                tag = UPDATE_AVAILABLE_TAG,
                onClick = onAcknowledgeUpdate,
                color = palette.accent.copy(alpha = 0.20f),
            ) {
                if (isCompact) {
                    Box(
                        modifier = updateBorder.sizeIn(
                            minWidth = CompactHudButtonMinWidth,
                            minHeight = CompactHudButtonMinHeight,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        HudGlyph(
                            glyph = "↑",
                            description = updateLabel,
                            color = palette.accent,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    HudLabel(
                        text = "↑ $updateLabel",
                        color = palette.accent,
                        fontWeight = FontWeight.Bold,
                        modifier = updateBorder.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
        }

        // Soft Keyboard Button. The wide HUD keeps its short label. The compact HUD has the full description.
        HudActionButton(
            glyph = "⌨",
            label = if (isCompact) stringResource(Res.string.hud_keyboard_description) else "Keybd",
            isCompact = isCompact,
            tag = "hudKeyboardButton",
            onClick = onRequestKeyboard,
            fontWeight = FontWeight.SemiBold,
        )

        // Split Pill (`◫ Splits`)
        Box {
            HudActionButton(
                glyph = "◫",
                label = stringResource(Res.string.hud_splits_pill_label),
                isCompact = isCompact,
                tag = "hudSplitPill",
                onClick = { showSplitMenu = true },
            )

            DropdownMenu(
                expanded = showSplitMenu,
                onDismissRequest = { showSplitMenu = false },
                modifier = Modifier.background(palette.panelBg),
            ) {
                DropdownMenuItem(
                    text = { Text("◫ " + stringResource(Res.string.hud_split_right), color = palette.text) },
                    onClick = {
                        showSplitMenu = false
                        onSplitRight()
                    },
                )
                DropdownMenuItem(
                    text = { Text("⊟ " + stringResource(Res.string.hud_split_down), color = palette.text) },
                    onClick = {
                        showSplitMenu = false
                        onSplitDown()
                    },
                )
                DropdownMenuItem(
                    text = { Text("⤢ " + stringResource(Res.string.hud_pane_zoom_toggle), color = palette.accent) },
                    onClick = {
                        showSplitMenu = false
                        onTogglePaneZoom()
                    },
                )
                if (canRefreshFocusedPane) {
                    DropdownMenuItem(
                        text = { Text("↻ " + stringResource(Res.string.hud_pane_refresh), color = palette.accent) },
                        onClick = {
                            showSplitMenu = false
                            onRefreshPane()
                        },
                        modifier = Modifier.testTag("hudRefreshPaneItem"),
                    )
                }
                HorizontalDivider(color = palette.text.copy(alpha = 0.14f))
                DropdownMenuItem(
                    text = { Text("✕ " + stringResource(Res.string.hud_pane_close), color = palette.red) },
                    onClick = {
                        showSplitMenu = false
                        onClosePane()
                    },
                )
            }
        }

        AgentAttentionPill(
            isCompact = isCompact,
            federatedAgents = federatedAgents,
            isStale = isControlLaneOffline,
            onClick = onToggleAgentDrawer,
        )
    }
}

/** The agent pill: the counts of the agents that need attention, and the `☰` symbol that opens the drawer. */
@Composable
private fun AgentAttentionPill(
    isCompact: Boolean,
    federatedAgents: List<FederatedAgentItem>,
    isStale: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    val (blockedCount, workingCount, doneCount) = remember(federatedAgents) {
        var blocked = 0
        var working = 0
        var done = 0
        for (item in federatedAgents) {
            when (item.agent.agentStatus) {
                AgentStatus.Blocked -> blocked++
                AgentStatus.Working -> working++
                AgentStatus.Done -> done++
                else -> Unit
            }
        }
        Triple(blocked, working, done)
    }
    val agentBorderColor = when {
        blockedCount > 0 -> palette.red
        doneCount > 0 -> palette.green
        workingCount > 0 -> palette.accent
        else -> palette.text.copy(alpha = 0.22f)
    }
    val agentsLabel = stringResource(Res.string.hud_agents_pill_label)

    HudPillSurface(
        tag = "hudAgentAttentionPill",
        onClick = onClick,
        modifier = if (isStale) Modifier.alpha(0.55f) else Modifier,
    ) {
        Row(
            modifier = Modifier
                .border(1.2.dp, agentBorderColor, HudPillShape)
                .then(
                    if (isCompact) {
                        Modifier.sizeIn(
                            minWidth = CompactHudButtonMinWidth,
                            minHeight = CompactHudButtonMinHeight,
                        )
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (blockedCount > 0) {
                HudLabel(text = "🔴$blockedCount ", color = palette.red, fontWeight = FontWeight.Bold)
            }
            if (workingCount > 0) {
                HudLabel(text = "🟠$workingCount ", color = palette.accent)
            } else if (doneCount > 0) {
                HudLabel(text = "🟢$doneCount ", color = palette.green)
            }
            if (isCompact) {
                HudGlyph(glyph = "☰", description = agentsLabel, color = palette.text)
            } else {
                HudLabel(text = "☰ $agentsLabel", color = palette.text)
            }
        }
    }
}

/**
 * Row 2 of the HUD: one strip with the tabs of the active workspace and the panes of the active tab.
 *
 * The strip scrolls when its content is wider than the screen, so each pill stays reachable. When the content is
 * narrower, the tabs are at the start and the panes are at the end. With [shortPaneLabels], only the pane with the
 * focus shows its label, and each other pane shows its number.
 */
@Composable
private fun TabAndPaneStrip(
    selection: HudSelection,
    focusedPaneId: String?,
    paneMarks: Map<String, MoshPaneStatusMark>,
    shortPaneLabels: Boolean,
    onFocusTab: (tabId: String) -> Unit,
    onNewTab: () -> Unit,
    onRenameTab: (tab: ClientShellTab) -> Unit,
    onCloseTab: (tabId: String) -> Unit,
    onFocusPane: (paneId: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    val workspaceTabs = selection.workspaceTabs
    val activeTabPanes = selection.activeTabPanes

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.terminalBg.copy(alpha = 0.55f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StripCaption("Tabs:")
            workspaceTabs.forEach { tab ->
                key(tab.tabId) {
                    TabPill(
                        tab = tab,
                        isFocused = tab.tabId == selection.activeTab?.tabId,
                        canClose = workspaceTabs.size > 1,
                        onFocusTab = onFocusTab,
                        onRenameTab = onRenameTab,
                        onCloseTab = onCloseTab,
                    )
                }
            }

            // + Tab button
            HudPillSurface(
                tag = "hudNewTabPill",
                onClick = onNewTab,
                color = palette.panelBg,
                corner = HudStripPillCorner,
            ) {
                Text(
                    text = "+ Tab",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .border(1.dp, palette.accent.copy(alpha = 0.30f), HudStripPillShape)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }

        // If the active tab has more than one pane, show 1-tap pane switcher pills
        if (activeTabPanes.size > 1) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp),
            ) {
                StripCaption("Panes:")
                activeTabPanes.forEachIndexed { idx, pane ->
                    key(pane.paneId) {
                        PanePill(
                            pane = pane,
                            number = idx + 1,
                            isFocused = pane.paneId == focusedPaneId || pane.focused,
                            paneMark = paneMarks[pane.paneId],
                            shortLabel = shortPaneLabels,
                            onFocusPane = onFocusPane,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StripCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = LocalBisonPalette.current.text.copy(alpha = 0.55f),
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun TabPill(
    tab: ClientShellTab,
    isFocused: Boolean,
    canClose: Boolean,
    onFocusTab: (tabId: String) -> Unit,
    onRenameTab: (tab: ClientShellTab) -> Unit,
    onCloseTab: (tabId: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    HudPillSurface(
        tag = "hudTabPill_${tab.tabId}",
        onClick = { onFocusTab(tab.tabId) },
        onLongClick = { onRenameTab(tab) },
        onLongClickLabel = stringResource(Res.string.hud_rename_description, tab.label),
        color = if (isFocused) palette.accent.copy(alpha = 0.22f) else palette.panelBg,
        corner = HudStripPillCorner,
    ) {
        Row(
            modifier = Modifier
                .border(
                    width = 1.dp,
                    color = if (isFocused) palette.accent else palette.text.copy(alpha = 0.14f),
                    shape = HudStripPillShape,
                )
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${tab.number}: ${tab.label}",
                style = MaterialTheme.typography.labelSmall,
                color = if (isFocused) palette.accent else palette.text.copy(alpha = 0.85f),
                fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
            )
            if (canClose && isFocused) {
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.red,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.clickable { onCloseTab(tab.tabId) },
                )
            }
        }
    }
}

@Composable
private fun PanePill(
    pane: ClientShellPane,
    number: Int,
    isFocused: Boolean,
    paneMark: MoshPaneStatusMark?,
    shortLabel: Boolean,
    onFocusPane: (paneId: String) -> Unit,
) {
    val palette = LocalBisonPalette.current
    val baseLabel = if (shortLabel && !isFocused) "#$number" else "#$number ${pane.label.ifBlank { pane.paneId }}"
    val markPrefix = when (paneMark) {
        MoshPaneStatusMark.Mosh -> "🔒 "
        MoshPaneStatusMark.Failed -> "! "
        MoshPaneStatusMark.InUseElsewhere,
        MoshPaneStatusMark.OverLimit,
        MoshPaneStatusMark.UdpBlocked,
        MoshPaneStatusMark.NotConfirmed,
        -> "• "
        null -> ""
    }
    val borderColor = when (paneMark) {
        MoshPaneStatusMark.Failed -> palette.red
        MoshPaneStatusMark.InUseElsewhere,
        MoshPaneStatusMark.OverLimit,
        MoshPaneStatusMark.UdpBlocked,
        MoshPaneStatusMark.NotConfirmed,
        -> palette.accent
        MoshPaneStatusMark.Mosh,
        null,
        -> null
    }
    HudPillSurface(
        tag = "hudPanePill_${pane.paneId}",
        onClick = { onFocusPane(pane.paneId) },
        color = if (isFocused) palette.accent else palette.panelBg,
        corner = HudStripPillCorner,
    ) {
        Text(
            text = "$markPrefix$baseLabel",
            style = MaterialTheme.typography.labelSmall,
            color = if (isFocused) palette.terminalBg else palette.text,
            fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .then(
                    if (borderColor != null && !isFocused) {
                        Modifier.border(1.dp, borderColor, HudStripPillShape)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

/**
 * Pane header strip for Mosh transport marks: control lane state, stale reply age, focused pane size lock and
 * transport marks, fallback reason, and the "Refresh pane" recovery action.
 */
@Composable
private fun MoshPaneHeaderStrip(
    moshStatus: MoshHudStatus,
    onRefreshPane: () -> Unit,
    onRetryControlLane: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.terminalBg.copy(alpha = 0.72f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .testTag("moshPaneHeaderStrip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        moshStatus.controlLane?.let { lane ->
            val laneColor = when (lane) {
                MoshControlLaneDisplay.NeedsLogin -> palette.red
                MoshControlLaneDisplay.Offline,
                is MoshControlLaneDisplay.OfflineWithCause,
                -> palette.accent
            }
            HudPillSurface(
                tag = "moshControlLaneMark",
                onClick = onRetryControlLane,
                color = laneColor.copy(alpha = 0.16f),
                corner = HudStripPillCorner,
            ) {
                Text(
                    text = moshControlLaneText(lane),
                    style = MaterialTheme.typography.labelSmall,
                    color = laneColor,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .border(1.dp, laneColor.copy(alpha = 0.45f), HudStripPillShape)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }

        moshStatus.staleReplySeconds?.let { seconds ->
            MoshStatusBadge(
                text = lastReplyText(seconds),
                color = palette.accent,
                tag = "moshLastReplyMark",
            )
        }

        moshStatus.focusedPaneMarks.forEach { mark ->
            when (mark) {
                MoshPaneMarkDisplay.SizeLock -> MoshStatusBadge(
                    text = "🔒 ${moshPaneMarkText(mark)}",
                    color = palette.text.copy(alpha = 0.78f),
                    tag = "moshPaneSizeLockMark",
                )

                MoshPaneMarkDisplay.InUseElsewhere,
                MoshPaneMarkDisplay.OverLimit,
                is MoshPaneMarkDisplay.UdpBlocked,
                -> MoshStatusBadge(
                    text = moshPaneMarkText(mark),
                    color = palette.accent,
                    tag = "moshPaneStatusMark",
                )

                is MoshPaneMarkDisplay.Failed -> MoshStatusBadge(
                    text = moshPaneMarkText(mark),
                    color = palette.red,
                    tag = "moshPaneStatusMark",
                )

                is MoshPaneMarkDisplay.NotConfirmed -> MoshStatusBadge(
                    text = moshPaneMarkText(mark),
                    color = palette.accent,
                    tag = "moshPaneNotConfirmedMark",
                )
            }
        }

        moshStatus.fallbackReason?.let { reason ->
            MoshStatusBadge(
                text = reason,
                color = palette.accent,
                tag = "moshFallbackReasonMark",
            )
        }

        if (moshStatus.canRefreshFocusedPane) {
            HudPillSurface(
                tag = "moshRefreshPaneButton",
                onClick = onRefreshPane,
                color = palette.panelBg,
                corner = HudStripPillCorner,
            ) {
                Text(
                    text = "↻ ${stringResource(Res.string.hud_pane_refresh)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .border(1.dp, palette.accent.copy(alpha = 0.35f), HudStripPillShape)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun MoshStatusBadge(
    text: String,
    color: Color,
    tag: String,
) {
    Surface(
        shape = HudStripPillShape,
        color = color.copy(alpha = 0.14f),
        modifier = Modifier
            .semantics(mergeDescendants = true) {}
            .testTag(tag),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .border(1.dp, color.copy(alpha = 0.35f), HudStripPillShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
