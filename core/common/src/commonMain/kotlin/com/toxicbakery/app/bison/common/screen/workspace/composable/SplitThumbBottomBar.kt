package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.workspace.TerminalBarLayout
import com.toxicbakery.app.bison.common.terminal.ModifierKeyState
import com.toxicbakery.app.bison.common.terminal.ModifierMode
import com.toxicbakery.app.bison.common.terminal.TerminalModifierKey
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.agent_action_approve
import com.toxicbakery.app.bison.resources.agent_action_reject
import com.toxicbakery.app.bison.resources.composer_placeholder
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

/** The maximum width of the placeholder of the prompt pill in the one-row forms of the bar. */
private val PillPlaceholderMaxWidth = 220.dp

/**
 * The maximum share of the width of the split row that the left key cluster can use. The eight default keys use
 * less. A longer list of keys scrolls, so that the prompt pill and the arrow cluster keep their width.
 */
private const val SPLIT_ROW_KEYS_MAX_FRACTION = 0.55f

/** The vertical padding of the bar. The dense value gives one more terminal row on a phone in landscape. */
private val BarVerticalPadding = 8.dp
private val DenseBarVerticalPadding = 2.dp

/** The maximum width of the prompt pill in the row that scrolls. */
private val ScrollRowPillMaxWidth = 260.dp

private val ClusterShape = RoundedCornerShape(18.dp)
private val PillShape = RoundedCornerShape(22.dp)
private val KeyButtonShape = RoundedCornerShape(10.dp)

/**
 * Ergonomic Split-Thumb Bottom Controls & Native Prompt Composer Pill.
 *
 * - **Left Thumb Cluster**: `[Esc]`, `[Tab]`, sticky/chorded `[Ctrl]` and `[Alt]`
 *   (single-tap arms sticky one-shot, double-tap locks, tap again releases), `[^C]`, `[^B]`, `[/]`, `[|]`.
 * - **Prompt Composer Pill**: a tap opens or closes the [PromptComposer]. The pill shows the draft text.
 * - **`[ ✓ Approve ]` and `[ ✕ Reject ]`**: they show whenever the agent of the focused pane is `Blocked`.
 * - **Right Thumb Cluster**: Swipeable directional arrow cluster (`[←]`, `[↓]`, `[↑]`, `[→]`) + `[⏎ Enter]`.
 *
 * [layout] selects the arrangement, and [com.toxicbakery.app.bison.common.screen.workspace.terminalLayoutSpec]
 * gives it:
 *
 * - [TerminalBarLayout.SplitRow]: left cluster, pill with the approval buttons, right cluster. The two clusters
 *   keep their width, and the pill has the weight. The left cluster has a maximum share of the row, and it scrolls
 *   when its keys need more.
 * - [TerminalBarLayout.TwoRows]: row 1 has the left cluster (it has the weight and it scrolls) and the approval
 *   buttons. Row 2 has the pill (it has the weight) and the right cluster. The bar has the same height with and
 *   without the approval buttons, so the terminal keeps its size when an agent becomes Blocked.
 * - [TerminalBarLayout.ScrollRow]: one row that scrolls, with all the controls.
 *
 * No label of the bar wraps. With [isDense], the bar has a small vertical padding.
 */
