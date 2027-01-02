package com.toxicbakery.app.bison.protocol

/**
 * Wraps [rows] as an immutable row-backed [List] of [CellData] for [FrameData].
 *
 * The caller must not modify [rows] or any row array after this call.
 */
fun rowBackedCellList(width: Int, height: Int, rows: Array<Array<CellData>>): List<CellData> =
    RowBackedCellList.fromRows(width, height, rows)

/**
 * Immutable row-backed [List] of [CellData] for [FrameData].
 *
 * Unchanged rows share their row arrays across frames. Partial updates clone only the rows that change.
 * Full-width scrolls shift only row references and reuse one shared blank row for vacated lines.
 */
internal class RowBackedCellList private constructor(
    val width: Int,
    val height: Int,
    val rows: Array<Array<CellData>>,
    private val blankRow: Array<CellData>,
) : AbstractList<CellData>(), RandomAccess {

    override val size: Int = width * height

    override fun get(index: Int): CellData {
        if (index < 0 || index >= size) {
            throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        }
        val row = index / width
        val col = index - row * width
        return rows[row][col]
    }

    override fun iterator(): Iterator<CellData> {
        if (size == 0) return EmptyIterator
        return RowIterator(rows, width, height)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*>) return false
        if (size != other.size) return false
        if (size == 0) return true
        if (other is RowBackedCellList && width == other.width && height == other.height) {
            val otherRows = other.rows
            for (r in 0..<height) {
                val rowA = rows[r]
                val rowB = otherRows[r]
                if (rowA === rowB) continue
                for (c in 0..<width) {
                    if (rowA[c] != rowB[c]) return false
                }
            }
            return true
        }
        val otherIter = other.iterator()
        for (r in 0..<height) {
            val row = rows[r]
            for (c in 0..<width) {
                if (row[c] != otherIter.next()) return false
            }
        }
        return true
    }

    override fun hashCode(): Int {
        if (size == 0) return 1
        var result = 1
        for (r in 0..<height) {
            val row = rows[r]
            for (c in 0..<width) {
                result = 31 * result + row[c].hashCode()
            }
        }
        return result
    }

    fun applyPatchRows(patchRows: List<PaneSurfacePatchRow>): RowBackedCellList {
        if (size == 0 || patchRows.isEmpty()) return this
        if (patchRows.size == 1) {
            val rowPatch = patchRows[0]
            val y = rowPatch.y.toInt()
            if (y >= height) return this
            val patchCells = rowPatch.cells
            val patchSize = patchCells.size
            if (patchSize == 0) return this
            val startX = rowPatch.startX.toInt()
            if (startX >= width) return this
            val count = minOf(patchSize, width - startX)
            val newRows = rows.copyOf()
            val targetRow = newRows[y].copyOf()
            for (offset in 0..<count) {
                targetRow[startX + offset] = patchCells[offset]
            }
            newRows[y] = targetRow
            return RowBackedCellList(width, height, newRows, blankRow)
        }
        var newRows: Array<Array<CellData>>? = null
        var cloned: BooleanArray? = null
        for (i in 0..<patchRows.size) {
            val rowPatch = patchRows[i]
            val y = rowPatch.y.toInt()
            if (y >= height) continue
            val patchCells = rowPatch.cells
            val patchSize = patchCells.size
            if (patchSize == 0) continue
            val startX = rowPatch.startX.toInt()
            if (startX >= width) continue
            val count = minOf(patchSize, width - startX)
            val targetRows = newRows ?: rows.copyOf().also { newRows = it }
            val clonedFlags = cloned ?: BooleanArray(height).also { cloned = it }
            if (!clonedFlags[y]) {
                targetRows[y] = targetRows[y].copyOf()
                clonedFlags[y] = true
            }
            val targetRow = targetRows[y]
            for (offset in 0..<count) {
                targetRow[startX + offset] = patchCells[offset]
            }
        }
        val updatedRows = newRows ?: return this
        return RowBackedCellList(width, height, updatedRows, blankRow)
    }

    fun scrollAndPatch(
        region: SurfaceRect,
        deltaRows: Int,
        patchRows: List<PaneSurfacePatchRow>?,
    ): RowBackedCellList {
        if (size == 0) return this
        val rx = region.x.toInt().coerceIn(0, width)
        val ry = region.y.toInt().coerceIn(0, height)
        val rw = region.width.toInt().coerceAtMost(width - rx)
        val rh = region.height.toInt().coerceAtMost(height - ry)

        if (rw <= 0 || rh <= 0 || deltaRows == 0) {
            return if (patchRows.isNullOrEmpty()) this else applyPatchRows(patchRows)
        }

        val hasPatch = !patchRows.isNullOrEmpty()
        val newRows = rows.copyOf()
        val cloned = if (hasPatch) BooleanArray(height) else null
        val clearAll = deltaRows >= rh || deltaRows <= -rh

        if (rx == 0 && rw == width) {
            if (clearAll) {
                for (localRow in 0..<rh) {
                    newRows[ry + localRow] = blankRow
                }
            } else {
                for (localRow in 0..<rh) {
                    val sourceLocalRow = localRow + deltaRows
                    newRows[ry + localRow] = if (sourceLocalRow in 0..<rh) {
                        rows[ry + sourceLocalRow]
                    } else {
                        blankRow
                    }
                }
            }
        } else {
            val rxEnd = rx + rw
            val copyFromSource = rw > width - rw
            if (clearAll) {
                for (localRow in 0..<rh) {
                    val targetRow = ry + localRow
                    val existing = rows[targetRow]
                    if (existing === blankRow) continue
                    val dest = if (copyFromSource) {
                        blankRow.copyOf().also {
                            if (rx > 0) existing.copyInto(it, 0, 0, rx)
                            if (rxEnd < width) existing.copyInto(it, rxEnd, rxEnd, width)
                        }
                    } else {
                        existing.copyOf().also { it.fill(CellData.EMPTY, rx, rxEnd) }
                    }
                    newRows[targetRow] = dest
                    if (cloned != null) cloned[targetRow] = true
                }
            } else {
                for (localRow in 0..<rh) {
                    val targetRow = ry + localRow
                    val existing = rows[targetRow]
                    val sourceLocalRow = localRow + deltaRows
                    val sourceRow = if (sourceLocalRow in 0..<rh) rows[ry + sourceLocalRow] else blankRow
                    if (sourceRow === existing) continue
                    val dest = if (copyFromSource) {
                        sourceRow.copyOf().also {
                            if (rx > 0) existing.copyInto(it, 0, 0, rx)
                            if (rxEnd < width) existing.copyInto(it, rxEnd, rxEnd, width)
                        }
                    } else {
                        existing.copyOf().also {
                            if (sourceRow === blankRow) {
                                it.fill(CellData.EMPTY, rx, rxEnd)
                            } else {
                                sourceRow.copyInto(it, destinationOffset = rx, startIndex = rx, endIndex = rxEnd)
                            }
                        }
                    }
                    newRows[targetRow] = dest
                    if (cloned != null) cloned[targetRow] = true
                }
            }
        }

        if (!patchRows.isNullOrEmpty() && cloned != null) {
            applyPatchRowsInto(newRows, cloned, width, height, patchRows)
        }

        return RowBackedCellList(width, height, newRows, blankRow)
    }

    private class RowIterator(
        private val rows: Array<Array<CellData>>,
        private val width: Int,
        private val height: Int,
    ) : Iterator<CellData> {
        private var rowIndex = 0
        private var colIndex = 0
        private var currentRow: Array<CellData> = rows[0]

        override fun hasNext(): Boolean = rowIndex < height

        override fun next(): CellData {
            if (rowIndex >= height) throw NoSuchElementException()
            val cell = currentRow[colIndex]
            val nextCol = colIndex + 1
            if (nextCol < width) {
                colIndex = nextCol
            } else {
                colIndex = 0
                val nextRow = rowIndex + 1
                rowIndex = nextRow
                if (nextRow < height) {
                    currentRow = rows[nextRow]
                }
            }
            return cell
        }
    }

    companion object {
        private object EmptyIterator : Iterator<CellData> {
            override fun hasNext(): Boolean = false
            override fun next(): CellData = throw NoSuchElementException()
        }

        fun empty(width: Int, height: Int): RowBackedCellList {
            val safeWidth = width.coerceAtLeast(0)
            val safeHeight = height.coerceAtLeast(0)
            if (safeWidth == 0 || safeHeight == 0) {
                return RowBackedCellList(safeWidth, safeHeight, emptyArray(), emptyArray())
            }
            val blankRow = Array(safeWidth) { CellData.EMPTY }
            val rows = Array(safeHeight) { blankRow }
            return RowBackedCellList(safeWidth, safeHeight, rows, blankRow)
        }

        fun fromFlatList(width: Int, height: Int, cells: List<CellData>): RowBackedCellList {
            if (cells is RowBackedCellList && cells.width == width && cells.height == height) {
                return cells
            }
            val safeWidth = width.coerceAtLeast(0)
            val safeHeight = height.coerceAtLeast(0)
            if (safeWidth == 0 || safeHeight == 0) {
                return RowBackedCellList(safeWidth, safeHeight, emptyArray(), emptyArray())
            }
            val blankRow = Array(safeWidth) { CellData.EMPTY }
            val sourceSize = cells.size
            val rows = Array(safeHeight) { r ->
                val rowStart = r * safeWidth
                if (rowStart >= sourceSize) {
                    blankRow
                } else {
                    Array(safeWidth) { c ->
                        val idx = rowStart + c
                        if (idx < sourceSize) cells[idx] else CellData.EMPTY
                    }
                }
            }
            return RowBackedCellList(safeWidth, safeHeight, rows, blankRow)
        }

        fun fromRows(width: Int, height: Int, rows: Array<Array<CellData>>): RowBackedCellList {
            val safeWidth = width.coerceAtLeast(0)
            val safeHeight = height.coerceAtLeast(0)
            if (safeWidth == 0 || safeHeight == 0) {
                return RowBackedCellList(safeWidth, safeHeight, emptyArray(), emptyArray())
            }
            require(rows.size == safeHeight) { "Row count ${rows.size} does not match height $safeHeight." }
            val blankRow = Array(safeWidth) { CellData.EMPTY }
            return RowBackedCellList(safeWidth, safeHeight, rows, blankRow)
        }

        private fun applyPatchRowsInto(
            rows: Array<Array<CellData>>,
            cloned: BooleanArray,
            width: Int,
            height: Int,
            patchRows: List<PaneSurfacePatchRow>,
        ) {
            for (i in 0..<patchRows.size) {
                val rowPatch = patchRows[i]
                val y = rowPatch.y.toInt()
                if (y >= height) continue
                val patchCells = rowPatch.cells
                val patchSize = patchCells.size
                if (patchSize == 0) continue
                val startX = rowPatch.startX.toInt()
                if (startX >= width) continue
                val count = minOf(patchSize, width - startX)
                if (!cloned[y]) {
                    rows[y] = rows[y].copyOf()
                    cloned[y] = true
                }
                val targetRow = rows[y]
                for (offset in 0..<count) {
                    targetRow[startX + offset] = patchCells[offset]
                }
            }
        }
    }
}
