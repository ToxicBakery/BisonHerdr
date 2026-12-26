package com.toxicbakery.app.bison.common.platform

import android.os.Build
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import com.toxicbakery.app.bison.common.terminal.KeyboardTextChange
import com.toxicbakery.app.bison.common.terminal.KeyboardTextModel

@Composable
internal actual fun TerminalInputMethod(content: @Composable () -> Unit) {
    InterceptPlatformTextInput(interceptor = terminalInputInterceptor, content = content)
}

/** One instance for the process: a new instance restarts the input session that is active. */
private val terminalInputInterceptor = PlatformTextInputInterceptor { request, nextHandler ->
    nextHandler.startInputMethod(TerminalInputMethodRequest(request))
}

private class TerminalInputMethodRequest(
    private val request: PlatformTextInputMethodRequest,
) : PlatformTextInputMethodRequest {

    override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
        val connection = request.createInputConnection(outAttributes)
        outAttributes.inputType = TERMINAL_INPUT_TYPE
        return TerminalInputConnection(connection)
    }
}

/**
 * Text of a visible password, with no suggestions.
 *
 * The two values are necessary. With `TYPE_TEXT_FLAG_NO_SUGGESTIONS` alone, Gboard shows suggestions, and it changes
 * two spaces to a full stop. Termux uses the two values together for the Samsung keyboard, which can keep the state
 * of a word (https://github.com/termux/termux-app/issues/686).
 *
 * `TYPE_TEXT_FLAG_MULTI_LINE` is the value that Compose gives to this text field. It has no effect on the action key.
 */
private const val TERMINAL_INPUT_TYPE: Int = InputType.TYPE_CLASS_TEXT or
    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
    InputType.TYPE_TEXT_FLAG_MULTI_LINE

/**
 * Sends each edit of the keyboard to the text field of the terminal as single Backspace edits and new text.
 *
 * The text field sees only the result of a batch edit, and it does not have the text of the word. Thus it cannot see
 * how many characters the keyboard deleted. For this reason, this connection sends no batch and no composition to the
 * text field.
 */
private class TerminalInputConnection(target: InputConnection) : InputConnectionWrapper(target, false) {

    private val model = KeyboardTextModel()

    override fun beginBatchEdit(): Boolean = true

    override fun endBatchEdit(): Boolean = false

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
        text == null || send(model.commit(text.toString()))

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        commitText(text, newCursorPosition)

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        text == null || send(model.compose(text.toString()))

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun setComposingText(
        text: CharSequence,
        newCursorPosition: Int,
        textAttribute: TextAttribute?,
    ): Boolean = setComposingText(text, newCursorPosition)

    override fun finishComposingText(): Boolean {
        model.finish()
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        send(model.deleteBefore(beforeLength))

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        send(model.deleteCharactersBefore(beforeLength))

    override fun sendKeyEvent(event: KeyEvent?): Boolean {
        model.reset()
        return super.sendKeyEvent(event)
    }

    override fun performEditorAction(editorAction: Int): Boolean {
        model.reset()
        return super.performEditorAction(editorAction)
    }

    private fun send(change: KeyboardTextChange): Boolean {
        repeat(change.backspaces) { super.deleteSurroundingText(1, 0) }
        if (change.text.isNotEmpty()) super.commitText(change.text, 1)
        return true
    }
}
