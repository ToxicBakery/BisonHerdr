package com.toxicbakery.app.bison.common

import androidx.compose.animation.EnterExitState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import com.toxicbakery.app.bison.common.navigation.NavigationController
import com.toxicbakery.app.bison.common.navigation.NotificationNavigationState
import com.toxicbakery.app.bison.common.navigation.ScreenKeyConnectingMachine
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineConfigure
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineFederation
import com.toxicbakery.app.bison.common.navigation.ScreenKeyMachineKeyStep
import com.toxicbakery.app.bison.common.navigation.ScreenKeyWorkspaceTerminal
import com.toxicbakery.app.bison.common.navigation.navConfig
import com.toxicbakery.app.bison.common.screen.machine.ConfigureMachineScreen
import com.toxicbakery.app.bison.common.screen.machine.ConnectingMachineScreen
import com.toxicbakery.app.bison.common.screen.machine.HardwareKeyTouchPromptHost
import com.toxicbakery.app.bison.common.screen.machine.KeyStepScreen
import com.toxicbakery.app.bison.common.screen.machine.KeyboardInteractivePromptHost
import com.toxicbakery.app.bison.common.screen.machine.MachineFederationScreen
import com.toxicbakery.app.bison.common.screen.workspace.WorkspaceTerminalScreen
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.common.theme.LocalSystemBarThemeEnabled
import com.toxicbakery.app.bison.common.theme.resolveTheme
import com.toxicbakery.app.bison.common.version.VersionWatcher
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.AppSettingsStore
import com.toxicbakery.app.bison.store.MachineStore
import com.toxicbakery.logging.Arbor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.kodein.di.compose.rememberInstance

private val log = Arbor.tag("App")

