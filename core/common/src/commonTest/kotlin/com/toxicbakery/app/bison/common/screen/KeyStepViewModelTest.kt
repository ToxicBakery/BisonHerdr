package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegateImpl
import com.toxicbakery.app.bison.common.screen.machine.KeyStepViewModel
import com.toxicbakery.app.bison.common.screen.machine.KeyStepViewModel.KeyState
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KeyAlgorithm
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull

/** Tests the key step of the first connection ([KeyStepViewModel]). */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyStepViewModelTest {

    private val testScope = TestScope(UnconfinedTestDispatcher())
    private val dispatcher = UnconfinedTestDispatcher(testScope.testScheduler)
    private val machineStore = MachineStore(InMemoryStoreIOProvider(), dispatcher = dispatcher)
    private val requestManager = SshRequestManager()
    private val machineDelegate = MachineViewModelDelegateImpl(machineStore, requestManager, EndpointSnapshotBus())

    private val keyMachine = HostMachine(
        id = MACHINE,
        name = "Workbox",
        hostname = "workbox.lan",
        username = "ian",
        authMethod = SshAuthMethod.KeystoreKey(keyAlias = ALIAS, algorithm = KeyAlgorithm.EcdsaP256),
    )

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private suspend fun viewModel(provider: SshPublicKeyProvider?, machine: HostMachine? = keyMachine): KeyStepViewModel {
        machineStore.awaitLoaded()
        machine?.let { machineStore.upsertMachine(it) }
        return KeyStepViewModel(
            machineId = MACHINE,
            machineStore = machineStore,
            machineViewModelDelegate = machineDelegate,
            sshPublicKeyProvider = provider,
        )
    }

    /** Collects the actions of [viewModel] until the end of the test. */
    private fun TestScope.actionsOf(viewModel: KeyStepViewModel): List<KeyStepViewModel.Action> {
        val actions = mutableListOf<KeyStepViewModel.Action>()
        backgroundScope.launch(dispatcher) { viewModel.actions.toList(actions) }
        return actions
    }

    /** Returns the next request, or null when no request comes in 1 s of test time. */
    private suspend fun nextRequest(): SshRequest? = withTimeoutOrNull(1_000) { requestManager.bus.first() }

    @Test
    fun aStoredKeyShowsItsPublicKeyAndMakesNoKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.keys[ALIAS] = STORED_LINE

        val state = viewModel(provider).state.value

        assertEquals(KeyState.Present(STORED_LINE), state.key)
        assertEquals(ALIAS, state.keyAlias)
        assertEquals("Workbox", state.machineName)
        assertEquals(keyMachine.displayAddress, state.displayAddress)
        assertTrue(state.canConnect)
        assertFalse(state.canMakeKey)
        assertTrue(provider.made.isEmpty())
    }

    @Test
    fun anAbsentKeyShowsNoKeyAndTheStepMakesNoKeyByItself() = testScope.runTest {
        val provider = FakeKeyProvider()

        val state = viewModel(provider).state.value

        assertEquals(KeyState.Absent, state.key)
        assertTrue(state.canMakeKey)
        assertFalse(state.canConnect)
        assertTrue(provider.made.isEmpty())
        assertEquals(listOf(ALIAS), provider.reads)
    }

    @Test
    fun makeKeyMakesTheKeyWithTheSettingsOfTheMachineAndShowsItsPublicKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        val biometricMachine = keyMachine.copy(
            authMethod = SshAuthMethod.KeystoreKey(ALIAS, KeyAlgorithm.EcdsaP256, requireBiometric = true),
        )
        val viewModel = viewModel(provider, biometricMachine)
        assertTrue(viewModel.state.value.requireBiometric)

        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)

        assertEquals(listOf(Triple(ALIAS, KeyAlgorithm.EcdsaP256, true)), provider.made)
        val state = viewModel.state.value
        assertEquals(KeyState.Present(FakeKeyProvider.lineOf(ALIAS, KeyAlgorithm.EcdsaP256)), state.key)
        assertFalse(state.isMakingKey)
        assertNull(state.keyCreationFailure)
        assertNull(state.keyError)
    }

    @Test
    fun makeKeyHasNoEffectWhenTheDeviceHasTheKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.keys[ALIAS] = STORED_LINE
        val viewModel = viewModel(provider)

        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)

        assertTrue(provider.made.isEmpty())
        assertEquals(KeyState.Present(STORED_LINE), viewModel.state.value.key)
    }

    @Test
    fun aSecondMakeKeyWhileTheKeyStoreWorksMakesOnlyOneKey() = testScope.runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = FakeKeyProvider(onMake = { gate.await() })
        val viewModel = viewModel(provider)

        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)
        assertTrue(viewModel.state.value.isMakingKey)
        assertFalse(viewModel.state.value.canMakeKey)
        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)
        gate.complete(Unit)

        assertEquals(1, provider.made.size)
        assertFalse(viewModel.state.value.isMakingKey)
    }

    @Test
    fun aKeyStoreFailureShowsItsCauseAndTheUserCanTryAgain() = testScope.runTest {
        var fail = true
        val failure = KeyCreationFailure.NoSecureLockScreen
        val provider = FakeKeyProvider(
            onMake = { if (fail) throw KeyCreationException(failure, "The device has no screen lock") },
        )
        val viewModel = viewModel(provider)

        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)

        assertEquals(failure, viewModel.state.value.keyCreationFailure)
        assertNull(viewModel.state.value.keyError)
        assertEquals(KeyState.Absent, viewModel.state.value.key)
        assertTrue(viewModel.state.value.canMakeKey)

        fail = false
        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)

        assertNull(viewModel.state.value.keyCreationFailure)
        assertTrue(viewModel.state.value.key is KeyState.Present)
    }

    @Test
    fun aDifferentErrorOfTheKeyStoreShowsItsText() = testScope.runTest {
        val provider = FakeKeyProvider(onMake = { error("The key alias is in use") })
        val viewModel = viewModel(provider)

        viewModel.onEvent(KeyStepViewModel.Event.MakeKey)

        assertEquals("The key alias is in use", viewModel.state.value.keyError)
        assertNull(viewModel.state.value.keyCreationFailure)
        assertEquals(KeyState.Absent, viewModel.state.value.key)
    }

    @Test
    fun aKeyThatTheDeviceCannotReadShowsTheErrorAndNoKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.readError = IllegalStateException("The key alias work_key holds an RSA key")

        val state = viewModel(provider).state.value

        assertEquals(KeyState.Unavailable, state.key)
        assertEquals("The key alias work_key holds an RSA key", state.keyError)
        assertFalse(state.canConnect)
        assertFalse(state.canMakeKey)
    }

    @Test
    fun aMachineWithADifferentLoginHasNoKeyStep() = testScope.runTest {
        val provider = FakeKeyProvider()
        val passwordMachine = keyMachine.copy(authMethod = SshAuthMethod.Password())

        val state = viewModel(provider, passwordMachine).state.value

        assertEquals(KeyState.Unavailable, state.key)
        assertTrue(state.hostExists)
        assertNull(state.keyAlias)
        assertNull(state.keyError)
        assertTrue(provider.reads.isEmpty())
    }

    @Test
    fun anUnknownMachineAndAPlatformWithNoProviderHaveNoKey() = testScope.runTest {
        val unknown = viewModel(FakeKeyProvider(), machine = null).state.value
        assertEquals(KeyState.Unavailable, unknown.key)
        assertFalse(unknown.hostExists)

        val noProvider = viewModel(provider = null).state.value
        assertEquals(KeyState.Unavailable, noProvider.key)
        assertTrue(noProvider.hostExists)
    }

    @Test
    fun aChangeOfTheKeyOfTheMachineReadsTheNewKey() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.keys[ALIAS] = STORED_LINE
        val viewModel = viewModel(provider)
        assertEquals(KeyState.Present(STORED_LINE), viewModel.state.value.key)

        machineStore.upsertMachine(keyMachine.copy(authMethod = SshAuthMethod.KeystoreKey(keyAlias = "other_key")))

        assertEquals(KeyState.Absent, viewModel.state.value.key)
        assertEquals("other_key", viewModel.state.value.keyAlias)

        // A change that has no effect on the key does not read the key again.
        val readsBefore = provider.reads.size
        machineStore.updateFontSize(MACHINE, 18f)
        assertEquals(readsBefore, provider.reads.size)
    }

    @Test
    fun connectSendsOneConnectRequestAndOpensTheConnectingScreen() = testScope.runTest {
        val provider = FakeKeyProvider()
        provider.keys[ALIAS] = STORED_LINE
        val viewModel = viewModel(provider)
        val actions = actionsOf(viewModel)
        val requests = mutableListOf<SshRequest>()
        backgroundScope.launch(dispatcher) { requestManager.bus.toList(requests) }

        viewModel.onEvent(KeyStepViewModel.Event.Connect)

        assertEquals(listOf<SshRequest>(SshRequest.Connect(MACHINE)), requests)
        assertEquals(listOf<KeyStepViewModel.Action>(KeyStepViewModel.Action.OpenConnecting(MACHINE)), actions)
        // The connecting screen takes the mark and sends no second request.
        assertTrue(machineDelegate.consumePendingConnect(MACHINE))
    }

    @Test
    fun connectHasNoEffectBeforeTheDeviceHasTheKey() = testScope.runTest {
        val viewModel = viewModel(FakeKeyProvider())
        val actions = actionsOf(viewModel)

        viewModel.onEvent(KeyStepViewModel.Event.Connect)

        assertTrue(actions.isEmpty())
        assertNull(nextRequest())
        assertFalse(machineDelegate.consumePendingConnect(MACHINE))
    }

    private companion object {
        const val MACHINE = "workbox"
        const val ALIAS = "work_key"

        /** The line of a key that the device has. It is test data and not a real key. */
        const val STORED_LINE = "ecdsa-sha2-nistp256 AAAAstored bisonherdr"
    }
}
