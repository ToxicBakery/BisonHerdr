package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.toxicbakery.app.bison.common.screen.workspace.TerminalComposerLayout
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.agent_action_approve
import com.toxicbakery.app.bison.resources.agent_action_reject
import com.toxicbakery.app.bison.resources.common_close
import com.toxicbakery.app.bison.resources.composer_expanded_title
import com.toxicbakery.app.bison.resources.composer_placeholder
import com.toxicbakery.app.bison.resources.composer_queued_offline
import com.toxicbakery.app.bison.resources.composer_send_button
import org.jetbrains.compose.resources.stringResource

/**
 * Target destination for prompts composed in the expandable Native Prompt Composer card.
 */
@Immutable
sealed interface PromptTarget {
    data object FocusedPane : PromptTarget
    data class SpecificAgent(val paneId: String, val agentName: String?) : PromptTarget
    data object BroadcastAllPanes : PromptTarget
}

/** The maximum width of the composer card on a wide screen. */
private val ComposerCardMaxWidth = 680.dp

/** The maximum share of the width of the inline row that the target chips can use. */
private const val INLINE_CHIPS_MAX_FRACTION = 0.4f

/** The maximum width of the label of a target chip. A longer agent name gets an ellipsis. */
private val TargetChipMaxWidth = 160.dp

/** A smaller content padding for the buttons of the card on a compact width, so that three buttons go in one row. */
private val CompactButtonPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)

private val CardShape = RoundedCornerShape(18.dp)
private val InlineShape = RoundedCornerShape(0.dp)
private val TargetChipShape = RoundedCornerShape(10.dp)
private val DenseFieldShape = RoundedCornerShape(10.dp)
private val CardFieldShape = RoundedCornerShape(4.dp)
private val InlineButtonShape = RoundedCornerShape(10.dp)
private val InlineLineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 1)
private val CardLineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 6)

/**
 * The open Native Prompt Composer: a native Compose text field (Android voice dictation and swipe typing), a target
 * selector (Focused Pane, Specific Agent, or Broadcast), the offline queue badge, and the Send button.
 *
 * The composer is an overlay. The caller puts it above the terminal, so the terminal keeps its size while the
 * composer is open. [layout] selects one of two forms:
 *
 * - [TerminalComposerLayout.Card]: a card with a header, the text field with two or more lines, and a button row.
 *   With [isCompactWidth], the card uses the full width, and the target chips are in a row of their own.
 * - [TerminalComposerLayout.InlineRow]: one row with the target chips, the text field with one line, Send, and
 *   Close. The caller puts this row in the position of the bottom bar.
 *
 * The text field is the same composable call in the two forms. Thus the text field keeps the focus, and the
 * software keyboard stays open, when the form changes because the keyboard changed the height of the screen.
 *
 * The view model holds the composer state ([draft] and [target]). Thus system Back can close the composer, and the
 * text stays when the screen layout changes.
 */
