package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.protocol.CellData
import kotlin.math.max

/** Reusable mutable output for [computeRowFingerprint]. */
internal class RowFingerprintScratch {
    var hashA: Long = 0L
    var hashB: Long = 0L
    var isBlank: Boolean = true
}

private const val FP_SEED_A: Long = -0x61C8864680B583EB // 0x9E3779B97F4A7C15
private const val FP_SEED_B: Long = -0x40A7B892E31B1A47 // 0xBF58476D1CE4E5B9
private const val FP_MUL_A: Long = -0x6B2FB644ECCEEE15 // 0x94D049BB133111EB
private const val FP_MUL_B: Long = -0x2917014799A6026D // 0xD6E8FEB86659FD93

private val BASE_VISIBLE_BLANK_MOD_MASK: Int =
    CellData.MOD_REVERSE.toInt() or
        CellData.MOD_UNDERLINE.toInt() or
        CellData.MOD_CURLY_UNDERLINE.toInt() or
        CellData.MOD_STRIKETHROUGH.toInt()

private val ECHO_VISIBLE_BLANK_MOD_MASK: Int =
    BASE_VISIBLE_BLANK_MOD_MASK or CellData.MOD_PREDICTED_ECHO.toInt()

/**
 * Computes a 128-bit fingerprint of the visible slice `[firstCol, rowEndCol)` of one terminal row
 * and checks whether the row has no visible content.
 */
internal fun computeRowFingerprint(
    cells: List<CellData>,
    rowBase: Int,
    firstCol: Int,
    rowEndCol: Int,
    predictiveEchoUnderlines: Boolean,
    out: RowFingerprintScratch,
) {
    val visibleBlankMask = if (predictiveEchoUnderlines) {
        ECHO_VISIBLE_BLANK_MOD_MASK
    } else {
        BASE_VISIBLE_BLANK_MOD_MASK
    }

    var h1 = FP_SEED_A xor ((rowEndCol - firstCol).toLong() * FP_MUL_A)
    var h2 = FP_SEED_B xor (if (predictiveEchoUnderlines) 0x517CC1B727220A95L else 0x2545F4914F6CDD1DL)
    var hasVisible = false

    for (col in firstCol until rowEndCol) {
        val cell = cells[rowBase + col]
        val modInt = cell.modifier.toInt()
        val symbol = cell.symbol
        val symLen = symbol.length

        if (!cell.skip) {
            if (!hasVisible) {
                val isSpace = symLen == 0 || (symLen == 1 && symbol[0].code == 0x20)
                if (!isSpace || cell.bg != CellData.DEFAULT_COLOR || (modInt and visibleBlankMask) != 0) {
                    hasVisible = true
                }
            }
        }

        val colorWord = (cell.fg.toLong() shl 32) or (cell.bg.toLong() and 0xFFFFFFFFL)
        val flagWord = (modInt.toLong() shl 1) or (if (cell.skip) 1L else 0L)

        val symWord = if (symLen == 1) {
            (1L shl 32) or (symbol[0].code.toLong() and 0xFFFFL)
        } else if (symLen == 0) {
            0L
        } else {
            var sHash = symLen.toLong() * FP_MUL_A
            for (i in 0 until symLen) {
                sHash = (sHash xor symbol[i].code.toLong()) * FP_MUL_B
            }
            sHash
        }

        h1 = (h1 xor colorWord) * FP_MUL_A
        h1 = (h1 xor (flagWord xor (symWord shl 17))) * FP_SEED_B
        h2 = (h2 xor symWord) * FP_MUL_B
        h2 = (h2 xor (colorWord.rotateLeft(23) xor flagWord)) * FP_MUL_A
    }

    // Final avalanche mix on both 64-bit lanes.
    h1 = (h1 xor (h1 ushr 30)) * FP_MUL_A
    h1 = (h1 xor (h1 ushr 27)) * FP_SEED_B
    h1 = h1 xor (h1 ushr 31)

    h2 = (h2 xor (h2 ushr 30)) * FP_MUL_B
    h2 = (h2 xor (h2 ushr 27)) * FP_SEED_A
    h2 = h2 xor (h2 ushr 31)

    out.hashA = h1
    out.hashB = h2
    out.isBlank = !hasVisible
}

/**
 * Checks whether the visible slice `[firstCol, rowEndCol)` of one terminal row has no visible cells.
 */
