package com.toxicbakery.app.bison.common.terminal

import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.SurfaceRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Makes a frame of [rows]. All rows get the width of the longest row. Without [panes], one pane has all cells. */
internal fun selectionFrame(vararg rows: String, panes: List<PaneSurfacePane>? = null): PaneSurfaceFrame {
    val width = rows.maxOf { it.length }
    return PaneSurfaceFrame(
        bootId = "boot",
        revision = 1u,
        frame = FrameData(
            width = width.toUShort(),
            height = rows.size.toUShort(),
            cells = rows.flatMap { row -> row.padEnd(width).map { CellData(symbol = it.toString()) } },
        ),
        panes = panes ?: listOf(selectionPane("p1", x = 0, y = 0, width = width, height = rows.size, focused = true)),
    )
}

internal fun selectionPane(
    id: String,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    focused: Boolean = false,
): PaneSurfacePane = PaneSurfacePane(
    paneId = id,
    rect = SurfaceRect(x.toUShort(), y.toUShort(), width.toUShort(), height.toUShort()),
    focused = focused,
)

class TerminalSelectionTest {

    private fun range(startCol: Int, startRow: Int, endCol: Int, endRow: Int, pane: String = "p1") =
        TerminalSelectionRange(pane, startCol = startCol, startRow = startRow, endCol = endCol, endRow = endRow)

    private fun wordText(frame: PaneSurfaceFrame, col: Int, row: Int = 0): String? =
        frame.wordAt(frame.panes.first(), TerminalGridCell(col, row))?.let(frame::selectedText)

    @Test
    fun aSelectionInOneRowGivesItsCells() {
        val frame = selectionFrame("git status --short  ")

        assertEquals("status", frame.selectedText(range(4, 0, 9, 0)))
        assertEquals(listOf(TerminalSelectionRow(0, 4, 9)), frame.selectionRows(range(4, 0, 9, 0)))
    }

    @Test
    fun aSelectionOfMoreRowsFollowsTheReadingOrderAndNotARectangle() {
        val frame = selectionFrame("one two   ", "three     ", "four five ")
        val selection = range(4, 0, 3, 2)

        assertEquals(
            listOf(TerminalSelectionRow(0, 4, 9), TerminalSelectionRow(1, 0, 9), TerminalSelectionRow(2, 0, 3)),
            frame.selectionRows(selection),
        )
        assertEquals("two\nthree\nfour", frame.selectedText(selection))
    }

    @Test
    fun theTextKeepsIndentAndBlankRowsAndRemovesThePaddingAtTheEnd() {
        val frame = selectionFrame("fun a() {  ", "    b()    ", "           ", "}          ", "           ")

        assertEquals("fun a() {\n    b()\n\n}", frame.selectedText(range(0, 0, 10, 4)))
    }

    @Test
    fun aLongLineThatContinuesOnTheNextRowsStaysOneLine() {
        // The client broke the line after the first row. Herdr broke it after the second row, which is not full.
        val frame = selectionFrame("see https://", "example.co  ", "m/a/b.      ", "next        ")
            .withContinuedRows(0 to 12, 1 to 10)

        assertEquals("see https://example.com/a/b.\nnext", frame.selectedText(range(0, 0, 11, 3)))
        assertEquals("https://example.co", frame.selectedText(range(4, 0, 11, 1)))
    }

    @Test
    fun aLongLineKeepsTheBlankAtWhichTheTerminalBrokeIt() {
        val frame = selectionFrame("one two ", "three   ").withContinuedRows(0 to 8)

        assertEquals("one two three", frame.selectedText(range(0, 0, 7, 1)))
    }

    @Test
    fun aFullRowThatDoesNotContinueKeepsTheLineBreak() {
        val frame = selectionFrame("┌────┐", "│ ab │", "abcdef", "gh    ")

        assertEquals("┌────┐\n│ ab │\nabcdef\ngh", frame.selectedText(range(0, 0, 5, 3)))
    }

    @Test
    fun aWordGoesAcrossTheRowsOfItsLine() {
        val frame = selectionFrame("see https://", "example.co  ", "m/a/b. now  ", "next        ")
            .withContinuedRows(0 to 12, 1 to 10)

        for ((col, row) in listOf(6 to 0, 0 to 1, 9 to 1, 2 to 2)) {
            assertEquals("https://example.com/a/b", wordText(frame, col = col, row = row), "at $col, $row")
        }
        assertEquals("now", wordText(frame, col = 7, row = 2))
        assertEquals("next", wordText(frame, col = 0, row = 3))
    }

    private fun PaneSurfaceFrame.withContinuedRows(vararg rows: Pair<Int, Int>): PaneSurfaceFrame =
        copy(panes = panes.map { it.copy(continuedRows = rows.toMap()) })

