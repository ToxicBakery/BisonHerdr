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
 */
internal class PaneDragScroll {
    private var accumulatorPx: Float = 0f

    /**
     * Calculates the scroll step for one pointer event from [panX], [panY], and [cellHeightPx], in pixels.
     * Returns the step.
     */
    fun onPan(panX: Float, panY: Float, cellHeightPx: Float): PaneDragScrollStep {
        if (abs(panY) > abs(panX) && abs(panY) > MIN_EVENT_PAN_PX) {
            accumulatorPx += panY
            val cellH = cellHeightPx.coerceAtLeast(MIN_CELL_HEIGHT_PX)
            val lineDelta = (accumulatorPx / cellH).toInt()
            if (lineDelta != 0) {
                accumulatorPx -= lineDelta * cellH
                return PaneDragScrollStep(lineDelta = lineDelta, consume = true)
            }
        }
        return PaneDragScrollStep(lineDelta = 0, consume = false)
    }

    private companion object {
        const val MIN_EVENT_PAN_PX = 3f
        const val MIN_CELL_HEIGHT_PX = 8f
    }
}
