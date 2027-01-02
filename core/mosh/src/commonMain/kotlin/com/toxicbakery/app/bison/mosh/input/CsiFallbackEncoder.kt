package com.toxicbakery.app.bison.mosh.input

import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientKeyKind

/**
 * Encodes SSH-class keys in xterm normal-mode CSI / ESC form for best-effort delivery over Mosh when the SSH lane
 * is closed or stalled (decision 5, R5, R6, R8).
 *
 * Examples from decision 5:
 * - Up -> `CSI A`
 * - Ctrl+Right -> `CSI 1;5C`
 * - F5 -> `CSI 15~`
 * - Shift+Tab -> `CSI Z`
 * - Alt+x -> `ESC x`
 *
 * Applies [MoshKeyEncoder.escapeAttachPrefix] so that `0x02` (for example in `Alt+Ctrl+B`) is doubled outside a
 * paste and cannot detach `herdr terminal attach` (black-box fact 9).
 */
object CsiFallbackEncoder {

    /** Encodes [event] in xterm normal-mode bytes for Mosh delivery, or returns null when [event] has no bytes. */
    fun encode(event: ClientKeyEvent): MoshEncodedInput? {
        if (event.kind == ClientKeyKind.Release) return null
        // Delegate keys that already have a direct Mosh encoding.
        MoshKeyEncoder.encodeKey(event)?.let { return it }

        val raw = when (event.code) {
            ClientKeyCode.Up -> MoshKeyEncoder.csiLetter('A', event)
            ClientKeyCode.Down -> MoshKeyEncoder.csiLetter('B', event)
            ClientKeyCode.Right -> MoshKeyEncoder.csiLetter('C', event)
            ClientKeyCode.Left -> MoshKeyEncoder.csiLetter('D', event)
            ClientKeyCode.F1 -> encodeSs3FunctionKey('P', event)
            ClientKeyCode.F2 -> encodeSs3FunctionKey('Q', event)
            ClientKeyCode.F3 -> encodeSs3FunctionKey('R', event)
            ClientKeyCode.F4 -> encodeSs3FunctionKey('S', event)
            ClientKeyCode.F5 -> MoshKeyEncoder.csiTilde(15, event)
            ClientKeyCode.F6 -> MoshKeyEncoder.csiTilde(17, event)
            ClientKeyCode.F7 -> MoshKeyEncoder.csiTilde(18, event)
            ClientKeyCode.F8 -> MoshKeyEncoder.csiTilde(19, event)
            ClientKeyCode.F9 -> MoshKeyEncoder.csiTilde(20, event)
            ClientKeyCode.F10 -> MoshKeyEncoder.csiTilde(21, event)
            ClientKeyCode.F11 -> MoshKeyEncoder.csiTilde(23, event)
            ClientKeyCode.F12 -> MoshKeyEncoder.csiTilde(24, event)
            ClientKeyCode.Tab -> encodeModifiedTab(event)
            ClientKeyCode.Enter -> encodeModifiedEnter(event)
            ClientKeyCode.Backspace -> encodeModifiedBackspace(event)
            ClientKeyCode.Escape -> encodeModifiedEscape(event)
            ClientKeyCode.Space -> encodeModifiedSpace(event)
            ClientKeyCode.Character,
            ClientKeyCode.CharC,
            ClientKeyCode.CharB,
            ClientKeyCode.CharD,
            ClientKeyCode.CharZ,
            ClientKeyCode.CharY,
            ClientKeyCode.CharN,
            -> encodeModifiedCharacter(event)
            ClientKeyCode.Home,
            ClientKeyCode.End,
            ClientKeyCode.PageUp,
            ClientKeyCode.PageDown,
            ClientKeyCode.Delete,
            ClientKeyCode.Insert,
            -> null
        } ?: return null

        return MoshEncodedInput(
            bytes = MoshKeyEncoder.escapeAttachPrefix(raw),
            endsWithLoneEsc = raw.isNotEmpty() && raw.last() == MoshKeyEncoder.ESC_BYTE,
            isPaste = false,
        )
    }

    /**
     * Parses a legacy Herdr key chord string such as `"Up"`, `"ctrl+right"`, `"shift+tab"`, `"alt+x"`, or `"F5"`
     * and encodes it in xterm normal-mode bytes, or returns null when the chord cannot be parsed.
     */
    fun encodeChord(chord: String): MoshEncodedInput? {
        val parsed = parseChord(chord) ?: return null
        return encode(parsed)
    }

    private fun encodeSs3FunctionKey(finalChar: Char, event: ClientKeyEvent): ByteArray {
        val mod = MoshKeyEncoder.xtermModifierParam(event)
        val text = if (mod == 1) "\u001bO$finalChar" else "\u001b[1;$mod$finalChar"
        return text.encodeToByteArray()
    }

    private fun encodeModifiedTab(event: ClientKeyEvent): ByteArray = when {
        event.shift && event.alt -> "\u001b\u001b[Z".encodeToByteArray()
        event.shift -> "\u001b[Z".encodeToByteArray()
        event.alt -> byteArrayOf(MoshKeyEncoder.ESC_BYTE, '\t'.code.toByte())
        else -> byteArrayOf('\t'.code.toByte())
    }

    private fun encodeModifiedEnter(event: ClientKeyEvent): ByteArray =
        if (event.alt) {
            byteArrayOf(MoshKeyEncoder.ESC_BYTE, '\r'.code.toByte())
        } else {
            byteArrayOf('\r'.code.toByte())
        }

    private fun encodeModifiedBackspace(event: ClientKeyEvent): ByteArray {
        val base: Byte = if (event.ctrl) 0x08 else 0x7F
        return if (event.alt) byteArrayOf(MoshKeyEncoder.ESC_BYTE, base) else byteArrayOf(base)
    }

