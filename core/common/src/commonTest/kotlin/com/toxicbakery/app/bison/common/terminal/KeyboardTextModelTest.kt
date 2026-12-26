package com.toxicbakery.app.bison.common.terminal

import kotlin.test.Test
import kotlin.test.assertEquals

class KeyboardTextModelTest {

    /** A host that keeps the text of one line. One Backspace deletes one character, like a shell. */
    private class HostLine {
        var text = ""
            private set

        fun apply(change: KeyboardTextChange) {
            repeat(change.backspaces) {
                text = text.dropLast(if (text.lastOrNull()?.isLowSurrogate() == true) 2 else 1)
            }
            text += change.text
        }
    }

    private val model = KeyboardTextModel()
    private val host = HostLine()

    @Test
    fun committedCharactersGoOutUnchanged() {
        "ls -la".forEach { char ->
            assertEquals(KeyboardTextChange(backspaces = 0, text = char.toString()), model.commit(char.toString()))
        }
    }

    @Test
    fun aComposedWordArrivesOneTime() {
        listOf("h", "he", "hel", "hell", "hello").forEach { host.apply(model.compose(it)) }
        host.apply(model.commit("hello"))
        host.apply(model.commit(" "))
        assertEquals("hello ", host.text)
    }

    @Test
    fun eachStepOfACompositionSendsOnlyTheNewCharacter() {
        val _ = model.compose("he")
        assertEquals(KeyboardTextChange(backspaces = 0, text = "l"), model.compose("hel"))
    }

    @Test
    fun aBackspaceInACompositionDeletesOneCharacter() {
        val _ = model.compose("hel")
        assertEquals(KeyboardTextChange(backspaces = 1, text = ""), model.compose("he"))
    }

    @Test
    fun aCorrectionOfACompositionReplacesTheWord() {
        host.apply(model.compose("dont"))
        host.apply(model.commit("don't "))
        assertEquals("don't ", host.text)
    }

    @Test
    fun aCorrectionThatDeletesTheCommittedWordReplacesTheWord() {
        "dont".forEach { host.apply(model.commit(it.toString())) }
        host.apply(model.deleteBefore(4))
        host.apply(model.commit("don't "))
        assertEquals("don't ", host.text)
    }

    @Test
    fun aDeleteOfTextThatTheModelDoesNotKnowSendsOneBackspaceForEachUnit() {
        assertEquals(KeyboardTextChange(backspaces = 3, text = ""), model.deleteBefore(3))
    }

    @Test
    fun aSurrogatePairIsOneBackspace() {
        val _ = model.commit("a\uD83D\uDC4B")
        assertEquals(KeyboardTextChange(backspaces = 1, text = ""), model.deleteBefore(2))
        val _ = model.compose("\uD83D\uDC4B")
        assertEquals(KeyboardTextChange(backspaces = 1, text = "b"), model.compose("b"))
    }

    @Test
    fun aDeleteOfCharactersCountsASurrogatePairOneTime() {
        host.apply(model.commit("ab\uD83D\uDC4Bc"))
        val change = model.deleteCharactersBefore(2)
        assertEquals(KeyboardTextChange(backspaces = 2, text = ""), change)
        host.apply(change)
        host.apply(model.deleteBefore(1))
        assertEquals("a", host.text)
    }

    @Test
    fun aDeleteOfUnknownCharactersSendsOneBackspaceForEachCharacter() {
        assertEquals(KeyboardTextChange(backspaces = 2, text = ""), model.deleteCharactersBefore(2))
    }

    @Test
    fun aDeleteBeforeACompositionKeepsTheComposition() {
        host.apply(model.commit("ab"))
        host.apply(model.compose("cd"))
        host.apply(model.deleteBefore(1))
        assertEquals("acd", host.text)
        host.apply(model.compose("cde"))
        assertEquals("acde", host.text)
    }

    @Test
    fun aFinishedCompositionStays() {
        host.apply(model.compose("git"))
        model.finish()
        host.apply(model.commit(" "))
        host.apply(model.compose("status"))
        assertEquals("git status", host.text)
    }

    @Test
    fun afterAResetTheNextCompositionIsNewText() {
        val _ = model.compose("git")
        model.reset()
        assertEquals(KeyboardTextChange(backspaces = 0, text = "git"), model.compose("git"))
    }
}
