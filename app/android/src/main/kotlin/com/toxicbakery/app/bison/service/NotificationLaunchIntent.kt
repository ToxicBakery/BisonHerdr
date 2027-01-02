package com.toxicbakery.app.bison.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.toxicbakery.app.bison.activity.MainActivity
import com.toxicbakery.app.bison.common.navigation.NotificationNavigationTarget
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot

/**
 * The fields of a launch [Intent] and its [PendingIntent] request code for a notification tap.
 *
 * Android compares two [PendingIntent] entries by request code, action, data URI, and component,
 * and ignores extras. Each distinct notification source gets a distinct [requestCode] and
 * [dataUri] so a second alert does not overwrite the extras of an earlier alert.
 */
internal data class NotificationLaunchSpec(
    val requestCode: Int,
    val action: String?,
    val dataUri: String,
    val extras: Map<String, String>,
)

/** Builds and consumes launch intents for notification taps. */
internal object NotificationLaunchIntent {
    const val ACTION_OPEN_NOTIFICATION_SOURCE: String =
        "com.toxicbakery.app.bison.action.OPEN_NOTIFICATION_SOURCE"

    const val EXTRA_NAV_MACHINE_ID: String = "com.toxicbakery.app.bison.extra.NAV_MACHINE_ID"
    const val EXTRA_NAV_WORKSPACE_ID: String = "com.toxicbakery.app.bison.extra.NAV_WORKSPACE_ID"
    const val EXTRA_NAV_PANE_ID: String = "com.toxicbakery.app.bison.extra.NAV_PANE_ID"

    /** Fixed request code for the single foreground session notification. */
    const val SESSION_NOTIFICATION_REQUEST_CODE: Int = 0

    private const val URI_SCHEME_PREFIX = "bison://notification/"
    private const val HEX_DIGITS = "0123456789ABCDEF"

    /**
     * Returns the launch spec for an agent alert or alert-failure notification.
     *
     * The spec carries [machineId] together with optional [workspaceId] and [paneId].
     */
    fun agentAlertLaunchSpec(
        machineId: String,
        workspaceId: String? = null,
        paneId: String? = null,
    ): NotificationLaunchSpec {
        val cleanMachineId = machineId.trim()
        val cleanWorkspaceId = workspaceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanPaneId = paneId?.trim()?.takeIf { it.isNotEmpty() }
        val extras = buildMap {
            put(EXTRA_NAV_MACHINE_ID, cleanMachineId)
            if (cleanWorkspaceId != null) put(EXTRA_NAV_WORKSPACE_ID, cleanWorkspaceId)
            if (cleanPaneId != null) put(EXTRA_NAV_PANE_ID, cleanPaneId)
        }
        return NotificationLaunchSpec(
            requestCode = requestCodeForTarget(cleanMachineId, cleanWorkspaceId, cleanPaneId),
            action = ACTION_OPEN_NOTIFICATION_SOURCE,
            dataUri = buildMachineUri(cleanMachineId, cleanWorkspaceId, cleanPaneId),
            extras = extras,
        )
    }

    /**
     * Returns the launch spec for the foreground session service notification.
     *
     * When [singleConnectedMachineId] is non-blank, a tap opens that machine. When zero or more
     * than one machine is connected, a tap brings the app to the front without a forced route.
     */
    fun sessionLaunchSpec(singleConnectedMachineId: String?): NotificationLaunchSpec {
        val cleanMachineId = singleConnectedMachineId?.trim()?.takeIf { it.isNotEmpty() }
        return if (cleanMachineId != null) {
            NotificationLaunchSpec(
                requestCode = SESSION_NOTIFICATION_REQUEST_CODE,
                action = ACTION_OPEN_NOTIFICATION_SOURCE,
                dataUri = "${URI_SCHEME_PREFIX}session/${encodeUriComponent(cleanMachineId)}",
                extras = mapOf(EXTRA_NAV_MACHINE_ID to cleanMachineId),
            )
        } else {
            NotificationLaunchSpec(
                requestCode = SESSION_NOTIFICATION_REQUEST_CODE,
                action = null,
                dataUri = "${URI_SCHEME_PREFIX}session",
                extras = emptyMap(),
            )
        }
    }

