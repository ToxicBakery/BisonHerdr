package com.toxicbakery.app.bison.protocol

import kotlin.math.roundToInt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Response payload from `pane.layout` used to synthesize `PaneSurfaceSplit` hit rects
 * and BSP paths.
 */
@Serializable
data class PaneLayoutSnapshot(
    @SerialName("workspace_id") val workspaceId: String = "w1",
    @SerialName("tab_id") val tabId: String = "w1:t1",
    val zoomed: Boolean = false,
    val panes: List<PaneLayoutPane> = emptyList(),
    val splits: List<PaneLayoutSplit> = emptyList(),
)

@Serializable
data class PaneLayoutPane(
    @SerialName("pane_id") val paneId: String,
    val rect: SurfaceRect,
    val focused: Boolean = false,
)

@Serializable
data class PaneLayoutSplit(
    val id: String,
    val direction: PaneSurfaceSplitDirection,
    val ratio: Float,
    val rect: SurfaceRect,
)

private val PATH_L: List<Boolean> = listOf(false)
private val PATH_R: List<Boolean> = listOf(true)
private val PATH_LL: List<Boolean> = listOf(false, false)
private val PATH_LR: List<Boolean> = listOf(false, true)
private val PATH_RL: List<Boolean> = listOf(true, false)
private val PATH_RR: List<Boolean> = listOf(true, true)

private fun isAsciiRoot(value: String, start: Int): Boolean {
    val c0 = value[start]
    val c1 = value[start + 1]
    val c2 = value[start + 2]
    val c3 = value[start + 3]
    return (c0 == 'r' || c0 == 'R') &&
        (c1 == 'o' || c1 == 'O') &&
        (c2 == 'o' || c2 == 'O') &&
        (c3 == 't' || c3 == 'T')
}

/**
 * Parses a Herdr split ID (such as `"s0:root"`, `"s1:l"`, `"s2:lr"`, `"s3:rlr"`) into a
 * binary space partition path (`List<Boolean>`, where `false` = left/top branch and `true` = right/bottom branch).
 */
fun parseBspPathFromSplitId(splitId: String): List<Boolean> {
    val colonIndex = splitId.indexOf(':')
    var start = if (colonIndex >= 0) colonIndex + 1 else 0
    var end = splitId.length
    while (start < end && splitId[start].isWhitespace()) start++
    while (end > start && splitId[end - 1].isWhitespace()) end--
    val tokenLen = end - start
    if (tokenLen == 0 || (tokenLen == 4 && isAsciiRoot(splitId, start))) {
        return emptyList()
    }
    var count = 0
    var first = false
    var second = false
    var list: ArrayList<Boolean>? = null
    for (i in start..<end) {
        val branch = when (splitId[i]) {
            'l', 'L', '0' -> false
            'r', 'R', '1' -> true
            else -> continue
        }
        when (count) {
            0 -> first = branch
            1 -> second = branch
            2 -> {
                val created = ArrayList<Boolean>(tokenLen)
                created.add(first)
                created.add(second)
                created.add(branch)
                list = created
            }
            else -> list!!.add(branch)
        }
        count++
    }
    return when (count) {
        0 -> emptyList()
        1 -> if (first) PATH_R else PATH_L
        2 -> when {
            !first && !second -> PATH_LL
            !first -> PATH_LR
            !second -> PATH_RL
            else -> PATH_RR
        }
        else -> list!!
    }
}

/**
 * Returns the layout that the tab shows.
 *
 * Herdr keeps all panes and their split sizes in the layout of a zoomed tab. Only [PaneLayoutSnapshot.zoomed] tells
 * that one pane has all of the area. Thus the result for a zoomed tab has one pane with the area of the tab, and no
 * splits. That pane is [zoomedPaneId], or the pane with the focus when the tab does not have [zoomedPaneId]. The
 * result for a different tab is this layout.
 */
