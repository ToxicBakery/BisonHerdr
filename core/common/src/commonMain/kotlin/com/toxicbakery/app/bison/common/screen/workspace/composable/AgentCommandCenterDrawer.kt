package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.toxicbakery.app.bison.common.screen.delegate.FederatedAgentItem
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.agent_action_approve
import com.toxicbakery.app.bison.resources.agent_action_jump_to_pane
import com.toxicbakery.app.bison.resources.agent_action_reject
import com.toxicbakery.app.bison.resources.agent_drawer_empty
import com.toxicbakery.app.bison.resources.agent_drawer_title
import com.toxicbakery.app.bison.resources.common_close
import org.jetbrains.compose.resources.stringResource

/** The maximum width of the drawer on a wide screen, with its padding. */
private val DrawerMaxWidth = 388.dp

/** The content padding of the Approve and Reject buttons. It leaves the width for the full label. */
private val CardButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)

private val DrawerShape = RoundedCornerShape(20.dp)
private val AgentCardShape = RoundedCornerShape(14.dp)
private val SnippetBoxShape = RoundedCornerShape(8.dp)

/**
 * Slide-Over Floating Agent Command Center Drawer on the right edge of the Zen Canvas.
 *
 * Aggregates [FederatedAgentItem] entries across all connected SSH machines sorted by
 * priority (`Blocked` -> `Done` -> `Working` -> `Idle`), shows live bottom-buffer snippets
 * (`agent.read` with `source = "visible"`), and provides one-tap `[ ✓ Approve ]`, `[ ✕ Reject ]`,
 * and `[ Jump to Pane ]` actions.
 *
 * The drawer has no fixed width. With [fillsWidth], it uses the full width of the terminal area. If not, it uses
 * the width of the terminal area up to [DrawerMaxWidth]. It uses the full height of the terminal area, and the
 * list of agents scrolls.
 */
@Composable
fun AgentCommandCenterDrawer(
    agents: List<FederatedAgentItem>,
    fillsWidth: Boolean,
    onApproveAgent: (FederatedAgentItem) -> Unit,
    onRejectAgent: (FederatedAgentItem) -> Unit,
    onJumpToAgentPane: (FederatedAgentItem) -> Unit,
    onRefreshAgentSnippet: (FederatedAgentItem) -> Unit,
    onCloseDrawer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current

    val activeAgentKeys = remember(agents) {
        agents
            .filter { it.agent.agentStatus == AgentStatus.Blocked || it.agent.agentStatus == AgentStatus.Working }
            .map { Triple(it.machineId, it.agent.paneId, it.agent.agentStatus) }
    }

    LaunchedEffect(activeAgentKeys) {
        agents.forEach { item ->
            if (item.agent.agentStatus == AgentStatus.Blocked || item.agent.agentStatus == AgentStatus.Working) {
                onRefreshAgentSnippet(item)
            }
        }
    }

    Surface(
        modifier = modifier
            .then(if (fillsWidth) Modifier else Modifier.widthIn(max = DrawerMaxWidth))
            .fillMaxWidth()
            .fillMaxHeight()
            .padding(8.dp)
            .border(1.dp, palette.accent.copy(alpha = 0.45f), DrawerShape)
            .testTag("agentCommandCenterDrawer"),
        shape = DrawerShape,
        color = palette.panelBg.copy(alpha = 0.96f),
        tonalElevation = 10.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(16.dp),
        ) {
            // The title has the weight, so the Close button keeps its width.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.agent_drawer_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.text,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCloseDrawer) {
                    Text(
                        text = "✕ " + stringResource(Res.string.common_close),
                        color = palette.text,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            HorizontalDivider(color = palette.text.copy(alpha = 0.15f))
            Spacer(Modifier.height(10.dp))

            if (agents.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(Res.string.agent_drawer_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.text.copy(alpha = 0.65f),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(
                        items = agents,
                        key = { index, item -> "${item.machineId}:${item.agent.paneId}:${item.agent.name.orEmpty()}:$index" },
                    ) { _, item ->
                        AgentCommandCard(
                            item = item,
                            onApprove = { onApproveAgent(item) },
                            onReject = { onRejectAgent(item) },
                            onJump = { onJumpToAgentPane(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentCommandCard(
    item: FederatedAgentItem,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onJump: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    val status = item.agent.agentStatus
    val statusColor = when (status) {
        AgentStatus.Blocked -> palette.red
        AgentStatus.Done -> palette.green
        AgentStatus.Working -> palette.accent
        else -> palette.text.copy(alpha = 0.6f)
    }
    val statusIcon = when (status) {
        AgentStatus.Blocked -> "🔴"
        AgentStatus.Done -> "🟢"
        AgentStatus.Working -> "🟠"
        else -> "⚪"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (status == AgentStatus.Blocked) 1.5.dp else 1.dp,
                color = statusColor.copy(alpha = if (status == AgentStatus.Blocked) 0.85f else 0.35f),
                shape = AgentCardShape,
            ),
        shape = AgentCardShape,
        color = palette.terminalBg.copy(alpha = 0.88f),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // The title has the weight, so the status keeps its width and stays on one line.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$statusIcon ${item.displayTitle} · ${item.machineName} (${item.agent.paneId})",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.text,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = status.wireName.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    maxLines = 1,
                    softWrap = false,
                )
            }

            val snippetText = item.snippet?.takeIf { it.isNotBlank() }
                ?: item.agent.title
                ?: item.agent.terminalTitleStripped
            if (!snippetText.isNullOrBlank()) {
                val baseBodySmall = MaterialTheme.typography.bodySmall
                val snippetStyle = remember(baseBodySmall) {
                    baseBodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.panelBg.copy(alpha = 0.75f), SnippetBoxShape)
                        .padding(8.dp)
                ) {
                    Text(
                        text = snippetText,
                        style = snippetStyle,
                        color = palette.text.copy(alpha = 0.90f),
                        maxLines = 4,
                    )
                }
            }

            // Approve and Reject share one row, and each label stays on one line. Jump to Pane has its own row.
            if (status == AgentStatus.Blocked) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onApprove,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("agentApprove_${item.machineId}_${item.agent.paneId}"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.green,
                            contentColor = palette.terminalBg,
                        ),
                        contentPadding = CardButtonPadding,
                    ) {
                        Text(
                            text = "✓ " + stringResource(Res.string.agent_action_approve),
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    OutlinedButton(
                        onClick = onReject,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("agentReject_${item.machineId}_${item.agent.paneId}"),
                        contentPadding = CardButtonPadding,
                    ) {
                        Text(
                            text = "✕ " + stringResource(Res.string.agent_action_reject),
                            color = palette.red,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onJump,
                    modifier = Modifier.testTag("agentJump_${item.machineId}_${item.agent.paneId}"),
                ) {
                    Text(
                        text = stringResource(Res.string.agent_action_jump_to_pane) + " ›",
                        color = palette.accent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
