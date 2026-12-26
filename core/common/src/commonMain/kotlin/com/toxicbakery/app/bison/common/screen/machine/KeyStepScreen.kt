package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.navigation.NavigationController
import com.toxicbakery.app.bison.common.navigation.ScreenKeyConnectingMachine
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineConfigure
import com.toxicbakery.app.bison.common.screen.machine.KeyStepViewModel.KeyState
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.common_connect
import com.toxicbakery.app.bison.resources.key_step_biometric_note
import com.toxicbakery.app.bison.resources.key_step_connect_hint
import com.toxicbakery.app.bison.resources.key_step_copy
import com.toxicbakery.app.bison.resources.key_step_edit_host
import com.toxicbakery.app.bison.resources.key_step_error
import com.toxicbakery.app.bison.resources.key_step_host_not_found
import com.toxicbakery.app.bison.resources.key_step_intro
import com.toxicbakery.app.bison.resources.key_step_make_key
import com.toxicbakery.app.bison.resources.key_step_no_key_login
import com.toxicbakery.app.bison.resources.key_step_not_now
import com.toxicbakery.app.bison.resources.key_step_title
import com.toxicbakery.app.bison.resources.navigation_back
import com.toxicbakery.app.bison.resources.needs_user_key_missing
import org.jetbrains.compose.resources.stringResource
import org.kodein.di.compose.viewmodel.rememberViewModel

/** Test tag of the public key line on the key step. */
const val KEY_STEP_LINE_TAG: String = "keyStepPublicKeyLine"

/** Test tag of the button that copies the public key on the key step. */
const val KEY_STEP_COPY_TAG: String = "keyStepCopy"

/** Test tag of the button that connects from the key step. */
const val KEY_STEP_CONNECT_TAG: String = "keyStepConnect"

/** Test tag of the button that makes the key on the key step. */
const val KEY_STEP_MAKE_KEY_TAG: String = "keyStepMakeKey"

/** Test tag of the text that tells why the key step has no key. */
const val KEY_STEP_ERROR_TAG: String = "keyStepError"

/**
 * The key step of the first connection to [machineId]. Each exit replaces this screen, so that the back stack
 * never has the key step below a different screen.
 */
@Composable
fun KeyStepScreen(
    navigationController: NavigationController,
    machineId: String,
) {
    KeyStepScreen(
        machineId = machineId,
        onClose = { navigationController.goBack() },
        onConnect = { connectId -> navigationController.replaceWith(ScreenKeyConnectingMachine(connectId)) },
        onEditHost = { navigationController.replaceWith(ScreenKeyMachineConfigure(machineId)) },
    )
}

/**
 * Shows the public key of the device key of [machineId], with the actions "Copy" and "Connect". When the device
 * has no key, the screen shows the action that makes the key.
 *
 * @param onClose Called when the user leaves the step and does not connect.
 * @param onConnect Called after the view model sent the connect request of the machine.
 * @param onEditHost Called when the user wants to change the machine.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun KeyStepScreen(
    machineId: String,
    onClose: () -> Unit,
    onConnect: (String) -> Unit,
    onEditHost: () -> Unit,
) {
    val viewModel: KeyStepViewModel by rememberViewModel(arg = machineId)
    val state by viewModel.state.collectAsState()
    val palette = LocalBisonPalette.current

    LaunchedEffect(viewModel) {
        viewModel.actions.collect { action ->
            when (action) {
                is KeyStepViewModel.Action.OpenConnecting -> onConnect(action.machineId)
            }
        }
    }

    Scaffold(
        containerColor = palette.bgDeep,
        contentColor = palette.fgPrimary,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(Res.string.key_step_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (state.displayAddress.isNotEmpty()) {
                            Text(
                                text = state.displayAddress,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.fgMuted,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(Res.string.navigation_back),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = palette.bgSurface,
                    titleContentColor = palette.fgPrimary,
                    navigationIconContentColor = palette.fgPrimary,
                ),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 840.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Surface(
                    color = palette.bgSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, palette.borderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        KeyStepContent(state = state)

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(onClick = onClose) {
                                Text(stringResource(Res.string.key_step_not_now))
                            }
                            // The key is present: the main action connects. In each other state, the user can
                            // change the machine.
                            if (state.key is KeyState.Present) {
                                Button(
                                    onClick = { viewModel.onEvent(KeyStepViewModel.Event.Connect) },
                                    enabled = state.canConnect,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accentPrimary,
                                        contentColor = palette.bgDeep,
                                    ),
                                    modifier = Modifier.testTag(KEY_STEP_CONNECT_TAG),
                                ) {
                                    Text(stringResource(Res.string.common_connect), fontWeight = FontWeight.SemiBold)
                                }
                            } else if (state.hostExists && state.key != KeyState.Loading) {
                                OutlinedButton(onClick = onEditHost) {
                                    Text(stringResource(Res.string.key_step_edit_host))
                                }
                            }
                            if (state.key == KeyState.Absent) {
                                Button(
                                    onClick = { viewModel.onEvent(KeyStepViewModel.Event.MakeKey) },
                                    enabled = state.canMakeKey,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accentPrimary,
                                        contentColor = palette.bgDeep,
                                    ),
                                    modifier = Modifier.testTag(KEY_STEP_MAKE_KEY_TAG),
                                ) {
                                    Text(stringResource(Res.string.key_step_make_key), fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Shows the text and the public key for the key state of [state]. It adds its elements to the column of the caller. */
@Composable
private fun KeyStepContent(state: KeyStepViewModel.State) {
    val palette = LocalBisonPalette.current
    val keyAlias = state.keyAlias.orEmpty()

    when (val key = state.key) {
        KeyState.Loading -> CircularProgressIndicator(
            color = palette.accentPrimary,
            strokeWidth = 2.dp,
            modifier = Modifier.size(24.dp),
        )

        is KeyState.Present -> {
            Text(
                text = stringResource(Res.string.key_step_intro, keyAlias),
                style = MaterialTheme.typography.bodyMedium,
            )
            AuthorizedKeyLine(
                publicKeyLine = key.publicKeyLine,
                lineTag = KEY_STEP_LINE_TAG,
                copyTag = KEY_STEP_COPY_TAG,
                copyLabel = stringResource(Res.string.key_step_copy),
            )
            Text(
                text = stringResource(Res.string.key_step_connect_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        KeyState.Absent -> {
            // The host card and the connecting screen show the same text for an absent key.
            Text(
                text = stringResource(Res.string.needs_user_key_missing, keyAlias),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (state.requireBiometric) {
                Text(
                    text = stringResource(Res.string.key_step_biometric_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.isMakingKey) {
                CircularProgressIndicator(
                    color = palette.accentPrimary,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        KeyState.Unavailable -> if (state.keyError == null) {
            Text(
                text = stringResource(
                    if (state.hostExists) Res.string.key_step_no_key_login else Res.string.key_step_host_not_found,
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(KEY_STEP_ERROR_TAG),
            )
        }
    }

    val errorText = state.keyCreationFailure?.let { keyCreationFailureText(it) }
        ?: state.keyError?.let { stringResource(Res.string.key_step_error, it) }
    if (errorText != null) {
        Text(
            text = errorText,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.accentError,
            modifier = Modifier.testTag(KEY_STEP_ERROR_TAG),
        )
    }
}