@Composable
fun App(
    onExitRequested: () -> Unit = {},
    onShownMachineChanged: (String?) -> Unit = {},
    notificationNavigationState: NotificationNavigationState? = null,
) {
    val backStack = rememberNavBackStack(
        configuration = navConfig,
        ScreenKeyMachineFederation,
    )
    val navigationController = remember(backStack) { NavigationController(backStack) }
    val machineStore: MachineStore by rememberInstance()
    val sshStateManager: SshStateManager by rememberInstance()
    val appSettingsStore: AppSettingsStore by rememberInstance()
    val versionWatcher: VersionWatcher by rememberInstance()
    val pendingNotificationTarget by remember(notificationNavigationState) {
        notificationNavigationState?.pendingTarget ?: MutableStateFlow(null)
    }.collectAsState()
    val themeId by remember(appSettingsStore) {
        appSettingsStore.settings.map { it.themeId }.distinctUntilChanged()
    }.collectAsState(initial = remember(appSettingsStore) { currentThemeId(appSettingsStore) })

    val globalPalette = remember(themeId) {
        resolveTheme(globalThemeId = themeId, hostOverrideThemeId = null)
    }

    LaunchedEffect(versionWatcher) {
        versionWatcher.start(this)
    }

    LaunchedEffect(pendingNotificationTarget, navigationController, machineStore, sshStateManager) {
        val target = pendingNotificationTarget ?: return@LaunchedEffect
        machineStore.awaitLoaded()
        val isConnected = sshStateManager.isMachineConnected(target.machineId)
        val machineExists = isConnected || machineStore.getMachine(target.machineId) != null
        if (machineExists) {
            navigationController.navigateToNotificationTarget(
                target = target,
                isConnected = isConnected,
            )
        } else {
            log.w { "Ignore notification target for unknown machine ${target.machineId}" }
        }
        notificationNavigationState?.consume(target)
    }

    LaunchedEffect(machineStore) {
        machineStore.knownMachines
            .map { it.size }
            .distinctUntilChanged()
            .collect { count ->
                log.d { "BisonHerdr fleet has $count configured hosts" }
            }
    }

    val saveableDecorator = rememberSaveableStateHolderNavEntryDecorator<NavKey>()
    val viewModelDecorator = rememberViewModelStoreNavEntryDecorator<NavKey>()
    val entryDecorators = remember(saveableDecorator, viewModelDecorator) {
        listOf(saveableDecorator, viewModelDecorator)
    }
    val onBack: () -> Unit = remember(backStack, onExitRequested) {
        {
            if (backStack.size == 1) {
                onExitRequested()
            } else {
                backStack.removeLastOrNull()
            }
        }
    }
    val navEntryProvider = remember(navigationController, onShownMachineChanged) {
        entryProvider<NavKey> {
            entry<ScreenKeyMachineFederation> {
                MachineFederationScreen(
                    navigationController = navigationController,
                )
            }
            entry<ScreenKeyWorkspaceTerminal> { screenKey ->
                // The terminal screen can have the theme of its host.
                SystemBarThemeWhileInView {
                    WorkspaceTerminalScreen(
                        navigationController = navigationController,
                        machineId = screenKey.machineId,
                        workspaceId = screenKey.workspaceId,
                        onShownMachineChanged = onShownMachineChanged,
                    )
                }
            }
            entry<ScreenKeyConnectingMachine> { screenKey ->
                ConnectingMachineScreen(
                    navigationController = navigationController,
                    machineId = screenKey.machineId,
                    workspaceId = screenKey.workspaceId,
                    paneId = screenKey.paneId,
                )
            }
            entry<ScreenKeyMachineConfigure> { screenKey ->
                ConfigureMachineScreen(
                    navigationController = navigationController,
                    machineId = screenKey.machineId,
                )
            }
            entry<ScreenKeyMachineKeyStep> { screenKey ->
                KeyStepScreen(
                    navigationController = navigationController,
                    machineId = screenKey.machineId,
                )
            }
        }
    }

    BisonTheme(palette = globalPalette) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = globalPalette.bgDeep,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                NavDisplay(
                    backStack = backStack,
                    entryDecorators = entryDecorators,
                    onBack = onBack,
                    entryProvider = navEntryProvider,
                )
                ShownMachineEffect(
                    topKey = backStack.lastOrNull(),
                    onShownMachineChanged = onShownMachineChanged,
                )
                // The questions of an SSH login show above each screen.
                KeyboardInteractivePromptHost()
                // The touch sheet of a security key shows above each screen (issue #23).
                HardwareKeyTouchPromptHost()
            }
        }
    }
}

private fun currentThemeId(appSettingsStore: AppSettingsStore): String =
    appSettingsStore.settings.value.themeId

/**
 * Reports the shown machine ID to [onShownMachineChanged] when the top navigation key changes.
 *
 * [ScreenKeyWorkspaceTerminal] reports its own active machine ID so in-place machine switches update the shown
 * machine. [ScreenKeyConnectingMachine] reports its target machine ID, and every other screen reports null.
 */
@Composable
private fun ShownMachineEffect(
    topKey: NavKey?,
    onShownMachineChanged: (String?) -> Unit,
) {
    LaunchedEffect(topKey, onShownMachineChanged) {
        when (topKey) {
            is ScreenKeyWorkspaceTerminal -> Unit
            is ScreenKeyConnectingMachine -> onShownMachineChanged(topKey.machineId)
            else -> onShownMachineChanged(null)
        }
    }
}

/**
 * Shows [content], a screen of the [NavDisplay] that has its own theme. While the screen goes out of view, its
 * theme does not set the icons of the system bars. The screen goes out of view when a different screen is the
 * target of the transition, also during a back gesture.
 */
@Composable
private fun SystemBarThemeWhileInView(content: @Composable () -> Unit) {
    val isTarget = LocalNavAnimatedContentScope.current.transition.targetState == EnterExitState.Visible
    CompositionLocalProvider(LocalSystemBarThemeEnabled provides isTarget, content = content)
}