fun PaneLayoutSnapshot.visibleLayout(zoomedPaneId: String?): PaneLayoutSnapshot {
    if (!zoomed || panes.isEmpty()) return this
    if (panes.size == 1 && splits.isEmpty()) return this
    val firstPane = panes[0]
    val firstRect = firstPane.rect
    var matchedById: PaneLayoutPane? = if (zoomedPaneId != null && firstPane.paneId == zoomedPaneId) firstPane else null
    var firstFocused: PaneLayoutPane? = if (firstPane.focused) firstPane else null
    var left = firstRect.x.toInt()
    var top = firstRect.y.toInt()
    var right = left + firstRect.width.toInt()
    var bottom = top + firstRect.height.toInt()

    for (i in 1..<panes.size) {
        val pane = panes[i]
        if (matchedById == null && zoomedPaneId != null && pane.paneId == zoomedPaneId) {
            matchedById = pane
        }
        if (firstFocused == null && pane.focused) {
            firstFocused = pane
        }
        val rect = pane.rect
        val x = rect.x.toInt()
        val y = rect.y.toInt()
        val r = x + rect.width.toInt()
        val b = y + rect.height.toInt()
        if (x < left) left = x
        if (y < top) top = y
        if (r > right) right = r
        if (b > bottom) bottom = b
    }

    val zoomedPane = matchedById ?: firstFocused ?: firstPane
    val area = SurfaceRect(
        x = left.toUShort(),
        y = top.toUShort(),
        width = (right - left).toUShort(),
        height = (bottom - top).toUShort(),
    )
    val resizedPane = if (zoomedPane.rect == area) zoomedPane else zoomedPane.copy(rect = area)
    return copy(panes = listOf(resizedPane), splits = emptyList())
}

/**
 * A pane layout scaled to a target viewport grid ([totalCols] by [totalRows]).
 *
 * [rawPanes] keeps the pane rectangles before scale, and [panes] holds the scaled panes. [layout] holds the scaled
 * [PaneLayoutSnapshot], or null when the caller gave no layout snapshot.
 */
data class ScaledPaneLayout(
    val totalCols: Int,
    val totalRows: Int,
    val rawTotalCols: Int,
    val rawTotalRows: Int,
    val rawPanes: List<PaneLayoutPane>,
    val panes: List<PaneLayoutPane>,
    val layout: PaneLayoutSnapshot?,
)

private const val DEFAULT_FALLBACK_PANE_ID = "w1:p1"
private const val DEFAULT_FALLBACK_COLS: Int = 120
private const val DEFAULT_FALLBACK_ROWS: Int = 40
private const val MIN_RAW_COLS = 20
private const val MAX_RAW_COLS = 300
private const val MIN_RAW_ROWS = 8
private const val MAX_RAW_ROWS = 150

/**
 * Scales [rect] from a source grid of [rawTotalCols] by [rawTotalRows] to a target grid of [totalCols] by [totalRows].
 */
fun scaleSurfaceRect(
    rect: SurfaceRect,
    rawTotalCols: Int,
    rawTotalRows: Int,
    totalCols: Int,
    totalRows: Int,
): SurfaceRect {
    if (totalCols == rawTotalCols && totalRows == rawTotalRows) return rect
    val sx = ((rect.x.toInt() * totalCols) / rawTotalCols).coerceIn(0, totalCols - 1)
    val sy = ((rect.y.toInt() * totalRows) / rawTotalRows).coerceIn(0, totalRows - 1)
    val ex = (((rect.x.toInt() + rect.width.toInt()) * totalCols) / rawTotalCols).coerceIn(sx + 1, totalCols)
    val ey = (((rect.y.toInt() + rect.height.toInt()) * totalRows) / rawTotalRows).coerceIn(sy + 1, totalRows)
    return SurfaceRect(
        x = sx.toUShort(),
        y = sy.toUShort(),
        width = (ex - sx).toUShort(),
        height = (ey - sy).toUShort(),
    )
}

/**
 * Scales [layout] to a viewport of [viewportCols] by [viewportRows], or keeps the raw bounds when those values are
 * null.
 *
 * When [layout] is null or has no panes, this function builds a single fallback pane from [snapshot]. Both the SSH
 * composite frame builder and the Mosh surface composer use this function so both paths produce identical pane
 * rectangles and split bounds.
 */
