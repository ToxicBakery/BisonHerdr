package com.toxicbakery.app.bison.common.terminal

/** A change of the text that the host already has: first [backspaces] Backspace keys, and then [text]. */
internal data class KeyboardTextChange(val backspaces: Int, val text: String)

/**
 * Follows the text edits of a software keyboard, and gives the [KeyboardTextChange] that makes the host agree.
 *
 * A terminal sends each character at once, so it cannot take a character back. But a keyboard can change text that
 * it sent before: it composes a word in steps (`h`, `he`, `hel`), or it deletes a word and commits a different word.
 * The hidden text field of the terminal has no text for these edits. Without this class, the host gets the full word
 * again after each step.
 *
 * The terminal asks the keyboard for no composition and no correction, but a keyboard can ignore this.
 */
internal class KeyboardTextModel {

    /** The newest text that the keyboard committed. It is only the end of the text, see [MAX_COMMITTED_CHARS]. */
    private var committed = ""

    /** The word that the keyboard composes now. The host already has it. */
    private var composing = ""

    /** The keyboard replaces its composition with [text], and can change [text] later. */
    fun compose(text: String): KeyboardTextChange {
        val change = replaceComposing(text)
        composing = text
        return change
    }

    /** The keyboard replaces its composition with [text], and the composition ends. */
    fun commit(text: String): KeyboardTextChange {
        val change = replaceComposing(text)
        composing = text
        finish()
        return change
    }

    /** The composition ends, and its text stays. */
    fun finish() {
        committed = (committed + composing).takeLast(MAX_COMMITTED_CHARS)
        composing = ""
    }

    /**
     * The keyboard deletes [length] UTF-16 units before the composition. One Backspace deletes one character, so a
     * surrogate pair is one Backspace. The host deletes from the end, so the composition goes out again.
     */
    fun deleteBefore(length: Int): KeyboardTextChange {
        val deleted = committed.takeLast(length)
        committed = committed.dropLast(deleted.length)
        return KeyboardTextChange(
            backspaces = composing.characterCount() + deleted.characterCount() + (length - deleted.length),
            text = composing,
        )
    }

    /** The same as [deleteBefore], but [count] is a number of characters and not of UTF-16 units. */
    fun deleteCharactersBefore(count: Int): KeyboardTextChange {
        var length = 0
        repeat(count) {
            val isPair = committed.getOrNull(committed.lastIndex - length)?.isLowSurrogate() == true
            length += if (isPair) 2 else 1
        }
        return deleteBefore(length)
    }

    /** Forgets all text, for example after a key that moves the cursor or that ends the line. */
    fun reset() {
        committed = ""
        composing = ""
    }

    private fun replaceComposing(text: String): KeyboardTextChange {
        val kept = composing.commonPrefixWith(text).length
        return KeyboardTextChange(
            backspaces = composing.substring(kept).characterCount(),
            text = text.substring(kept),
        )
    }

    private fun String.characterCount(): Int = count { !it.isLowSurrogate() }

    private companion object {
        const val MAX_COMMITTED_CHARS = 256
    }
}
