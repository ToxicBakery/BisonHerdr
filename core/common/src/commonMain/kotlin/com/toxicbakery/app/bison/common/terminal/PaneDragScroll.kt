package com.toxicbakery.app.bison.common.terminal

import kotlin.math.abs

/**
 * The result of one pointer event in a drag.
 * [lineDelta] lines move the pane (positive is up into the history).
 * When [consume] is true, the canvas consumes the pointer changes of the event.
 */
internal data class PaneDragScrollStep(
    val lineDelta: Int,
    val consume: Boolean,
)

/**
 * Calculates the line steps of a one-finger drag that scrolls a terminal pane.
 *
 * A 120 Hz display sends small pan deltas of 1 to 3 px in each frame during a slow drag.
 * This class adds the pan across frames and checks the vertical direction after the touch slop.
 * When the scroll starts, it consumes each pointer event.
 */
internal class PaneDragScroll {
    private var totalX: Float = 0f
    private var totalY: Float = 0f
    private var remainderPx: Float = 0f
    private var scrolling: Boolean = false

    /** Starts a new drag. It removes the remainder and the movement of the last drag. */
    fun start() {
        totalX = 0f
        totalY = 0f
        remainderPx = 0f
        scrolling = false
    }

    /**
     * Gives the pan of one pointer event, in pixels. [cellHeightPx] is the cell height, and [touchSlopPx] is
     * the touch slop of the platform. Returns the step.
     */
    fun onPan(panX: Float, panY: Float, cellHeightPx: Float, touchSlopPx: Float): PaneDragScrollStep {
        totalX += panX
        totalY += panY
        if (!scrolling) {
            if (abs(totalY) > touchSlopPx && abs(totalY) > abs(totalX)) {
                scrolling = true
                remainderPx = totalY
            } else {
                return PaneDragScrollStep(lineDelta = 0, consume = false)
            }
        } else {
            remainderPx += panY
        }
        val cellH = cellHeightPx.coerceAtLeast(MIN_CELL_HEIGHT_PX)
        val lineDelta = (remainderPx / cellH).toInt()
        if (lineDelta != 0) {
            remainderPx -= lineDelta * cellH
        }
        return PaneDragScrollStep(lineDelta = lineDelta, consume = true)
    }

    private companion object {
        const val MIN_CELL_HEIGHT_PX = 8f
    }
}
