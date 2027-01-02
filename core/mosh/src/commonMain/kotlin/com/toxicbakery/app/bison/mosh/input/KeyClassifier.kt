package com.toxicbakery.app.bison.mosh.input

import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientKeyKind
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrLimits

/**
 * The transport classification of one [ClientPaneInputEvent] for a Mosh pane (decision 5).
 */
sealed interface InputClass {
    /** Goes directly into the Mosh user stream as encoded bytes. */
    data class Mosh(val encoded: MoshEncodedInput) : InputClass

    /** Goes over SSH `pane.send_keys` with [spec], with optional xterm CSI [fallback] bytes for Mosh. */
    data class SshKey(val spec: String, val fallback: MoshEncodedInput?) : InputClass

    /** A paste over 128 KiB and within [HerdrLimits.MAX_REQUEST_BYTES], sent over SSH `pane.send_input` (`keys: []`). */
    data class SshLargePaste(val text: String, val requestBytes: Int) : InputClass

    /** A paste whose JSON request line exceeds [HerdrLimits.MAX_REQUEST_BYTES], refused on all paths (R7). */
    data class RefusedPaste(val requestBytes: Int, val reason: String) : InputClass

    /** Produces no input on either path (for example empty text, key release, or disabled mouse mode). */
    data object Ignored : InputClass
}

/**
 * Classifies each [ClientPaneInputEvent] into Mosh, SSH key, SSH large paste, refused paste, or ignored (decision 5).
 *
 * Rules:
 * - Text, Enter, Backspace, Tab, Esc, plain Space, Ctrl+A..Z / Ctrl+Space / Ctrl+`[ \ ] ^ _`, PageUp, PageDown,
 *   Delete, Insert, Home, End (with or without modifiers), paste up to 128 KiB, and SGR mouse events (when a mouse
 *   mode and `?1006` are active) go over Mosh.
 * - Arrows, F1 to F12 (with or without modifiers), Shift+Tab, Shift+Enter, Ctrl+Enter, and any key with Alt, Super,
 *   or a Ctrl or Shift combination not in the Mosh rows go over SSH `pane.send_keys`.
 * - A paste whose JSON request line exceeds [HerdrLimits.MAX_REQUEST_BYTES] (1,048,576 bytes) is refused on both
 *   the Mosh path and the SSH path (R7).
 * - A paste whose UTF-8 text is over [MAX_MOSH_PASTE_BYTES] (128 KiB) and whose JSON request line fits within
 *   [HerdrLimits.MAX_REQUEST_BYTES] goes over SSH `pane.send_input` with `keys: []`.
 */
object KeyClassifier {

    /** The maximum UTF-8 byte length of a paste sent over Mosh (128 KiB, decision 5). */
    const val MAX_MOSH_PASTE_BYTES: Int = 128 * 1024

    /** Classifies [event] for [paneId] under the current Mosh screen [modes]. */
    fun classify(
        paneId: String,
        event: ClientPaneInputEvent,
        modes: ScreenModes = ScreenModes(),
    ): InputClass = when (event) {
        is ClientPaneInputEvent.TextCommit -> {
            if (event.text.isEmpty()) InputClass.Ignored else InputClass.Mosh(MoshKeyEncoder.encodeText(event.text))
        }

        is ClientPaneInputEvent.Paste -> classifyPaste(paneId, event.text)

        is ClientPaneInputEvent.Mouse -> {
            val encoded = MoshKeyEncoder.encodeMouse(event.event, modes)
            if (encoded != null) InputClass.Mosh(encoded) else InputClass.Ignored
        }

        is ClientPaneInputEvent.Key -> classifyKey(event.event)

        is ClientPaneInputEvent.KeyChord -> {
            val spec = event.chord.trim()
            if (spec.isEmpty()) {
                InputClass.Ignored
            } else {
                InputClass.SshKey(spec = spec, fallback = CsiFallbackEncoder.encodeChord(spec))
            }
        }
    }

