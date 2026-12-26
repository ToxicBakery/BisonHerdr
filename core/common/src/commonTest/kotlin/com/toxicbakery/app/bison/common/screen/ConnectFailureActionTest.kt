package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.machine.ConnectFailureAction
import com.toxicbakery.app.bison.common.screen.machine.connectFailureActions
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.ssh.NeedsUserCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Tests the actions of the connecting screen after a failed connect ([connectFailureActions]). */
class ConnectFailureActionTest {

    private val keyMachine = HostMachine(
        id = "workbox",
        name = "Workbox",
        hostname = "workbox.lan",
        username = "ian",
        authMethod = SshAuthMethod.KeystoreKey(keyAlias = KEY_ALIAS),
    )
    private val passwordMachine = keyMachine.copy(authMethod = SshAuthMethod.Password())

    @Test
    fun anAbsentKeyOpensTheKeyStepAndGivesNoRetry() {
        val actions = connectFailureActions(NeedsUserCause.KeyMissing(KEY_ALIAS), keyMachine)

        assertEquals(listOf(ConnectFailureAction.EditHost, ConnectFailureAction.SetUpKey), actions)
        // A retry fails again until the device has the key.
        assertFalse(ConnectFailureAction.Retry in actions)
    }

    @Test
    fun aKeyFromAnEarlierVersionOpensOnlyTheEditor() {
        assertEquals(
            listOf(ConnectFailureAction.EditHost),
            connectFailureActions(NeedsUserCause.KeyFromEarlierVersion(KEY_ALIAS), keyMachine),
        )
    }

    @Test
    fun aRefusedLoginOfAKeyMachineShowsTheKeyAndKeepsTheRetryAsTheMainAction() {
        assertEquals(
            listOf(ConnectFailureAction.EditHost, ConnectFailureAction.ShowKey, ConnectFailureAction.Retry),
            connectFailureActions(NeedsUserCause.LoginRefused("Auth fail"), keyMachine),
        )
    }

    @Test
    fun aRefusedLoginOfAPasswordMachineHasNoKeyStep() {
        assertEquals(
            listOf(ConnectFailureAction.EditHost, ConnectFailureAction.Retry),
            connectFailureActions(NeedsUserCause.LoginRefused("Auth fail"), passwordMachine),
        )
    }

    @Test
    fun eachOtherCauseGivesTheEditorAndTheRetry() {
        val expected = listOf(ConnectFailureAction.EditHost, ConnectFailureAction.Retry)

        assertEquals(expected, connectFailureActions(NeedsUserCause.Unreachable("Connection refused"), keyMachine))
        assertEquals(expected, connectFailureActions(NeedsUserCause.Other("No transport"), keyMachine))
        assertEquals(expected, connectFailureActions(NeedsUserCause.PasswordMissing, passwordMachine))
        // A cancelled connect has no cause.
        assertEquals(expected, connectFailureActions(cause = null, machine = keyMachine))
    }

    @Test
    fun aMachineThatTheStoreDoesNotHaveGivesOnlyTheRetry() {
        assertEquals(
            listOf(ConnectFailureAction.Retry),
            connectFailureActions(NeedsUserCause.KeyMissing(KEY_ALIAS), machine = null),
        )
    }

    private companion object {
        const val KEY_ALIAS = "work_key"
    }
}
