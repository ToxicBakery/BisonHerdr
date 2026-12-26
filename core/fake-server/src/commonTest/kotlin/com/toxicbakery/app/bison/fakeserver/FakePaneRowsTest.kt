package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.protocol.CellData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FakePaneRowsTest {

    private fun plain(text: String): List<CellData> = StyledLine(text, fg = 0u).toCells()

    private fun bold(text: String): List<CellData> = StyledLine(text, fg = 0u, bold = true).toCells()

    private fun PaneRows.texts(): List<String> = rows.map { row -> row.joinToString("") { it.symbol } }

    @Test
    fun shortLinesStartAtTheTopOfThePane() {
        val rows = layoutPaneRows(listOf(plain("ab"), plain("cd")), width = 10, height = 5)

        assertEquals(listOf("ab", "cd"), rows.texts())
        assertEquals(0, rows.rowsAbove)
        assertEquals(2, rows.cursorCol)
        assertEquals(1, rows.cursorRow)
    }

    @Test
    fun longLineContinuesOnTheNextRows() {
        val rows = layoutPaneRows(listOf(plain("abcdefghij")), width = 4, height = 5)

        assertEquals(listOf("abcd", "efgh", "ij"), rows.texts())
        assertEquals(2, rows.cursorCol)
        assertEquals(2, rows.cursorRow)
    }

    @Test
    fun lineWithTheWidthOfThePaneStaysOnOneRow() {
        val rows = layoutPaneRows(listOf(plain("abcd")), width = 4, height = 5)

        assertEquals(listOf("abcd"), rows.texts())
        // The cursor stays in the pane.
        assertEquals(3, rows.cursorCol)
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun lastRowsStayInViewWhenThePaneIsFull() {
        val lines = listOf("one", "two", "three", "four", "five", "six").map(::plain)

        val rows = layoutPaneRows(lines, width = 10, height = 3)

        assertEquals(listOf("four", "five", "six"), rows.texts())
        assertEquals(3, rows.rowsAbove)
        assertEquals(3, rows.cursorCol)
        assertEquals(2, rows.cursorRow)
    }

    @Test
    fun rowsOfAWrappedLineCountForTheLastRows() {
        val lines = listOf(plain("first"), plain("abcdefghij"), plain("end"))

        val rows = layoutPaneRows(lines, width = 4, height = 3)

        // "first" gives 2 rows, "abcdefghij" gives 3 rows, and "end" gives 1 row. The last 3 rows stay.
        assertEquals(listOf("efgh", "ij", "end"), rows.texts())
        assertEquals(3, rows.rowsAbove)
    }

    @Test
    fun emptyRowsAtTheEndGoBeforeRowsWithText() {
        val lines = listOf(plain("a"), plain("b"), plain("c"), plain(""), plain(""))

        val rows = layoutPaneRows(lines, width = 10, height = 3)

        assertEquals(listOf("a", "b", "c"), rows.texts())
        assertEquals(0, rows.rowsAbove)
    }

    @Test
    fun emptyRowsAtTheEndStayWhenThePaneHasSpace() {
        val rows = layoutPaneRows(listOf(plain("a"), plain("")), width = 10, height = 3)

        assertEquals(listOf("a", ""), rows.texts())
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun horizontalRuleStaysOnOneRow() {
        val rows = layoutPaneRows(listOf(plain("╰──────────╯"), plain("x")), width = 5, height = 5)

        assertEquals(listOf("╰────", "x"), rows.texts())
    }

    @Test
    fun ruleDetectionNeedsEightCharactersAndThreeQuartersOfLineCharacters() {
        assertTrue(isHorizontalRule(plain("────────")))
        assertTrue(isHorizontalRule(plain("-- ---- ==")))
        assertTrue(isHorizontalRule(plain("╰──────────╯")))
        assertFalse(isHorizontalRule(plain("───────")))
        assertFalse(isHorizontalRule(plain("╭─ Claude Code · Pane #1 ─╮")))
    }

    @Test
    fun boxTitleWithTextWraps() {
        val rows = layoutPaneRows(listOf(plain("╭─ Claude Code ─╮")), width = 10, height = 5)

        assertEquals(listOf("╭─ Claude ", "Code ─╮"), rows.texts())
    }

    @Test
    fun cursorIsAfterThePlainBlanksAtTheEndOfTheLastLine() {
        val rows = layoutPaneRows(listOf(plain("out"), plain("$ ")), width = 10, height = 5)

        // The blank after "$" has no style, so it is not in the row. The cursor is after it.
        assertEquals(listOf("out", "$"), rows.texts())
        assertEquals(2, rows.cursorCol)
        assertEquals(1, rows.cursorRow)
    }

    @Test
    fun cursorIsAfterTheBlanksWithAStyle() {
        val rows = layoutPaneRows(listOf(bold("Prompt > ")), width = 20, height = 5)

        assertEquals(listOf("Prompt > "), rows.texts())
        assertEquals(9, rows.cursorCol)
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun cursorFollowsTheTextOfAWrappedPrompt() {
        val rows = layoutPaneRows(listOf(bold("Prompt > abc")), width = 10, height = 5)

        assertEquals(listOf("Prompt > a", "bc"), rows.texts())
        assertEquals(2, rows.cursorCol)
        assertEquals(1, rows.cursorRow)
    }

    @Test
    fun cursorIsOnTheLastRowWithText() {
        val rows = layoutPaneRows(listOf(plain("abc"), plain(""), plain("")), width = 10, height = 5)

        assertEquals(3, rows.cursorCol)
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun paneWithNoTextPutsTheCursorInTheSecondColumn() {
        val rows = layoutPaneRows(emptyList(), width = 10, height = 5)

        assertTrue(rows.rows.isEmpty())
        assertEquals(1, rows.cursorCol)
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun sizeBelowOneCellGivesOneCell() {
        val rows = layoutPaneRows(listOf(plain("ab")), width = 0, height = 0)

        assertEquals(listOf("b"), rows.texts())
        assertEquals(1, rows.rowsAbove)
        assertEquals(0, rows.cursorCol)
        assertEquals(0, rows.cursorRow)
    }

    @Test
    fun styledLineKeepsItsColorAndItsModifiers() {
        val cells = StyledLine("ab", fg = 7u, bold = true, predicted = true).toCells()

        assertEquals(listOf("a", "b"), cells.map { it.symbol })
        assertTrue(cells.all { it.fg == 7u && it.isBold && it.isPredictedEcho })
        assertTrue(plain("a").none { it.isBold || it.isPredictedEcho })
    }

    @Test
    fun codePointAboveTheBasicPlaneGivesOneCell() {
        // U+1F600 is the surrogate pair D83D DE00.
        val cells = plain("a\uD83D\uDE00b")

        assertEquals(listOf("a", "\uD83D\uDE00", "b"), cells.map { it.symbol })

        // The pair stays in one cell when the line wraps.
        val rows = layoutPaneRows(listOf(plain("ab\uD83D\uDE00cd")), width = 3, height = 5)
        assertEquals(listOf("ab\uD83D\uDE00", "cd"), rows.texts())
        assertEquals(listOf(3, 2), rows.rows.map { it.size })
    }

    @Test
    fun halfOfASurrogatePairGivesOneCell() {
        assertEquals(listOf("a", "\uD83D"), plain("a\uD83D").map { it.symbol })
        assertEquals(listOf("\uDE00", "a"), plain("\uDE00a").map { it.symbol })
    }

    @Test
    fun controlCharactersGiveNoCell() {
        assertEquals(listOf("a", "b", "c"), plain("a\u0007b\u007Fc\r\u0008").map { it.symbol })
        // The escape character gives no cell. The simulated server does not read the escape sequence.
        assertEquals(listOf("[", "1", "m", "x"), plain("\u001B[1mx").map { it.symbol })
    }

    @Test
    fun zeroWidthCharactersGiveNoCell() {
        // U+0301 is a non-spacing mark, U+20DD is an enclosing mark, and U+00AD is a format character.
        assertEquals(listOf("e", "a", "b"), plain("e\u0301a\u20DDb\u00AD").map { it.symbol })
        // A variation selector, a zero-width space, and the two zero-width joiners.
        assertEquals(listOf("a", "b", "c"), plain("a\uFE0Fb\u200B\u200Cc\u200D").map { it.symbol })

        assertTrue(isZeroWidth(0x0301))
        assertTrue(isZeroWidth(0xFE00))
        assertTrue(isZeroWidth(0x200D))
        assertFalse(isZeroWidth('a'.code))
        assertFalse(isZeroWidth(0x2500))
        // A code point above U+FFFF has no category here.
        assertFalse(isZeroWidth(0x1F600))
    }

    @Test
    fun tabGivesPlainBlanksToTheNextTabStop() {
        val cells = bold("a\tbcd\te\t")

        assertEquals("a   bcd e   ", cells.joinToString("") { it.symbol })
        assertEquals(
            listOf(true, false, false, false, true, true, true, false, true, false, false, false),
            cells.map { it.isBold },
        )
        assertEquals(listOf(" ", " ", " ", " ", "x"), plain("\tx").map { it.symbol })
    }

    @Test
    fun lineHasAMaximumOf512Cells() {
        assertEquals(512, StyledLine.MAX_LINE_CELLS)
        assertEquals(512, plain("x".repeat(600)).size)
        assertEquals(512, plain("x".repeat(511) + "\tyz").size)
        assertEquals(512, plain("\uD83D\uDE00".repeat(600)).size)

        val rows = layoutPaneRows(listOf(plain("x".repeat(600))), width = 100, height = 10)
        assertEquals(listOf(100, 100, 100, 100, 100, 12), rows.rows.map { it.size })
    }
}
