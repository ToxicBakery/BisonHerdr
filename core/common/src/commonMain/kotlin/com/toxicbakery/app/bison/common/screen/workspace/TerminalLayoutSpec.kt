package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.navigation.TWO_PANE_MIN_WIDTH

/** The form of the top HUD of the terminal screen. */
enum class TerminalHudLayout {
    /** No HUD. The terminal and the bottom bar use all of the height. */
    Hidden,

    /** One row with icon buttons that have no text, and one switcher pill for the host and the workspace. */
    Compact,

    /** One row with text buttons, the host pill, and the workspace pills. */
    Wide,
}

/** The form of the split-thumb bottom bar of the terminal screen. */
enum class TerminalBarLayout {
    /** One row: the left key cluster, the prompt pill, and the arrow cluster. */
    SplitRow,

    /** Two rows: the left keys in row 1, and the prompt pill with the arrow cluster in row 2. */
    TwoRows,

    /** One row that scrolls: the left keys, the prompt pill, and the arrow cluster. */
    ScrollRow,
}

/** The form of the open prompt composer of the terminal screen. */
enum class TerminalComposerLayout {
    /** A card above the bottom bar. The card covers a part of the terminal, and the terminal keeps its size. */
    Card,

    /** One row in the position of the bottom bar. */
    InlineRow,
}

/**
 * The layout of the terminal screen for one size of the terminal area.
 *
 * [terminalLayoutSpec] makes this value. The composables of the terminal screen read it, and they contain no
 * breakpoint of their own.
 */
data class TerminalLayoutSpec(
    /** The form of the top HUD. */
    val hud: TerminalHudLayout,
    /** True when the HUD shows its second row: the strip with the tabs and the panes. */
    val showsHudStrip: Boolean,
    /** The form of the bottom bar. */
    val bar: TerminalBarLayout,
    /** True when the bottom bar uses a small vertical padding. */
    val isBarDense: Boolean,
    /** The form of the open prompt composer. */
    val composer: TerminalComposerLayout,
    /** True when the width is compact. Then the overlays (drawer and composer card) use the full width. */
    val isCompactWidth: Boolean,
    /**
     * True when the terminal must show only the pane that has the focus. No code reads this value in this
     * version: the canvas shows all the panes.
     */
    val showsFocusedPaneOnly: Boolean,
)

/** The breakpoints of [terminalLayoutSpec]. No other code of the terminal screen compares a size with a number. */
object TerminalBreakpoints {
    /** Below this width, the width is compact: the HUD is [TerminalHudLayout.Compact]. */
    val COMPACT_WIDTH: Dp = TWO_PANE_MIN_WIDTH

    /**
     * From this width, the bottom bar is [TerminalBarLayout.SplitRow]. Below it, the two key clusters leave no
     * width for the prompt pill in one row.
     */
    val SPLIT_BAR_MIN_WIDTH: Dp = 760.dp

    /**
     * Below this height, the height is minimal: the HUD is [TerminalHudLayout.Hidden] and the bar has one dense
     * row. A phone in landscape with the software keyboard has this height.
     */
    val MINIMAL_HEIGHT: Dp = 240.dp

    /**
     * Below this height, the height is short: the HUD has no second row, and the prompt composer is
     * [TerminalComposerLayout.InlineRow]. A phone in landscape with no software keyboard has this height.
     */
    val SHORT_HEIGHT: Dp = 360.dp
}

/**
 * Returns the layout of the terminal screen for a terminal area of [width] by [height].
 *
 * The size is the area after the window insets. Thus the height decreases when the software keyboard opens, and
 * the layout then gives more of the height to the terminal.
 */
fun terminalLayoutSpec(width: Dp, height: Dp): TerminalLayoutSpec {
    val isCompactWidth = width < TerminalBreakpoints.COMPACT_WIDTH
    val isMinimalHeight = height < TerminalBreakpoints.MINIMAL_HEIGHT
    val isShortHeight = height < TerminalBreakpoints.SHORT_HEIGHT
    return TerminalLayoutSpec(
        hud = when {
            isMinimalHeight -> TerminalHudLayout.Hidden
            isCompactWidth -> TerminalHudLayout.Compact
            else -> TerminalHudLayout.Wide
        },
        showsHudStrip = !isShortHeight,
        bar = when {
            width >= TerminalBreakpoints.SPLIT_BAR_MIN_WIDTH -> TerminalBarLayout.SplitRow
            isMinimalHeight -> TerminalBarLayout.ScrollRow
            else -> TerminalBarLayout.TwoRows
        },
        isBarDense = isMinimalHeight,
        composer = if (isShortHeight) TerminalComposerLayout.InlineRow else TerminalComposerLayout.Card,
        isCompactWidth = isCompactWidth,
        showsFocusedPaneOnly = isCompactWidth,
    )
}
