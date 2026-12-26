package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.AgentActionDelegateImpl
import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.workspace.WorkspaceTerminalViewModel
import com.toxicbakery.app.bison.common.screen.workspace.WorkspaceTerminalViewModel.Event
import com.toxicbakery.app.bison.common.screen.workspace.composable.PromptTarget
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.SemanticNotificationBus
import com.toxicbakery.app.bison.ssh.SshRequest
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

/** Tests the composer state of [WorkspaceTerminalViewModel]. */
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

    private fun viewModel(): WorkspaceTerminalViewModel = WorkspaceTerminalViewModel(
        machineId = WORKBOX,
        machineStore = machineStore,
        sshStateManager = stateManager,
        paneSurfaceBus = PaneSurfaceBus(),
        machineViewModelDelegate = MachineViewModelDelegateImpl(machineStore, requestManager, snapshotBus),
        agentActionDelegate = AgentActionDelegateImpl(requestManager, SemanticNotificationBus(), snapshotBus),
    )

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

    private companion object {
        const val WORKBOX = "workbox"
    }
}
