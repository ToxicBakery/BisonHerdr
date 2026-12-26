package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Limits the width of a child to [fraction] of the width that its parent offers. A child that is narrower keeps its
 * own width.
 *
 * Use it for the first child of a `Row` that has no weight, when that child can be wider than the row. The child
 * then gets its width before the child with the weight, and it cannot take the width that the other children with a
 * fixed size need. A child that scrolls shows the remainder with a scroll.
 */
internal fun Modifier.widthAtMostFraction(fraction: Float): Modifier = layout { measurable, constraints ->
    val maxWidth = if (constraints.hasBoundedWidth) {
        (constraints.maxWidth * fraction).roundToInt()
    } else {
        constraints.maxWidth
    }
    val placeable = measurable.measure(
        constraints.copy(minWidth = min(constraints.minWidth, maxWidth), maxWidth = maxWidth)
    )
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(0, 0)
    }
}
