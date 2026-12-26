package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Tests that [SshStateManager.failedConnectSteps] has the connect step that failed. */
class FailedConnectStepTest {

    private val stateManager = SshStateManager()

    /** Sets the progress values that the transport sets for a connect that fails after [steps]. */
    private fun failAfter(vararg steps: ConnectionProgress) {
        steps.forEach { stateManager.setConnectionProgress(MACHINE, it) }
        // The transport marks the machine disconnected before it sets the failure.
        stateManager.markMachineDisconnected(MACHINE)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)
    }

    @Test
    fun aFailedLoginGivesTheLoginStep() {
        failAfter(ConnectionProgress.AuthenticatingSsh)

        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[MACHINE])
        assertEquals(ConnectionProgress.AuthenticatingSsh, stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun aFailureAfterTheLoginGivesTheLastStepThatStarted() {
        failAfter(
            ConnectionProgress.AuthenticatingSsh,
            ConnectionProgress.BootstrappingMoshOrBridge,
            ConnectionProgress.VerifyingUdpOrHello,
            ConnectionProgress.SyncingHerdrSnapshot,
        )

        assertEquals(ConnectionProgress.SyncingHerdrSnapshot, stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun aFailureWithNoDisconnectBeforeItGivesTheStepOfTheProgress() {
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.AuthenticatingSsh)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.BootstrappingMoshOrBridge)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)

        assertEquals(ConnectionProgress.BootstrappingMoshOrBridge, stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun aFailureBeforeTheFirstStepGivesNoStepAndRemovesTheStepOfAnEarlierFailure() {
        failAfter(ConnectionProgress.AuthenticatingSsh, ConnectionProgress.BootstrappingMoshOrBridge)

        // The next connect stops before its first step, for example for a login method with no support.
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)

        assertNull(stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun aNewConnectStepRemovesTheFailedStep() {
        failAfter(ConnectionProgress.AuthenticatingSsh, ConnectionProgress.BootstrappingMoshOrBridge)

        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.AuthenticatingSsh)

        assertNull(stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun aConnectionAndADisconnectRemoveTheFailedStep() {
        failAfter(ConnectionProgress.AuthenticatingSsh)
        stateManager.markMachineDisconnected(MACHINE)
        assertNull(stateManager.failedConnectSteps.value[MACHINE])

        failAfter(ConnectionProgress.AuthenticatingSsh)
        stateManager.markMachineConnected(MACHINE, ActiveBackbone.SshEndpoint(rttMs = 10))
        assertNull(stateManager.failedConnectSteps.value[MACHINE])

        // The reconnect loop of a connected machine stops with no connect step.
        stateManager.markMachineDisconnected(MACHINE)
        stateManager.setConnectionProgress(MACHINE, ConnectionProgress.Failed)
        assertNull(stateManager.failedConnectSteps.value[MACHINE])
    }

    @Test
    fun eachMachineHasItsOwnFailedStep() {
        stateManager.setConnectionProgress(OTHER_MACHINE, ConnectionProgress.AuthenticatingSsh)
        failAfter(ConnectionProgress.AuthenticatingSsh, ConnectionProgress.BootstrappingMoshOrBridge)

        assertEquals(
            mapOf(MACHINE to ConnectionProgress.BootstrappingMoshOrBridge),
            stateManager.failedConnectSteps.value,
        )
    }

    private companion object {
        const val MACHINE = "workbox"
        const val OTHER_MACHINE = "gpu-rig"
    }
}