fun scalePaneLayout(
    snapshot: ClientShellSnapshot,
    layout: PaneLayoutSnapshot?,
    viewportCols: Int? = null,
    viewportRows: Int? = null,
): ScaledPaneLayout {
    val rawPanes = layout?.panes?.takeIf { it.isNotEmpty() } ?: run {
        val fallbackPaneId = snapshot.focusedPaneId ?: snapshot.panes.firstOrNull()?.paneId ?: DEFAULT_FALLBACK_PANE_ID
        listOf(
            PaneLayoutPane(
                paneId = fallbackPaneId,
                rect = SurfaceRect(0u, 0u, DEFAULT_FALLBACK_COLS.toUShort(), DEFAULT_FALLBACK_ROWS.toUShort()),
                focused = true,
            ),
        )
    }

    val rawTotalCols = rawPanes.maxOf { (it.rect.x + it.rect.width).toInt() }.coerceIn(MIN_RAW_COLS, MAX_RAW_COLS)
    val rawTotalRows = rawPanes.maxOf { (it.rect.y + it.rect.height).toInt() }.coerceIn(MIN_RAW_ROWS, MAX_RAW_ROWS)
    val totalCols = viewportCols?.coerceAtLeast(1) ?: rawTotalCols
    val totalRows = viewportRows?.coerceAtLeast(1) ?: rawTotalRows

    val scaledPanes = rawPanes.map { pane ->
        val scaledRect = scaleSurfaceRect(pane.rect, rawTotalCols, rawTotalRows, totalCols, totalRows)
        if (scaledRect == pane.rect) pane else pane.copy(rect = scaledRect)
    }
    val scaledLayout = layout?.copy(
        panes = scaledPanes,
        splits = layout.splits.map { split ->
            val scaledRect = scaleSurfaceRect(split.rect, rawTotalCols, rawTotalRows, totalCols, totalRows)
            if (scaledRect == split.rect) split else split.copy(rect = scaledRect)
        },
    )

    return ScaledPaneLayout(
        totalCols = totalCols,
        totalRows = totalRows,
        rawTotalCols = rawTotalCols,
        rawTotalRows = rawTotalRows,
        rawPanes = rawPanes,
        panes = scaledPanes,
        layout = scaledLayout,
    )
}

/**
 * Pure KMP derivation of [PaneSurfaceSplit] items from a [PaneLayoutSnapshot].
 *
 * - Returns `emptyList()` when [PaneLayoutSnapshot.zoomed] is `true` (since a zoomed tab shows only
 *   the maximized focused pane).
 * - Parses the BSP tree `path` from each [PaneLayoutSplit.id] (`"s0:root"`, `"s1:lr"`).
 * - Computes the 1-cell divider `hitRect` from `direction`, `ratio`, and the split's bounding `rect`.
 */
fun deriveSplitsFromLayout(layout: PaneLayoutSnapshot): List<PaneSurfaceSplit> {
    val layoutSplits = layout.splits
    if (layout.zoomed || layoutSplits.isEmpty()) return emptyList()
    val result = ArrayList<PaneSurfaceSplit>(layoutSplits.size)
    for (i in 0..<layoutSplits.size) {
        val split = layoutSplits[i]
        val clampedRatio = split.ratio.coerceIn(0.1f, 0.9f)
        val path = parseBspPathFromSplitId(split.id)
        val hitRect = when (split.direction) {
            PaneSurfaceSplitDirection.Vertical -> {
                val width = split.rect.width.toInt().coerceAtLeast(1)
                val offsetCols = (width * clampedRatio).roundToInt().coerceIn(0, width - 1)
                val dividerCol = (split.rect.x.toInt() + offsetCols).toUShort()
                SurfaceRect(
                    x = dividerCol,
                    y = split.rect.y,
                    width = 1u,
                    height = split.rect.height,
                )
            }

            PaneSurfaceSplitDirection.Horizontal -> {
                val height = split.rect.height.toInt().coerceAtLeast(1)
                val offsetRows = (height * clampedRatio).roundToInt().coerceIn(0, height - 1)
                val dividerRow = (split.rect.y.toInt() + offsetRows).toUShort()
                SurfaceRect(
                    x = split.rect.x,
                    y = dividerRow,
                    width = split.rect.width,
                    height = 1u,
                )
            }
        }
        result.add(
            PaneSurfaceSplit(
                id = split.id,
                direction = split.direction,
                ratio = clampedRatio,
                hitRect = hitRect,
                path = path,
                workspaceRect = split.rect,
            ),
        )
    }
    return result
}
