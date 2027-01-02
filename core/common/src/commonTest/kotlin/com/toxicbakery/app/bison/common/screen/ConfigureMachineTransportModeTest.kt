package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineViewModel
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineViewModel.Event
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.InMemorySecretStore
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Tests the transport mode MVI state of [ConfigureMachineViewModel] with [FeatureFlags.moshTransport] off and on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfigureMachineTransportModeTest {

    @Test
    fun moshOnlyIsNotSelectableWhenMoshTransportFlagIsOff() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
            machineStore.awaitLoaded()
            val viewModel = ConfigureMachineViewModel(
                machineId = "",
                machineStore = machineStore,
                machineViewModelDelegate = MachineViewModelDelegateImpl(
                    machineStore,
                    SshRequestManager(),
                    EndpointSnapshotBus(),
                ),
                secretStore = InMemorySecretStore(),
                featureFlags = FeatureFlags(moshTransport = false),
            )

            assertFalse(viewModel.state.value.moshTransportEnabled)
            assertTrue(viewModel.state.value.isTransportModeSelectable(TransportMode.AutoPreferMosh))
            assertTrue(viewModel.state.value.isTransportModeSelectable(TransportMode.SshEndpointOnly))
            assertFalse(viewModel.state.value.isTransportModeSelectable(TransportMode.MoshOnly))

            viewModel.onEvent(Event.UpdateTransportMode(TransportMode.MoshOnly))
            assertEquals(TransportMode.AutoPreferMosh, viewModel.state.value.transportMode)

            viewModel.onEvent(Event.UpdateTransportMode(TransportMode.SshEndpointOnly))
            assertEquals(TransportMode.SshEndpointOnly, viewModel.state.value.transportMode)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun moshOnlyIsSelectableWithDefaultFeatureFlags() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
            machineStore.awaitLoaded()
            val viewModel = ConfigureMachineViewModel(
                machineId = "",
                machineStore = machineStore,
                machineViewModelDelegate = MachineViewModelDelegateImpl(
                    machineStore,
                    SshRequestManager(),
                    EndpointSnapshotBus(),
                ),
                secretStore = InMemorySecretStore(),
            )

            assertTrue(viewModel.state.value.moshTransportEnabled)
            assertTrue(viewModel.state.value.isTransportModeSelectable(TransportMode.MoshOnly))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun moshOnlyAndServerPathSaveWhenMoshTransportFlagIsOn() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
            machineStore.awaitLoaded()
            val viewModel = ConfigureMachineViewModel(
                machineId = "",
                machineStore = machineStore,
                machineViewModelDelegate = MachineViewModelDelegateImpl(
                    machineStore,
                    SshRequestManager(),
                    EndpointSnapshotBus(),
                ),
                secretStore = InMemorySecretStore(),
                featureFlags = FeatureFlags(moshTransport = true),
            )

            assertTrue(viewModel.state.value.moshTransportEnabled)
            assertTrue(viewModel.state.value.isTransportModeSelectable(TransportMode.MoshOnly))

            viewModel.onEvent(Event.UpdateHostname("devbox"))
            viewModel.onEvent(Event.UpdateUsername("ian"))
            viewModel.onEvent(Event.UpdateTransportMode(TransportMode.MoshOnly))
            viewModel.onEvent(Event.UpdateMoshServerPath(" /usr/local/bin/mosh-server "))
            assertEquals(TransportMode.MoshOnly, viewModel.state.value.transportMode)

            viewModel.onEvent(Event.SaveMachine)

            val saved = assertNotNull(machineStore.getMachine("host-devbox-ian"))
            assertEquals(TransportMode.MoshOnly, saved.transportMode)
            assertEquals("/usr/local/bin/mosh-server", saved.moshServerPath)

            // Clearing the custom server path stores null.
            viewModel.onEvent(Event.UpdateMoshServerPath("   "))
            viewModel.onEvent(Event.SaveMachine)
            assertNull(machineStore.getMachine("host-devbox-ian")?.moshServerPath)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
