package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.AgentActionDelegateImpl
import com.toxicbakery.app.bison.common.screen.delegate.FederatedAgentItem
import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.workspace.NameTarget
import com.toxicbakery.app.bison.common.screen.workspace.TerminalOverlay
import com.toxicbakery.app.bison.common.screen.workspace.WorkspaceTerminalViewModel
import com.toxicbakery.app.bison.common.screen.workspace.WorkspaceTerminalViewModel.Event
import com.toxicbakery.app.bison.common.screen.workspace.composable.PromptTarget
import com.toxicbakery.app.bison.common.terminal.HeldModifiers
import com.toxicbakery.app.bison.common.terminal.TerminalModifierKey
import com.toxicbakery.app.bison.common.terminal.TerminalSelectionRange
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.MoshControlLaneState
import com.toxicbakery.app.bison.ssh.MoshMachineState
import com.toxicbakery.app.bison.ssh.MoshPaneState
import com.toxicbakery.app.bison.ssh.MoshPaneStatusMark
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.SemanticNotificationBus
import com.toxicbakery.app.bison.ssh.SshRequest
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.AppSettingsStore
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull

/** Tests the composer state of [WorkspaceTerminalViewModel], and the overlay that system Back closes. */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceTerminalViewModelTest {

    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val dispatcher = UnconfinedTestDispatcher(testScope.testScheduler)
    private val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
    private val requestManager = SshRequestManager()
    private val stateManager = SshStateManager()
    private val snapshotBus = EndpointSnapshotBus()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        appSettingsStore: AppSettingsStore? = null,
    ): WorkspaceTerminalViewModel = WorkspaceTerminalViewModel(
        machineId = WORKBOX,
        machineStore = machineStore,
        sshStateManager = stateManager,
        paneSurfaceBus = PaneSurfaceBus(),
        machineViewModelDelegate = MachineViewModelDelegateImpl(machineStore, requestManager, snapshotBus),
        agentActionDelegate = AgentActionDelegateImpl(requestManager, SemanticNotificationBus(), snapshotBus),
        appSettingsStore = appSettingsStore,
    )

    /** Returns a settings store in memory with the split-thumb bottom bar on or off. */
    private suspend fun settingsStore(splitThumbLayoutEnabled: Boolean): AppSettingsStore {
        val store = AppSettingsStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
        store.updateSettings { it.copy(splitThumbLayoutEnabled = splitThumbLayoutEnabled) }
        return store
    }

    /** Returns the next request, or null when no request comes in 1 s of test time. */
    private suspend fun nextRequest(): SshRequest? = withTimeoutOrNull(1_000) { requestManager.bus.first() }

    @Test
    fun theComposerStartsClosedWithNoTextAndTheFocusedPaneTarget() = testScope.runTest {
        val state = viewModel().state.value

        assertFalse(state.isComposerExpanded)
        assertEquals("", state.composerDraft)
        assertEquals(PromptTarget.FocusedPane, state.composerTarget)
    }

    @Test
    fun theComposerEventsChangeTheComposerState() = testScope.runTest {
        val viewModel = viewModel()
        val agent = PromptTarget.SpecificAgent(paneId = "w1:p2", agentName = "claude")

        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("Run the tests"))
        viewModel.onEvent(Event.SelectComposerTarget(agent))

        val state = viewModel.state.value
        assertTrue(state.isComposerExpanded)
        assertEquals("Run the tests", state.composerDraft)
        assertEquals(agent, state.composerTarget)
    }

    @Test
    fun aClosedComposerKeepsItsTextAndItsTarget() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("Not sent"))
        viewModel.onEvent(Event.SelectComposerTarget(PromptTarget.BroadcastAllPanes))

        viewModel.onEvent(Event.SetComposerExpanded(false))

        val state = viewModel.state.value
        assertFalse(state.isComposerExpanded)
        assertEquals("Not sent", state.composerDraft)
        assertEquals(PromptTarget.BroadcastAllPanes, state.composerTarget)
    }

    @Test
    fun aSubmitSendsTheTextWithNoSpaceAtTheEndsToTheTargetAndClosesTheComposer() = testScope.runTest {
        stateManager.markMachineConnected(WORKBOX, ActiveBackbone.SshEndpoint(rttMs = 10))
        val viewModel = viewModel()
        val agent = PromptTarget.SpecificAgent(paneId = "w1:p2", agentName = "claude")
        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("  Run the tests \n"))
        viewModel.onEvent(Event.SelectComposerTarget(agent))

        viewModel.onEvent(Event.SubmitComposerDraft)

        assertEquals(
            SshRequest.SubmitAgentPrompt(
                machineId = WORKBOX,
                paneId = "w1:p2",
                agentName = "claude",
                prompt = "Run the tests",
            ),
            nextRequest(),
        )
        val state = viewModel.state.value
        assertFalse(state.isComposerExpanded)
        assertEquals("", state.composerDraft)
        // The target stays for the next prompt.
        assertEquals(agent, state.composerTarget)
    }

    @Test
    fun aSubmitOfABlankTextSendsNothingAndKeepsTheComposerOpen() = testScope.runTest {
        stateManager.markMachineConnected(WORKBOX, ActiveBackbone.SshEndpoint(rttMs = 10))
        val viewModel = viewModel()
        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("  \n"))

        viewModel.onEvent(Event.SubmitComposerDraft)

        assertNull(nextRequest())
        val state = viewModel.state.value
        assertTrue(state.isComposerExpanded)
        assertEquals("  \n", state.composerDraft)
    }

    @Test
    fun aPasteGoesToOnePaneAsOnePasteAndClosesTheSelection() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.SelectionChanged(SELECTION))

        viewModel.onEvent(Event.PasteText("echo a\necho b", paneId = "w1:p2"))

        assertNull(viewModel.state.value.selectionRange)
        assertEquals(
            SshRequest.SendPaneInput(WORKBOX, "w1:p2", ClientPaneInputEvent.Paste("echo a\necho b")),
            nextRequest(),
        )
        assertNull(nextRequest())
    }

    @Test
    fun aPasteWithNoPaneGoesToThePaneWithTheFocus() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.PasteText("text"))
        viewModel.onEvent(Event.PasteText(""))

        assertEquals(
            SshRequest.SendPaneInput(WORKBOX, viewModel.focusedPaneId(), ClientPaneInputEvent.Paste("text")),
            nextRequest(),
        )
        assertNull(nextRequest())
    }

    @Test
    fun anInputToThePaneClosesTheSelection() = testScope.runTest {
        val viewModel = viewModel()
        val inputs = listOf(
            Event.TypeText("a"),
            Event.PressEnterKey,
            Event.PressSpecialKey(ClientKeyCode.Up),
            Event.PressKeyChord("a", HeldModifiers(ctrl = true)),
            Event.PressQuickKey("ESC"),
        )
        for (input in inputs) {
            viewModel.onEvent(Event.SelectionChanged(SELECTION))

            viewModel.onEvent(input)

            assertNull(viewModel.state.value.selectionRange, input.toString())
        }
    }

    @Test
    fun aChordOfTheHardwareKeyboardIsAKeyEventAndLeavesTheScreenKeysOff() = testScope.runTest {
        val viewModel = viewModel()
        val chords = mapOf(
            Event.PressKeyChord("c", HeldModifiers(ctrl = true)) to
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "c"),
            Event.PressKeyChord("b", HeldModifiers(alt = true, shift = true)) to
                ClientKeyEvent(code = ClientKeyCode.Character, alt = true, shift = true, character = "b"),
            Event.PressKeyChord(" ", HeldModifiers(ctrl = true)) to
                ClientKeyEvent(code = ClientKeyCode.Space, ctrl = true),
        )
        for ((event, key) in chords) {
            viewModel.onEvent(event)

            assertEquals(
                SshRequest.SendPaneInput(WORKBOX, viewModel.focusedPaneId(), ClientPaneInputEvent.Key(key)),
                nextRequest(),
            )
            assertFalse(viewModel.state.value.modifierKeyState.hasActiveModifiers)
        }
    }

    @Test
    fun aChordAlsoUsesTheScreenKeys() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.TapModifierWithTimestamp(TerminalModifierKey.Alt, timestampMs = 1_000))

        viewModel.onEvent(Event.PressKeyChord("a", HeldModifiers(ctrl = true)))

        assertEquals(
            SshRequest.SendPaneInput(
                WORKBOX,
                viewModel.focusedPaneId(),
                ClientPaneInputEvent.Key(
                    ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, alt = true, character = "a"),
                ),
            ),
            nextRequest(),
        )
        assertFalse(viewModel.state.value.modifierKeyState.hasActiveModifiers)
    }

    @Test
    fun eachDefaultKeyBarButtonSendsPaneInputWithoutModifiers() = testScope.runTest {
        val viewModel = viewModel()
        val paneId = viewModel.focusedPaneId()
        val buttons = listOf<Pair<Event, ClientPaneInputEvent>>(
            Event.PressQuickKey("Esc") to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Escape)),
            Event.PressQuickKey("Tab") to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Tab)),
            Event.PressQuickKey("^C") to ClientPaneInputEvent.Key(
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "c"),
            ),
            Event.PressQuickKey("^B") to ClientPaneInputEvent.Key(
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "b"),
            ),
            Event.PressQuickKey("/") to ClientPaneInputEvent.TextCommit("/"),
            Event.PressQuickKey("|") to ClientPaneInputEvent.TextCommit("|"),
            Event.PressArrowKey(ClientKeyCode.Left) to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Left)),
            Event.PressArrowKey(ClientKeyCode.Down) to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Down)),
            Event.PressArrowKey(ClientKeyCode.Up) to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
            Event.PressArrowKey(ClientKeyCode.Right) to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Right)),
            Event.PressEnterKey to ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
        )
        for ((event, expected) in buttons) {
            viewModel.onEvent(event)

            assertEquals(SshRequest.SendPaneInput(WORKBOX, paneId, expected), nextRequest(), event.toString())
        }
    }

    @Test
    fun eachDefaultKeyBarButtonWithModifiersSendsAKeyEventAndConsumesOneShot() = testScope.runTest {
        val viewModel = viewModel()
        val paneId = viewModel.focusedPaneId()
        val cases = listOf(
            Triple(
                listOf(TerminalModifierKey.Ctrl),
                Event.PressQuickKey("Esc"),
                ClientKeyEvent(code = ClientKeyCode.Escape, ctrl = true),
            ),
            Triple(
                listOf(TerminalModifierKey.Shift),
                Event.PressQuickKey("Tab"),
                ClientKeyEvent(code = ClientKeyCode.Tab, shift = true),
            ),
            Triple(
                listOf(TerminalModifierKey.Alt),
                Event.PressQuickKey("^C"),
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, alt = true, character = "c"),
            ),
            Triple(
                listOf(TerminalModifierKey.Shift),
                Event.PressQuickKey("^B"),
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, shift = true, character = "b"),
            ),
            Triple(
                listOf(TerminalModifierKey.Ctrl),
                Event.PressQuickKey("/"),
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "/"),
            ),
            Triple(
                listOf(TerminalModifierKey.Alt),
                Event.PressQuickKey("|"),
                ClientKeyEvent(code = ClientKeyCode.Character, alt = true, character = "|"),
            ),
            Triple(
                listOf(TerminalModifierKey.Ctrl, TerminalModifierKey.Alt),
                Event.PressArrowKey(ClientKeyCode.Right),
                ClientKeyEvent(code = ClientKeyCode.Right, ctrl = true, alt = true),
            ),
            Triple(
                listOf(TerminalModifierKey.Shift),
                Event.PressEnterKey,
                ClientKeyEvent(code = ClientKeyCode.Enter, shift = true),
            ),
        )
        for ((modifiers, event, expectedKey) in cases) {
            modifiers.forEach { viewModel.onEvent(Event.SingleTapModifier(it)) }

            viewModel.onEvent(event)

            assertEquals(
                SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.Key(expectedKey)),
                nextRequest(),
                "$modifiers + $event",
            )
            assertFalse(viewModel.state.value.modifierKeyState.hasActiveModifiers)
        }
    }

    @Test
    fun customQuickKeysMapNamedKeysCaretChordsAndModifiedSymbolsToKeyEvents() = testScope.runTest {
        val viewModel = viewModel()
        val paneId = viewModel.focusedPaneId()
        val namedButtons = listOf(
            "Space" to ClientKeyCode.Space,
            "Home" to ClientKeyCode.Home,
            "End" to ClientKeyCode.End,
            "PgUp" to ClientKeyCode.PageUp,
            "PgDn" to ClientKeyCode.PageDown,
            "Del" to ClientKeyCode.Delete,
            "Ins" to ClientKeyCode.Insert,
            "Enter" to ClientKeyCode.Enter,
            "Backspace" to ClientKeyCode.Backspace,
            "F1" to ClientKeyCode.F1,
            "F2" to ClientKeyCode.F2,
            "F3" to ClientKeyCode.F3,
            "F4" to ClientKeyCode.F4,
            "F5" to ClientKeyCode.F5,
            "F6" to ClientKeyCode.F6,
            "F7" to ClientKeyCode.F7,
            "F8" to ClientKeyCode.F8,
            "F9" to ClientKeyCode.F9,
            "F10" to ClientKeyCode.F10,
            "F11" to ClientKeyCode.F11,
            "F12" to ClientKeyCode.F12,
        )
        for ((label, code) in namedButtons) {
            viewModel.onEvent(Event.PressQuickKey(label))
            assertEquals(
                SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.Key(ClientKeyEvent(code = code))),
                nextRequest(),
                label,
            )

            viewModel.onEvent(Event.SingleTapModifier(TerminalModifierKey.Alt))
            viewModel.onEvent(Event.PressQuickKey(label))
            assertEquals(
                SshRequest.SendPaneInput(
                    WORKBOX,
                    paneId,
                    ClientPaneInputEvent.Key(ClientKeyEvent(code = code, alt = true)),
                ),
                nextRequest(),
                "Alt+$label",
            )
        }

        viewModel.onEvent(Event.PressQuickKey("^D"))
        assertEquals(
            SshRequest.SendPaneInput(
                WORKBOX,
                paneId,
                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "d")),
            ),
            nextRequest(),
        )

        viewModel.onEvent(Event.PressQuickKey("^ "))
        assertEquals(
            SshRequest.SendPaneInput(
                WORKBOX,
                paneId,
                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Space, ctrl = true)),
            ),
            nextRequest(),
        )

        viewModel.onEvent(Event.PressQuickKey("^"))
        assertEquals(
            SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.TextCommit("^")),
            nextRequest(),
        )

        viewModel.onEvent(Event.DoubleTapModifier(TerminalModifierKey.Ctrl))
        viewModel.onEvent(Event.PressQuickKey("^"))
        assertEquals(
            SshRequest.SendPaneInput(
                WORKBOX,
                paneId,
                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "^")),
            ),
            nextRequest(),
        )
        assertTrue(viewModel.state.value.modifierKeyState.ctrl.isActive)
    }

    @Test
    fun typedTextWithActiveModifiersSendsAKeyEvent() = testScope.runTest {
        val viewModel = viewModel()
        val paneId = viewModel.focusedPaneId()
        val cases = listOf(
            Triple(
                TerminalModifierKey.Ctrl,
                "a",
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "a"),
            ),
            Triple(
                TerminalModifierKey.Ctrl,
                "A",
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "a"),
            ),
            Triple(
                TerminalModifierKey.Ctrl,
                " ",
                ClientKeyEvent(code = ClientKeyCode.Space, ctrl = true),
            ),
            Triple(
                TerminalModifierKey.Shift,
                "\t",
                ClientKeyEvent(code = ClientKeyCode.Tab, shift = true),
            ),
            Triple(
                TerminalModifierKey.Ctrl,
                "+",
                ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, character = "+"),
            ),
            Triple(
                TerminalModifierKey.Shift,
                "\n",
                ClientKeyEvent(code = ClientKeyCode.Enter, shift = true),
            ),
        )
        for ((modifier, text, expectedKey) in cases) {
            viewModel.onEvent(Event.SingleTapModifier(modifier))

            viewModel.onEvent(Event.TypeText(text))

            assertEquals(
                SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.Key(expectedKey)),
                nextRequest(),
                "$modifier + $text",
            )
            assertFalse(viewModel.state.value.modifierKeyState.hasActiveModifiers)
        }

        // Plain text and multi-character text commits stay TextCommit.
        viewModel.onEvent(Event.TypeText("a"))
        assertEquals(SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.TextCommit("a")), nextRequest())

        viewModel.onEvent(Event.SingleTapModifier(TerminalModifierKey.Ctrl))
        viewModel.onEvent(Event.TypeText("ls"))
        assertEquals(SshRequest.SendPaneInput(WORKBOX, paneId, ClientPaneInputEvent.TextCommit("ls")), nextRequest())
    }

    @Test
    fun aSpecialKeyGetsTheModifiersOfTheHardwareKeyboard() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.PressSpecialKey(ClientKeyCode.Left, HeldModifiers(ctrl = true, shift = true)))

        val key = ClientKeyEvent(code = ClientKeyCode.Left, ctrl = true, shift = true)
        assertEquals(
            SshRequest.SendPaneInput(WORKBOX, viewModel.focusedPaneId(), ClientPaneInputEvent.Key(key)),
            nextRequest(),
        )
        assertFalse(viewModel.state.value.modifierKeyState.hasActiveModifiers)
    }

    /** Opens the given overlays of [viewModel] and closes the others. */
    private fun setOverlays(
        viewModel: WorkspaceTerminalViewModel,
        selection: Boolean,
        composer: Boolean,
        drawer: Boolean,
    ) {
        viewModel.onEvent(Event.SelectionChanged(SELECTION.takeIf { selection }))
        viewModel.onEvent(Event.SetComposerExpanded(composer))
        viewModel.onEvent(Event.SetAgentDrawerOpen(drawer))
    }

    /** Returns the overlays that are open in the state of [viewModel]. */
    private fun openOverlays(viewModel: WorkspaceTerminalViewModel): Set<TerminalOverlay> {
        val state = viewModel.state.value
        return buildSet {
            if (state.selectionRange != null) add(TerminalOverlay.Selection)
            if (state.isComposerExpanded) add(TerminalOverlay.Composer)
            if (state.isAgentDrawerOpen) add(TerminalOverlay.AgentDrawer)
        }
    }

    @Test
    fun backClosesTheSelectionThenTheComposerThenTheDrawer() = testScope.runTest {
        val viewModel = viewModel()
        setOverlays(viewModel, selection = true, composer = true, drawer = true)
        assertEquals(TerminalOverlay.Selection, viewModel.state.value.topOverlay)

        viewModel.onEvent(Event.DismissTopOverlay)
        assertEquals(setOf(TerminalOverlay.Composer, TerminalOverlay.AgentDrawer), openOverlays(viewModel))
        assertEquals(TerminalOverlay.Composer, viewModel.state.value.topOverlay)

        viewModel.onEvent(Event.DismissTopOverlay)
        assertEquals(setOf(TerminalOverlay.AgentDrawer), openOverlays(viewModel))
        assertEquals(TerminalOverlay.AgentDrawer, viewModel.state.value.topOverlay)

        viewModel.onEvent(Event.DismissTopOverlay)
        assertEquals(emptySet<TerminalOverlay>(), openOverlays(viewModel))
        // No overlay is open. The back handler of the screen is off, and Back leaves the screen.
        assertNull(viewModel.state.value.topOverlay)
    }

    @Test
    fun backClosesOnlyTheTopOverlayForEachCombinationOfOpenOverlays() = testScope.runTest {
        val viewModel = viewModel()
        for (selection in listOf(false, true)) {
            for (composer in listOf(false, true)) {
                for (drawer in listOf(false, true)) {
                    setOverlays(viewModel, selection = selection, composer = composer, drawer = drawer)
                    val before = openOverlays(viewModel)
                    val expectedTop = when {
                        selection -> TerminalOverlay.Selection
                        composer -> TerminalOverlay.Composer
                        drawer -> TerminalOverlay.AgentDrawer
                        else -> null
                    }
                    assertEquals(expectedTop, viewModel.state.value.topOverlay, "top overlay of $before")

                    viewModel.onEvent(Event.DismissTopOverlay)

                    assertEquals(before - setOfNotNull(expectedTop), openOverlays(viewModel), "after Back from $before")
                }
            }
        }
    }

    @Test
    fun backWithNoOpenOverlayDoesNotChangeTheState() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.UpdateComposerDraft("Not sent"))
        val before = viewModel.state.value
        assertNull(before.topOverlay)

        viewModel.onEvent(Event.DismissTopOverlay)

        assertEquals(before, viewModel.state.value)
    }

    @Test
    fun backFromTheComposerKeepsItsTextAndItsTarget() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("Not sent"))
        viewModel.onEvent(Event.SelectComposerTarget(PromptTarget.BroadcastAllPanes))

        viewModel.onEvent(Event.DismissTopOverlay)

        val state = viewModel.state.value
        assertFalse(state.isComposerExpanded)
        assertEquals("Not sent", state.composerDraft)
        assertEquals(PromptTarget.BroadcastAllPanes, state.composerTarget)
    }

    /** Gives [viewModel] a selection, the composer text "Not sent", and one agent of the first machine as target. */
    private fun setMachineState(viewModel: WorkspaceTerminalViewModel) {
        viewModel.onEvent(Event.SelectionChanged(SELECTION))
        viewModel.onEvent(Event.UpdateComposerDraft("Not sent"))
        viewModel.onEvent(Event.SelectComposerTarget(WORKBOX_AGENT))
    }

    /** Returns the next prompt request, or null when no prompt request comes in 1 s of test time. */
    private suspend fun nextPromptRequest(): SshRequest.SubmitAgentPrompt? {
        while (true) {
            val request = nextRequest() ?: return null
            if (request is SshRequest.SubmitAgentPrompt) return request
        }
    }

    @Test
    fun aSwitchToADifferentMachineRemovesTheSelectionAndTheComposerTargetAndKeepsTheText() = testScope.runTest {
        val viewModel = viewModel()
        setMachineState(viewModel)

        viewModel.onEvent(Event.SwitchMachine(GPU_RIG))

        val state = viewModel.state.value
        assertEquals(GPU_RIG, state.activeMachineId)
        assertNull(state.selectionRange)
        assertEquals(PromptTarget.FocusedPane, state.composerTarget)
        assertEquals("Not sent", state.composerDraft)
    }

    @Test
    fun aSwitchToTheActiveMachineKeepsTheSelectionAndTheComposerTarget() = testScope.runTest {
        val viewModel = viewModel()
        setMachineState(viewModel)

        viewModel.onEvent(Event.SwitchMachine(WORKBOX))

        val state = viewModel.state.value
        assertEquals(SELECTION, state.selectionRange)
        assertEquals(WORKBOX_AGENT, state.composerTarget)
        assertEquals("Not sent", state.composerDraft)
    }

    @Test
    fun aJumpToAnAgentOfADifferentMachineRemovesTheSelectionAndTheComposerTarget() = testScope.runTest {
        val viewModel = viewModel()
        setMachineState(viewModel)
        viewModel.onEvent(Event.SetAgentDrawerOpen(true))

        viewModel.onEvent(Event.JumpToFederatedAgent(agentItem(GPU_RIG)))

        val state = viewModel.state.value
        assertEquals(GPU_RIG, state.activeMachineId)
        assertFalse(state.isAgentDrawerOpen)
        assertNull(state.selectionRange)
        assertEquals(PromptTarget.FocusedPane, state.composerTarget)
        assertEquals("Not sent", state.composerDraft)
    }

    @Test
    fun aJumpToAnAgentOfTheActiveMachineKeepsTheSelectionAndTheComposerTarget() = testScope.runTest {
        val viewModel = viewModel()
        setMachineState(viewModel)
        viewModel.onEvent(Event.SetAgentDrawerOpen(true))

        viewModel.onEvent(Event.JumpToFederatedAgent(agentItem(WORKBOX)))

        val state = viewModel.state.value
        assertFalse(state.isAgentDrawerOpen)
        assertEquals(SELECTION, state.selectionRange)
        assertEquals(WORKBOX_AGENT, state.composerTarget)
    }

    @Test
    fun aPromptAfterAMachineChangeDoesNotGoToThePaneOfTheFirstMachine() = testScope.runTest {
        stateManager.markMachineConnected(WORKBOX, ActiveBackbone.SshEndpoint(rttMs = 10))
        stateManager.markMachineConnected(GPU_RIG, ActiveBackbone.SshEndpoint(rttMs = 10))
        val viewModel = viewModel()
        viewModel.onEvent(Event.SelectComposerTarget(WORKBOX_AGENT))
        viewModel.onEvent(Event.SwitchMachine(GPU_RIG))
        viewModel.onEvent(Event.UpdateComposerDraft("Run the tests"))

        viewModel.onEvent(Event.SubmitComposerDraft)

        val request = assertNotNull(nextPromptRequest())
        assertEquals(GPU_RIG, request.machineId)
        assertEquals(viewModel.focusedPaneId(), request.paneId)
        assertNotEquals(WORKBOX_AGENT.paneId, request.paneId)
        assertNull(request.agentName)
        assertEquals("Run the tests", request.prompt)
    }

    @Test
    fun theComposerClosesWhenTheBottomBarGoesOffAndBackThenLeavesTheScreen() = testScope.runTest {
        val store = settingsStore(splitThumbLayoutEnabled = true)
        val viewModel = viewModel(store)
        viewModel.onEvent(Event.SetComposerExpanded(true))
        viewModel.onEvent(Event.UpdateComposerDraft("Not sent"))
        assertEquals(TerminalOverlay.Composer, viewModel.state.value.topOverlay)

        store.updateSettings { it.copy(splitThumbLayoutEnabled = false) }

        val state = viewModel.state.value
        assertFalse(state.isComposerExpanded)
        // No overlay is open. The back handler of the screen is off, and Back leaves the screen.
        assertNull(state.topOverlay)
        assertEquals("Not sent", state.composerDraft)
    }

    @Test
    fun theComposerDoesNotOpenWhileTheBottomBarIsOff() = testScope.runTest {
        val viewModel = viewModel(settingsStore(splitThumbLayoutEnabled = false))

        viewModel.onEvent(Event.SetComposerExpanded(true))

        assertFalse(viewModel.state.value.isComposerExpanded)
        assertNull(viewModel.state.value.topOverlay)
    }

    @Test
    fun theComposerStaysClosedWhenTheBottomBarGoesOnAgain() = testScope.runTest {
        val store = settingsStore(splitThumbLayoutEnabled = true)
        val viewModel = viewModel(store)
        viewModel.onEvent(Event.SetComposerExpanded(true))
        store.updateSettings { it.copy(splitThumbLayoutEnabled = false) }

        store.updateSettings { it.copy(splitThumbLayoutEnabled = true) }

        assertFalse(viewModel.state.value.isComposerExpanded)
        // The bar shows again, so the card can open.
        viewModel.onEvent(Event.SetComposerExpanded(true))
        assertTrue(viewModel.state.value.isComposerExpanded)
    }

    /** Submits [name] in the name dialog of [target], and returns the request that the view model sends. */
    private suspend fun submitName(target: NameTarget, name: String): ClientShellEndpointRequest? {
        val viewModel = viewModel()
        viewModel.onEvent(Event.OpenNameDialog(target))
        assertEquals(target, viewModel.state.value.nameTarget)

        viewModel.onEvent(Event.SubmitName(name))

        assertNull(viewModel.state.value.nameTarget, "The dialog must close")
        return (nextRequest() as? SshRequest.SendEndpointCommand)?.request
    }

    @Test
    fun aNewGroupGetsTheNameOfTheUserOrTheAutomaticName() = testScope.runTest {
        val target = NameTarget.NewGroup(automaticName = "space-3")

        assertEquals(HerdrRpcBuilder.workspaceCreate(label = "build"), submitName(target, " build "))
        assertEquals(HerdrRpcBuilder.workspaceCreate(label = "space-3"), submitName(target, "  "))
    }

    @Test
    fun aNewTabGetsTheNameOfTheUserOrNoName() = testScope.runTest {
        assertEquals(HerdrRpcBuilder.tabCreate(label = "logs"), submitName(NameTarget.NewTab, "logs"))
        // Herdr then uses the number of the tab.
        assertEquals(HerdrRpcBuilder.tabCreate(label = null), submitName(NameTarget.NewTab, ""))
    }

    @Test
    fun aRenameSendsTheNewNameOfTheGroupOrTheTab() = testScope.runTest {
        assertEquals(
            HerdrRpcBuilder.workspaceRename(workspaceId = "w2", label = "build"),
            submitName(NameTarget.Group(workspaceId = "w2", currentName = "space-2"), "build"),
        )
        assertEquals(
            HerdrRpcBuilder.tabRename(tabId = "w2:t1", label = "logs"),
            submitName(NameTarget.Tab(tabId = "w2:t1", currentName = "1"), "logs"),
        )
    }

    @Test
    fun aRenameWithTheSameNameSendsNothing() = testScope.runTest {
        assertNull(submitName(NameTarget.Tab(tabId = "w2:t1", currentName = "logs"), " logs "))
    }

    @Test
    fun aRenameWithABlankNameKeepsTheDialogOpenAndSendsNothing() = testScope.runTest {
        val viewModel = viewModel()
        val target = NameTarget.Group(workspaceId = "w2", currentName = "build")
        viewModel.onEvent(Event.OpenNameDialog(target))

        viewModel.onEvent(Event.SubmitName("  "))

        assertEquals(target, viewModel.state.value.nameTarget)
        assertNull(nextRequest())
    }

    @Test
    fun aCancelOrADifferentMachineClosesTheNameDialogAndSendsNoName() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.OpenNameDialog(NameTarget.NewTab))
        viewModel.onEvent(Event.DismissNameDialog)
        assertNull(viewModel.state.value.nameTarget)
        assertNull(nextRequest())

        // The IDs in the target are of the old machine.
        val state = viewModel.state.value.copy(nameTarget = NameTarget.Tab(tabId = "w2:t1", currentName = "1"))
        assertNull(state.withActiveMachine(GPU_RIG).nameTarget)
    }

    @Test
    fun refreshPaneEmitsRefreshRequestForExplicitOrFocusedPane() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.RefreshPane())
        assertEquals(SshRequest.RefreshPane(WORKBOX, viewModel.focusedPaneId()), nextRequest())

        viewModel.onEvent(Event.RefreshPane("w1:p2"))
        assertEquals(SshRequest.RefreshPane(WORKBOX, "w1:p2"), nextRequest())
    }

    @Test
    fun retryControlLaneEmitsNetworkRoamForActiveMachine() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.RetryControlLane)
        assertEquals(SshRequest.TriggerNetworkRoam(WORKBOX), nextRequest())
    }

    @Test
    fun scrollPaneEmitsScrollPaneRequest() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.ScrollPane("w1:p2", offsetFromBottom = 12))
        assertEquals(SshRequest.ScrollPane(WORKBOX, "w1:p2", offsetFromBottom = 12), nextRequest())
    }

    @Test
    fun activeMoshStateFollowsTheActiveMachine() = testScope.runTest {
        val workboxMosh = MoshMachineState(
            controlLane = MoshControlLaneState.NeedsLogin,
            paneStates = mapOf("w1:p1" to MoshPaneState(MoshPaneStatusMark.Mosh)),
        )
        val gpuMosh = MoshMachineState(
            controlLane = MoshControlLaneState.Offline,
            controlLaneCause = "timeout",
            paneStates = mapOf("w2:p1" to MoshPaneState(MoshPaneStatusMark.InUseElsewhere)),
        )
        stateManager.setMoshMachineState(WORKBOX, workboxMosh)
        stateManager.setMoshMachineState(GPU_RIG, gpuMosh)
        val viewModel = viewModel()

        assertEquals(workboxMosh, viewModel.activeMoshState.value)

        viewModel.onEvent(Event.SwitchMachine(GPU_RIG))
        assertEquals(gpuMosh, viewModel.activeMoshState.value)
    }

    @Test
    fun navigateToTargetFocusesPaneImmediatelyWhenSnapshotIsLoaded() = testScope.runTest {
        snapshotBus.publish(WORKBOX, sampleMultiWorkspaceSnapshot())
        val viewModel = viewModel()

        viewModel.onEvent(Event.NavigateToTarget(machineId = WORKBOX, workspaceId = "w2", paneId = "w2:p1"))

        assertEquals(
            SshRequest.SendEndpointCommand(WORKBOX, HerdrRpcBuilder.paneFocus("w2:p1")),
            nextRequest(),
        )
        assertNull(nextRequest())
    }

    @Test
    fun navigateToTargetWaitsForSnapshotAndAppliesOnceWhenSnapshotArrivesAsynchronously() = testScope.runTest {
        val viewModel = viewModel()

        viewModel.onEvent(Event.NavigateToTarget(machineId = WORKBOX, workspaceId = "w2", paneId = "w2:p1"))
        assertNull(nextRequest())

        val firstSnapshot = sampleMultiWorkspaceSnapshot()
        snapshotBus.publish(WORKBOX, firstSnapshot)

        assertEquals(
            SshRequest.SendEndpointCommand(WORKBOX, HerdrRpcBuilder.paneFocus("w2:p1")),
            nextRequest(),
        )

        // A later snapshot update must not re-send the consumed notification target.
        snapshotBus.publish(WORKBOX, firstSnapshot.copy(revision = 2u))
        assertNull(nextRequest())
    }

    @Test
    fun navigateToTargetFallsBackToWorkspaceWhenPaneIsMissingFromSnapshot() = testScope.runTest {
        snapshotBus.publish(WORKBOX, sampleMultiWorkspaceSnapshot())
        val viewModel = viewModel()

        viewModel.onEvent(Event.NavigateToTarget(machineId = WORKBOX, workspaceId = "w2", paneId = "w2:p99"))

        assertEquals(
            SshRequest.SendEndpointCommand(WORKBOX, HerdrRpcBuilder.workspaceFocus("w2")),
            nextRequest(),
        )
        assertNull(nextRequest())
    }

    @Test
    fun navigateToTargetSwitchesMachineClosesDrawerAndFocusesTargetPane() = testScope.runTest {
        stateManager.markMachineConnected(WORKBOX, ActiveBackbone.SshEndpoint(rttMs = 10))
        stateManager.markMachineConnected(GPU_RIG, ActiveBackbone.SshEndpoint(rttMs = 10))
        snapshotBus.publish(GPU_RIG, sampleMultiWorkspaceSnapshot())
        val viewModel = viewModel()
        viewModel.onEvent(Event.SetAgentDrawerOpen(true))

        viewModel.onEvent(Event.NavigateToTarget(machineId = GPU_RIG, workspaceId = "w2", paneId = "w2:p1"))

        assertEquals(GPU_RIG, viewModel.state.value.activeMachineId)
        assertFalse(viewModel.state.value.isAgentDrawerOpen)
        val requests = buildList {
            while (true) {
                add(nextRequest() ?: break)
            }
        }
        assertTrue(SshRequest.SendEndpointCommand(GPU_RIG, HerdrRpcBuilder.paneFocus("w2:p1")) in requests)
        assertTrue(SshRequest.SetSurfaceLease(GPU_RIG, active = true) in requests)
    }

    @Test
    fun navigateToTargetWithoutWorkspaceOrPaneSwitchesMachineWithoutFocusRpc() = testScope.runTest {
        stateManager.markMachineConnected(WORKBOX, ActiveBackbone.SshEndpoint(rttMs = 10))
        stateManager.markMachineConnected(GPU_RIG, ActiveBackbone.SshEndpoint(rttMs = 10))
        snapshotBus.publish(GPU_RIG, sampleMultiWorkspaceSnapshot())
        val viewModel = viewModel()

        viewModel.onEvent(Event.NavigateToTarget(machineId = GPU_RIG))

        assertEquals(GPU_RIG, viewModel.state.value.activeMachineId)
        assertEquals(SshRequest.SetSurfaceLease(GPU_RIG, active = true), nextRequest())
        assertNull(nextRequest())
    }

    @Test
    fun manualFocusClearsPendingNotificationTargetBeforeSnapshotArrives() = testScope.runTest {
        val viewModel = viewModel()
        viewModel.onEvent(Event.NavigateToTarget(machineId = WORKBOX, workspaceId = "w2", paneId = "w2:p1"))

        viewModel.onEvent(Event.FocusPane("w1:p2"))
        assertEquals(
            SshRequest.SendEndpointCommand(WORKBOX, HerdrRpcBuilder.paneFocus("w1:p2")),
            nextRequest(),
        )

        snapshotBus.publish(WORKBOX, sampleMultiWorkspaceSnapshot())
        assertNull(nextRequest())
    }

    private fun sampleMultiWorkspaceSnapshot() = ClientShellSnapshot(
        revision = 1u,
        focusedWorkspaceId = "w1",
        focusedTabId = "w1:t1",
        focusedPaneId = "w1:p1",
        workspaces = listOf(
            ClientShellWorkspace(workspaceId = "w1", label = "main", focused = true),
            ClientShellWorkspace(workspaceId = "w2", label = "mosh", focused = false),
        ),
        panes = listOf(
            ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1", focused = true),
            ClientShellPane(paneId = "w1:p2", workspaceId = "w1", tabId = "w1:t1", focused = false),
            ClientShellPane(paneId = "w2:p1", workspaceId = "w2", tabId = "w2:t1", focused = false),
        ),
    )
    private fun agentItem(machineId: String) = FederatedAgentItem(
        machineId = machineId,
        machineName = machineId,
        agent = ClientShellAgent(paneId = "w2:p1", name = "gemini"),
    )

    private companion object {
        const val WORKBOX = "workbox"
        const val GPU_RIG = "gpu-rig"
        val WORKBOX_AGENT = PromptTarget.SpecificAgent(paneId = "w7:p3", agentName = "claude")
        val SELECTION = TerminalSelectionRange(paneId = "w1:p1", startCol = 2, startRow = 3, endCol = 9, endRow = 3)
    }
}