    @Test
    fun aWideCharacterIsInTheTextOneTime() {
        val base = selectionFrame("a  b")
        val cells = base.frame.cells.toMutableList()
        cells[1] = CellData(symbol = "一")
        cells[2] = CellData(symbol = "", skip = true)
        val frame = base.copy(frame = base.frame.copy(cells = cells))

        assertEquals("a一b", frame.selectedText(range(0, 0, 3, 0)))
        assertEquals("a一b", wordText(frame, col = 2))
    }

    @Test
    fun aSelectionStaysInItsPane() {
        val left = selectionPane("left", x = 0, y = 0, width = 4, height = 2, focused = true)
        val right = selectionPane("right", x = 4, y = 0, width = 4, height = 2)
        val frame = selectionFrame("ab  cd  ", "ef  gh  ", panes = listOf(left, right))
        val all = assertNotNull(frame.allTextOf("right"))

        assertEquals("cd\ngh", frame.selectedText(all))
        assertEquals(
            listOf(TerminalSelectionRow(0, 4, 7), TerminalSelectionRow(1, 4, 7)),
            frame.selectionRows(all),
        )
        // The pointer is in the left pane, and the drag started in the right pane.
        val drag = TerminalSelectionDrag(range(5, 1, 5, 1, pane = "right"))
        val cells = assertNotNull(frame.cellsOfPane("right"))
        assertEquals(range(4, 0, 5, 1, pane = "right"), drag.rangeTo(TerminalGridCell(0, 0), cells))
    }

    @Test
    fun aRangeOfAPaneThatTheFrameDoesNotShowHasNoText() {
        val frame = selectionFrame("text")

        assertEquals("", frame.selectedText(range(0, 0, 3, 0, pane = "gone")))
        assertEquals(emptyList(), frame.selectionRows(range(0, 0, 3, 0, pane = "gone")))
        assertNull(frame.allTextOf("gone"))
    }

    @Test
    fun allTextStartsAndEndsAtTheRowsWithText() {
        val frame = selectionFrame("    ", " ab ", "    ", "cd  ", "    ")

        assertEquals(range(0, 1, 3, 3), frame.allTextOf("p1"))
        assertNull(selectionFrame("   ", "   ").allTextOf("p1"))
    }

    @Test
    fun aWordIsAPathAUrlOrAnOption() {
        assertEquals("core/common/A.kt:12", wordText(selectionFrame("see core/common/A.kt:12 now"), col = 8))
        assertEquals("https://a.b/c?d=e#f", wordText(selectionFrame("(https://a.b/c?d=e#f)"), col = 5))
        assertEquals("--no-daemon", wordText(selectionFrame("gradlew --no-daemon"), col = 12))
        assertEquals("KEY=value", wordText(selectionFrame("env \"KEY=value\" x"), col = 7))
    }

    @Test
    fun aWordHasNoPunctuationOfTheSentenceAtItsEnd() {
        assertEquals("done", wordText(selectionFrame("It is done."), col = 7))
        assertEquals("README.md", wordText(selectionFrame("Read README.md: now"), col = 6))
    }

    @Test
    fun aPressOnABlankCellSelectsOnlyThatCell() {
        val frame = selectionFrame("ab   cd")
        val blank = assertNotNull(frame.wordAt(frame.panes.first(), TerminalGridCell(3, 0)))

        assertEquals(range(3, 0, 3, 0), blank)
        assertEquals("", frame.selectedText(blank))
    }

    @Test
    fun aDragFromAWordAlwaysContainsTheWord() {
        val frame = selectionFrame("one two three ", "four five six ")
        val cells = assertNotNull(frame.cellsOfPane("p1"))
        val drag = TerminalSelectionDrag(range(4, 0, 6, 0))

        assertEquals("two th", frame.selectedText(drag.rangeTo(TerminalGridCell(9, 0), cells)))
        assertEquals("ne two", frame.selectedText(drag.rangeTo(TerminalGridCell(1, 0), cells)))
        assertEquals("two", frame.selectedText(drag.rangeTo(TerminalGridCell(5, 0), cells)))
        assertEquals("two three\nfour", frame.selectedText(drag.rangeTo(TerminalGridCell(3, 1), cells)))
    }

    @Test
    fun aHandleCanGoPastTheOtherEnd() {
        val frame = selectionFrame("abcdefgh")
        val cells = assertNotNull(frame.cellsOfPane("p1"))
        // The user drags the end handle of "def". The first cell of the selection does not move.
        val drag = TerminalSelectionDrag(range(3, 0, 3, 0))

        assertEquals("defgh", frame.selectedText(drag.rangeTo(TerminalGridCell(7, 0), cells)))
        assertEquals("bcd", frame.selectedText(drag.rangeTo(TerminalGridCell(1, 0), cells)))
    }
}
