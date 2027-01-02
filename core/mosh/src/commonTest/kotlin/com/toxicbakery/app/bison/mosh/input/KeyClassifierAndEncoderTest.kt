package com.toxicbakery.app.bison.mosh.input

import com.toxicbakery.app.bison.mosh.term.MouseEncoding
import com.toxicbakery.app.bison.mosh.term.MouseTracking
import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientKeyKind
import com.toxicbakery.app.bison.protocol.ClientMouseButton
import com.toxicbakery.app.bison.protocol.ClientMouseEvent
import com.toxicbakery.app.bison.protocol.ClientMouseKind
import com.toxicbakery.app.bison.protocol.ClientMousePosition
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KeyClassifierAndEncoderTest {

    private val paneId = "w1:p1"

    @Test
    fun classifiesPlainTextControlKeysAndNavigationKeysToMosh() {
        val text = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, ClientPaneInputEvent.TextCommit("hello")))
        assertContentEquals("hello".encodeToByteArray(), text.encoded.bytes)
        assertFalse(text.encoded.endsWithLoneEsc)
        assertFalse(text.encoded.isPaste)

        val enter = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Enter)))
        assertContentEquals(byteArrayOf('\r'.code.toByte()), enter.encoded.bytes)

        val backspace = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Backspace)))
        assertContentEquals(byteArrayOf(0x7F), backspace.encoded.bytes)

        val tab = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Tab)))
        assertContentEquals(byteArrayOf('\t'.code.toByte()), tab.encoded.bytes)

        val esc = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Escape)))
        assertContentEquals(byteArrayOf(0x1B), esc.encoded.bytes)
        assertTrue(esc.encoded.endsWithLoneEsc)

        val space = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Space)))
        assertContentEquals(byteArrayOf(' '.code.toByte()), space.encoded.bytes)

        val ctrlSpace = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, key(ClientKeyCode.Space, ctrl = true)))
        assertContentEquals(byteArrayOf(0x00), ctrlSpace.encoded.bytes)

        // Ctrl+A to Ctrl+Z (with Ctrl+B doubled by the 0x02 rule).
        for (letter in 'a'..'z') {
            val expectedByte = (letter.code - 'a'.code + 1).toByte()
            val classified = assertIs<InputClass.Mosh>(
                KeyClassifier.classify(paneId, key(ClientKeyCode.Character, ctrl = true, character = letter.toString())),
            )
            val expectedBytes = if (expectedByte == 0x02.toByte()) byteArrayOf(0x02, 0x02) else byteArrayOf(expectedByte)
            assertContentEquals(expectedBytes, classified.encoded.bytes, "ctrl+$letter")
        }

        // Ctrl+[ \ ] ^ _
        val punctuationCtrl = mapOf(
            "[" to (byteArrayOf(0x1B) to true),
            "\\" to (byteArrayOf(0x1C) to false),
            "]" to (byteArrayOf(0x1D) to false),
            "^" to (byteArrayOf(0x1E) to false),
            "_" to (byteArrayOf(0x1F) to false),
        )
        for ((ch, expected) in punctuationCtrl) {
            val classified = assertIs<InputClass.Mosh>(
                KeyClassifier.classify(paneId, key(ClientKeyCode.Character, ctrl = true, character = ch)),
            )
            assertContentEquals(expected.first, classified.encoded.bytes, "ctrl+$ch")
            assertEquals(expected.second, classified.encoded.endsWithLoneEsc, "ctrl+$ch lone esc")
        }

        // PageUp, PageDown, Delete, Insert, Home, End with and without modifiers stay on Mosh (D1).
        assertBytes("\u001b[5~", KeyClassifier.classify(paneId, key(ClientKeyCode.PageUp)))
        assertBytes("\u001b[6~", KeyClassifier.classify(paneId, key(ClientKeyCode.PageDown)))
        assertBytes("\u001b[3~", KeyClassifier.classify(paneId, key(ClientKeyCode.Delete)))
        assertBytes("\u001b[2~", KeyClassifier.classify(paneId, key(ClientKeyCode.Insert)))
        assertBytes("\u001b[5;5~", KeyClassifier.classify(paneId, key(ClientKeyCode.PageUp, ctrl = true)))
        assertBytes("\u001b[3;2~", KeyClassifier.classify(paneId, key(ClientKeyCode.Delete, shift = true)))
        assertBytes("\u001b[H", KeyClassifier.classify(paneId, key(ClientKeyCode.Home)))
        assertBytes("\u001b[F", KeyClassifier.classify(paneId, key(ClientKeyCode.End)))
        assertBytes("\u001b[1;5H", KeyClassifier.classify(paneId, key(ClientKeyCode.Home, ctrl = true)))
        assertBytes("\u001b[1;3F", KeyClassifier.classify(paneId, key(ClientKeyCode.End, alt = true)))
    }

    @Test
    fun classifiesArrowsFunctionKeysAndModifiedKeysToSshWithCsiFallback() {
        val up = assertIs<InputClass.SshKey>(KeyClassifier.classify(paneId, key(ClientKeyCode.Up)))
        assertEquals("Up", up.spec)
        assertContentEquals("\u001b[A".encodeToByteArray(), assertNotNull(up.fallback).bytes)

        val ctrlRight = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.Right, ctrl = true)),
        )
        assertEquals("ctrl+Right", ctrlRight.spec)
        assertContentEquals("\u001b[1;5C".encodeToByteArray(), assertNotNull(ctrlRight.fallback).bytes)

        val f5 = assertIs<InputClass.SshKey>(KeyClassifier.classify(paneId, key(ClientKeyCode.F5)))
        assertEquals("F5", f5.spec)
        assertContentEquals("\u001b[15~".encodeToByteArray(), assertNotNull(f5.fallback).bytes)

        val f1 = assertIs<InputClass.SshKey>(KeyClassifier.classify(paneId, key(ClientKeyCode.F1)))
        assertEquals("F1", f1.spec)
        assertContentEquals("\u001bOP".encodeToByteArray(), assertNotNull(f1.fallback).bytes)

        val shiftF1 = assertIs<InputClass.SshKey>(KeyClassifier.classify(paneId, key(ClientKeyCode.F1, shift = true)))
        assertEquals("shift+F1", shiftF1.spec)
        assertContentEquals("\u001b[1;2P".encodeToByteArray(), assertNotNull(shiftF1.fallback).bytes)

        val shiftTab = assertIs<InputClass.SshKey>(KeyClassifier.classify(paneId, key(ClientKeyCode.Tab, shift = true)))
        assertEquals("shift+Tab", shiftTab.spec)
        assertContentEquals("\u001b[Z".encodeToByteArray(), assertNotNull(shiftTab.fallback).bytes)

        val shiftEnter = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.Enter, shift = true)),
        )
        assertEquals("shift+Enter", shiftEnter.spec)

        val ctrlEnter = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.Enter, ctrl = true)),
        )
        assertEquals("ctrl+Enter", ctrlEnter.spec)

        val altX = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.Character, alt = true, character = "x")),
        )
        assertEquals("alt+x", altX.spec)
        assertContentEquals("\u001bx".encodeToByteArray(), assertNotNull(altX.fallback).bytes)

        val superA = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.Character, superKey = true, character = "a")),
        )
        assertEquals("super+a", superA.spec)

        // Release events are ignored.
        val release = KeyClassifier.classify(
            paneId,
            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up, kind = ClientKeyKind.Release)),
        )
        assertEquals(InputClass.Ignored, release)
    }

    @Test
    fun enforcesAttachPrefixDoublingOutsidePasteAndSkipsItInsidePasteAndDetach() {
        // Raw 0x02 in typed text doubles so "0x02 q" cannot detach.
        val text = assertIs<InputClass.Mosh>(
            KeyClassifier.classify(paneId, ClientPaneInputEvent.TextCommit("\u0002q")),
        )
        assertContentEquals(byteArrayOf(0x02, 0x02, 'q'.code.toByte()), text.encoded.bytes)

        // Alt+Ctrl+B in CSI fallback also doubles 0x02 (black-box fact 9: ESC 0x02 q).
        val altCtrlB = assertIs<InputClass.SshKey>(
            KeyClassifier.classify(paneId, key(ClientKeyCode.CharB, ctrl = true, alt = true)),
        )
        assertEquals("ctrl+alt+b", altCtrlB.spec)
        assertContentEquals(byteArrayOf(0x1B, 0x02, 0x02), assertNotNull(altCtrlB.fallback).bytes)

        // Inside a complete bracketed paste, 0x02 is NOT doubled, and ESC [201~ is stripped (including nested).
        val nestedEndMarker = "a\u001b[\u001b[201~201~\u0002q"
        val paste = assertIs<InputClass.Mosh>(
            KeyClassifier.classify(paneId, ClientPaneInputEvent.Paste(nestedEndMarker)),
        )
        assertTrue(paste.encoded.isPaste)
        assertContentEquals("\u001b[200~a\u0002q\u001b[201~".encodeToByteArray(), paste.encoded.bytes)

        // Detach skips the 0x02 rule and sends raw 0x02 q.
        val detach = MoshKeyEncoder.encodeDetach()
        assertTrue(detach.isDetach)
        assertContentEquals(byteArrayOf(0x02, 'q'.code.toByte()), detach.bytes)
    }

    @Test
    fun enforcesPasteThresholdsAndRequestByteLimit() {
        val exactMoshLimit = "a".repeat(KeyClassifier.MAX_MOSH_PASTE_BYTES)
        assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, ClientPaneInputEvent.Paste(exactMoshLimit)))

        val overMoshLimit = "a".repeat(KeyClassifier.MAX_MOSH_PASTE_BYTES + 1)
        val sshPaste = assertIs<InputClass.SshLargePaste>(
            KeyClassifier.classify(paneId, ClientPaneInputEvent.Paste(overMoshLimit)),
        )
        assertEquals(overMoshLimit, sshPaste.text)
        assertTrue(sshPaste.requestBytes <= HerdrLimits.MAX_REQUEST_BYTES)

        // Many escaped characters push a 1,000,000-byte text over MAX_REQUEST_BYTES (black-box fact 18).
        val escapedHeavy = "\t\"\\".repeat(350_000)
        val refused = assertIs<InputClass.RefusedPaste>(
            KeyClassifier.classify(paneId, ClientPaneInputEvent.Paste(escapedHeavy)),
        )
        assertTrue(refused.requestBytes > HerdrLimits.MAX_REQUEST_BYTES)
    }

    @Test
    fun encodesSgrMouseEventsOnlyWhenMouseModeAnd1006AreActive() {
        val click = ClientPaneInputEvent.Mouse(
            ClientMouseEvent(
                kind = ClientMouseKind.Down,
                button = ClientMouseButton.Left,
                position = ClientMousePosition(col = 9u, row = 4u),
                ctrl = true,
            ),
        )
        // Disabled by default.
        assertEquals(InputClass.Ignored, KeyClassifier.classify(paneId, click, ScreenModes()))
        // Enabled without ?1006 stays ignored.
        assertEquals(
            InputClass.Ignored,
            KeyClassifier.classify(paneId, click, ScreenModes(mouseTracking = MouseTracking.Normal)),
        )
        // Enabled with ?1006 produces SGR sequence (1-based coordinates 10;5, ctrl=+16).
        val sgrModes = ScreenModes(mouseTracking = MouseTracking.Normal, mouseEncoding = MouseEncoding.Sgr)
        val encoded = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, click, sgrModes))
        assertContentEquals("\u001b[<16;10;5M".encodeToByteArray(), encoded.encoded.bytes)

        val release = ClientPaneInputEvent.Mouse(
            ClientMouseEvent(
                kind = ClientMouseKind.Up,
                button = ClientMouseButton.Left,
                position = ClientMousePosition(col = 9u, row = 4u),
            ),
        )
        val encodedUp = assertIs<InputClass.Mosh>(KeyClassifier.classify(paneId, release, sgrModes))
        assertContentEquals("\u001b[<0;10;5m".encodeToByteArray(), encodedUp.encoded.bytes)

        val wheel = MoshKeyEncoder.encodeWheelScroll(up = true, col = 2, row = 3, steps = 2)
        assertContentEquals("\u001b[<64;3;4M\u001b[<64;3;4M".encodeToByteArray(), wheel.bytes)
    }

    private fun key(
        code: ClientKeyCode,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        superKey: Boolean = false,
        character: String? = null,
    ): ClientPaneInputEvent.Key = ClientPaneInputEvent.Key(
        ClientKeyEvent(
            code = code,
            ctrl = ctrl,
            alt = alt,
            shift = shift,
            superKey = superKey,
            character = character,
        ),
    )

    private fun assertBytes(expected: String, actual: InputClass) {
        val mosh = assertIs<InputClass.Mosh>(actual)
        assertContentEquals(expected.encodeToByteArray(), mosh.encoded.bytes)
    }
}
