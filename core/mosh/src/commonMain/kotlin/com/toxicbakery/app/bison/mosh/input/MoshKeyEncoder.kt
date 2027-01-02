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

/**
 * Encoded bytes ready for a Mosh user stream, with metadata needed by the order barrier (decision 5).
 *
 * [endsWithLoneEsc] is true when the payload ends with a lone ESC (`0x1B`), so the order barrier waits 200 ms more
 * after the echo ack (decision 5, barrier step 3). [isPaste] is true for a bracketed paste (`CSI 200~ ... CSI 201~`),
 * which also waits 200 ms more after the echo ack. [isDetach] is true for the raw attach detach bytes `0x02 q`.
 */
class MoshEncodedInput(
    val bytes: ByteArray,
    val endsWithLoneEsc: Boolean = false,
    val isPaste: Boolean = false,
    val isDetach: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is MoshEncodedInput &&
            bytes.contentEquals(other.bytes) &&
            endsWithLoneEsc == other.endsWithLoneEsc &&
            isPaste == other.isPaste &&
            isDetach == other.isDetach

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + endsWithLoneEsc.hashCode()
        result = 31 * result + isPaste.hashCode()
        result = 31 * result + isDetach.hashCode()
        return result
    }

    override fun toString(): String =
        "MoshEncodedInput(size=${bytes.size}, endsWithLoneEsc=$endsWithLoneEsc, isPaste=$isPaste, isDetach=$isDetach)"
}

/**
 * Encodes Mosh-class input into raw terminal bytes for `herdr terminal attach` (decision 5).
 *
 * Outside a complete bracketed paste and outside a detach command, [escapeAttachPrefix] doubles every `0x02` byte.
 * Herdr `terminal attach` treats `0x02` as its detach prefix (`0x02 q`), and turns two `0x02` bytes into one `0x02`
 * for the pane (black-box fact 9). Inside a complete bracketed paste, Herdr skips the prefix rule.
 */
object MoshKeyEncoder {

    /** The detach prefix byte of `herdr terminal attach` (Ctrl+B). */
    const val ATTACH_PREFIX_BYTE: Byte = 0x02

    /** The ESC byte (`0x1B`). */
    const val ESC_BYTE: Byte = 0x1B

    /** Default lines moved by one mouse wheel event in Herdr (`ui.mouse_scroll_lines`). */
    const val DEFAULT_WHEEL_LINES: Int = 3

    private const val PASTE_START = "\u001b[200~"
    private const val PASTE_END = "\u001b[201~"
    private val DETACH_BYTES = byteArrayOf(ATTACH_PREFIX_BYTE, 'q'.code.toByte())
    private val CARRIAGE_RETURN_BYTES = byteArrayOf('\r'.code.toByte())
    private val BACKSPACE_BYTES = byteArrayOf(0x7F.toByte())
    private val TAB_BYTES = byteArrayOf('\t'.code.toByte())
    private val ESCAPE_BYTES = byteArrayOf(ESC_BYTE)
    private val SPACE_BYTES = byteArrayOf(' '.code.toByte())
    private val NUL_BYTES = byteArrayOf(0x00)

    /**
     * Doubles every `0x02` byte in [bytes] so `herdr terminal attach` forwards each `0x02` to the pane and cannot
     * interpret a following `q` as detach (decision 5, black-box fact 9).
     */
    fun escapeAttachPrefix(bytes: ByteArray): ByteArray {
        var extra = 0
        for (byte in bytes) {
            if (byte == ATTACH_PREFIX_BYTE) extra++
        }
        if (extra == 0) return bytes
        val escaped = ByteArray(bytes.size + extra)
        var out = 0
        for (byte in bytes) {
            escaped[out++] = byte
            if (byte == ATTACH_PREFIX_BYTE) {
                escaped[out++] = ATTACH_PREFIX_BYTE
            }
        }
        return escaped
    }

    /** Encodes keyboard [text] as UTF-8 bytes with the `0x02` attach-prefix rule applied. */
    fun encodeText(text: String): MoshEncodedInput {
        val raw = text.encodeToByteArray()
        return MoshEncodedInput(
            bytes = escapeAttachPrefix(raw),
            endsWithLoneEsc = raw.isNotEmpty() && raw.last() == ESC_BYTE,
            isPaste = false,
        )
    }

