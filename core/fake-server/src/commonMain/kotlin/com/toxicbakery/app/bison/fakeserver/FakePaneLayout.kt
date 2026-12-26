package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.protocol.PaneLayoutPane
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneLayoutSplit
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.math.roundToInt

/**
 * The binary tree of the panes of one simulated tab. A [Leaf] is one pane. A [Split] divides its area between
 * two nodes.
 */
internal sealed interface FakeLayoutNode {
    data class Leaf(val paneId: String) : FakeLayoutNode

    /**
     * A [PaneSurfaceSplitDirection.Vertical] split puts [first] on the left and [second] on the right. A
     * [PaneSurfaceSplitDirection.Horizontal] split puts [first] on top and [second] below. [ratio] is the part of
     * the area that [first] gets.
     */
    data class Split(
        val direction: PaneSurfaceSplitDirection,
        val ratio: Float,
        val first: FakeLayoutNode,
        val second: FakeLayoutNode,
    ) : FakeLayoutNode
}

/**
 * Returns a tree that shows [paneIds] in a row from left to right, or null when [paneIds] is empty. The simulated
 * server uses it for a tab that has no stored tree.
 */
internal fun fakeLayoutOf(paneIds: List<String>): FakeLayoutNode? {
    if (paneIds.isEmpty()) return null
    return paneIds.dropLast(1).foldRight<String, FakeLayoutNode>(FakeLayoutNode.Leaf(paneIds.last())) { paneId, rest ->
        FakeLayoutNode.Split(PaneSurfaceSplitDirection.Vertical, 0.5f, FakeLayoutNode.Leaf(paneId), rest)
    }
}

/** Returns the pane ids of this tree: the first node of each split comes before the second node. */
internal fun FakeLayoutNode.paneIds(): List<String> = when (this) {
    is FakeLayoutNode.Leaf -> listOf(paneId)
    is FakeLayoutNode.Split -> first.paneIds() + second.paneIds()
}

/**
 * Returns this tree with the pane [paneId] divided into two panes. [paneId] stays in the first position, and
 * [newPaneId] gets the second position. A tree that does not have [paneId] does not change.
 */
internal fun FakeLayoutNode.withSplit(
    paneId: String,
    newPaneId: String,
    direction: PaneSurfaceSplitDirection,
    ratio: Float,
): FakeLayoutNode = when (this) {
    is FakeLayoutNode.Leaf ->
        if (this.paneId == paneId) {
            FakeLayoutNode.Split(direction, ratio, this, FakeLayoutNode.Leaf(newPaneId))
        } else {
            this
        }

    is FakeLayoutNode.Split -> copy(
        first = first.withSplit(paneId, newPaneId, direction, ratio),
        second = second.withSplit(paneId, newPaneId, direction, ratio),
    )
}

/**
 * Returns this tree with no pane [paneId], or null when [paneId] is the only pane. The other node of the split of
 * [paneId] gets the full area of that split.
 */
internal fun FakeLayoutNode.withoutPane(paneId: String): FakeLayoutNode? = when (this) {
    is FakeLayoutNode.Leaf -> takeIf { it.paneId != paneId }
    is FakeLayoutNode.Split -> {
        val nextFirst = first.withoutPane(paneId)
        val nextSecond = second.withoutPane(paneId)
        when {
            nextFirst == null -> nextSecond
            nextSecond == null -> nextFirst
            else -> copy(first = nextFirst, second = nextSecond)
        }
    }
}

/**
 * Returns the node that gets the area of the pane [paneId] when that pane closes: the other node of the split of
 * [paneId]. Returns null when the tree does not have [paneId], or when [paneId] is the only pane.
 */
internal fun FakeLayoutNode.siblingOf(paneId: String): FakeLayoutNode? = when (this) {
    is FakeLayoutNode.Leaf -> null
    is FakeLayoutNode.Split -> when {
        first is FakeLayoutNode.Leaf && first.paneId == paneId -> second
        second is FakeLayoutNode.Leaf && second.paneId == paneId -> first
        else -> first.siblingOf(paneId) ?: second.siblingOf(paneId)
    }
}

/**
 * Returns this tree with [ratio] in the split at [path]. Each item of [path] selects a node of a split: `false`
 * selects the first node, and `true` selects the second node. An empty [path] is the root. A [path] that does not
 * go to a split changes nothing.
 */
internal fun FakeLayoutNode.withRatio(path: List<Boolean>, ratio: Float): FakeLayoutNode = when (this) {
    is FakeLayoutNode.Leaf -> this
    is FakeLayoutNode.Split -> when {
        path.isEmpty() -> copy(ratio = ratio)
        path.first() -> copy(second = second.withRatio(path.drop(1), ratio))
        else -> copy(first = first.withRatio(path.drop(1), ratio))
    }
}

