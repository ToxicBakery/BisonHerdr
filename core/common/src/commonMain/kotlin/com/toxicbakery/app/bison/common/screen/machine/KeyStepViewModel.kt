package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.toxicbakery.app.bison.common.screen.delegate.MachineViewModelDelegate
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.ssh.KeyCreationException
import com.toxicbakery.app.bison.ssh.KeyCreationFailure
import com.toxicbakery.app.bison.ssh.SshPublicKeyProvider
import com.toxicbakery.app.bison.store.MachineStore
import com.toxicbakery.app.bison.util.BaseViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The key step of the first connection to a machine. It shows the public key of the device key of the machine, so
 * that the user can add it to the host before the app connects.
 *
 * - The view model reads the key with [SshPublicKeyProvider.existingAuthorizedKeyLine], which makes no key.
 * - Only [Event.MakeKey] makes a key, and only when the device has no key for the alias.
 * - The state has only the public key. The private key stays in the device key store.
 * - [Event.Connect] sends the connect request and then [Action.OpenConnecting].
 */
class KeyStepViewModel(
    val machineId: String,
    private val machineStore: MachineStore,
    private val machineViewModelDelegate: MachineViewModelDelegate,
    private val sshPublicKeyProvider: SshPublicKeyProvider? = null,
) : BaseViewModel<KeyStepViewModel.State, KeyStepViewModel.Event, KeyStepViewModel.Action>(
    initialState = State(),
), MachineViewModelDelegate by machineViewModelDelegate {

    /** What the device has for the key of the machine. */
    sealed interface KeyState {
        /** The view model did not read the key yet. */
        data object Loading : KeyState

        /** The device has no key for the alias. [Event.MakeKey] makes it. */
        data object Absent : KeyState

        /** The device has the key. [publicKeyLine] is its `authorized_keys` line. */
        data class Present(val publicKeyLine: String) : KeyState

        /**
         * The view model cannot show a key: the machine does not log in with a device key, the platform gives no
         * [SshPublicKeyProvider], or the read failed with [State.keyError].
         */
        data object Unavailable : KeyState
    }

    @Immutable
    data class State(
        /** False when the store has no machine with the id of this view model. */
        val hostExists: Boolean = true,
        val machineName: String = "",
        val displayAddress: String = "",
        /** The alias of the device key of the machine, or null when the machine does not log in with a device key. */
        val keyAlias: String? = null,
        /** True when a new key of this machine needs a user authentication before it can sign. */
        val requireBiometric: Boolean = false,
        val key: KeyState = KeyState.Loading,
        /** True while [Event.MakeKey] waits for the device key store. */
        val isMakingKey: Boolean = false,
        /** The cause when the device key store did not make the key. */
        val keyCreationFailure: KeyCreationFailure? = null,
        /** The error text when the read or the creation of the key failed for a different cause. */
        val keyError: String? = null,
        /** True after [Event.Connect], until the screen opens the connecting screen. */
        val isConnecting: Boolean = false,
    ) {
        /** True when [Event.Connect] has an effect. */
        val canConnect: Boolean
            get() = key is KeyState.Present && !isConnecting

        /** True when [Event.MakeKey] has an effect. */
        val canMakeKey: Boolean
            get() = key == KeyState.Absent && !isMakingKey
    }

    sealed interface Event {
        /** Makes the device key of the machine. It has an effect only when the device has no key for the alias. */
        data object MakeKey : Event

        /** Connects to the machine. It has an effect only when the device has the key. */
        data object Connect : Event
    }

    sealed interface Action {
        /** The connect request is sent. The screen opens the connecting screen of [machineId]. */
        data class OpenConnecting(val machineId: String) : Action
    }

    init {
        viewModelScope.launch {
            // Before the store loads, it has no machines. The screen must not show "host not found" then.
            machineStore.awaitLoaded()
            machineStore.knownMachines
                .map { machines -> machines.firstOrNull { it.id == machineId } }
                // Only these values have an effect on the key step. A different change must not read the key again.
                .distinctUntilChanged { old, new ->
                    old?.name == new?.name && old?.displayAddress == new?.displayAddress &&
                        old?.authMethod == new?.authMethod
                }
                .collectLatest { machine -> showKeyOf(machine) }
        }
    }

    override fun onEvent(event: Event) {
        when (event) {
            Event.MakeKey -> makeKey()
            Event.Connect -> connectToMachine()
        }
    }

    /** Reads the stored key of [machine] and puts it in the state. It makes no key. */
    private suspend fun showKeyOf(machine: HostMachine?) {
        val keyLogin = machine?.authMethod as? SshAuthMethod.KeystoreKey
        val provider = sshPublicKeyProvider
        updateState {
            it.copy(
                hostExists = machine != null,
                machineName = machine?.name.orEmpty(),
                displayAddress = machine?.displayAddress.orEmpty(),
                keyAlias = keyLogin?.keyAlias,
                requireBiometric = keyLogin?.requireBiometric ?: false,
                key = if (keyLogin == null || provider == null) KeyState.Unavailable else KeyState.Loading,
                isMakingKey = false,
                keyCreationFailure = null,
                keyError = null,
            )
        }
        if (keyLogin == null || provider == null) return
        val result = keyResult { provider.existingAuthorizedKeyLine(keyLogin.keyAlias, keyLogin.algorithm) }
        val error = result.exceptionOrNull()
        val key = when {
            error != null -> KeyState.Unavailable
            else -> result.getOrNull()?.let { line -> KeyState.Present(line) } ?: KeyState.Absent
        }
        val keyError = error?.let { cause -> errorText(cause) }
        updateState { it.copy(key = key, keyError = keyError) }
    }

    private fun makeKey() {
        val provider = sshPublicKeyProvider ?: return
        if (!state.value.canMakeKey) return
        val keyLogin = machineStore.getMachine(machineId)?.authMethod as? SshAuthMethod.KeystoreKey ?: return
        updateState { it.copy(isMakingKey = true, keyCreationFailure = null, keyError = null) }
        viewModelScope.launch {
            val result = keyResult {
                provider.authorizedKeyLine(keyLogin.keyAlias, keyLogin.algorithm, keyLogin.requireBiometric)
            }
            val error = result.exceptionOrNull()
            val madeKey = result.getOrNull()?.let { line -> KeyState.Present(line) }
            val failure = (error as? KeyCreationException)?.failure
            val keyError = if (error != null && failure == null) errorText(error) else null
            updateState { current ->
                when {
                    // The machine changed to a different key while the key store made the key.
                    current.keyAlias != keyLogin.keyAlias || !current.isMakingKey -> current
                    else -> current.copy(
                        isMakingKey = false,
                        key = madeKey ?: current.key,
                        keyCreationFailure = failure,
                        keyError = keyError,
                    )
                }
            }
        }
    }

    private fun connectToMachine() {
        if (!state.value.canConnect) return
        updateState { it.copy(isConnecting = true) }
        viewModelScope.launch {
            // The connecting screen must not send a second connect request.
            markPendingConnect(machineId)
            connect(machineId)
            sendAction(Action.OpenConnecting(machineId))
            updateState { it.copy(isConnecting = false) }
        }
    }

    /** Returns the result of [block]. A cancellation goes to the caller. */
    private suspend fun keyResult(block: suspend () -> String?): Result<String?> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /** Returns the text of [error] for the screen. The errors of the key store contain no secret. */
    private fun errorText(error: Throwable): String = error.message ?: error::class.simpleName.orEmpty()
}
