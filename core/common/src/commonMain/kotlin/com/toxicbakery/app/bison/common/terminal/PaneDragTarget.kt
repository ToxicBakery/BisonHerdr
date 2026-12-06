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
 *
 * Herdr keeps a scrolled viewport on the same text when new lines arrive
 * (`vendor/libghostty-vt/src/terminal/PageList.zig:476-479` in Herdr v0.9.5).
 * Thus, `offsetFromBottom` and `maxScrollback` both increase with new output.
 * This class keeps the distance from the top of the history during the drag, while a viewport at
 * the bottom stays at offset 0.
 */
internal class PaneDragTarget {
    private var paneId: String? = null
    private var offset: Int = 0
    private var basisMax: Int = 0

    /** Starts a new drag with no target pane. */
    fun start() {
        paneId = null
        offset = 0
        basisMax = 0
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
                basisMax = targetPane.scroll.maxScrollback.toInt()
            }
        }
        val scrollPaneId = paneId ?: return null
        val paneMax = panes.firstOrNull { it.paneId == scrollPaneId }?.scroll?.maxScrollback?.toInt() ?: 0
        val frameMax = if (paneMax > 0) paneMax else basisMax
        val current = if (offset > 0 && basisMax > 0) {
            (offset.toLong() + (frameMax.toLong() - basisMax.toLong()))
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        } else {
            offset
        }
        val next = nextPaneScrollOffset(current, lineDelta, frameMax)
        val changed = next != offset
        basisMax = frameMax
        offset = next
        return if (changed) {
            PaneDragScrollRequest(paneId = scrollPaneId, offsetFromBottom = next)
        } else {
            null
        }
    }
}