@Composable
fun SplitThumbBottomBar(
    layout: TerminalBarLayout,
    isDense: Boolean,
    modifierKeyState: ModifierKeyState,
    leftThumbKeys: List<String>,
    focusedPaneAgent: ClientShellAgent?,
    composerExpanded: Boolean,
    composerDraft: String,
    hudOpacity: Float = 1f,
    onSingleTapModifier: (TerminalModifierKey) -> Unit,
    onDoubleTapModifier: (TerminalModifierKey) -> Unit,
    onQuickKeyPress: (keyLabel: String) -> Unit,
    onArrowKeyPress: (ClientKeyCode) -> Unit,
    onEnterPress: () -> Unit,
    onApproveFocusedAgent: () -> Unit,
    onRejectFocusedAgent: () -> Unit,
    onComposerExpandedChange: (expanded: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFocusedAgentBlocked = focusedPaneAgent?.agentStatus == AgentStatus.Blocked
    val onPillClick = remember(composerExpanded, onComposerExpandedChange) {
        { onComposerExpandedChange(!composerExpanded) }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = if (isDense) DenseBarVerticalPadding else BarVerticalPadding)
            .alpha(hudOpacity),
    ) {
        when (layout) {
            TerminalBarLayout.SplitRow -> Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LeftThumbCluster(
                    modifierKeyState = modifierKeyState,
                    leftThumbKeys = leftThumbKeys,
                    scrolls = true,
                    onSingleTapModifier = onSingleTapModifier,
                    onDoubleTapModifier = onDoubleTapModifier,
                    onQuickKeyPress = onQuickKeyPress,
                    modifier = Modifier.widthAtMostFraction(SPLIT_ROW_KEYS_MAX_FRACTION),
                )
                PromptComposerPill(
                    composerDraft = composerDraft,
                    isFocusedAgentBlocked = isFocusedAgentBlocked,
                    showApprovalButtons = isFocusedAgentBlocked,
                    fillsWidth = false,
                    onClick = onPillClick,
                    onApproveFocusedAgent = onApproveFocusedAgent,
                    onRejectFocusedAgent = onRejectFocusedAgent,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(horizontal = 8.dp),
                )
                RightArrowThumbCluster(
                    onArrowKeyPress = onArrowKeyPress,
                    onEnterPress = onEnterPress,
                )
            }

            TerminalBarLayout.TwoRows -> Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LeftThumbCluster(
                        modifierKeyState = modifierKeyState,
                        leftThumbKeys = leftThumbKeys,
                        scrolls = true,
                        onSingleTapModifier = onSingleTapModifier,
                        onDoubleTapModifier = onDoubleTapModifier,
                        onQuickKeyPress = onQuickKeyPress,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isFocusedAgentBlocked) {
                        ApprovalButtons(
                            onApproveFocusedAgent = onApproveFocusedAgent,
                            onRejectFocusedAgent = onRejectFocusedAgent,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PromptComposerPill(
                        composerDraft = composerDraft,
                        isFocusedAgentBlocked = isFocusedAgentBlocked,
                        showApprovalButtons = false,
                        fillsWidth = true,
                        onClick = onPillClick,
                        onApproveFocusedAgent = onApproveFocusedAgent,
                        onRejectFocusedAgent = onRejectFocusedAgent,
                        modifier = Modifier.weight(1f),
                    )
                    RightArrowThumbCluster(
                        onArrowKeyPress = onArrowKeyPress,
                        onEnterPress = onEnterPress,
                    )
                }
            }

            TerminalBarLayout.ScrollRow -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The row scrolls, so the cluster does not scroll: a scroll area cannot contain a second one
                // in the same direction.
                LeftThumbCluster(
                    modifierKeyState = modifierKeyState,
                    leftThumbKeys = leftThumbKeys,
                    scrolls = false,
                    onSingleTapModifier = onSingleTapModifier,
                    onDoubleTapModifier = onDoubleTapModifier,
                    onQuickKeyPress = onQuickKeyPress,
                )
                PromptComposerPill(
                    composerDraft = composerDraft,
                    isFocusedAgentBlocked = isFocusedAgentBlocked,
                    showApprovalButtons = isFocusedAgentBlocked,
                    fillsWidth = false,
                    onClick = onPillClick,
                    onApproveFocusedAgent = onApproveFocusedAgent,
                    onRejectFocusedAgent = onRejectFocusedAgent,
                    modifier = Modifier.widthIn(max = ScrollRowPillMaxWidth),
                )
                RightArrowThumbCluster(
                    onArrowKeyPress = onArrowKeyPress,
                    onEnterPress = onEnterPress,
                )
            }
        }
    }
}

