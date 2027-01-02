package com.toxicbakery.app.bison.common.terminal

import androidx.compose.ui.input.key.Key
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalHardwareKeysTest {

    private val acute = '´'.code
    private val acuteKey = acute or Int.MIN_VALUE
    private val keyText = HardwareKeyText { accent, character ->
        when {
            accent == acute && character == 'e'.code -> 'é'.code
            accent == acute && character == acute -> acute
            else -> 0
        }
    }

    @Test
    fun aLetterKeyGivesItsLetter() {
        assertEquals("e", keyText.onKeyDown('e'.code))
        assertEquals(" ", keyText.onKeyDown(' '.code))
    }

    @Test
    fun anAccentWaitsForItsLetter() {
        assertNull(keyText.onKeyDown(acuteKey))
        assertEquals("é", keyText.onKeyDown('e'.code))
        assertEquals("e", keyText.onKeyDown('e'.code))
    }

    @Test
    fun anAccentTwoTimesGivesTheAccent() {
        assertNull(keyText.onKeyDown(acuteKey))
        assertEquals("´", keyText.onKeyDown(acuteKey))
    }

    @Test
    fun aLetterThatDoesNotTakeTheAccentStays() {
        assertNull(keyText.onKeyDown(acuteKey))
        assertEquals("k", keyText.onKeyDown('k'.code))
    }

    @Test
    fun aCharacterAboveTheBasicPlaneIsASurrogatePair() {
        assertTrue(HardwareKeyText.isText(0x1F44B))
        assertEquals("\uD83D\uDC4B", keyText.onKeyDown(0x1F44B))
    }

    @Test
    fun aKeyWithNoCharacterAndAControlCharacterAreNotText() {
        assertFalse(HardwareKeyText.isText(0))
        assertFalse(HardwareKeyText.isText('\n'.code))
        assertFalse(HardwareKeyText.isText('\t'.code))
        assertTrue(HardwareKeyText.isText('a'.code))
        assertTrue(HardwareKeyText.isText(acuteKey))
    }

    @Test
    fun onlyTheSpecialKeysHaveATerminalKey() {
        assertEquals(ClientKeyCode.Enter, terminalSpecialKey(Key.NumPadEnter))
        assertEquals(ClientKeyCode.Home, terminalSpecialKey(Key.MoveHome))
        val functionKeys = listOf(
            Key.F1 to ClientKeyCode.F1,
            Key.F2 to ClientKeyCode.F2,
            Key.F3 to ClientKeyCode.F3,
            Key.F4 to ClientKeyCode.F4,
            Key.F5 to ClientKeyCode.F5,
            Key.F6 to ClientKeyCode.F6,
            Key.F7 to ClientKeyCode.F7,
            Key.F8 to ClientKeyCode.F8,
            Key.F9 to ClientKeyCode.F9,
            Key.F10 to ClientKeyCode.F10,
            Key.F11 to ClientKeyCode.F11,
            Key.F12 to ClientKeyCode.F12,
        )
        for ((key, code) in functionKeys) {
            assertEquals(code, terminalSpecialKey(key))
        }
        assertNull(terminalSpecialKey(Key.A))
        assertNull(terminalSpecialKey(Key.Back))
    }

    @Test
    fun aKeyWithCtrlIsAChordAndAPlainKeyIsText() {
        assertTrue(isChord(0, HeldModifiers(ctrl = true)))
        assertTrue(isChord(0, HeldModifiers(ctrl = true, shift = true)))
        assertFalse(isChord('a'.code, HeldModifiers()))
        assertFalse(isChord('A'.code, HeldModifiers(shift = true)))
    }

    @Test
    fun aKeyWithAltIsAChordOnlyWhenItGivesNoText() {
        assertTrue(isChord(0, HeldModifiers(alt = true)))
        // A German keyboard gives "@" for AltGr and Q. Android can report AltGr as Ctrl and Alt.
        assertFalse(isChord('@'.code, HeldModifiers(alt = true)))
        assertFalse(isChord('@'.code, HeldModifiers(ctrl = true, alt = true)))
    }

    @Test
    fun aChordUsesTheCharacterOfTheKeyAndALatinLetterForADifferentAlphabet() {
        assertEquals("c", chordCharacter('c'.code, 'c'))
        // The key of the letter A on a French keyboard is at the position of Q.
        assertEquals("a", chordCharacter('a'.code, 'q'))
        assertEquals("[", chordCharacter('['.code, null))
        assertEquals("c", chordCharacter('с'.code, 'c'))
        assertEquals("´", chordCharacter(acuteKey, null))
        // The Ctrl key itself has no character.
        assertNull(chordCharacter(0, null))
    }

    @Test
    fun onlyALetterKeepsShiftInAChord() {
        val held = HeldModifiers(ctrl = true, shift = true)
        assertEquals(held, chordModifiers("C", held))
        assertEquals(HeldModifiers(ctrl = true), chordModifiers("_", held))
    }
}
