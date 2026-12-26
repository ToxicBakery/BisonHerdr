package com.toxicbakery.app.bison.common.terminal

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.terminal_selection_all
import com.toxicbakery.app.bison.resources.terminal_selection_close_description
import com.toxicbakery.app.bison.resources.terminal_selection_copy
import com.toxicbakery.app.bison.resources.terminal_selection_paste
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.stringResource

private val ToolbarCorner = RoundedCornerShape(24.dp)

/** The space between the toolbar and the selection. It contains the handles. */
private val ToolbarMargin = TerminalSelectionHandleRadius * 2 + 6.dp

/** The smallest height and width of a toolbar button. */
private val ToolbarButtonSize = 48.dp

/**
 * The actions of a terminal selection: Copy, Paste, Select all, and Close.
 *
 * The toolbar is near [range] and does not cover it when the canvas has space. With [canCopy] false, the selection has
 * no text, for example after a long press on a blank cell, and the toolbar does not show Copy.
 *
 * The buttons do not take the keyboard focus. Thus the input goes to the terminal again after the action.
 */
@Composable
internal fun TerminalSelectionToolbar(
    range: TerminalSelectionRange,
    fit: TerminalGridFit,
    canCopy: Boolean,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val closeDescription = stringResource(Res.string.terminal_selection_close_description)
    Surface(
        modifier = modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                val centerX = if (range.startRow == range.endRow) {
                    (fit.columnLeftPx(range.startCol) + fit.columnLeftPx(range.endCol + 1)) / 2f
                } else {
                    constraints.maxWidth / 2f
                }
                val top = terminalSelectionToolbarTop(
                    selectionTopPx = fit.rowTopPx(range.startRow),
                    selectionBottomPx = fit.rowTopPx(range.endRow + 1),
                    toolbarHeightPx = placeable.height.toFloat(),
                    canvasHeightPx = constraints.maxHeight.toFloat(),
                    marginPx = ToolbarMargin.toPx(),
                )
                val left = (centerX - placeable.width / 2f).roundToInt()
                    .coerceIn(0, maxOf(0, constraints.maxWidth - placeable.width))
                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(left, top.roundToInt()) }
            }
            .testTag("terminalSelectionToolbar"),
        shape = ToolbarCorner,
        color = palette.panelBg,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .border(1.dp, palette.accent.copy(alpha = 0.6f), ToolbarCorner)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canCopy) {
                ToolbarButton(
                    label = stringResource(Res.string.terminal_selection_copy),
                    color = palette.accent,
                    tag = "terminalSelectionCopy",
                    onClick = onCopy,
                )
            }
            ToolbarButton(
                label = stringResource(Res.string.terminal_selection_paste),
                color = palette.accent,
                tag = "terminalSelectionPaste",
                onClick = onPaste,
            )
            ToolbarButton(
                label = stringResource(Res.string.terminal_selection_all),
                color = palette.text,
                tag = "terminalSelectionAll",
                onClick = onSelectAll,
            )
            ToolbarButton(
                label = "✕",
                color = palette.red,
                tag = "terminalSelectionClose",
                onClick = onClose,
                description = closeDescription,
            )
        }
    }
}

@Composable
private fun ToolbarButton(
    label: String,
    color: Color,
    tag: String,
    onClick: () -> Unit,
    description: String? = null,
) {
    Box(
        modifier = Modifier
            .focusProperties { canFocus = false }
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = ToolbarButtonSize)
            .widthIn(min = ToolbarButtonSize)
            .padding(horizontal = 10.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = color,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            modifier = if (description == null) {
                Modifier
            } else {
                Modifier.semantics { contentDescription = description }
            },
        )
    }
}