/** The left key cluster. With [scrolls], the keys scroll when the cluster gets less than its width. */
@Composable
private fun LeftThumbCluster(
    modifierKeyState: ModifierKeyState,
    leftThumbKeys: List<String>,
    scrolls: Boolean,
    onSingleTapModifier: (TerminalModifierKey) -> Unit,
    onDoubleTapModifier: (TerminalModifierKey) -> Unit,
    onQuickKeyPress: (keyLabel: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    Surface(
        shape = ClusterShape,
        color = palette.panelBg.copy(alpha = 0.90f),
        tonalElevation = 4.dp,
        modifier = modifier.testTag("leftThumbCluster"),
    ) {
        Row(
            modifier = Modifier
                .border(1.dp, palette.text.copy(alpha = 0.18f), ClusterShape)
                .then(if (scrolls) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leftThumbKeys.forEach { keyLabel ->
                when (keyLabel.lowercase()) {
                    "ctrl" -> ModifierThumbButton(
                        label = "Ctrl",
                        mode = modifierKeyState.ctrl,
                        onSingleTap = { onSingleTapModifier(TerminalModifierKey.Ctrl) },
                        onDoubleTap = { onDoubleTapModifier(TerminalModifierKey.Ctrl) },
                    )
                    "alt" -> ModifierThumbButton(
                        label = "Alt",
                        mode = modifierKeyState.alt,
                        onSingleTap = { onSingleTapModifier(TerminalModifierKey.Alt) },
                        onDoubleTap = { onDoubleTapModifier(TerminalModifierKey.Alt) },
                    )
                    "shift" -> ModifierThumbButton(
                        label = "Shift",
                        mode = modifierKeyState.shift,
                        onSingleTap = { onSingleTapModifier(TerminalModifierKey.Shift) },
                        onDoubleTap = { onDoubleTapModifier(TerminalModifierKey.Shift) },
                    )
                    else -> QuickKeyButton(
                        label = keyLabel,
                        onClick = { onQuickKeyPress(keyLabel) },
                    )
                }
            }
        }
    }
}

/**
 * The prompt pill. The approval buttons keep their width, and the text has the weight and gets an ellipsis. With
 * [fillsWidth], the text uses all of the width of the pill.
 */
@Composable
private fun PromptComposerPill(
    composerDraft: String,
    isFocusedAgentBlocked: Boolean,
    showApprovalButtons: Boolean,
    fillsWidth: Boolean,
    onClick: () -> Unit,
    onApproveFocusedAgent: () -> Unit,
    onRejectFocusedAgent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    Surface(
        modifier = modifier
            .clip(PillShape)
            .clickable(onClick = onClick)
            .testTag("centerPromptComposerPill"),
        shape = PillShape,
        color = palette.panelBg.copy(alpha = 0.90f),
        tonalElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .border(
                    width = if (isFocusedAgentBlocked) 1.5.dp else 1.dp,
                    color = if (isFocusedAgentBlocked) palette.red else palette.accent.copy(alpha = 0.45f),
                    shape = PillShape,
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (composerDraft.isNotBlank()) {
                    "❯ $composerDraft"
                } else {
                    "❯ " + stringResource(Res.string.composer_placeholder)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (composerDraft.isNotBlank()) palette.text else palette.text.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (fillsWidth) {
                    Modifier.weight(1f)
                } else {
                    Modifier
                        .weight(1f, fill = false)
                        .widthIn(max = PillPlaceholderMaxWidth)
                },
            )

            if (showApprovalButtons) {
                ApprovalButtons(
                    onApproveFocusedAgent = onApproveFocusedAgent,
                    onRejectFocusedAgent = onRejectFocusedAgent,
                )
            }
        }
    }
}

/** The Approve and Reject buttons for the agent of the focused pane. The caller supplies the row. */
@Composable
private fun ApprovalButtons(
    onApproveFocusedAgent: () -> Unit,
    onRejectFocusedAgent: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Box(
        modifier = Modifier
            .clip(KeyButtonShape)
            .background(palette.green)
            .clickable(onClick = onApproveFocusedAgent)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("pillQuickApproveButton"),
    ) {
        Text(
            text = "✓ " + stringResource(Res.string.agent_action_approve),
            style = MaterialTheme.typography.labelMedium,
            color = palette.terminalBg,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
    Box(
        modifier = Modifier
            .clip(KeyButtonShape)
            .background(palette.red.copy(alpha = 0.22f))
            .clickable(onClick = onRejectFocusedAgent)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("pillQuickRejectButton"),
    ) {
        Text(
            text = "✕ " + stringResource(Res.string.agent_action_reject),
            style = MaterialTheme.typography.labelMedium,
            color = palette.red,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ModifierThumbButton(
    label: String,
    mode: ModifierMode,
    onSingleTap: () -> Unit,
    onDoubleTap: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    val bgColor = when (mode) {
        ModifierMode.Off -> palette.terminalBg.copy(alpha = 0.85f)
        ModifierMode.StickyOneShot -> palette.accent.copy(alpha = 0.28f)
        ModifierMode.Locked -> palette.accent
    }
    val textColor = when (mode) {
        ModifierMode.Off -> palette.text
        ModifierMode.StickyOneShot -> palette.accent
        ModifierMode.Locked -> palette.terminalBg
    }
    val displayText = when (mode) {
        ModifierMode.Off -> label
        ModifierMode.StickyOneShot -> "$label•"
        ModifierMode.Locked -> "$label🔒"
    }

    Box(
        modifier = Modifier
            .clip(KeyButtonShape)
            .background(bgColor)
            .border(
                width = 1.dp,
                color = if (mode.isActive) palette.accent else palette.text.copy(alpha = 0.16f),
                shape = KeyButtonShape,
            )
            .pointerInput(label) {
                detectTapGestures(
                    onTap = { onSingleTap() },
                    onDoubleTap = { onDoubleTap() },
                )
            }
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("thumbMod_$label"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = displayText,
            style = MaterialTheme.typography.labelLarge,
            color = textColor,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun QuickKeyButton(
    label: String,
    onClick: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Box(
        modifier = Modifier
            .clip(KeyButtonShape)
            .background(palette.terminalBg.copy(alpha = 0.85f))
            .border(1.dp, palette.text.copy(alpha = 0.16f), KeyButtonShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 7.dp)
            .testTag("thumbKey_$label"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = palette.text,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun RightArrowThumbCluster(
    onArrowKeyPress: (ClientKeyCode) -> Unit,
    onEnterPress: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    var dragAccumX by remember { mutableFloatStateOf(0f) }
    var dragAccumY by remember { mutableFloatStateOf(0f) }

    val onLeftClick = remember(onArrowKeyPress) { { onArrowKeyPress(ClientKeyCode.Left) } }
    val onDownClick = remember(onArrowKeyPress) { { onArrowKeyPress(ClientKeyCode.Down) } }
    val onUpClick = remember(onArrowKeyPress) { { onArrowKeyPress(ClientKeyCode.Up) } }
    val onRightClick = remember(onArrowKeyPress) { { onArrowKeyPress(ClientKeyCode.Right) } }

    Surface(
        shape = ClusterShape,
        color = palette.panelBg.copy(alpha = 0.90f),
        tonalElevation = 4.dp,
        modifier = Modifier
            .pointerInput(Unit) {
                val stepPx = 22.dp.toPx()
                detectDragGestures(
                    onDragStart = {
                        dragAccumX = 0f
                        dragAccumY = 0f
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragAccumX += dragAmount.x
                        dragAccumY += dragAmount.y
                        while (abs(dragAccumX) >= stepPx) {
                            if (dragAccumX > 0) {
                                onArrowKeyPress(ClientKeyCode.Right)
                                dragAccumX -= stepPx
                            } else {
                                onArrowKeyPress(ClientKeyCode.Left)
                                dragAccumX += stepPx
                            }
                        }
                        while (abs(dragAccumY) >= stepPx) {
                            if (dragAccumY > 0) {
                                onArrowKeyPress(ClientKeyCode.Down)
                                dragAccumY -= stepPx
                            } else {
                                onArrowKeyPress(ClientKeyCode.Up)
                                dragAccumY += stepPx
                            }
                        }
                    },
                )
            }
            .testTag("rightThumbCluster"),
    ) {
        Row(
            modifier = Modifier
                .border(1.dp, palette.text.copy(alpha = 0.18f), ClusterShape)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickKeyButton(label = "←", onClick = onLeftClick)
            QuickKeyButton(label = "↓", onClick = onDownClick)
            QuickKeyButton(label = "↑", onClick = onUpClick)
            QuickKeyButton(label = "→", onClick = onRightClick)
            Box(
                modifier = Modifier
                    .clip(KeyButtonShape)
                    .background(palette.accent)
                    .clickable(onClick = onEnterPress)
                    .padding(horizontal = 11.dp, vertical = 7.dp)
                    .testTag("thumbKey_Enter"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "⏎",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.terminalBg,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