    private fun encodeModifiedEscape(event: ClientKeyEvent): ByteArray =
        if (event.alt) {
            byteArrayOf(MoshKeyEncoder.ESC_BYTE, MoshKeyEncoder.ESC_BYTE)
        } else {
            byteArrayOf(MoshKeyEncoder.ESC_BYTE)
        }

    private fun encodeModifiedSpace(event: ClientKeyEvent): ByteArray {
        val base: Byte = if (event.ctrl) 0x00 else ' '.code.toByte()
        return if (event.alt) byteArrayOf(MoshKeyEncoder.ESC_BYTE, base) else byteArrayOf(base)
    }

    private fun encodeModifiedCharacter(event: ClientKeyEvent): ByteArray? {
        val ch = event.resolvedCharacter ?: return null
        val payload = if (event.ctrl && ch.length == 1) {
            val c0 = MoshKeyEncoder.ctrlC0Byte(ch[0]) ?: when (ch[0]) {
                '@' -> 0x00.toByte()
                '?' -> 0x7F.toByte()
                else -> null
            }
            c0?.let { byteArrayOf(it) } ?: ch.encodeToByteArray()
        } else if (event.shift && ch.length == 1 && ch[0] in 'a'..'z') {
            ch[0].uppercaseChar().toString().encodeToByteArray()
        } else {
            ch.encodeToByteArray()
        }
        return if (event.alt) {
            ByteArray(payload.size + 1).also { combined ->
                combined[0] = MoshKeyEncoder.ESC_BYTE
                payload.copyInto(combined, destinationOffset = 1)
            }
        } else {
            payload
        }
    }

    private fun parseChord(rawChord: String): ClientKeyEvent? {
        val trimmed = rawChord.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals("c-c", ignoreCase = true)) {
            return ClientKeyEvent(code = ClientKeyCode.CharC, ctrl = true)
        }
        if (trimmed == "+") {
            return ClientKeyEvent(code = ClientKeyCode.Character, character = "+")
        }

        var ctrl = false
        var alt = false
        var shift = false
        var superKey = false
        var keyToken: String? = null

        for (part in trimmed.split('+')) {
            val token = part.trim()
            if (token.isEmpty()) return null
            when (token.lowercase()) {
                "ctrl", "control" -> ctrl = true
                "alt", "option", "meta" -> alt = true
                "shift" -> shift = true
                "super", "cmd", "command", "hyper" -> superKey = true
                else -> {
                    if (keyToken != null) return null
                    keyToken = token
                }
            }
        }

        val name = keyToken ?: return null
        val lower = name.lowercase()
        val mapped = NAMED_KEY_MAP[lower]
        if (mapped != null) {
            return ClientKeyEvent(
                code = mapped,
                ctrl = ctrl,
                alt = alt,
                shift = shift,
                superKey = superKey,
            )
        }
        val symbol = SYMBOL_KEY_MAP[lower]
        if (symbol != null) {
            return ClientKeyEvent(
                code = ClientKeyCode.Character,
                ctrl = ctrl,
                alt = alt,
                shift = shift,
                superKey = superKey,
                character = symbol,
            )
        }
        if (name.length == 1 || (name.length == 2 && name[0].isHighSurrogate() && name[1].isLowSurrogate())) {
            return ClientKeyEvent(
                code = ClientKeyCode.Character,
                ctrl = ctrl,
                alt = alt,
                shift = shift,
                superKey = superKey,
                character = name,
            )
        }
        return null
    }

    private val NAMED_KEY_MAP = mapOf(
        "enter" to ClientKeyCode.Enter,
        "return" to ClientKeyCode.Enter,
        "esc" to ClientKeyCode.Escape,
        "escape" to ClientKeyCode.Escape,
        "tab" to ClientKeyCode.Tab,
        "backspace" to ClientKeyCode.Backspace,
        "bs" to ClientKeyCode.Backspace,
        "space" to ClientKeyCode.Space,
        "up" to ClientKeyCode.Up,
        "down" to ClientKeyCode.Down,
        "left" to ClientKeyCode.Left,
        "right" to ClientKeyCode.Right,
        "home" to ClientKeyCode.Home,
        "end" to ClientKeyCode.End,
        "pageup" to ClientKeyCode.PageUp,
        "page_up" to ClientKeyCode.PageUp,
        "pagedown" to ClientKeyCode.PageDown,
        "page_down" to ClientKeyCode.PageDown,
        "delete" to ClientKeyCode.Delete,
        "insert" to ClientKeyCode.Insert,
        "f1" to ClientKeyCode.F1,
        "f2" to ClientKeyCode.F2,
        "f3" to ClientKeyCode.F3,
        "f4" to ClientKeyCode.F4,
        "f5" to ClientKeyCode.F5,
        "f6" to ClientKeyCode.F6,
        "f7" to ClientKeyCode.F7,
        "f8" to ClientKeyCode.F8,
        "f9" to ClientKeyCode.F9,
        "f10" to ClientKeyCode.F10,
        "f11" to ClientKeyCode.F11,
        "f12" to ClientKeyCode.F12,
    )

    private val SYMBOL_KEY_MAP = mapOf(
        "plus" to "+",
        "minus" to "-",
        "comma" to ",",
        "period" to ".",
        "slash" to "/",
        "backslash" to "\\",
        "quote" to "'",
        "double_quote" to "\"",
        "double-quote" to "\"",
        "semicolon" to ";",
        "colon" to ":",
        "percent" to "%",
        "ampersand" to "&",
        "backtick" to "`",
    )
}
