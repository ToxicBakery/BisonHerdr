package com.toxicbakery.app.bison.common.navigation

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * The source target of a notification tap.
 *
 * [machineId] names the host machine. [workspaceId] and [paneId] are optional targets on that
 * machine. [requestId] separates two taps that point to the same source.
 */
@Immutable
data class NotificationNavigationTarget(
    val machineId: String,
    val workspaceId: String? = null,
    val paneId: String? = null,
    val requestId: Long = 0L,
)

/**
 * Holds one [NotificationNavigationTarget] until the app routes to it.
 *
 * A newer target replaces an older target that the app did not consume yet. Each call to [post]
 * assigns a new [NotificationNavigationTarget.requestId].
 */
@Stable
class NotificationNavigationState {
    private val nextRequestId = MutableStateFlow(0L)
    private val _pendingTarget = MutableStateFlow<NotificationNavigationTarget?>(null)

    /** The target that waits for the app, or null when no target waits. */
    val pendingTarget: StateFlow<NotificationNavigationTarget?> = _pendingTarget.asStateFlow()

    /** Stores a new target for [machineId], with optional [workspaceId] and [paneId]. */
    fun post(
        machineId: String,
        workspaceId: String? = null,
        paneId: String? = null,
    ): NotificationNavigationTarget {
        val requestId = nextRequestId.updateAndGet { it + 1L }
        val target = NotificationNavigationTarget(
            machineId = machineId,
            workspaceId = workspaceId?.takeIf { it.isNotBlank() },
            paneId = paneId?.takeIf { it.isNotBlank() },
            requestId = requestId,
        )
        _pendingTarget.value = target
        return target
    }

    /** Stores a copy of [target] with a new [NotificationNavigationTarget.requestId]. */
    fun post(target: NotificationNavigationTarget): NotificationNavigationTarget =
        post(
            machineId = target.machineId,
            workspaceId = target.workspaceId,
            paneId = target.paneId,
        )

    /** Clears [target] when it is still the active target, and returns true if cleared. */
    fun consume(target: NotificationNavigationTarget): Boolean =
        _pendingTarget.compareAndSet(target, null)
}