    /** Returns the workspace ID of [paneId] in [snapshot], or null when absent. */
    fun resolveWorkspaceIdForPane(
        snapshot: ClientShellSnapshot?,
        paneId: String?,
    ): String? {
        if (snapshot == null || paneId.isNullOrBlank()) return null
        val fromPane = snapshot.panes
            .firstOrNull { it.paneId == paneId }
            ?.workspaceId
            ?.takeIf { it.isNotBlank() }
        if (fromPane != null) return fromPane
        return snapshot.agents
            .firstOrNull { it.paneId == paneId }
            ?.workspaceId
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Parses a [NotificationNavigationTarget] from raw intent fields.
     *
     * Returns null when [launchedFromHistory] is true, when [action] does not match
     * [ACTION_OPEN_NOTIFICATION_SOURCE], or when [machineId] is null or blank.
     */
    fun parseNotificationTarget(
        action: String?,
        machineId: String?,
        workspaceId: String?,
        paneId: String?,
        launchedFromHistory: Boolean = false,
    ): NotificationNavigationTarget? {
        if (launchedFromHistory) return null
        if (action != ACTION_OPEN_NOTIFICATION_SOURCE) return null
        val cleanMachineId = machineId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanWorkspaceId = workspaceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanPaneId = paneId?.trim()?.takeIf { it.isNotEmpty() }
        return NotificationNavigationTarget(
            machineId = cleanMachineId,
            workspaceId = cleanWorkspaceId,
            paneId = cleanPaneId,
        )
    }

    /**
     * Parses a [NotificationNavigationTarget] from [extras] and removes the navigation keys so a
     * second read returns null.
     */
    fun consumeNotificationTargetFromMap(
        action: String?,
        extras: MutableMap<String, String>,
        launchedFromHistory: Boolean = false,
    ): NotificationNavigationTarget? {
        val target = parseNotificationTarget(
            action = action,
            machineId = extras[EXTRA_NAV_MACHINE_ID],
            workspaceId = extras[EXTRA_NAV_WORKSPACE_ID],
            paneId = extras[EXTRA_NAV_PANE_ID],
            launchedFromHistory = launchedFromHistory,
        )
        if (target != null) {
            extras.remove(EXTRA_NAV_MACHINE_ID)
            extras.remove(EXTRA_NAV_WORKSPACE_ID)
            extras.remove(EXTRA_NAV_PANE_ID)
        }
        return target
    }

    /** Builds a [PendingIntent] that launches [MainActivity] with [spec]. */
    fun buildPendingIntent(
        context: Context,
        spec: NotificationLaunchSpec,
    ): PendingIntent {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            action = spec.action
            data = spec.dataUri.toUri()
            spec.extras.forEach { (key, value) -> putExtra(key, value) }
        }
        return PendingIntent.getActivity(
            context,
            spec.requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Reads the [NotificationNavigationTarget] from [intent] and removes its navigation extras so
     * that a later check does not trigger a second jump.
     */
    fun consumeFromIntent(intent: Intent?): NotificationNavigationTarget? {
        if (intent == null) return null
        val launchedFromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val target = parseNotificationTarget(
            action = intent.action,
            machineId = intent.getStringExtra(EXTRA_NAV_MACHINE_ID),
            workspaceId = intent.getStringExtra(EXTRA_NAV_WORKSPACE_ID),
            paneId = intent.getStringExtra(EXTRA_NAV_PANE_ID),
            launchedFromHistory = launchedFromHistory,
        )
        if (target != null) {
            intent.removeExtra(EXTRA_NAV_MACHINE_ID)
            intent.removeExtra(EXTRA_NAV_WORKSPACE_ID)
            intent.removeExtra(EXTRA_NAV_PANE_ID)
        }
        return target
    }

    private fun requestCodeForTarget(
        machineId: String,
        workspaceId: String?,
        paneId: String?,
    ): Int {
        var hash = machineId.hashCode()
        hash = hash * 31 + (workspaceId?.hashCode() ?: 0)
        hash = hash * 31 + (paneId?.hashCode() ?: 0)
        val positive = hash and 0x7FFFFFFF
        return if (positive == SESSION_NOTIFICATION_REQUEST_CODE) 1 else positive
    }

    private fun buildMachineUri(
        machineId: String,
        workspaceId: String?,
        paneId: String?,
    ): String = buildString {
        append(URI_SCHEME_PREFIX)
        append("machine/")
        append(encodeUriComponent(machineId))
        var hasQuery = false
        if (workspaceId != null) {
            append("?workspace=")
            append(encodeUriComponent(workspaceId))
            hasQuery = true
        }
        if (paneId != null) {
            append(if (hasQuery) "&pane=" else "?pane=")
            append(encodeUriComponent(paneId))
        }
    }

    private fun encodeUriComponent(value: String): String {
        val bytes = value.encodeToByteArray()
        val out = StringBuilder(bytes.size)
        for (byte in bytes) {
            val ch = byte.toInt() and 0xFF
            val isUnreserved = (ch in 'A'.code..'Z'.code) ||
                (ch in 'a'.code..'z'.code) ||
                (ch in '0'.code..'9'.code) ||
                ch == '-'.code ||
                ch == '_'.code ||
                ch == '.'.code ||
                ch == '~'.code
            if (isUnreserved) {
                out.append(ch.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[ch ushr 4])
                out.append(HEX_DIGITS[ch and 0x0F])
            }
        }
        return out.toString()
    }
}