@Composable
fun PromptComposer(
    layout: TerminalComposerLayout,
    isCompactWidth: Boolean,
    draft: String,
    target: PromptTarget,
    availableAgents: List<ClientShellAgent>,
    queuedPromptCount: Int,
    isFocusedAgentBlocked: Boolean,
    onDraftChange: (text: String) -> Unit,
    onTargetChange: (target: PromptTarget) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
    onApproveFocusedAgent: () -> Unit,
    onRejectFocusedAgent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val isInline = layout == TerminalComposerLayout.InlineRow
    val shape = if (isInline) InlineShape else CardShape
    val widthModifier = if (isInline || isCompactWidth) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.widthIn(max = ComposerCardMaxWidth).fillMaxWidth(0.92f)
    }

    Surface(
        modifier = modifier
            .then(widthModifier)
            .border(if (isInline) 1.dp else 1.5.dp, palette.accent, shape)
            .testTag("expandedPromptComposerCard"),
        shape = shape,
        // The composer covers a part of the terminal. Its color is opaque, so the terminal text does not show
        // through the composer.
        color = palette.panelBg,
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = if (isInline) 8.dp else 14.dp,
                    vertical = if (isInline) 4.dp else 14.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        ) {
            if (!isInline) {
                ComposerHeader(
                    isCompactWidth = isCompactWidth,
                    target = target,
                    availableAgents = availableAgents,
                    onTargetChange = onTargetChange,
                    onClose = onClose,
                )
                if (queuedPromptCount > 0) {
                    Text(
                        text = "⏳ " + stringResource(Res.string.composer_queued_offline, queuedPromptCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accent,
                    )
                }
            }

            // The text field row. It is at the same position in the two forms, so the text field keeps its state.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isInline) {
                    // The chips keep their width up to a share of the row, and scroll when they need more.
                    Row(
                        modifier = Modifier
                            .widthAtMostFraction(INLINE_CHIPS_MAX_FRACTION)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TargetChips(
                            target = target,
                            availableAgents = availableAgents,
                            onTargetChange = onTargetChange,
                        )
                    }
                }
                ComposerTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    isDense = isInline,
                    modifier = Modifier.weight(1f),
                )
                if (isInline) {
                    if (isFocusedAgentBlocked && !isCompactWidth) {
                        InlineButton(
                            label = "✓ " + stringResource(Res.string.agent_action_approve),
                            background = palette.green,
                            contentColor = palette.terminalBg,
                            onClick = onApproveFocusedAgent,
                        )
                        InlineButton(
                            label = "✕ " + stringResource(Res.string.agent_action_reject),
                            background = palette.red.copy(alpha = 0.22f),
                            contentColor = palette.red,
                            onClick = onRejectFocusedAgent,
                        )
                    }
                    InlineButton(
                        label = stringResource(Res.string.composer_send_button) + " ⏎",
                        background = palette.accent,
                        contentColor = palette.terminalBg,
                        onClick = onSubmit,
                        modifier = Modifier.testTag("promptComposerSendButton"),
                    )
                    val closeDescription = stringResource(Res.string.common_close)
                    InlineButton(
                        label = "✕",
                        background = palette.terminalBg,
                        contentColor = palette.text,
                        onClick = onClose,
                        modifier = Modifier.semantics { contentDescription = closeDescription },
                    )
                }
            }

            if (!isInline) {
                ComposerFooter(
                    isCompactWidth = isCompactWidth,
                    isFocusedAgentBlocked = isFocusedAgentBlocked,
                    onApproveFocusedAgent = onApproveFocusedAgent,
                    onRejectFocusedAgent = onRejectFocusedAgent,
                    onSubmit = onSubmit,
                )
            }
        }
    }
}

/**
 * The header of the card. On a wide screen it is one row: the title has the weight, and the target chips and Close
 * keep their width. On a compact width, the title and Close are in row 1, and the chips are in row 2, which scrolls.
 */
@Composable
private fun ComposerHeader(
    isCompactWidth: Boolean,
    target: PromptTarget,
    availableAgents: List<ClientShellAgent>,
    onTargetChange: (target: PromptTarget) -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.composer_expanded_title),
            style = MaterialTheme.typography.titleMedium,
            color = palette.text,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!isCompactWidth) {
            TargetChips(target = target, availableAgents = availableAgents, onTargetChange = onTargetChange)
        }
        TextButton(onClick = onClose) {
            Text(
                text = "✕ " + stringResource(Res.string.common_close),
                color = palette.text,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    if (isCompactWidth) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TargetChips(target = target, availableAgents = availableAgents, onTargetChange = onTargetChange)
        }
    }
}

/** The three target chips. The caller supplies the row. */
@Composable
private fun TargetChips(
    target: PromptTarget,
    availableAgents: List<ClientShellAgent>,
    onTargetChange: (target: PromptTarget) -> Unit,
) {
    TargetChip(
        label = "Focused Pane",
        selected = target is PromptTarget.FocusedPane,
        onClick = { onTargetChange(PromptTarget.FocusedPane) },
    )
    availableAgents.firstOrNull()?.let { agent ->
        TargetChip(
            label = agent.displayAgent.ifBlank { agent.name ?: "Agent" },
            selected = target is PromptTarget.SpecificAgent,
            onClick = {
                onTargetChange(
                    PromptTarget.SpecificAgent(
                        paneId = agent.paneId,
                        agentName = agent.name,
                    )
                )
            },
        )
    }
    TargetChip(
        label = "Broadcast",
        selected = target is PromptTarget.BroadcastAllPanes,
        onClick = { onTargetChange(PromptTarget.BroadcastAllPanes) },
    )
}