    /**
     * Encodes [text] as a complete bracketed paste (`CSI 200~` + sanitized text + `CSI 201~`).
     *
     * Removes every `ESC [201~` sequence from [text] first (repeating until none remain so nested markers cannot
     * reform). Does not double `0x02` inside a complete paste (decision 5, black-box fact 9).
     */
    fun encodePaste(text: String): MoshEncodedInput {
        var sanitized = text
        while (sanitized.contains(PASTE_END)) {
            sanitized = sanitized.replace(PASTE_END, "")
        }
        val wrapped = buildString(PASTE_START.length + sanitized.length + PASTE_END.length) {
            append(PASTE_START)
            append(sanitized)
            append(PASTE_END)
        }
        return MoshEncodedInput(
            bytes = wrapped.encodeToByteArray(),
            endsWithLoneEsc = false,
            isPaste = true,
        )
    }

    /** Returns the raw detach sequence `0x02 q`, which skips the `0x02` rule (decision 5). */
    fun encodeDetach(): MoshEncodedInput = MoshEncodedInput(
        bytes = DETACH_BYTES.copyOf(),
        endsWithLoneEsc = false,
        isPaste = false,
        isDetach = true,
    )

    /** Returns the carriage return state (`\r`) sent after a composer paste (decision 5, R2). */
    fun encodeComposerEnter(): MoshEncodedInput = MoshEncodedInput(
        bytes = CARRIAGE_RETURN_BYTES.copyOf(),
        endsWithLoneEsc = false,
        isPaste = false,
    )

    /**
     * Encodes a Mosh-class [event], or returns null when [event] belongs to the SSH class or is a release event.
     */
    fun encodeKey(event: ClientKeyEvent): MoshEncodedInput? {
        if (event.kind == ClientKeyKind.Release) return null
        val noMods = !event.ctrl && !event.alt && !event.shift && !event.superKey
        val ctrlOnly = event.ctrl && !event.alt && !event.shift && !event.superKey

        return when (event.code) {
            ClientKeyCode.Enter -> if (noMods) MoshEncodedInput(CARRIAGE_RETURN_BYTES.copyOf()) else null
            ClientKeyCode.Backspace -> if (noMods) MoshEncodedInput(BACKSPACE_BYTES.copyOf()) else null
            ClientKeyCode.Tab -> if (noMods) MoshEncodedInput(TAB_BYTES.copyOf()) else null
            ClientKeyCode.Escape -> if (noMods) {
                MoshEncodedInput(ESCAPE_BYTES.copyOf(), endsWithLoneEsc = true)
            } else {
                null
            }
            ClientKeyCode.Space -> when {
                noMods -> MoshEncodedInput(SPACE_BYTES.copyOf())
                ctrlOnly -> MoshEncodedInput(NUL_BYTES.copyOf())
                else -> null
            }
            ClientKeyCode.Insert -> MoshEncodedInput(csiTilde(2, event))
            ClientKeyCode.Delete -> MoshEncodedInput(csiTilde(3, event))
            ClientKeyCode.PageUp -> MoshEncodedInput(csiTilde(5, event))
            ClientKeyCode.PageDown -> MoshEncodedInput(csiTilde(6, event))
            ClientKeyCode.Home -> MoshEncodedInput(csiLetter('H', event))
            ClientKeyCode.End -> MoshEncodedInput(csiLetter('F', event))
            ClientKeyCode.Character,
            ClientKeyCode.CharC,
            ClientKeyCode.CharB,
            ClientKeyCode.CharD,
            ClientKeyCode.CharZ,
            ClientKeyCode.CharY,
            ClientKeyCode.CharN,
            -> encodeCharacterKey(event, noMods = noMods, ctrlOnly = ctrlOnly)
            ClientKeyCode.Up,
            ClientKeyCode.Down,
            ClientKeyCode.Left,
            ClientKeyCode.Right,
            ClientKeyCode.F1,
            ClientKeyCode.F2,
            ClientKeyCode.F3,
            ClientKeyCode.F4,
            ClientKeyCode.F5,
            ClientKeyCode.F6,
            ClientKeyCode.F7,
            ClientKeyCode.F8,
            ClientKeyCode.F9,
            ClientKeyCode.F10,
            ClientKeyCode.F11,
            ClientKeyCode.F12,
            -> null
        }
    }