    /** Classifies a paste of [text] to [paneId] under rule R7 and the 128 KiB Mosh threshold. */
    fun classifyPaste(paneId: String, text: String): InputClass {
        if (text.isEmpty()) return InputClass.Ignored
        val requestBytes = HerdrLimits.pasteRequestLineBytes(paneId, text)
        if (HerdrLimits.exceedsRequestLimit(requestBytes)) {
            return InputClass.RefusedPaste(
                requestBytes = requestBytes,
                reason = "The paste request has $requestBytes bytes, which exceeds ${HerdrLimits.MAX_REQUEST_BYTES} bytes.",
            )
        }
        val utf8Bytes = text.encodeToByteArray().size
        return if (utf8Bytes <= MAX_MOSH_PASTE_BYTES) {
            InputClass.Mosh(MoshKeyEncoder.encodePaste(text))
        } else {
            InputClass.SshLargePaste(text = text, requestBytes = requestBytes)
        }
    }

    /** Encodes a [ClientKeyEvent] into a Herdr `pane.send_keys` key name, or returns null when unsupported. */
    fun encodeHerdrKeySpec(event: ClientKeyEvent): String? {
        if (event.kind == ClientKeyKind.Release) return null
        val base = when (event.code) {
            ClientKeyCode.Enter -> "Enter"
            ClientKeyCode.Escape -> "Esc"
            ClientKeyCode.Tab -> "Tab"
            ClientKeyCode.Backspace -> "Backspace"
            ClientKeyCode.Space -> "Space"
            ClientKeyCode.Up -> "Up"
            ClientKeyCode.Down -> "Down"
            ClientKeyCode.Left -> "Left"
            ClientKeyCode.Right -> "Right"
            ClientKeyCode.F1 -> "F1"
            ClientKeyCode.F2 -> "F2"
            ClientKeyCode.F3 -> "F3"
            ClientKeyCode.F4 -> "F4"
            ClientKeyCode.F5 -> "F5"
            ClientKeyCode.F6 -> "F6"
            ClientKeyCode.F7 -> "F7"
            ClientKeyCode.F8 -> "F8"
            ClientKeyCode.F9 -> "F9"
            ClientKeyCode.F10 -> "F10"
            ClientKeyCode.F11 -> "F11"
            ClientKeyCode.F12 -> "F12"
            ClientKeyCode.CharC -> "c"
            ClientKeyCode.CharB -> "b"
            ClientKeyCode.CharD -> "d"
            ClientKeyCode.CharZ -> "z"
            ClientKeyCode.CharY -> "y"
            ClientKeyCode.CharN -> "n"
            ClientKeyCode.Character -> encodeCharacterBase(event.character) ?: return null
            ClientKeyCode.Home,
            ClientKeyCode.End,
            ClientKeyCode.PageUp,
            ClientKeyCode.PageDown,
            ClientKeyCode.Delete,
            ClientKeyCode.Insert,
            -> return null
        }
        return buildString {
            if (event.ctrl) append("ctrl+")
            if (event.alt) append("alt+")
            if (event.shift) append("shift+")
            if (event.superKey) append("super+")
            append(base)
        }
    }

    private fun classifyKey(event: ClientKeyEvent): InputClass {
        if (event.kind == ClientKeyKind.Release) return InputClass.Ignored
        val moshEncoded = MoshKeyEncoder.encodeKey(event)
        if (moshEncoded != null) return InputClass.Mosh(moshEncoded)
        val spec = encodeHerdrKeySpec(event) ?: return InputClass.Ignored
        return InputClass.SshKey(spec = spec, fallback = CsiFallbackEncoder.encode(event))
    }

    private fun encodeCharacterBase(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val isSingleCodePoint = raw.length == 1 ||
            (raw.length == 2 && raw[0].isHighSurrogate() && raw[1].isLowSurrogate())
        if (!isSingleCodePoint) return null
        return when (raw) {
            " " -> "Space"
            "\t" -> "Tab"
            "\r", "\n" -> "Enter"
            "+" -> "plus"
            else -> {
                val code = raw[0].code
                if (raw.length == 1 && (code < 0x20 || code in 0x7F..0x9F)) null else raw
            }
        }
    }
}
