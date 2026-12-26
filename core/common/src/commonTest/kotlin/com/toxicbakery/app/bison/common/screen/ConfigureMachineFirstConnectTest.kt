package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineViewModel
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineViewModel.Action
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineViewModel.Event
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KeyAlgorithm
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.InMemorySecretStore
import com.toxicbakery.app.bison.ssh.KeyCreationException
import com.toxicbakery.app.bison.ssh.KeyCreationFailure
import com.toxicbakery.app.bison.ssh.SshPublicKeyProvider
import com.toxicbakery.app.bison.ssh.SshRequest
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Tests "Save & Connect" for the first connection of a machine with a key login: the view model makes the key
 * and opens the key step, and it does not connect before the host can have the public key.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfigureMachineFirstConnectTest {

    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val dispatcher = UnconfinedTestDispatcher(testScope.testScheduler)
    private val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
    private val requestManager = SshRequestManager()
    private val machineDelegate = MachineViewModelDelegateImpl(machineStore, requestManager, EndpointSnapshotBus())

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** What a test sees from one view model: its actions and the requests to the transport. */
    private class Harness(
        val viewModel: ConfigureMachineViewModel,
        val actions: List<Action>,
        val requests: List<SshRequest>,
    )

    /** Makes the view model of [machineId] with a valid form for a new machine. */
    private suspend fun TestScope.harness(
        provider: SshPublicKeyProvider?,
        machineId: String = "",
        isConnectSimulated: Boolean = false,
    ): Harness {
        machineStore.awaitLoaded()
        val viewModel = ConfigureMachineViewModel(
            machineId = machineId,
            machineStore = machineStore,
            machineViewModelDelegate = machineDelegate,
            secretStore = InMemorySecretStore(),
            sshPublicKeyProvider = provider,
            isConnectSimulated = { isConnectSimulated },
        )
        val actions = mutableListOf<Action>()
        val requests = mutableListOf<SshRequest>()
        backgroundScope.launch(dispatcher) { viewModel.actions.toList(actions) }
        backgroundScope.launch(dispatcher) { requestManager.bus.toList(requests) }
        if (machineId.isEmpty()) {
            viewModel.onEvent(Event.UpdateHostname("workbox.lan"))
            viewModel.onEvent(Event.UpdateUsername("ian"))
        }
        return Harness(viewModel, actions, requests)
    }

    @Test
    fun aNewHostWithNoKeyGetsTheKeyAndTheKeyStepAndDoesNotConnect() = testScope.runTest {
        val provider = FakeKeyProvider()
        val harness = harness(provider)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertEquals(listOf(Triple(DEFAULT_ALIAS, KeyAlgorithm.Ed25519, false)), provider.made)
        assertEquals(listOf<Action>(Action.OpenKeyStep(NEW_MACHINE_ID)), harness.actions)
        assertTrue(harness.requests.isEmpty(), "The view model sent ${harness.requests}")
        assertFalse(machineDelegate.consumePendingConnect(NEW_MACHINE_ID))
        assertNotNull(machineStore.getMachine(NEW_MACHINE_ID))
        assertFalse(harness.viewModel.state.value.isSaving)
    }

    @Test
    fun theBiometricSwitchAndTheKeyTypeOfTheFormGoToTheNewKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        val harness = harness(provider)
        harness.viewModel.onEvent(Event.UpdateKeyAlgorithm(KeyAlgorithm.EcdsaP256))
        harness.viewModel.onEvent(Event.UpdateKeystoreAlias("work_key"))
        harness.viewModel.onEvent(Event.UpdateRequireBiometric(true))

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertEquals(listOf(Triple("work_key", KeyAlgorithm.EcdsaP256, true)), provider.made)
        assertEquals(
            SshAuthMethod.KeystoreKey(keyAlias = "work_key", algorithm = KeyAlgorithm.EcdsaP256, requireBiometric = true),
            machineStore.getMachine(NEW_MACHINE_ID)?.authMethod,
        )
    }

    @Test
    fun aNewHostWithAStoredKeyGetsTheKeyStepAndNoNewKey() = testScope.runTest {
        // A second host uses the default key alias of the first host. Its host does not have the public key.
        val provider = FakeKeyProvider()
        provider.keys[DEFAULT_ALIAS] = STORED_LINE
        val harness = harness(provider)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertTrue(provider.made.isEmpty())
        assertEquals(listOf<Action>(Action.OpenKeyStep(NEW_MACHINE_ID)), harness.actions)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aSavedHostWithAStoredKeyConnectsAtOnce() = testScope.runTest {
        machineStore.awaitLoaded()
        machineStore.upsertMachine(savedMachine)
        val provider = FakeKeyProvider()
        provider.keys[DEFAULT_ALIAS] = STORED_LINE
        val harness = harness(provider, machineId = savedMachine.id)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertTrue(provider.made.isEmpty())
        assertEquals(listOf<Action>(Action.Saved(savedMachine.id, connectImmediately = true)), harness.actions)
        assertEquals(listOf<SshRequest>(SshRequest.Connect(savedMachine.id)), harness.requests)
    }

    @Test
    fun aSavedHostWithNoKeyGetsTheKeyAndTheKeyStep() = testScope.runTest {
        machineStore.awaitLoaded()
        machineStore.upsertMachine(savedMachine)
        val provider = FakeKeyProvider()
        val harness = harness(provider, machineId = savedMachine.id)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertEquals(listOf(Triple(DEFAULT_ALIAS, KeyAlgorithm.Ed25519, false)), provider.made)
        assertEquals(listOf<Action>(Action.OpenKeyStep(savedMachine.id)), harness.actions)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aKeyStoreFailureKeepsTheFormAndDoesNotSaveOrConnect() = testScope.runTest {
        val failure = KeyCreationFailure.NoSecureLockScreen
        val provider = FakeKeyProvider(onMake = { throw KeyCreationException(failure, "The device has no screen lock") })
        val harness = harness(provider)
        harness.viewModel.onEvent(Event.UpdateRequireBiometric(true))

        harness.viewModel.onEvent(Event.SaveAndConnect)

        val state = harness.viewModel.state.value
        assertEquals(failure, state.keyCreationFailure)
        assertTrue(state.keyErrorAtSave)
        assertFalse(state.isSaving)
        assertEquals("workbox.lan", state.hostname)
        assertTrue(harness.actions.isEmpty())
        assertTrue(harness.requests.isEmpty())
        assertNull(machineStore.getMachine(NEW_MACHINE_ID))

        // A change of the biometric switch removes the error. The next "Save & Connect" then makes the key.
        harness.viewModel.onEvent(Event.UpdateRequireBiometric(false))
        assertFalse(harness.viewModel.state.value.keyErrorAtSave)
        assertNull(harness.viewModel.state.value.keyCreationFailure)
    }

    @Test
    fun aKeyThatTheDeviceCannotReadShowsTheErrorAndDoesNotConnect() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.readError = IllegalStateException("The key alias holds an RSA key")
        val harness = harness(provider)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        val state = harness.viewModel.state.value
        assertTrue(state.keyErrorAtSave)
        assertEquals("Could not get the public key: The key alias holds an RSA key", state.publicKeyError)
        assertNull(state.keyCreationFailure)
        assertTrue(provider.made.isEmpty())
        assertTrue(harness.actions.isEmpty())
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aSecondTapWhileTheKeyStoreWorksStartsNoSecondSave() = testScope.runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = FakeKeyProvider(onMake = { gate.await() })
        val harness = harness(provider)

        harness.viewModel.onEvent(Event.SaveAndConnect)
        assertTrue(harness.viewModel.state.value.isSaving)
        harness.viewModel.onEvent(Event.SaveAndConnect)
        gate.complete(Unit)

        assertEquals(1, provider.made.size)
        assertEquals(listOf<Action>(Action.OpenKeyStep(NEW_MACHINE_ID)), harness.actions)
        assertFalse(harness.viewModel.state.value.isSaving)
    }

    @Test
    fun aPasswordHostConnectsAtOnceAndMakesNoKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        val harness = harness(provider)
        harness.viewModel.onEvent(Event.UpdateAuthType(ConfigureMachineViewModel.AuthType.Password))

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertTrue(provider.made.isEmpty())
        assertTrue(provider.reads.isEmpty())
        assertEquals(listOf<Action>(Action.Saved(NEW_MACHINE_ID, connectImmediately = true)), harness.actions)
        assertEquals(listOf<SshRequest>(SshRequest.Connect(NEW_MACHINE_ID)), harness.requests)
    }

    @Test
    fun saveHostMakesNoKeyAndOpensNoKeyStep() = testScope.runTest {
        val provider = FakeKeyProvider()
        val harness = harness(provider)

        harness.viewModel.onEvent(Event.SaveMachine)

        assertTrue(provider.made.isEmpty())
        assertTrue(provider.reads.isEmpty())
        assertEquals(listOf<Action>(Action.Saved(NEW_MACHINE_ID, connectImmediately = false)), harness.actions)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aSimulatedConnectMakesNoKeyAndConnectsAtOnce() = testScope.runTest {
        val provider = FakeKeyProvider()
        val harness = harness(provider, isConnectSimulated = true)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertTrue(provider.made.isEmpty())
        assertTrue(provider.reads.isEmpty())
        assertEquals(listOf<Action>(Action.Saved(NEW_MACHINE_ID, connectImmediately = true)), harness.actions)
        assertEquals(listOf<SshRequest>(SshRequest.Connect(NEW_MACHINE_ID)), harness.requests)
    }

    @Test
    fun aPlatformWithNoKeyProviderConnectsAtOnce() = testScope.runTest {
        val harness = harness(provider = null)

        harness.viewModel.onEvent(Event.SaveAndConnect)

        assertEquals(listOf<Action>(Action.Saved(NEW_MACHINE_ID, connectImmediately = true)), harness.actions)
        assertEquals(listOf<SshRequest>(SshRequest.Connect(NEW_MACHINE_ID)), harness.requests)
    }

    private companion object {
        /** The id that the view model gives to the new machine `ian@workbox.lan`. */
        const val NEW_MACHINE_ID = "host-workbox-lan-ian"

        val DEFAULT_ALIAS = KeyAlgorithm.Ed25519.defaultKeystoreAlias

        /** The line of a key that the device has. It is test data and not a real key. */
        const val STORED_LINE = "ssh-ed25519 AAAAstored bisonherdr"

        val savedMachine = HostMachine(
            id = "saved-box",
            name = "Saved Box",
            hostname = "saved.lan",
            username = "ian",
            authMethod = SshAuthMethod.KeystoreKey(),
        )
    }
}
