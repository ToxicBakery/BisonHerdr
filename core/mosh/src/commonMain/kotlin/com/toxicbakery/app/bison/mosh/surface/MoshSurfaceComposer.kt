package com.toxicbakery.app.bison.mosh.surface

import com.toxicbakery.app.bison.mosh.term.CellColor
import com.toxicbakery.app.bison.mosh.term.CellStyle
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MouseTracking
import com.toxicbakery.app.bison.mosh.term.ScreenCell
import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.CursorShape
import com.toxicbakery.app.bison.protocol.CursorState
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.protocol.deriveSplitsFromLayout
import com.toxicbakery.app.bison.protocol.rowBackedCellList
import com.toxicbakery.app.bison.protocol.scalePaneLayout

/**
 * The output of [MoshSurfaceComposer.compose]: the rendered [PaneSurfaceFrame], the resolved pane marks, and the
 * terminal modes of each Mosh pane.
 */
data class ComposedMoshSurface(
    val frame: PaneSurfaceFrame,
    val paneMarks: Map<String, MoshPaneMarkInfo>,
    val paneModes: Map<String, ScreenModes>,
)

/**
 * Composes one [PaneSurfaceFrame] from Mosh screens, fallback `pane.read` ANSI text, and a Herdr layout (PR 8).
 *
 * Uses [scalePaneLayout] so each pane rectangle matches `RealHerdrSshClient.buildCompositeSurfaceFrame`, and derives
 * split dividers with [deriveSplitsFromLayout]. Sets the cursor from the focused pane, maps Mosh screen colors and
 * reverse video to [CellData], copies titles and mouse modes, and resolves pane marks.
 */
object MoshSurfaceComposer {

    /**
     * Computes the scaled cell rectangle of each visible pane for [snapshot] and [layout] at the optional viewport
     * size [viewportCols] by [viewportRows].
     */
    fun paneRects(
        snapshot: ClientShellSnapshot,
        layout: PaneLayoutSnapshot?,
        viewportCols: Int? = null,
        viewportRows: Int? = null,
    ): Map<String, SurfaceRect> {
        val scaled = scalePaneLayout(snapshot, layout, viewportCols, viewportRows)
        val result = LinkedHashMap<String, SurfaceRect>(scaled.panes.size)
        for (pane in scaled.panes) {
            result[pane.paneId] = pane.rect
        }
        return result
    }

