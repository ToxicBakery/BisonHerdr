package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.PaneSurfacePane

/**
 * A scroll request of a drag: move the pane [paneId] to [offsetFromBottom] lines above the bottom.
 */
internal data class PaneDragScrollRequest(
    val paneId: String,
    val offsetFromBottom: Int,
)

/**
 * Keeps the target pane and the scroll position of one drag on the terminal canvas.
 */
internal class PaneDragTarget {
    private var paneId: String? = null
    private var offset: Int = 0
    private var maxOffset: Int = 0

    /** Starts a new drag with no target pane. */
    fun start() {
        paneId = null
        offset = 0
        maxOffset = 0
    }

    /**
     * Moves the target pane [lineDelta] lines (positive is up into the history). [panes] are the panes of the newest
     * frame. At the first step of a drag, the target is the pane that contains the cell ([col], [row]), or else the
     * focused pane. Returns the request, or null when no pane is found or the position does not change.
     */
    fun step(
        lineDelta: Int,
        panes: List<PaneSurfacePane>,
        col: Int,
        row: Int,
    ): PaneDragScrollRequest? {
        if (paneId == null) {
            val targetPane = panes.firstOrNull { it.rect.contains(col, row) }
                ?: panes.firstOrNull { it.focused }
            if (targetPane != null) {
                paneId = targetPane.paneId
                offset = targetPane.scroll.offsetFromBottom.toInt()
                maxOffset = targetPane.scroll.maxScrollback.toInt()
            }
        }
        val scrollPaneId = paneId ?: return null
        val nextOffset = nextPaneScrollOffset(offset, lineDelta, maxOffset)
        if (nextOffset == offset) {
            return null
        }
        offset = nextOffset
        return PaneDragScrollRequest(paneId = scrollPaneId, offsetFromBottom = nextOffset)
    }
}
