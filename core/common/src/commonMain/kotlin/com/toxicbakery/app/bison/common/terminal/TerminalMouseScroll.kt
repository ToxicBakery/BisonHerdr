package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope

/** The number of lines that one step of a mouse wheel moves a pane. */
private const val WHEEL_LINES = 3f

/**
 * Adds the movement of a mouse wheel or of a two-finger touchpad swipe, and gives the full lines.
 *
 * A wheel with a high resolution and a touchpad send steps that are smaller than one line. Thus this class keeps the
 * remainder for the next event. A positive number of lines moves the pane up into the history.
 */
internal class TerminalMouseScroll {
    private var remainder: Float = 0f

    /** Removes the remainder of the last scroll. */
    fun start() {
        remainder = 0f
    }

    /** Returns the lines of a wheel event. A positive [deltaY] is a turn of the wheel to the user, thus down. */
    fun onWheel(deltaY: Float): Int = add(-deltaY * WHEEL_LINES)

    /**
     * Returns the lines of a swipe of [panOffsetY] pixels. As with a wheel, a positive offset moves the content up, and
     * thus the pane down to the newest text. The natural scroll setting of Android already changed the sign.
     */
    fun onPan(panOffsetY: Float, cellHeightPx: Float): Int =
        if (cellHeightPx > 0f) add(-panOffsetY / cellHeightPx) else 0

    private fun add(lines: Float): Int {
        // A change of the direction starts again, so that the first step in the new direction is not smaller.
        if (lines * remainder < 0f) remainder = 0f
        val total = remainder + lines
        val full = total.toInt()
        remainder = total - full
        return full
    }
}

/**
 * Scrolls with a mouse wheel and with a two-finger swipe on a touchpad. These events have no pressed pointer, so the
 * drag detector of the canvas does not get them.
 *
 * [onScrollStart] is called before the first step of a swipe and before each wheel event. [onScroll] gets the position
 * of the pointer and the number of lines. A positive number moves the pane up into the history.
 */
internal suspend fun PointerInputScope.detectTerminalMouseScroll(
    cellHeightPx: () -> Float,
    onScrollStart: () -> Unit,
    onScroll: (position: Offset, lineDelta: Int) -> Unit,
) {
    val scroll = TerminalMouseScroll()
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: continue
            val lineDelta = when (event.type) {
                PointerEventType.Scroll -> {
                    onScrollStart()
                    scroll.onWheel(change.scrollDelta.y)
                }

                PointerEventType.PanStart -> {
                    scroll.start()
                    onScrollStart()
                    scroll.onPan(change.panOffsetY(), cellHeightPx())
                }

                PointerEventType.PanMove, PointerEventType.PanEnd -> scroll.onPan(change.panOffsetY(), cellHeightPx())
                else -> continue
            }
            event.changes.forEach { it.consume() }
            if (lineDelta != 0) onScroll(change.position, lineDelta)
        }
    }
}

/** Returns the full vertical offset of a swipe event. Android can put more than one step in one event. */
private fun PointerInputChange.panOffsetY(): Float =
    historical.fold(panOffset.y) { sum, step -> sum + step.panOffset.y }
