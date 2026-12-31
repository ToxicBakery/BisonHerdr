package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.toxicbakery.app.bison.common.screen.workspace.TerminalBarLayout
import com.toxicbakery.app.bison.common.screen.workspace.TerminalComposerLayout
import com.toxicbakery.app.bison.common.terminal.ModifierKeyState
import com.toxicbakery.app.bison.common.theme.BisonTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Focus tests for [SplitThumbBottomBar] and [PromptComposer]. */
@OptIn(ExperimentalTestApi::class)
class PromptComposerFocusTest {

    @Test
    fun tappingPromptPillExpandsComposerAndFocusesTextField() = runComposeUiTest {
        val keyboardController = RecordingSoftwareKeyboardController()

        setContent {
            var composerExpanded by remember { mutableStateOf(false) }
            var draft by remember { mutableStateOf("") }
            var target by remember { mutableStateOf<PromptTarget>(PromptTarget.FocusedPane) }

            BisonTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboardController) {
                    Column {
                        SplitThumbBottomBar(
                            layout = TerminalBarLayout.SplitRow,
                            isDense = false,
                            modifierKeyState = ModifierKeyState(),
                            leftThumbKeys = listOf("Esc", "Tab", "Ctrl"),
                            focusedPaneAgent = null,
                            composerExpanded = composerExpanded,
                            composerDraft = draft,
                            onSingleTapModifier = {},
                            onDoubleTapModifier = {},
                            onQuickKeyPress = {},
                            onArrowKeyPress = {},
                            onEnterPress = {},
                            onApproveFocusedAgent = {},
                            onRejectFocusedAgent = {},
                            onComposerExpandedChange = { composerExpanded = it },
                        )
                        if (composerExpanded) {
                            PromptComposer(
                                layout = TerminalComposerLayout.Card,
                                isCompactWidth = false,
                                draft = draft,
                                target = target,
                                availableAgents = emptyList(),
                                queuedPromptCount = 0,
                                isFocusedAgentBlocked = false,
                                onDraftChange = { draft = it },
                                onTargetChange = { target = it },
                                onSubmit = { composerExpanded = false },
                                onClose = { composerExpanded = false },
                                onApproveFocusedAgent = {},
                                onRejectFocusedAgent = {},
                            )
                        }
                    }
                }
            }
        }

        onNodeWithTag("expandedPromptComposerCard").assertDoesNotExist()
        assertEquals(0, keyboardController.showCount)

        onNodeWithTag("centerPromptComposerPill").performClick()
        waitForIdle()

        onNodeWithTag("expandedPromptComposerCard").assertExists()
        onNodeWithTag("promptComposerTextField").assertExists().assertIsFocused()
        assertEquals(1, keyboardController.showCount)
    }

    @Test
    fun inlineComposerLayoutFocusesTextFieldAndOpensKeyboard() = runComposeUiTest {
        val keyboardController = RecordingSoftwareKeyboardController()

        setContent {
            var draft by remember { mutableStateOf("") }
            var target by remember { mutableStateOf<PromptTarget>(PromptTarget.FocusedPane) }

            BisonTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboardController) {
                    PromptComposer(
                        layout = TerminalComposerLayout.InlineRow,
                        isCompactWidth = true,
                        draft = draft,
                        target = target,
                        availableAgents = emptyList(),
                        queuedPromptCount = 0,
                        isFocusedAgentBlocked = false,
                        onDraftChange = { draft = it },
                        onTargetChange = { target = it },
                        onSubmit = {},
                        onClose = {},
                        onApproveFocusedAgent = {},
                        onRejectFocusedAgent = {},
                    )
                }
            }
        }

        waitForIdle()

        onNodeWithTag("expandedPromptComposerCard").assertExists()
        onNodeWithTag("promptComposerTextField").assertExists().assertIsFocused()
        assertEquals(1, keyboardController.showCount)
    }

    @Test
    fun reopeningComposerAfterCloseFocusesTextFieldAgain() = runComposeUiTest {
        val keyboardController = RecordingSoftwareKeyboardController()

        setContent {
            var composerExpanded by remember { mutableStateOf(false) }
            var draft by remember { mutableStateOf("") }
            var target by remember { mutableStateOf<PromptTarget>(PromptTarget.FocusedPane) }

            BisonTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboardController) {
                    Column {
                        SplitThumbBottomBar(
                            layout = TerminalBarLayout.TwoRows,
                            isDense = false,
                            modifierKeyState = ModifierKeyState(),
                            leftThumbKeys = listOf("Esc", "Tab"),
                            focusedPaneAgent = null,
                            composerExpanded = composerExpanded,
                            composerDraft = draft,
                            onSingleTapModifier = {},
                            onDoubleTapModifier = {},
                            onQuickKeyPress = {},
                            onArrowKeyPress = {},
                            onEnterPress = {},
                            onApproveFocusedAgent = {},
                            onRejectFocusedAgent = {},
                            onComposerExpandedChange = { composerExpanded = it },
                        )
                        if (composerExpanded) {
                            PromptComposer(
                                layout = TerminalComposerLayout.Card,
                                isCompactWidth = true,
                                draft = draft,
                                target = target,
                                availableAgents = emptyList(),
                                queuedPromptCount = 0,
                                isFocusedAgentBlocked = false,
                                onDraftChange = { draft = it },
                                onTargetChange = { target = it },
                                onSubmit = { composerExpanded = false },
                                onClose = { composerExpanded = false },
                                onApproveFocusedAgent = {},
                                onRejectFocusedAgent = {},
                            )
                        }
                    }
                }
            }
        }

        onNodeWithTag("centerPromptComposerPill").performClick()
        waitForIdle()
        onNodeWithTag("promptComposerTextField").assertIsFocused()
        assertEquals(1, keyboardController.showCount)

        onNodeWithTag("centerPromptComposerPill").performClick()
        waitForIdle()
        onNodeWithTag("expandedPromptComposerCard").assertDoesNotExist()

        onNodeWithTag("centerPromptComposerPill").performClick()
        waitForIdle()
        onNodeWithTag("promptComposerTextField").assertIsFocused()
        assertEquals(2, keyboardController.showCount)
    }

    private class RecordingSoftwareKeyboardController : SoftwareKeyboardController {
        var showCount: Int = 0
            private set

        override fun show() {
            showCount++
        }

        override fun hide() = Unit
    }
}
