package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.machine.ConnectingMachineViewModel
import com.toxicbakery.app.bison.common.screen.machine.ConnectingMachineViewModel.StepStatus
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.SshDebugLog
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/** Tests that the failure screen marks the connect step that failed, and not always the first step. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectingFailedStepTest {

    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val dispatcher = UnconfinedTestDispatcher(testScope.testScheduler)
    private val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
    private val stateManager = SshStateManager()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(): ConnectingMachineViewModel = ConnectingMachineViewModel(
        machineId = MACHINE,
        sshStateManager = stateManager,
        machineStore = machineStore,
        machineViewModelDelegate = MachineViewModelDelegateImpl(machineStore, SshRequestManager(), EndpointSnapshotBus()),
        sshDebugLog = SshDebugLog(),
        knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider(), dispatcher = dispatcher),
    )

    /** Returns the status of each step for a connect that failed at [failedStep]. */
    private fun statusesFor(failedStep: ConnectionProgress?): List<StepStatus> =
        ConnectingMachineViewModel.buildStepsForProgress(ConnectionProgress.Failed, failedStep).map { it.status }

    @Test
    fun eachFailedStepMapsToItsOwnRow() {
        assertEquals(0, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.AuthenticatingSsh))
        assertEquals(1, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.BootstrappingMoshOrBridge))
        assertEquals(2, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.VerifyingUdpOrHello))
        assertEquals(3, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.SyncingHerdrSnapshot))
    }

    @Test
    fun aFailureWithNoStepMapsToTheFirstRow() {
        assertEquals(0, ConnectingMachineViewModel.failedStepIndex(null))
        // These values are not connect steps.
        assertEquals(0, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.Failed))
        assertEquals(0, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.Idle))
        assertEquals(0, ConnectingMachineViewModel.failedStepIndex(ConnectionProgress.Connected))
    }

    @Test
    fun aFailedLoginMarksOnlyTheFirstStep() {
        val expected = listOf(StepStatus.Failed, StepStatus.Pending, StepStatus.Pending, StepStatus.Pending)

        assertEquals(expected, statusesFor(ConnectionProgress.AuthenticatingSsh))
        assertEquals(expected, statusesFor(null))
    }

    @Test
    fun aFailureInALaterStepMarksThatStepAndCompletesTheStepsBeforeIt() {
        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Failed, StepStatus.Pending, StepStatus.Pending),
            statusesFor(ConnectionProgress.BootstrappingMoshOrBridge),
        )
        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Completed, StepStatus.Failed, StepStatus.Pending),
            statusesFor(ConnectionProgress.VerifyingUdpOrHello),
        )
        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Completed, StepStatus.Completed, StepStatus.Failed),
            statusesFor(ConnectionProgress.SyncingHerdrSnapshot),
        )
    }

    @Test
    fun theFailedStepHasNoEffectOnAProgressThatIsNotFailed() {
        val steps = ConnectingMachineViewModel.buildStepsForProgress(
            progress = ConnectionProgress.BootstrappingMoshOrBridge,
            failedStep = ConnectionProgress.SyncingHerdrSnapshot,
        )

        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Active, StepStatus.Pending, StepStatus.Pending),
            steps.map { it.status },
        )
    }

    @Test
    fun theViewModelMarksTheStepThatTheTransportFailedAt() = testScope.runTest {
        val viewModel = viewModel()

        // The transport sets these values for a connect that fails while it reads the Herdr workspace.
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.AuthenticatingSsh)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.BootstrappingMoshOrBridge)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.SyncingHerdrSnapshot)
        stateManager.markMachineDisconnected(MACHINE)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)

        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Completed, StepStatus.Completed, StepStatus.Failed),
            viewModel.steps.value.map { it.status },
        )

        // A retry starts at the first step again.
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.AuthenticatingSsh)
        assertEquals(
            listOf(StepStatus.Active, StepStatus.Pending, StepStatus.Pending, StepStatus.Pending),
            viewModel.steps.value.map { it.status },
        )
    }

    @Test
    fun aViewModelThatStartsAfterTheFailureMarksTheSameStep() = testScope.runTest {
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.AuthenticatingSsh)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.BootstrappingMoshOrBridge)
        stateManager.markMachineDisconnected(MACHINE)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)

        assertEquals(
            listOf(StepStatus.Completed, StepStatus.Failed, StepStatus.Pending, StepStatus.Pending),
            viewModel().steps.value.map { it.status },
        )
    }

    private companion object {
        const val MACHINE = "workbox"
    }
}
