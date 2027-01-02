package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Immutable
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent

enum class TerminalModifierKey {
    Ctrl,
    Alt,
    Shift,
}

/**
 * State of a touch modifier key (`Ctrl`, `Alt`, `Shift`) in the Left Split-Thumb Cluster:
 * - [Off]: Modifier is inactive.
 * - [StickyOneShot]: Armed for the next key press only, then automatically resets to [Off].
 * - [Locked]: Locked active for all subsequent key presses until tapped again.
 */
enum class ModifierMode {
    Off,
    StickyOneShot,
    Locked,
    ;

    val isActive: Boolean
        get() = this != Off
}

/** The modifier keys that the user holds on a hardware keyboard during a key press. */
@Immutable
data class HeldModifiers(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
)

@Immutable
data class ModifierKeyState(
    val ctrl: ModifierMode = ModifierMode.Off,
    val alt: ModifierMode = ModifierMode.Off,
    val shift: ModifierMode = ModifierMode.Off,
    val lastCtrlTapMs: Long? = null,
    val lastAltTapMs: Long? = null,
    val lastShiftTapMs: Long? = null,
) {
    val hasActiveModifiers: Boolean
        get() = ctrl.isActive || alt.isActive || shift.isActive

    fun modeFor(key: TerminalModifierKey): ModifierMode = when (key) {
        TerminalModifierKey.Ctrl -> ctrl
        TerminalModifierKey.Alt -> alt
        TerminalModifierKey.Shift -> shift
    }

    /**
     * Handles a single tap on [key]:
     * - [ModifierMode.Off] -> [ModifierMode.StickyOneShot]
     * - [ModifierMode.StickyOneShot] or [ModifierMode.Locked] -> [ModifierMode.Off]
     */
    fun onSingleTap(key: TerminalModifierKey): ModifierKeyState {
        val next = when (modeFor(key)) {
            ModifierMode.Off -> ModifierMode.StickyOneShot
            ModifierMode.StickyOneShot, ModifierMode.Locked -> ModifierMode.Off
        }
        return withMode(key, next, tapTimestampMs = null)
    }

    /**
     * Handles a double-tap on [key], locking the modifier until tapped again.
     */
    fun onDoubleTap(key: TerminalModifierKey): ModifierKeyState {
        val next = when (modeFor(key)) {
            ModifierMode.Locked -> ModifierMode.Off
            ModifierMode.Off, ModifierMode.StickyOneShot -> ModifierMode.Locked
        }
        return withMode(key, next, tapTimestampMs = null)
    }

    /**
     * Handles a tap on [key] at [timestampMs]:
     * - Single tap from [ModifierMode.Off] arms [ModifierMode.StickyOneShot].
     * - Second tap within [doubleTapWindowMs] upgrades [ModifierMode.StickyOneShot] to [ModifierMode.Locked].
     * - Tap after [doubleTapWindowMs] or while [ModifierMode.Locked] releases to [ModifierMode.Off].
     */
    fun onTap(
        key: TerminalModifierKey,
        timestampMs: Long,
        doubleTapWindowMs: Long = DEFAULT_DOUBLE_TAP_WINDOW_MS,
    ): ModifierKeyState {
        val currentMode = modeFor(key)
        val lastTap = lastTapFor(key)
        val isRapidSecondTap = lastTap != null && (timestampMs - lastTap) in 0..doubleTapWindowMs
        val nextMode = when (currentMode) {
            ModifierMode.Off -> ModifierMode.StickyOneShot
            ModifierMode.StickyOneShot -> if (isRapidSecondTap) ModifierMode.Locked else ModifierMode.Off
            ModifierMode.Locked -> ModifierMode.Off
        }
        val recordedTimestamp = if (nextMode == ModifierMode.StickyOneShot) timestampMs else null
        return withMode(key, nextMode, recordedTimestamp)
    }

    /** Returns this state with the keys of [held] also active. It is only for one key press, so do not keep it. */
    fun with(held: HeldModifiers): ModifierKeyState = copy(
        ctrl = if (held.ctrl && !ctrl.isActive) ModifierMode.StickyOneShot else ctrl,
        alt = if (held.alt && !alt.isActive) ModifierMode.StickyOneShot else alt,
        shift = if (held.shift && !shift.isActive) ModifierMode.StickyOneShot else shift,
    )

    /**
     * Consumes any [ModifierMode.StickyOneShot] modifiers after a key or character is sent,
     * while preserving [ModifierMode.Locked] modifiers.
     */
    fun consumeOneShot(): ModifierKeyState = copy(
        ctrl = if (ctrl == ModifierMode.StickyOneShot) ModifierMode.Off else ctrl,
        alt = if (alt == ModifierMode.StickyOneShot) ModifierMode.Off else alt,
        shift = if (shift == ModifierMode.StickyOneShot) ModifierMode.Off else shift,
        lastCtrlTapMs = null,
        lastAltTapMs = null,
        lastShiftTapMs = null,
    )

    /** Returns a [ClientKeyEvent] for [code] with the active modifier keys of this state. */
    fun keyEvent(code: ClientKeyCode, character: String? = null): ClientKeyEvent = ClientKeyEvent(
        code = code,
        ctrl = ctrl.isActive,
        alt = alt.isActive,
        shift = shift.isActive,
        character = character,
    )

    /**
     * Returns a [ClientKeyEvent] for the character [character] with the active modifier keys of this state.
     *
     * Space, tab, and line breaks map to their named key codes. Other characters use [ClientKeyCode.Character] in
     * lower case.
     */
    fun keyEventForCharacter(character: String): ClientKeyEvent = when (character) {
        " " -> keyEvent(ClientKeyCode.Space)
        "\t" -> keyEvent(ClientKeyCode.Tab)
        "\r", "\n" -> keyEvent(ClientKeyCode.Enter)
        else -> keyEvent(ClientKeyCode.Character, character = character.lowercase())
    }

    /**
     * Formats [baseKey] (e.g. `"c"`, `"b"`, `"Tab"`, `"Up"`) into a Herdr key chord string
     * incorporating any active [ctrl], [alt], and [shift] modifiers.
     */
    fun formatKeyChord(baseKey: String): String {
        val normalizedBase = when {
            baseKey.startsWith("^") && baseKey.length == 2 -> {
                val letter = baseKey[1].lowercaseChar()
                return buildList {
                    add("ctrl")
                    if (alt.isActive) add("alt")
                    if (shift.isActive) add("shift")
                    add(letter.toString())
                }.joinToString("+")
            }
            // Herdr removes the spaces at the ends of a chord, so "ctrl+ " has no key. Thus the chord uses the Herdr
            // names "space" and "tab". Herdr 0.9.0 does not accept "ctrl++", so the chord uses "plus".
            baseKey == " " -> "space"
            baseKey == "\t" -> "tab"
            baseKey == "+" -> "plus"
            else -> baseKey
        }
        if (!hasActiveModifiers) return normalizedBase
        return buildList {
            if (ctrl.isActive) add("ctrl")
            if (alt.isActive) add("alt")
            if (shift.isActive) add("shift")
            add(normalizedBase.lowercase())
        }.joinToString("+")
    }

    private fun lastTapFor(key: TerminalModifierKey): Long? = when (key) {
        TerminalModifierKey.Ctrl -> lastCtrlTapMs
        TerminalModifierKey.Alt -> lastAltTapMs
        TerminalModifierKey.Shift -> lastShiftTapMs
    }

    private fun withMode(
        key: TerminalModifierKey,
        mode: ModifierMode,
        tapTimestampMs: Long?,
    ): ModifierKeyState = when (key) {
        TerminalModifierKey.Ctrl -> copy(ctrl = mode, lastCtrlTapMs = tapTimestampMs)
        TerminalModifierKey.Alt -> copy(alt = mode, lastAltTapMs = tapTimestampMs)
        TerminalModifierKey.Shift -> copy(shift = mode, lastShiftTapMs = tapTimestampMs)
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_WINDOW_MS: Long = 350L
    }
}
