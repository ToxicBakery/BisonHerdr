package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.composable.ScreenInsets
import com.toxicbakery.app.bison.common.navigation.NavigationController
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineConfigure
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineKeyStep
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.common_cancel
import com.toxicbakery.app.bison.resources.common_open_terminal
import com.toxicbakery.app.bison.resources.common_retry
import com.toxicbakery.app.bison.resources.key_step_edit_host
import com.toxicbakery.app.bison.resources.key_step_set_up_key
import com.toxicbakery.app.bison.resources.key_step_show_key
import com.toxicbakery.app.bison.resources.machine_connecting_log_empty
import com.toxicbakery.app.bison.resources.machine_connecting_progress_title
import org.jetbrains.compose.resources.stringResource
import org.kodein.di.compose.viewmodel.rememberViewModel

/** Test tag of the text that tells why the connection stopped. */
const val NEEDS_USER_TEXT_TAG: String = "needs-user-text"

@Composable
fun ConnectingMachineScreen(
    navigationController: NavigationController,
    machineId: String,
    workspaceId: String? = null,
    paneId: String? = null,
) {
    ConnectingMachineScreen(
        machineId = machineId,
        onConnected = { connectedId ->
            navigationController.navigateToWorkspaceTerminal(
                machineId = connectedId,
                workspaceId = workspaceId,
                paneId = paneId,
            )
        },
        onCancel = {
            navigationController.goBack()
        },
        // These exits replace the connecting screen, so that a later connect does not put a second one above it.
        onOpenKeyStep = { navigationController.replaceWith(ScreenKeyMachineKeyStep(machineId)) },
        onEditHost = { navigationController.replaceWith(ScreenKeyMachineConfigure(machineId)) },
    )
}

/**
 * Shows the connect steps of [machineId] and the debug log. After a failed connect, it shows the cause and the
 * actions of [connectFailureActions].
 *
 * @param onOpenKeyStep Called when the user wants the key step of the machine.
 * @param onEditHost Called when the user wants to change the machine.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ConnectingMachineScreen(
    machineId: String,
    onConnected: (String) -> Unit,
    onCancel: () -> Unit,
    onOpenKeyStep: () -> Unit,
    onEditHost: () -> Unit,
) {
    val viewModel: ConnectingMachineViewModel by rememberViewModel(arg = machineId)
    val state by viewModel.state.collectAsState()
    val machine by viewModel.machine.collectAsState()
    val progress by viewModel.progress.collectAsState()
    val steps by viewModel.steps.collectAsState()
    val logs by viewModel.logs.collectAsState()
    val activeBackbone by viewModel.activeBackbone.collectAsState()
    val palette = LocalBisonPalette.current

    var hasNavigatedOnConnect by remember(machineId) { mutableStateOf(false) }

    LaunchedEffect(machineId) {
        viewModel.onEvent(ConnectingMachineViewModel.Event.StartConnectIfNeeded)
    }

    LaunchedEffect(progress) {
        if (progress == ConnectionProgress.Connected && !hasNavigatedOnConnect) {
            hasNavigatedOnConnect = true
            onConnected(machineId)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.actions.collect { action ->
            when (action) {
                is ConnectingMachineViewModel.Action.Connected -> {
                    if (!hasNavigatedOnConnect) {
                        hasNavigatedOnConnect = true
                        onConnected(action.machineId)
                    }
                }
                ConnectingMachineViewModel.Action.Cancelled -> onCancel()
            }
        }
    }

    Scaffold(
        containerColor = palette.bgDeep,
        contentColor = palette.fgPrimary,
        contentWindowInsets = ScreenInsets.content,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Connecting to ${machine?.name ?: machineId}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (machine != null) {
                            Text(
                                text = machine?.displayAddress.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.fgMuted,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = { viewModel.onEvent(ConnectingMachineViewModel.Event.CancelConnect) },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Cancel",
                        )
                    }
                },
                windowInsets = ScreenInsets.topBar,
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
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 820.dp)
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 4-Step Bootstrap Stepper Card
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(Res.string.machine_connecting_progress_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = palette.accentPrimary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val backboneBadge = when (val bb = activeBackbone) {
                                is ActiveBackbone.MoshUdp -> "MOSH UDP :${bb.udpPort} (${backboneLatencyText(bb)})"
                                is ActiveBackbone.SshEndpoint -> "SSH (${backboneLatencyText(bb)})"
                                null -> progress.name
                            }
                            Text(
                                text = backboneBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.accentInfo,
                                fontFamily = FontFamily.Monospace,
                            )
                        }

                        val fallbackReason = (activeBackbone as? ActiveBackbone.SshEndpoint)
                            ?.fallbackReason
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        if (fallbackReason != null) {
                            Text(
                                text = fallbackReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                                modifier = Modifier.testTag("connecting-fallback-reason"),
                            )
                        }

                        steps.forEach { step ->
                            BootstrapStepRow(step = step)
                        }

                        // The cause of a stopped connection, and what the user can do.
                        val needsUser = state.needsUser
                        if (needsUser != null && progress == ConnectionProgress.Failed) {
                            Text(
                                text = needsUserText(needsUser),
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.accentWarning,
                                modifier = Modifier.testTag(NEEDS_USER_TEXT_TAG),
                            )
                        }

                        // The buttons go to a second line when the row is too narrow, for example on a phone.
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.onEvent(ConnectingMachineViewModel.Event.CancelConnect) },
                            ) {
                                Text(stringResource(Res.string.common_cancel))
                            }
                            if (progress == ConnectionProgress.Failed) {
                                val actions = connectFailureActions(needsUser, machine)
                                actions.forEach { action ->
                                    ConnectFailureButton(
                                        action = action,
                                        isMainAction = action == actions.last(),
                                        onClick = {
                                            when (action) {
                                                ConnectFailureAction.EditHost -> onEditHost()
                                                ConnectFailureAction.SetUpKey,
                                                ConnectFailureAction.ShowKey,
                                                -> onOpenKeyStep()
                                                ConnectFailureAction.Retry ->
                                                    viewModel.onEvent(ConnectingMachineViewModel.Event.RetryConnect)
                                            }
                                        },
                                    )
                                }
                            } else if (progress == ConnectionProgress.Connected) {
                                Button(
                                    onClick = { onConnected(machineId) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accentSuccess,
                                        contentColor = palette.bgDeep,
                                    ),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.common_open_terminal),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }

                // Live SSH Transport Diagnostic Log
                Surface(
                    color = palette.bgSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, palette.borderSubtle),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                    ) {
                        Text(
                            text = "Transport Diagnostic Log",
                            style = MaterialTheme.typography.titleSmall,
                            color = palette.fgPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            color = palette.bgDeep,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, palette.borderSubtle),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (logs.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = stringResource(Res.string.machine_connecting_log_empty),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.fgMuted,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    itemsIndexed(
                                        items = logs,
                                        key = { index, entry ->
                                            if (entry.id != 0L) {
                                                entry.id
                                            } else {
                                                "$index-${entry.timestampEpochMs}-${entry.tag}-${entry.message.hashCode()}"
                                            }
                                        },
                                    ) { _, entry ->
                                        Text(
                                            text = "[${entry.tag}] ${entry.message}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = if (entry.isError) palette.accentError else palette.fgPrimary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Host key decision: the connection stops until the user accepts or rejects the key.
            val hostKeyPrompt = state.hostKeyPrompt
            if (hostKeyPrompt != null) {
                HostKeyPromptSheet(
                    prompt = hostKeyPrompt,
                    onAccept = { viewModel.onEvent(ConnectingMachineViewModel.Event.AcceptHostKey) },
                    onReject = { viewModel.onEvent(ConnectingMachineViewModel.Event.RejectHostKey) },
                    onRemoveSavedKey = { viewModel.onEvent(ConnectingMachineViewModel.Event.RemoveSavedHostKey) },
                )
            }
        }
    }
}

/**
 * The button of [action] on the failure screen. The main action has a filled button, and each other action has
 * an outlined button.
 */