/** Returns the size of [rect] in the direction of a split: the width for a vertical split, or the height. */
private fun splitAxisSize(rect: SurfaceRect, direction: PaneSurfaceSplitDirection): Int = when (direction) {
    PaneSurfaceSplitDirection.Vertical -> rect.width.toInt()
    PaneSurfaceSplitDirection.Horizontal -> rect.height.toInt()
}

/**
 * Returns the divider position that `deriveSplitsFromLayout` calculates for a split of [size] cells with [ratio],
 * before its limit to the cells of the split. [ratio] has the same limits of 0.1 and 0.9.
 */
private fun derivedDividerOffset(size: Int, ratio: Float): Int = (size * ratio.coerceIn(0.1f, 0.9f)).roundToInt()

/**
 * Returns the size of the first area of a split of [size] cells. It is the divider position of
 * [derivedDividerOffset], with these limits: the first area has a minimum of one cell, and one cell for the divider
 * and one cell for the second area stay free.
 */
private fun firstAreaSize(size: Int, ratio: Float): Int =
    derivedDividerOffset(size, ratio).coerceAtMost(size - 2).coerceAtLeast(1)

/**
 * Divides [rect] between the two nodes of a split. Each area has a minimum of one cell. One column or one row
 * between the two areas stays free for the divider.
 *
 * When [rect] has two cells in the direction of the split, the two areas have no free cell between them. When it
 * has one cell, the two areas are the same cell.
 */
internal fun splitRect(
    rect: SurfaceRect,
    direction: PaneSurfaceSplitDirection,
    ratio: Float,
): Pair<SurfaceRect, SurfaceRect> {
    val size = splitAxisSize(rect, direction)
    val firstSize = firstAreaSize(size, ratio)
    val secondOffset = (firstSize + 1).coerceAtMost(size - 1).coerceAtLeast(0)
    val secondSize = (size - secondOffset).coerceAtLeast(1)
    return when (direction) {
        PaneSurfaceSplitDirection.Vertical ->
            rect.copy(width = firstSize.toUShort()) to
                rect.copy(x = (rect.x.toInt() + secondOffset).toUShort(), width = secondSize.toUShort())

        PaneSurfaceSplitDirection.Horizontal ->
            rect.copy(height = firstSize.toUShort()) to
                rect.copy(y = (rect.y.toInt() + secondOffset).toUShort(), height = secondSize.toUShort())
    }
}

/**
 * Returns the ratio that a split of [rect] reports, so that `deriveSplitsFromLayout` puts the divider in the free
 * cell between the two areas of [splitRect].
 *
 * `deriveSplitsFromLayout` calculates the divider position from the area and the ratio of the split. It does not
 * know the minimum of one cell for each area. Thus this function returns [ratio] only when that minimum did not
 * change the size of the first area. If the minimum changed the size, this function returns the part of [rect] that
 * the first area has. That value is in the limits of 0.1 and 0.9 for each [rect] of three cells or more.
 */
internal fun reportedSplitRatio(rect: SurfaceRect, direction: PaneSurfaceSplitDirection, ratio: Float): Float {
    val size = splitAxisSize(rect, direction)
    val firstSize = firstAreaSize(size, ratio)
    return if (derivedDividerOffset(size, ratio) == firstSize) ratio else firstSize.toFloat() / size
}

/**
 * Returns the answer that a Herdr server gives to `pane.layout` for this tree in [bounds]: the area of each pane, and
 * each split with its id, its area, and its ratio ([reportedSplitRatio]). The id of a split has the depth and the
 * path of the split, for example `s0:root` and `s2:rl`, so `parseBspPathFromSplitId` finds the path again. The root
 * split is the first split.
 */
internal fun FakeLayoutNode.toLayoutSnapshot(
    workspaceId: String,
    tabId: String,
    bounds: SurfaceRect,
    focusedPaneId: String?,
): PaneLayoutSnapshot {
    val panes = mutableListOf<PaneLayoutPane>()
    val splits = mutableListOf<PaneLayoutSplit>()

    fun place(node: FakeLayoutNode, rect: SurfaceRect, path: String) {
        when (node) {
            is FakeLayoutNode.Leaf -> panes.add(
                PaneLayoutPane(paneId = node.paneId, rect = rect, focused = node.paneId == focusedPaneId),
            )

            is FakeLayoutNode.Split -> {
                splits.add(
                    PaneLayoutSplit(
                        id = "s${path.length}:${path.ifEmpty { "root" }}",
                        direction = node.direction,
                        ratio = reportedSplitRatio(rect, node.direction, node.ratio),
                        rect = rect,
                    ),
                )
                val (firstRect, secondRect) = splitRect(rect, node.direction, node.ratio)
                place(node.first, firstRect, path + "l")
                place(node.second, secondRect, path + "r")
            }
        }
    }

    place(this, bounds, path = "")
    return PaneLayoutSnapshot(
        workspaceId = workspaceId,
        tabId = tabId,
        zoomed = false,
        panes = panes,
        splits = splits,
    )
}