internal fun isTerminalRowBlank(
    cells: List<CellData>,
    rowBase: Int,
    firstCol: Int,
    rowEndCol: Int,
    predictiveEchoUnderlines: Boolean,
): Boolean {
    val visibleBlankMask = if (predictiveEchoUnderlines) {
        ECHO_VISIBLE_BLANK_MOD_MASK
    } else {
        BASE_VISIBLE_BLANK_MOD_MASK
    }
    for (col in firstCol until rowEndCol) {
        val cell = cells[rowBase + col]
        if (cell.skip) continue
        val symbol = cell.symbol
        val symLen = symbol.length
        val isSpace = symLen == 0 || (symLen == 1 && symbol[0].code == 0x20)
        if (!isSpace || cell.bg != CellData.DEFAULT_COLOR || (cell.modifier.toInt() and visibleBlankMask) != 0) {
            return false
        }
    }
    return true
}

/**
 * Content-addressed generational row cache with O(1) lookup, LRU eviction, and zero allocations in
 * steady state.
 *
 * The cache keys each row by its 128-bit content fingerprint. Identical rows on the same frame and
 * shifted rows after vertical scroll reuse cached entries with no re-record work.
 */
internal class TerminalRowCache<T : Any>(
    private val createEntry: () -> T,
    private val resetEntry: (T) -> Unit = {},
) {
    private var hasConfig: Boolean = false
    private var cfgFirstCol: Int = 0
    private var cfgEndCol: Int = 0
    private var cfgCellWidthBits: Int = 0
    private var cfgCellHeightBits: Int = 0
    private var cfgFontSizeSpBits: Int = 0
    private var cfgDensityBits: Int = 0
    private var cfgFontScaleBits: Int = 0
    private var cfgPalette: BisonThemePalette? = null
    private var cfgPredictiveEcho: Boolean = false

    private var maxEntries: Int = INITIAL_MAX_ENTRIES
    private var tableCapacity: Int = nextPowerOfTwo(INITIAL_MAX_ENTRIES * 2)
    private var tableMask: Int = tableCapacity - 1

    private var indexTable: IntArray = IntArray(tableCapacity) { EMPTY_SLOT }
    private var poolHashA: LongArray = LongArray(maxEntries)
    private var poolHashB: LongArray = LongArray(maxEntries)
    private var poolLastGen: LongArray = LongArray(maxEntries)
    private var poolEntries: Array<Any?> = arrayOfNulls(maxEntries)

    private var activeCount: Int = 0
    private var currentGen: Long = 0L

    var cacheHits: Long = 0L
        private set
    var cacheMisses: Long = 0L
        private set
    var fullInvalidations: Long = 0L
        private set
    var evictions: Long = 0L
        private set

    val cachedRowCount: Int get() = activeCount

    /**
     * Starts a new frame. Invalidates all cached rows when any global render setting changes.
     */
    fun beginFrame(
        firstCol: Int,
        endCol: Int,
        cellWidthPx: Float,
        cellHeightPx: Float,
        renderFontSizeSp: Float,
        density: Float,
        fontScale: Float,
        palette: BisonThemePalette,
        predictiveEchoUnderlines: Boolean,
        visibleRows: Int,
    ) {
        val cwBits = cellWidthPx.toRawBits()
        val chBits = cellHeightPx.toRawBits()
        val fsBits = renderFontSizeSp.toRawBits()
        val dBits = density.toRawBits()
        val scBits = fontScale.toRawBits()

        val configChanged = !hasConfig ||
            cfgFirstCol != firstCol ||
            cfgEndCol != endCol ||
            cfgCellWidthBits != cwBits ||
            cfgCellHeightBits != chBits ||
            cfgFontSizeSpBits != fsBits ||
            cfgDensityBits != dBits ||
            cfgFontScaleBits != scBits ||
            cfgPredictiveEcho != predictiveEchoUnderlines ||
            (cfgPalette !== palette && cfgPalette != palette)

        if (configChanged) {
            invalidateAll()
            hasConfig = true
            cfgFirstCol = firstCol
            cfgEndCol = endCol
            cfgCellWidthBits = cwBits
            cfgCellHeightBits = chBits
            cfgFontSizeSpBits = fsBits
            cfgDensityBits = dBits
            cfgFontScaleBits = scBits
            cfgPalette = palette
            cfgPredictiveEcho = predictiveEchoUnderlines
            fullInvalidations++
        }

        val neededEntries = max(visibleRows + EXTRA_HEADROOM_ROWS, INITIAL_MAX_ENTRIES)
        if (neededEntries > maxEntries) {
            growPool(neededEntries)
        }

        currentGen++
    }

    /**
     * Returns the cached entry for `(fpA, fpB)` or populates a pool entry through [onRecord].
     */
    @Suppress("UNCHECKED_CAST")
    fun acquire(fpA: Long, fpB: Long, onRecord: (T) -> Unit): T {
        val mask = tableMask
        var slot = mixSlot(fpA, fpB) and mask
        while (true) {
            val poolIdx = indexTable[slot]
            if (poolIdx == EMPTY_SLOT) break
            if (poolHashA[poolIdx] == fpA && poolHashB[poolIdx] == fpB) {
                poolLastGen[poolIdx] = currentGen
                cacheHits++
                return poolEntries[poolIdx] as T
            }
            slot = (slot + 1) and mask
        }

        cacheMisses++
        val targetPoolIdx = if (activeCount < maxEntries) {
            activeCount++
        } else {
            val victim = findLruPoolIndex()
            removeFromIndexTable(victim)
            evictions++
            victim
        }

        var entry = poolEntries[targetPoolIdx] as T?
        if (entry == null) {
            entry = createEntry()
            poolEntries[targetPoolIdx] = entry
        }

        poolHashA[targetPoolIdx] = fpA
        poolHashB[targetPoolIdx] = fpB
        poolLastGen[targetPoolIdx] = currentGen
        insertIntoIndexTable(targetPoolIdx)

        onRecord(entry)
        return entry
    }

    /** Clears active cache keys and keeps allocated pool objects for reuse. */
    @Suppress("UNCHECKED_CAST")
    fun invalidateAll() {
        for (i in 0 until activeCount) {
            val entry = poolEntries[i] as T?
            if (entry != null) {
                resetEntry(entry)
            }
        }
        indexTable.fill(EMPTY_SLOT)
        activeCount = 0
    }

    /** Releases all pooled entries and resets cache configuration. */
    @Suppress("UNCHECKED_CAST")
    fun dispose() {
        for (i in poolEntries.indices) {
            val entry = poolEntries[i] as T?
            if (entry != null) {
                resetEntry(entry)
                poolEntries[i] = null
            }
        }
        indexTable.fill(EMPTY_SLOT)
        activeCount = 0
        hasConfig = false
        cfgPalette = null
    }

    fun resetMetrics() {
        cacheHits = 0L
        cacheMisses = 0L
        fullInvalidations = 0L
        evictions = 0L
    }

    private fun growPool(newMaxEntries: Int) {
        val newTableCap = nextPowerOfTwo(newMaxEntries * 2)
        poolHashA = poolHashA.copyOf(newMaxEntries)
        poolHashB = poolHashB.copyOf(newMaxEntries)
        poolLastGen = poolLastGen.copyOf(newMaxEntries)
        poolEntries = poolEntries.copyOf(newMaxEntries)
        maxEntries = newMaxEntries
        tableCapacity = newTableCap
        tableMask = newTableCap - 1
        indexTable = IntArray(newTableCap) { EMPTY_SLOT }
        for (poolIdx in 0 until activeCount) {
            insertIntoIndexTable(poolIdx)
        }
    }

    private fun findLruPoolIndex(): Int {
        var bestIdx = 0
        var bestGen = poolLastGen[0]
        for (i in 1 until activeCount) {
            val g = poolLastGen[i]
            if (g < bestGen) {
                bestGen = g
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun insertIntoIndexTable(poolIdx: Int) {
        val mask = tableMask
        var slot = mixSlot(poolHashA[poolIdx], poolHashB[poolIdx]) and mask
        while (indexTable[slot] != EMPTY_SLOT) {
            slot = (slot + 1) and mask
        }
        indexTable[slot] = poolIdx
    }

    /** Removes [poolIdx] with backward-shift deletion so probe chains stay compact. */
    private fun removeFromIndexTable(poolIdx: Int) {
        val mask = tableMask
        var slot = mixSlot(poolHashA[poolIdx], poolHashB[poolIdx]) and mask
        while (true) {
            val current = indexTable[slot]
            if (current == EMPTY_SLOT) return
            if (current == poolIdx) break
            slot = (slot + 1) and mask
        }

        var hole = slot
        var next = (hole + 1) and mask
        while (true) {
            val candidate = indexTable[next]
            if (candidate == EMPTY_SLOT) {
                indexTable[hole] = EMPTY_SLOT
                return
            }
            val ideal = mixSlot(poolHashA[candidate], poolHashB[candidate]) and mask
            val distFromIdeal = (next - ideal) and mask
            val distHoleFromIdeal = (hole - ideal) and mask
            if (distHoleFromIdeal < distFromIdeal) {
                indexTable[hole] = candidate
                hole = next
            }
            next = (next + 1) and mask
        }
    }

    private fun mixSlot(fpA: Long, fpB: Long): Int {
        val mixed = fpA xor (fpA ushr 32) xor fpB xor (fpB ushr 32)
        return mixed.toInt()
    }

    private companion object {
        const val EMPTY_SLOT = -1
        const val INITIAL_MAX_ENTRIES = 128
        const val EXTRA_HEADROOM_ROWS = 32

        fun nextPowerOfTwo(minValue: Int): Int {
            var v = max(16, minValue)
            v--
            v = v or (v shr 1)
            v = v or (v shr 2)
            v = v or (v shr 4)
            v = v or (v shr 8)
            v = v or (v shr 16)
            return v + 1
        }
    }
}
