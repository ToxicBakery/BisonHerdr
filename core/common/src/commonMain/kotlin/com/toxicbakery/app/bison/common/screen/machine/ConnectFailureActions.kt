package com.toxicbakery.app.bison.common.screen.machine

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.ssh.NeedsUserCause

/** An action that the connecting screen offers after a failed connect. See [connectFailureActions]. */
internal enum class ConnectFailureAction {
    /** Open the machine editor. */
    EditHost,

    /** Open the key step. The device has no key, and the key step makes it. */
    SetUpKey,

    /** Open the key step. It shows the public key that the host possibly does not have. */
    ShowKey,

    /** Connect again with no change. */
    Retry,
}

/**
 * Returns the actions of the connecting screen after a failed connect of [machine], in the sequence of the
 * buttons. The last action is the main action. [cause] is the cause of the failure, or null when the transport gave
 * no cause.
 *
 * - An absent key gives no retry, because a retry fails again. The key step makes the key.
 * - A key from an earlier version gives no retry. The machine editor makes a new key.
 * - A refused login of a machine with a device key also gives the key step, because the most frequent cause is a
 *   host that does not have the public key.
 * - A machine that the store does not have gives only the retry, because no screen can open it.
 */
internal fun connectFailureActions(cause: NeedsUserCause?, machine: HostMachine?): List<ConnectFailureAction> =
    when {
        machine == null -> listOf(ConnectFailureAction.Retry)
        cause is NeedsUserCause.KeyMissing -> listOf(ConnectFailureAction.EditHost, ConnectFailureAction.SetUpKey)
        cause is NeedsUserCause.KeyFromEarlierVersion -> listOf(ConnectFailureAction.EditHost)
        cause is NeedsUserCause.LoginRefused && machine.authMethod is SshAuthMethod.KeystoreKey ->
            listOf(ConnectFailureAction.EditHost, ConnectFailureAction.ShowKey, ConnectFailureAction.Retry)
        else -> listOf(ConnectFailureAction.EditHost, ConnectFailureAction.Retry)
    }
