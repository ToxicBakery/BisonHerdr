package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalClipboardTest {

    private fun shortcut(
        key: Key,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
        selection: Boolean = false,
    ): TerminalClipboardShortcut? = terminalClipboardShortcut(key, ctrl, shift, alt, selection)

    @Test
    fun aPasteKeepsItsTextItsTabsAndItsLines() {
        assertEquals("a\tb\nc\nd\n", terminalPasteText("a\tb\r\nc\rd\n"))
        assertEquals("é 一 🙂", terminalPasteText("é 一 🙂"))
    }

    @Test
    fun aPasteCannotEndTheBracketedPasteOfThePane() {
        assertEquals("echo [201~\nrm x", terminalPasteText("echo \u001b[201~\nrm\u0003 x\u0000\u009b"))
        assertEquals("", terminalPasteText("\u001b\u0007"))
    }

    @Test
    fun thePasteKeysPasteWithAndWithoutASelection() {
        for (selection in listOf(true, false)) {
            assertEquals(TerminalClipboardShortcut.Paste, shortcut(Key.V, ctrl = true, selection = selection))
            assertEquals(TerminalClipboardShortcut.Paste, shortcut(Key.V, ctrl = true, shift = true, selection = selection))
            assertEquals(TerminalClipboardShortcut.Paste, shortcut(Key.Insert, shift = true, selection = selection))
            assertEquals(TerminalClipboardShortcut.Paste, shortcut(Key.Paste, selection = selection))
        }
    }

    @Test
    fun theCopyKeysCopyOnlyDuringASelection() {
        val copy = TerminalClipboardShortcut.Copy
        assertEquals(copy, shortcut(Key.C, ctrl = true, selection = true))
        assertEquals(copy, shortcut(Key.C, ctrl = true, shift = true, selection = true))
        assertEquals(copy, shortcut(Key.Insert, ctrl = true, selection = true))
        assertEquals(copy, shortcut(Key.Copy, selection = true))

        assertNull(shortcut(Key.C, ctrl = true))
        assertNull(shortcut(Key.Insert, ctrl = true))
        assertNull(shortcut(Key.Copy))
    }

    @Test
    fun ctrlShiftCNeverGoesToTheTerminal() {
        // Herdr sends Ctrl+Shift+C as Ctrl+C, which stops the program of the pane.
        assertEquals(TerminalClipboardShortcut.Copy, shortcut(Key.C, ctrl = true, shift = true))
    }

    @Test
    fun escapeClosesASelectionAndGoesToTheTerminalWithoutOne() {
        assertEquals(TerminalClipboardShortcut.CloseSelection, shortcut(Key.Escape, selection = true))
        assertNull(shortcut(Key.Escape))
    }

    @Test
    fun theOtherKeysGoToTheTerminal() {
        for (selection in listOf(true, false)) {
            assertNull(shortcut(Key.V, selection = selection))
            assertNull(shortcut(Key.C, shift = true, selection = selection))
            assertNull(shortcut(Key.Insert, selection = selection))
            assertNull(shortcut(Key.V, ctrl = true, alt = true, selection = selection))
        }
    }

    @Test
    fun aKeyboardTextWithMoreThanOneLineIsAPaste() {
        assertTrue(isKeyboardPaste("echo a\necho b"))
        assertTrue(isKeyboardPaste("echo a\r\necho b\n"))

        assertFalse(isKeyboardPaste("echo a"))
        assertFalse(isKeyboardPaste("echo a\n"))
        assertFalse(isKeyboardPaste("\n"))
        assertFalse(isKeyboardPaste(""))
    }
}
