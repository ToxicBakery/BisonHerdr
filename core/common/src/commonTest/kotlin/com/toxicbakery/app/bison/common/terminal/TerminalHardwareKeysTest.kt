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
        assertNull(terminalSpecialKey(Key.A))
        assertNull(terminalSpecialKey(Key.Back))
    }
}
