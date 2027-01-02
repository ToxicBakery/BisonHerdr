package com.toxicbakery.app.bison.common.navigation

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests [NotificationNavigationState] and [NavigationController] notification routes. */
class NotificationNavigationTest {

    @Test
    fun notificationStateAssignsDistinctIdsAndConsumesOnce() {
        val state = NotificationNavigationState()

        val first = state.post(machineId = "workbox", workspaceId = "w1", paneId = "w1:p1")
        assertEquals(first, state.pendingTarget.value)
        assertTrue(state.consume(first))
        assertNull(state.pendingTarget.value)
        assertFalse(state.consume(first))

        val second = state.post(machineId = "workbox", workspaceId = "w1", paneId = "w1:p1")
        assertTrue(second.requestId > first.requestId)

        val third = state.post(machineId = "gpu-rig", workspaceId = "w2", paneId = "w2:p3")
        // A stale consume call must not clear a newer target.
        assertFalse(state.consume(second))
        assertEquals(third, state.pendingTarget.value)
        assertTrue(state.consume(third))
        assertNull(state.pendingTarget.value)
    }

    @Test
    fun fleetToConnectedMachineOpensWorkspaceTerminalAndSetsFocusTarget() {
        val backStack = NavBackStack<NavKey>(ScreenKeyMachineFederation)
        val controller = NavigationController(backStack)
        val target = NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p1")

        controller.navigateToNotificationTarget(target, isConnected = true)

        assertEquals(
            listOf<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox")),
            backStack.toList(),
        )
        val focus = assertNotNull(controller.pendingTerminalFocus.value)
        assertEquals("workbox", focus.machineId)
        assertEquals("w2", focus.workspaceId)
        assertEquals("w2:p1", focus.paneId)
    }

    @Test
    fun fleetToDisconnectedMachineOpensConnectingScreenAndCarriesTargetToTerminal() {
        val backStack = NavBackStack<NavKey>(ScreenKeyMachineFederation)
        val controller = NavigationController(backStack)
        val target = NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p3")

        controller.navigateToNotificationTarget(target, isConnected = false)

        assertEquals(
            listOf<NavKey>(
                ScreenKeyMachineFederation,
                ScreenKeyConnectingMachine(machineId = "workbox", workspaceId = "w2", paneId = "w2:p3"),
            ),
            backStack.toList(),
        )
        assertNull(controller.pendingTerminalFocus.value)

        // When the connect finishes, ConnectingMachineScreen opens the terminal with the saved target.
        controller.navigateToWorkspaceTerminal(machineId = "workbox", workspaceId = "w2", paneId = "w2:p3")

        assertEquals(
            listOf<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox")),
            backStack.toList(),
        )
        val focus = assertNotNull(controller.pendingTerminalFocus.value)
        assertEquals("workbox", focus.machineId)
        assertEquals("w2", focus.workspaceId)
        assertEquals("w2:p3", focus.paneId)
    }

    @Test
    fun machineAToMachineBReplacesTerminalWithoutDuplicateBackStackEntries() {
        val backStack = NavBackStack<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox"))
        val controller = NavigationController(backStack)

        controller.navigateToNotificationTarget(
            NotificationNavigationTarget(machineId = "gpu-rig", workspaceId = "w1", paneId = "w1:p2"),
            isConnected = true,
        )

        assertEquals(
            listOf<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("gpu-rig")),
            backStack.toList(),
        )
        val focus = assertNotNull(controller.pendingTerminalFocus.value)
        assertEquals("gpu-rig", focus.machineId)
        assertEquals("w1", focus.workspaceId)
        assertEquals("w1:p2", focus.paneId)
    }

    @Test
    fun alreadyOnTargetMachineUpdatesFocusWithoutDuplicateBackStackEntries() {
        val backStack = NavBackStack<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox"))
        val controller = NavigationController(backStack)

        controller.navigateToNotificationTarget(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p1"),
            isConnected = true,
        )
        val first = assertNotNull(controller.pendingTerminalFocus.value)
        assertTrue(controller.consumeTerminalFocus(first))

        controller.navigateToNotificationTarget(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p1"),
            isConnected = true,
        )
        val second = assertNotNull(controller.pendingTerminalFocus.value)

        assertEquals(
            listOf<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox")),
            backStack.toList(),
        )
        assertTrue(second.requestId > first.requestId)
    }

    @Test
    fun nestedBackStackCollapsesCleanlyAboveFleetRoot() {
        val backStack = NavBackStack<NavKey>(
            ScreenKeyMachineFederation,
            ScreenKeyWorkspaceTerminal("workbox"),
            ScreenKeyMachineFederation,
        )
        val controller = NavigationController(backStack)

        controller.navigateToNotificationTarget(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w1", paneId = "w1:p3"),
            isConnected = true,
        )

        assertEquals(
            listOf<NavKey>(ScreenKeyMachineFederation, ScreenKeyWorkspaceTerminal("workbox")),
            backStack.toList(),
        )
    }

    @Test
    fun connectingScreenUpdatesTargetWhenNewNotificationArrivesForSameMachine() {
        val backStack = NavBackStack<NavKey>(
            ScreenKeyMachineFederation,
            ScreenKeyConnectingMachine(machineId = "workbox", workspaceId = "w1", paneId = "w1:p1"),
        )
        val controller = NavigationController(backStack)

        controller.navigateToNotificationTarget(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p4"),
            isConnected = false,
        )

        assertEquals(
            listOf<NavKey>(
                ScreenKeyMachineFederation,
                ScreenKeyConnectingMachine(machineId = "workbox", workspaceId = "w2", paneId = "w2:p4"),
            ),
            backStack.toList(),
        )
    }
}