    /**
     * Composes a [ComposedMoshSurface] for [snapshot] and [layout].
     *
     * Each pane with an entry in [moshScreens] renders directly from its [MoshScreen]. Each other pane renders from
     * [fallbackAnsiByPane]. A pane with a [MoshScreen] gets [MoshPaneMark.Mosh] unless [paneMarks] gives a different
     * mark for that pane.
     */
    fun compose(
        snapshot: ClientShellSnapshot,
        layout: PaneLayoutSnapshot?,
        revision: ULong,
        moshScreens: Map<String, MoshScreen> = emptyMap(),
        fallbackAnsiByPane: Map<String, String> = emptyMap(),
        paneMarks: Map<String, MoshPaneMarkInfo> = emptyMap(),
        paneScrolls: Map<String, PaneSurfaceScroll> = emptyMap(),
        contentRevisions: Map<String, ULong> = emptyMap(),
        viewportCols: Int? = null,
        viewportRows: Int? = null,
        focusedPaneIdOverride: String? = null,
        presentationEpoch: ULong? = null,
    ): ComposedMoshSurface {
        val scaled = scalePaneLayout(snapshot, layout, viewportCols, viewportRows)
        val totalCols = scaled.totalCols
        val totalRows = scaled.totalRows
        val gridRows = Array(totalRows) { Array(totalCols) { CellData.EMPTY } }

        val resolvedMarks = LinkedHashMap<String, MoshPaneMarkInfo>()
        val resolvedModes = LinkedHashMap<String, ScreenModes>()
        val surfacePanes = ArrayList<PaneSurfacePane>(scaled.panes.size)
        var focusedCursor: CursorState? = null

        for (index in scaled.panes.indices) {
            val lp = scaled.panes[index]
            val paneId = lp.paneId
            val paneMeta = snapshot.panes.firstOrNull { pane -> pane.paneId == paneId }
            val agentMeta = snapshot.agents.firstOrNull { agent -> agent.paneId == paneId }
            val isFocused = if (focusedPaneIdOverride != null) {
                paneId == focusedPaneIdOverride
            } else {
                paneId == snapshot.focusedPaneId || lp.focused
            }
            val defaultTitle = agentMeta?.displayAgent?.takeIf { text -> text.isNotBlank() }
                ?: paneMeta?.label
                ?: paneId

            val screen = moshScreens[paneId]
            if (screen != null) {
                val continuedRows = renderMoshScreenIntoRect(
                    screen = screen,
                    rect = lp.rect,
                    gridRows = gridRows,
                    gridCols = totalCols,
                    gridHeight = totalRows,
                )
                if (isFocused) {
                    val startX = lp.rect.x.toInt().coerceIn(0, (totalCols - 1).coerceAtLeast(0))
                    val startY = lp.rect.y.toInt().coerceIn(0, (totalRows - 1).coerceAtLeast(0))
                    val maxCol = (minOf(totalCols, startX + lp.rect.width.toInt()) - 1).coerceAtLeast(startX)
                    val maxRow = (minOf(totalRows, startY + lp.rect.height.toInt()) - 1).coerceAtLeast(startY)
                    val cursorX = (startX + screen.cursorColumn).coerceIn(startX, maxCol)
                    val cursorY = (startY + screen.cursorRow).coerceIn(startY, maxRow)
                    focusedCursor = CursorState(
                        x = cursorX.toUShort(),
                        y = cursorY.toUShort(),
                        shape = CursorShape.Block,
                        visible = screen.modes.cursorVisible,
                    )
                }
                resolvedModes[paneId] = screen.modes
                resolvedMarks[paneId] = paneMarks[paneId] ?: MoshPaneMarkInfo(MoshPaneMark.Mosh)

                surfacePanes.add(
                    PaneSurfacePane(
                        paneId = paneId,
                        rect = lp.rect,
                        innerRect = lp.rect,
                        scroll = paneScrolls[paneId]?.copy(viewportRows = lp.rect.height)
                            ?: PaneSurfaceScroll(viewportRows = lp.rect.height),
                        focused = isFocused,
                        zoomed = scaled.layout?.zoomed == true,
                        mouseReporting = screen.modes.mouseTracking != MouseTracking.Off,
                        contentRevision = contentRevisions[paneId] ?: 0uL,
                        title = screen.title.takeIf { text -> text.isNotBlank() } ?: defaultTitle,
                        agentStatus = agentMeta?.agentStatus ?: AgentStatus.Unknown,
                        continuedRows = continuedRows,
                    ),
                )
            } else {
                val ansiText = fallbackAnsiByPane[paneId].orEmpty()
                val rendered = AnsiPaneRenderer.render(
                    ansiText = ansiText,
                    rect = lp.rect,
                    layoutCols = scaled.rawPanes[index].rect.width.toInt(),
                    gridRows = gridRows,
                    gridCols = totalCols,
                    gridHeight = totalRows,
                )
                if (isFocused) {
                    focusedCursor = CursorState(
                        x = rendered.cursorCol.toUShort(),
                        y = rendered.cursorRow.toUShort(),
                        shape = CursorShape.Block,
                        visible = true,
                    )
                }
                paneMarks[paneId]?.let { markInfo -> resolvedMarks[paneId] = markInfo }

                surfacePanes.add(
                    PaneSurfacePane(
                        paneId = paneId,
                        rect = lp.rect,
                        innerRect = lp.rect,
                        scroll = paneScrolls[paneId]?.copy(viewportRows = lp.rect.height)
                            ?: PaneSurfaceScroll(viewportRows = lp.rect.height),
                        focused = isFocused,
                        zoomed = scaled.layout?.zoomed == true,
                        mouseReporting = false,
                        contentRevision = contentRevisions[paneId] ?: 0uL,
                        title = defaultTitle,
                        agentStatus = agentMeta?.agentStatus ?: AgentStatus.Unknown,
                        continuedRows = rendered.continuedRows,
                    ),
                )
            }
        }

        val splits = scaled.layout?.let(::deriveSplitsFromLayout).orEmpty()
        val frame = PaneSurfaceFrame(
            bootId = snapshot.bootId,
            revision = revision,
            frame = FrameData(
                width = totalCols.toUShort(),
                height = totalRows.toUShort(),
                cells = rowBackedCellList(totalCols, totalRows, gridRows),
                cursor = focusedCursor,
            ),
            panes = surfacePanes,
            splits = splits,
            presentationEpoch = presentationEpoch,
        )
        return ComposedMoshSurface(
            frame = frame,
            paneMarks = resolvedMarks,
            paneModes = resolvedModes,
        )
    }