    /**
     * Encodes an SGR mouse event (`?1006`) when [modes] has a mouse tracking mode and [MouseEncoding.Sgr] active.
     * Returns null when the screen modes do not accept this mouse event.
     */
    fun encodeMouse(event: ClientMouseEvent, modes: ScreenModes): MoshEncodedInput? {
        if (modes.mouseEncoding != MouseEncoding.Sgr) return null
        val tracking = modes.mouseTracking
        if (tracking == MouseTracking.Off) return null
        when (event.kind) {
            ClientMouseKind.Move -> if (tracking != MouseTracking.AnyMotion) return null
            ClientMouseKind.Drag -> if (tracking != MouseTracking.ButtonMotion && tracking != MouseTracking.AnyMotion) {
                return null
            }
            ClientMouseKind.Down,
            ClientMouseKind.Up,
            ClientMouseKind.ScrollUp,
            ClientMouseKind.ScrollDown,
            -> Unit
        }

        val buttonCode = when (event.button) {
            ClientMouseButton.Left -> 0
            ClientMouseButton.Middle -> 1
            ClientMouseButton.Right -> 2
            ClientMouseButton.None -> 3
        }
        val base = when (event.kind) {
            ClientMouseKind.Down, ClientMouseKind.Up -> buttonCode
            ClientMouseKind.Drag -> buttonCode + 32
            ClientMouseKind.Move -> 35
            ClientMouseKind.ScrollUp -> 64
            ClientMouseKind.ScrollDown -> 65
        }
        val modBits = (if (event.shift) 4 else 0) +
            (if (event.alt) 8 else 0) +
            (if (event.ctrl) 16 else 0)
        val cb = base + modBits
        val cx = event.position.col.toInt() + 1
        val cy = event.position.row.toInt() + 1
        val finalChar = if (event.kind == ClientMouseKind.Up) 'm' else 'M'
        val sequence = "\u001b[<$cb;$cx;$cy$finalChar"
        return MoshEncodedInput(sequence.encodeToByteArray())
    }

    /**
     * Encodes [steps] SGR mouse wheel events at 0-based cell position ([col], [row]).
     */
    fun encodeWheelScroll(up: Boolean, col: Int, row: Int, steps: Int = 1): MoshEncodedInput {
        val count = steps.coerceAtLeast(1)
        val cb = if (up) 64 else 65
        val cx = col.coerceAtLeast(0) + 1
        val cy = row.coerceAtLeast(0) + 1
        val single = "\u001b[<$cb;$cx;$cy" + "M"
        val sequence = if (count == 1) single else single.repeat(count)
        return MoshEncodedInput(sequence.encodeToByteArray())
    }

    internal fun xtermModifierParam(event: ClientKeyEvent): Int = 1 +
        (if (event.shift) 1 else 0) +
        (if (event.alt) 2 else 0) +
        (if (event.ctrl) 4 else 0) +
        (if (event.superKey) 8 else 0)

    internal fun csiTilde(number: Int, event: ClientKeyEvent): ByteArray {
        val mod = xtermModifierParam(event)
        val text = if (mod == 1) "\u001b[${number}~" else "\u001b[$number;${mod}~"
        return text.encodeToByteArray()
    }

    internal fun csiLetter(finalChar: Char, event: ClientKeyEvent): ByteArray {
        val mod = xtermModifierParam(event)
        val text = if (mod == 1) "\u001b[$finalChar" else "\u001b[1;$mod$finalChar"
        return text.encodeToByteArray()
    }

    private fun encodeCharacterKey(
        event: ClientKeyEvent,
        noMods: Boolean,
        ctrlOnly: Boolean,
    ): MoshEncodedInput? {
        val ch = event.resolvedCharacter ?: return null
        if (noMods) return encodeText(ch)
        if (!ctrlOnly) return null
        if (ch.length != 1) return null
        val c0 = ctrlC0Byte(ch[0]) ?: return null
        val raw = byteArrayOf(c0)
        return MoshEncodedInput(
            bytes = escapeAttachPrefix(raw),
            endsWithLoneEsc = c0 == ESC_BYTE,
            isPaste = false,
        )
    }

    /**
     * Maps the Mosh-class Ctrl characters (`A`-`Z`, `Space`, `[`, `\`, `]`, `^`, `_`) to their C0 byte, or returns
     * null for any other character (decision 5).
     */
    internal fun ctrlC0Byte(ch: Char): Byte? = when (ch) {
        in 'a'..'z' -> (ch.code - 'a'.code + 1).toByte()
        in 'A'..'Z' -> (ch.code - 'A'.code + 1).toByte()
        ' ' -> 0x00
        '[' -> 0x1B
        '\\' -> 0x1C
        ']' -> 0x1D
        '^' -> 0x1E
        '_' -> 0x1F
        else -> null
    }
}
