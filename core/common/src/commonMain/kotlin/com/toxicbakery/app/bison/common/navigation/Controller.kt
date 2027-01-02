package com.toxicbakery.app.bison.common.navigation

import androidx.compose.runtime.Stable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.savedstate.serialization.SavedStateConfiguration
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

/**
 * The narrowest container that shows two panes side by side (Material 3 medium window breakpoint).
 */
val TWO_PANE_MIN_WIDTH: Dp = 600.dp

/**
 * True when a screen container of [maxWidth] by [maxHeight] shows two panes side by side.
 */
fun fitsTwoPanes(maxWidth: Dp, maxHeight: Dp): Boolean =
    maxWidth > maxHeight && maxWidth >= TWO_PANE_MIN_WIDTH

internal val navConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(ScreenKeyMachineFederation::class, ScreenKeyMachineFederation.serializer())
            subclass(ScreenKeyWorkspaceTerminal::class, ScreenKeyWorkspaceTerminal.serializer())
            subclass(ScreenKeyConnectingMachine::class, ScreenKeyConnectingMachine.serializer())
            subclass(ScreenKeyMachineConfigure::class, ScreenKeyMachineConfigure.serializer())
            subclass(ScreenKeyMachineKeyStep::class, ScreenKeyMachineKeyStep.serializer())
        }
    }
}

@Stable
class NavigationController(
    private val backStack: NavBackStack<NavKey>,
) {
    private val terminalFocusState = NotificationNavigationState()

    /** The workspace and pane focus target for the open [ScreenKeyWorkspaceTerminal] screen, or null. */
    val pendingTerminalFocus: StateFlow<NotificationNavigationTarget?> = terminalFocusState.pendingTarget

    val currentScreen: NavKey?
        get() = backStack.lastOrNull()

    /** Consumes [target] when it is still the active terminal focus target, and returns true if consumed. */
    fun consumeTerminalFocus(target: NotificationNavigationTarget): Boolean =
        terminalFocusState.consume(target)

    fun goTo(screenKey: ScreenKey) {
        if (backStack.lastOrNull() != screenKey) {
            backStack.add(screenKey)
        }
    }

    fun replaceWith(screenKey: ScreenKey) {
        if (backStack.isNotEmpty()) {
            backStack.removeLastOrNull()
        }
        backStack.add(screenKey)
    }

    fun goBack() {
        if (backStack.size > 1) {
            backStack.removeLastOrNull()
        }
    }

    fun navigateToWorkspaceTerminal(
        machineId: String,
        workspaceId: String? = null,
        paneId: String? = null,
    ) {
        val cleanWorkspaceId = workspaceId?.takeIf { it.isNotBlank() }
        val cleanPaneId = paneId?.takeIf { it.isNotBlank() }
        if (cleanWorkspaceId != null || cleanPaneId != null) {
            terminalFocusState.post(
                machineId = machineId,
                workspaceId = cleanWorkspaceId,
                paneId = cleanPaneId,
            )
        }
        val current = backStack.lastOrNull()
        if (current is ScreenKeyWorkspaceTerminal && current.machineId == machineId) {
            return
        }
        val target = ScreenKeyWorkspaceTerminal(machineId = machineId)
        if (current is ScreenKeyWorkspaceTerminal || current is ScreenKeyConnectingMachine) {
            backStack.removeLastOrNull()
        }
        if (backStack.lastOrNull() != target) {
            backStack.add(target)
        }
    }

    /**
     * Routes the app to the source of a notification [target].
     *
     * When [isConnected] is true, the controller opens [ScreenKeyWorkspaceTerminal] for
     * [NotificationNavigationTarget.machineId] and posts [target] to [pendingTerminalFocus]. When
     * the top screen is already [ScreenKeyWorkspaceTerminal] for that machine, the back stack does
     * not change.
     *
     * When [isConnected] is false, the controller opens [ScreenKeyConnectingMachine] with the
     * target workspace and pane so the connect flow forwards them after the connection completes.
     */
    fun navigateToNotificationTarget(
        target: NotificationNavigationTarget,
        isConnected: Boolean,
    ) {
        if (isConnected) {
            terminalFocusState.post(target)
            val current = backStack.lastOrNull()
            if (current is ScreenKeyWorkspaceTerminal && current.machineId == target.machineId) {
                return
            }
            resetAboveRoot()
            val destination = ScreenKeyWorkspaceTerminal(machineId = target.machineId)
            if (backStack.lastOrNull() != destination) {
                backStack.add(destination)
            }
        } else {
            val destination = ScreenKeyConnectingMachine(
                machineId = target.machineId,
                workspaceId = target.workspaceId,
                paneId = target.paneId,
            )
            val current = backStack.lastOrNull()
            if (current == destination) {
                return
            }
            if (current is ScreenKeyConnectingMachine && current.machineId == target.machineId) {
                backStack.removeLastOrNull()
                backStack.add(destination)
                return
            }
            resetAboveRoot()
            if (backStack.lastOrNull() != destination) {
                backStack.add(destination)
            }
        }
    }

    private fun resetAboveRoot() {
        while (backStack.size > 1) {
            backStack.removeLastOrNull()
        }
    }
}
