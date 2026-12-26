package com.toxicbakery.app.bison.common.screen.workspace

/**
 * An overlay of the terminal screen that system Back closes.
 *
 * The order of the values is the order in which Back closes the overlays. When more than one overlay is open, Back
 * closes the overlay that comes first in this list.
 */
enum class TerminalOverlay {
    /** A text selection in a pane. */
    Selection,

    /** The expanded card of the prompt composer. */
    Composer,

    /** The agent drawer. */
    AgentDrawer,
}

/**
 * Returns the overlay that system Back closes, or null when no overlay is open. With null, Back leaves the terminal
 * screen.
 */
fun topTerminalOverlay(
    hasSelection: Boolean,
    isComposerExpanded: Boolean,
    isAgentDrawerOpen: Boolean,
): TerminalOverlay? = when {
    hasSelection -> TerminalOverlay.Selection
    isComposerExpanded -> TerminalOverlay.Composer
    isAgentDrawerOpen -> TerminalOverlay.AgentDrawer
    else -> null
}