    /** Converts one [CellColor] to the wire color encoding of [CellData]. */
    fun encodeColor(color: CellColor): UInt = when (color) {
        CellColor.Default -> CellData.DEFAULT_COLOR
        is CellColor.Indexed -> CellData.indexedColor(color.index)
        is CellColor.Rgb -> CellData.rgbColor(color.red, color.green, color.blue)
    }

    /** Converts one [ScreenCell] to [CellData], applying [reverseVideo] (DECSET 5). */
    fun toCellData(cell: ScreenCell, reverseVideo: Boolean = false): CellData {
        val style = cell.style
        val modifier = encodeModifiers(style, reverseVideo)
        val fg = encodeColor(style.foreground)
        val bg = encodeColor(style.background)
        val symbol = when {
            style.invisible || cell.isEmpty -> " "
            else -> cell.text
        }
        if (symbol == " " && fg == CellData.DEFAULT_COLOR && bg == CellData.DEFAULT_COLOR && modifier == 0u.toUShort()) {
            return CellData.EMPTY
        }
        return CellData(
            symbol = symbol,
            fg = fg,
            bg = bg,
            modifier = modifier,
            skip = false,
        )
    }

    private fun encodeModifiers(style: CellStyle, reverseVideo: Boolean): UShort {
        var bits = 0
        if (style.bold) bits = bits or CellData.MOD_BOLD.toInt()
        if (style.faint) bits = bits or CellData.MOD_DIM.toInt()
        if (style.italic) bits = bits or CellData.MOD_ITALIC.toInt()
        if (style.underline || style.doubleUnderline) bits = bits or CellData.MOD_UNDERLINE.toInt()
        if (style.inverse xor reverseVideo) bits = bits or CellData.MOD_REVERSE.toInt()
        if (style.strikethrough) bits = bits or CellData.MOD_STRIKETHROUGH.toInt()
        return bits.toUShort()
    }

    private fun renderMoshScreenIntoRect(
        screen: MoshScreen,
        rect: SurfaceRect,
        gridRows: Array<Array<CellData>>,
        gridCols: Int,
        gridHeight: Int,
    ): Map<Int, Int> {
        val startX = rect.x.toInt().coerceIn(0, (gridCols - 1).coerceAtLeast(0))
        val startY = rect.y.toInt().coerceIn(0, (gridHeight - 1).coerceAtLeast(0))
        val endX = minOf(gridCols, startX + rect.width.toInt())
        val endY = minOf(gridHeight, startY + rect.height.toInt())
        val usableW = (endX - startX).coerceAtLeast(0)
        val usableH = (endY - startY).coerceAtLeast(0)
        val copyRows = minOf(usableH, screen.rows)
        val copyCols = minOf(usableW, screen.columns)
        val reverseVideo = screen.modes.reverseVideo
        val blankCell = if (reverseVideo) {
            CellData(symbol = " ", modifier = CellData.MOD_REVERSE)
        } else {
            CellData.EMPTY
        }
        val continuedRows = LinkedHashMap<Int, Int>()

        for (localRow in 0 until copyRows) {
            val screenRow = screen.row(localRow)
            val destRow = gridRows[startY + localRow]
            var localCol = 0
            while (localCol < copyCols) {
                val cell = screenRow[localCol]
                val cellData = toCellData(cell, reverseVideo)
                destRow[startX + localCol] = cellData
                if (cell.wide && localCol + 1 < copyCols) {
                    destRow[startX + localCol + 1] = CellData(
                        symbol = "",
                        fg = cellData.fg,
                        bg = cellData.bg,
                        modifier = cellData.modifier,
                        skip = true,
                    )
                    localCol += 2
                } else {
                    localCol++
                }
            }
            if (reverseVideo && copyCols < usableW) {
                for (padCol in copyCols until usableW) {
                    destRow[startX + padCol] = blankCell
                }
            }
            if (screenRow.wrapped && localRow < copyRows - 1) {
                continuedRows[startY + localRow] = startX + copyCols
            }
        }
        if (reverseVideo && copyRows < usableH) {
            for (padRow in copyRows until usableH) {
                val destRow = gridRows[startY + padRow]
                for (padCol in 0 until usableW) {
                    destRow[startX + padCol] = blankCell
                }
            }
        }
        return continuedRows
    }
}
