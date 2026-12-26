package com.toxicbakery.app.bison.common.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import com.toxicbakery.app.bison.common.platform.plainTextClipEntry
import com.toxicbakery.app.bison.common.platform.plainTextOrNull
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.terminal_selection_clip_label
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Returns the clipboard text [text] as terminal input, or an empty text when nothing stays.
 *
 * Each line break becomes `\n`. The function removes the other control characters and keeps the tab. A control character
 * in a paste can end the bracketed paste early, and the shell then runs the remaining text as commands. The user cannot
 * see such a character on the page that the text came from.
 */
internal fun terminalPasteText(text: String): String =
    text.replace("\r\n", "\n")
        .replace('\r', '\n')
        .filter { it == '\n' || it == '\t' || !it.isISOControl() }

/**
 * Returns true when [text] from the software keyboard is a paste of more than one line, for example from the clipboard
 * of the keyboard. The keyboard sends typed text and pasted text in the same way. But a person types a line break as
 * one key, so typed text has no line break before other text. As typed text, a shell runs each line at once.
 */
internal fun isKeyboardPaste(text: String): Boolean =
    text.trimEnd('\n', '\r').any { it == '\n' || it == '\r' }

/** An action of the terminal clipboard that has a key combination. */
internal enum class TerminalClipboardShortcut { Copy, Paste, CloseSelection }

/**
 * Returns the clipboard action of a key press, or null when the key is not for the clipboard.
 *
 * The combinations are those of the desktop terminals: Ctrl+Shift+C or Ctrl+Insert copies, and Ctrl+Shift+V or
 * Shift+Insert pastes. Ctrl+V also pastes. Ctrl+C copies only during a selection. Without a selection, it is not for
 * the clipboard, because a shell uses it to stop a program. Ctrl+Shift+C is always for the clipboard: Herdr sends it as
 * Ctrl+C, so a copy with no selection would stop the program.
 */
internal fun terminalClipboardShortcut(
    key: Key,
    isCtrlPressed: Boolean,
    isShiftPressed: Boolean,
    isAltPressed: Boolean,
    hasSelection: Boolean,
): TerminalClipboardShortcut? = when {
    isAltPressed -> null
    key == Key.Escape && hasSelection -> TerminalClipboardShortcut.CloseSelection
    key == Key.Paste || (key == Key.V && isCtrlPressed) -> TerminalClipboardShortcut.Paste
    key == Key.Insert && isShiftPressed && !isCtrlPressed -> TerminalClipboardShortcut.Paste
    key == Key.C && isCtrlPressed && isShiftPressed -> TerminalClipboardShortcut.Copy
    !hasSelection -> null
    key == Key.Copy || (key == Key.C && isCtrlPressed) -> TerminalClipboardShortcut.Copy
    key == Key.Insert && isCtrlPressed && !isShiftPressed -> TerminalClipboardShortcut.Copy
    else -> null
}

/** Copies terminal text to the clipboard of the device, and pastes from it. */
internal class TerminalClipboard(
    private val clipboard: Clipboard,
    private val scope: CoroutineScope,
    private val clipLabel: String,
    private val onPaste: (text: String, paneId: String?) -> Unit,
) {
    /** Puts [text] on the clipboard. An empty text does not change the clipboard. */
    fun copy(text: String) {
        if (text.isEmpty()) return
        scope.launch { clipboard.setClipEntry(plainTextClipEntry(label = clipLabel, text = text)) }
    }

    /**
     * Reads the clipboard and gives its text to the pane [paneId], or to the pane with the focus when [paneId] is null.
     * A clipboard with no text does nothing.
     */
    fun paste(paneId: String?) {
        scope.launch {
            val text = clipboard.getClipEntry()?.plainTextOrNull()?.let(::terminalPasteText).orEmpty()
            if (text.isNotEmpty()) onPaste(text, paneId)
        }
    }
}

@Composable
internal fun rememberTerminalClipboard(onPaste: (text: String, paneId: String?) -> Unit): TerminalClipboard {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val clipLabel = stringResource(Res.string.terminal_selection_clip_label)
    val currentOnPaste by rememberUpdatedState(onPaste)
    return remember(clipboard, scope, clipLabel) {
        TerminalClipboard(
            clipboard = clipboard,
            scope = scope,
            clipLabel = clipLabel,
            onPaste = { text, paneId -> currentOnPaste(text, paneId) },
        )
    }
}