@Composable
private fun TargetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    Box(
        modifier = Modifier
            .clip(TargetChipShape)
            .background(if (selected) palette.accent.copy(alpha = 0.22f) else palette.terminalBg)
            .border(
                width = 1.dp,
                color = if (selected) palette.accent else palette.text.copy(alpha = 0.2f),
                shape = TargetChipShape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) palette.accent else palette.text,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = TargetChipMaxWidth),
        )
    }
}

/**
 * The text field of the composer. The card shows two to six lines. The inline row shows one line with a small
 * padding, because the row must not be higher than the bottom bar.
 *
 * The view model holds the text ([value]). The text field has its own state, and this function keeps the two the
 * same: each change of the field goes to [onValueChange], and a change that the view model makes goes to the field.
 *
 * When the composer opens, the field gets the focus and opens the software keyboard.
 */
@Composable
private fun ComposerTextField(
    value: String,
    onValueChange: (String) -> Unit,
    isDense: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        val _ = runCatching { focusRequester.requestFocus() }
        keyboardController?.show()
    }
    val fieldState = rememberTextFieldState(initialText = value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    // The last text that the field and the view model agreed on. A value that is different from it is a change
    // that the view model made, and not the echo of a change of the field.
    var syncedText by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != syncedText) {
            syncedText = value
            fieldState.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { text ->
            if (text != syncedText) {
                syncedText = text
                currentOnValueChange(text)
            }
        }
    }

    var isFocused by remember { mutableStateOf(false) }
    val baseTextStyle = if (isDense) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val textStyle = remember(baseTextStyle, palette.text) { baseTextStyle.copy(color = palette.text) }
    val cursorBrush = remember(palette.accent) { SolidColor(palette.accent) }
    val fieldShape = if (isDense) DenseFieldShape else CardFieldShape

    BasicTextField(
        state = fieldState,
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged { isFocused = it.isFocused }
            .testTag("promptComposerTextField"),
        textStyle = textStyle,
        // The dense field also permits more than one line of text, so a text from the card stays complete.
        lineLimits = if (isDense) InlineLineLimits else CardLineLimits,
        cursorBrush = cursorBrush,
        decorator = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = if (isFocused) 2.dp else 1.dp,
                        color = if (isFocused) palette.accent else palette.text.copy(alpha = 0.40f),
                        shape = fieldShape,
                    )
                    .padding(
                        horizontal = if (isDense) 10.dp else 16.dp,
                        vertical = if (isDense) 8.dp else 16.dp,
                    ),
            ) {
                if (fieldState.text.isEmpty()) {
                    Text(
                        text = stringResource(Res.string.composer_placeholder),
                        style = textStyle,
                        color = palette.text.copy(alpha = 0.60f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
        },
    )
}

/** A small button of the inline row. It has the height of a key of the bottom bar, and its label does not wrap. */
@Composable
private fun InlineButton(
    label: String,
    background: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(InlineButtonShape)
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * The button row of the card. Approve and Reject show only while the agent of the focused pane is Blocked. Each
 * button keeps its width, and a spacer has the weight.
 */
@Composable
private fun ComposerFooter(
    isCompactWidth: Boolean,
    isFocusedAgentBlocked: Boolean,
    onApproveFocusedAgent: () -> Unit,
    onRejectFocusedAgent: () -> Unit,
    onSubmit: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    val buttonPadding = if (isCompactWidth) CompactButtonPadding else ButtonDefaults.ContentPadding
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isFocusedAgentBlocked) {
            Button(
                onClick = onApproveFocusedAgent,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.green,
                    contentColor = palette.terminalBg,
                ),
                contentPadding = buttonPadding,
            ) {
                Text(
                    text = "✓ " + stringResource(Res.string.agent_action_approve),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            OutlinedButton(onClick = onRejectFocusedAgent, contentPadding = buttonPadding) {
                Text(
                    text = "✕ " + stringResource(Res.string.agent_action_reject),
                    color = palette.red,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Button(
            // The view model sends the text, removes it, and closes the card.
            onClick = onSubmit,
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accent,
                contentColor = palette.terminalBg,
            ),
            contentPadding = buttonPadding,
            modifier = Modifier.testTag("promptComposerSendButton"),
        ) {
            Text(
                text = stringResource(Res.string.composer_send_button) + " ⏎",
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