@Composable
private fun ConnectFailureButton(
    action: ConnectFailureAction,
    isMainAction: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalBisonPalette.current
    val label = stringResource(
        when (action) {
            ConnectFailureAction.EditHost -> Res.string.key_step_edit_host
            ConnectFailureAction.SetUpKey -> Res.string.key_step_set_up_key
            ConnectFailureAction.ShowKey -> Res.string.key_step_show_key
            ConnectFailureAction.Retry -> Res.string.common_retry
        },
    )
    if (!isMainAction) {
        OutlinedButton(onClick = onClick, modifier = Modifier.testTag(action.testTag)) {
            Text(label)
        }
        return
    }
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.accentWarning,
            contentColor = palette.bgDeep,
        ),
        modifier = Modifier.testTag(action.testTag),
    ) {
        if (action == ConnectFailureAction.Retry) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(text = label, fontWeight = FontWeight.SemiBold)
    }
}

/** The test tag of the button of this action on the failure screen. */
private val ConnectFailureAction.testTag: String
    get() = "connect-failure-${name.lowercase()}"

@Composable
private fun BootstrapStepRow(
    step: ConnectingMachineViewModel.BootstrapStep,
) {
    val palette = LocalBisonPalette.current
    val indicatorColor = when (step.status) {
        ConnectingMachineViewModel.StepStatus.Completed -> palette.accentSuccess
        ConnectingMachineViewModel.StepStatus.Active -> palette.accentPrimary
        ConnectingMachineViewModel.StepStatus.Failed -> palette.accentError
        ConnectingMachineViewModel.StepStatus.Pending -> palette.borderSubtle
    }

    Surface(
        color = palette.bgElevated,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, indicatorColor.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(indicatorColor.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center,
            ) {
                when (step.status) {
                    ConnectingMachineViewModel.StepStatus.Completed -> {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Completed",
                            tint = palette.accentSuccess,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    ConnectingMachineViewModel.StepStatus.Active -> {
                        CircularProgressIndicator(
                            color = palette.accentPrimary,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    ConnectingMachineViewModel.StepStatus.Failed -> {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Failed",
                            tint = palette.accentError,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    ConnectingMachineViewModel.StepStatus.Pending -> {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.fgMuted),
                        )
                    }
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = step.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.fgPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = step.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.fgMuted,
                )
            }
        }
    }
}
