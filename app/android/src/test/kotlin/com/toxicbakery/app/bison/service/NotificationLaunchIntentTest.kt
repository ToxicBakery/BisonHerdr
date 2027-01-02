package com.toxicbakery.app.bison.service

import com.toxicbakery.app.bison.common.navigation.NotificationNavigationTarget
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests [NotificationLaunchIntent] specs, workspace lookup, and single consumption. */
class NotificationLaunchIntentTest {

    @Test
    fun distinctAgentAlertsGetDistinctRequestCodesAndUris() {
        val alertA = NotificationLaunchIntent.agentAlertLaunchSpec(
            machineId = "workbox",
            workspaceId = "w1",
            paneId = "w1:p1",
        )
        val alertB = NotificationLaunchIntent.agentAlertLaunchSpec(
            machineId = "workbox",
            workspaceId = "w2",
            paneId = "w2:p1",
        )
        val alertC = NotificationLaunchIntent.agentAlertLaunchSpec(
            machineId = "gpu-rig",
            workspaceId = "w1",
            paneId = "w1:p1",
        )
        val alertD = NotificationLaunchIntent.agentAlertLaunchSpec(
            machineId = "workbox",
            workspaceId = "w1",
            paneId = "w1:p2",
        )

        val specs = listOf(alertA, alertB, alertC, alertD)
        assertEquals(specs.size, specs.map { it.requestCode }.toSet().size)
        assertEquals(specs.size, specs.map { it.dataUri }.toSet().size)
        assertTrue(specs.all { it.requestCode > NotificationLaunchIntent.SESSION_NOTIFICATION_REQUEST_CODE })
        assertTrue(specs.all { it.action == NotificationLaunchIntent.ACTION_OPEN_NOTIFICATION_SOURCE })
    }

    @Test
    fun agentAlertSpecCarriesMachineWorkspaceAndPaneExtrasAndPercentEncodesUri() {
        val spec = NotificationLaunchIntent.agentAlertLaunchSpec(
            machineId = "box/1",
            workspaceId = "w2",
            paneId = "w2:p3",
        )

        assertEquals(
            mapOf(
                NotificationLaunchIntent.EXTRA_NAV_MACHINE_ID to "box/1",
                NotificationLaunchIntent.EXTRA_NAV_WORKSPACE_ID to "w2",
                NotificationLaunchIntent.EXTRA_NAV_PANE_ID to "w2:p3",
            ),
            spec.extras,
        )
        assertEquals("bison://notification/machine/box%2F1?workspace=w2&pane=w2%3Ap3", spec.dataUri)
    }

    @Test
    fun sameAgentAlertSpecIsDeterministic() {
        val first = NotificationLaunchIntent.agentAlertLaunchSpec("workbox", "w1", "w1:p1")
        val second = NotificationLaunchIntent.agentAlertLaunchSpec("workbox", "w1", "w1:p1")

        assertEquals(first, second)
    }

    @Test
    fun sessionSpecTargetsSingleConnectedMachineAndOmitsTargetForZeroOrMultipleMachines() {
        val single = NotificationLaunchIntent.sessionLaunchSpec("workbox")
        assertEquals(NotificationLaunchIntent.SESSION_NOTIFICATION_REQUEST_CODE, single.requestCode)
        assertEquals(NotificationLaunchIntent.ACTION_OPEN_NOTIFICATION_SOURCE, single.action)
        assertEquals(mapOf(NotificationLaunchIntent.EXTRA_NAV_MACHINE_ID to "workbox"), single.extras)
        assertEquals("bison://notification/session/workbox", single.dataUri)

        val multiOrNone = NotificationLaunchIntent.sessionLaunchSpec(null)
        assertEquals(NotificationLaunchIntent.SESSION_NOTIFICATION_REQUEST_CODE, multiOrNone.requestCode)
        assertNull(multiOrNone.action)
        assertTrue(multiOrNone.extras.isEmpty())
        assertEquals("bison://notification/session", multiOrNone.dataUri)

        assertNotEquals(single.dataUri, multiOrNone.dataUri)
    }

    @Test
    fun resolveWorkspaceIdForPaneReadsPanesAndFallsBackToAgents() {
        val snapshot = ClientShellSnapshot(
            panes = listOf(
                ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1"),
            ),
            agents = listOf(
                ClientShellAgent(paneId = "w2:p4", workspaceId = "w2", tabId = "w2:t1"),
            ),
        )

        assertEquals("w1", NotificationLaunchIntent.resolveWorkspaceIdForPane(snapshot, "w1:p1"))
        assertEquals("w2", NotificationLaunchIntent.resolveWorkspaceIdForPane(snapshot, "w2:p4"))
        assertNull(NotificationLaunchIntent.resolveWorkspaceIdForPane(snapshot, "w9:p9"))
        assertNull(NotificationLaunchIntent.resolveWorkspaceIdForPane(null, "w1:p1"))
        assertNull(NotificationLaunchIntent.resolveWorkspaceIdForPane(snapshot, null))
    }

    @Test
    fun parseNotificationTargetRejectsInvalidActionBlankMachineOrHistoryLaunch() {
        val valid = NotificationLaunchIntent.parseNotificationTarget(
            action = NotificationLaunchIntent.ACTION_OPEN_NOTIFICATION_SOURCE,
            machineId = " workbox ",
            workspaceId = " w2 ",
            paneId = " w2:p1 ",
        )
        assertEquals(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p1"),
            valid,
        )

        assertNull(
            NotificationLaunchIntent.parseNotificationTarget(
                action = "android.intent.action.MAIN",
                machineId = "workbox",
                workspaceId = "w2",
                paneId = "w2:p1",
            ),
        )
        assertNull(
            NotificationLaunchIntent.parseNotificationTarget(
                action = NotificationLaunchIntent.ACTION_OPEN_NOTIFICATION_SOURCE,
                machineId = "   ",
                workspaceId = "w2",
                paneId = "w2:p1",
            ),
        )
        assertNull(
            NotificationLaunchIntent.parseNotificationTarget(
                action = NotificationLaunchIntent.ACTION_OPEN_NOTIFICATION_SOURCE,
                machineId = "workbox",
                workspaceId = "w2",
                paneId = "w2:p1",
                launchedFromHistory = true,
            ),
        )
    }

    @Test
    fun consumeNotificationTargetFromMapConsumesExtrasOnce() {
        val spec = NotificationLaunchIntent.agentAlertLaunchSpec("workbox", "w2", "w2:p3")
        val extras = spec.extras.toMutableMap()

        val first = NotificationLaunchIntent.consumeNotificationTargetFromMap(spec.action, extras)
        val second = NotificationLaunchIntent.consumeNotificationTargetFromMap(spec.action, extras)

        assertEquals(
            NotificationNavigationTarget(machineId = "workbox", workspaceId = "w2", paneId = "w2:p3"),
            first,
        )
        assertNull(second)
        assertTrue(extras.isEmpty())
    }
}
