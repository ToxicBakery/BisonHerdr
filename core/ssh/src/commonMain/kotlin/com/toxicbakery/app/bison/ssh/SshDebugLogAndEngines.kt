package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.TransportMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable

/**
 * Structured transport diagnostic log entry stored in [SshDebugLog].
 */
@Serializable
data class SshLogEntry(
    val id: Long = 0L,
    val timestampEpochMs: Long = 0L,
    val machineId: String,
    val tag: String,
    val message: String,
    val isError: Boolean = false,
)

/**
 * Bounded ring buffer of structured SSH and Herdr diagnostic log entries.
 */
class SshDebugLog(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val nextId = MutableStateFlow(0L)
    private val _entries = MutableStateFlow<List<SshLogEntry>>(emptyList())
    val entries: StateFlow<List<SshLogEntry>> = _entries.asStateFlow()

    fun record(
        machineId: String,
        tag: String,
        message: String,
        isError: Boolean = false,
        timestampEpochMs: Long = 0L,
    ) {
        val entry = SshLogEntry(
            id = nextId.updateAndGet { it + 1L },
            timestampEpochMs = timestampEpochMs,
            machineId = machineId,
            tag = tag,
            message = message,
            isError = isError,
        )
        _entries.update { current ->
            if (maxEntries <= 0) {
                emptyList()
            } else if (current.size < maxEntries) {
                current + entry
            } else {
                buildList(maxEntries) {
                    addAll(current.subList(current.size - maxEntries + 1, current.size))
                    add(entry)
                }
            }
        }
    }

    fun log(
        machineId: String,
        message: String,
        tag: String = "SSH",
        isError: Boolean = false,
    ) {
        record(machineId = machineId, tag = tag, message = message, isError = isError)
    }

    fun clear() {
        _entries.value = emptyList()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 256
    }
}

/**
 * Platform-agnostic contract for an engine of per-pane Mosh UDP sessions (issue #22).
 *
 * Each visible pane of the shown machine can hold its own Mosh session (`herdr terminal attach <terminal_id>`).
 */
interface MoshSessionEngine {
    /** Returns true when [machineId] has at least one active Mosh pane session. */
    fun isSessionActive(machineId: String): Boolean

    /** Returns true when [paneId] on [machineId] has an active Mosh session. */
    fun isPaneSessionActive(machineId: String, paneId: String): Boolean

    /** Returns the pane IDs that currently have active Mosh sessions on [machineId]. */
    fun activePaneIds(machineId: String): Set<String>

    /** Sends encoded [bytes] to the Mosh session of [paneId] on [machineId]. Returns false when none is active. */
    suspend fun sendInput(machineId: String, paneId: String, bytes: ByteArray): Boolean

    /** Updates the viewport size of [machineId] to [cols] x [rows] and resizes active pane sessions. */
    suspend fun resize(machineId: String, cols: UShort, rows: UShort): Boolean

    /** Sends a recovery resize to [paneId] on [machineId] so the server sends a full paint. Returns false when none is active. */
    suspend fun refresh(machineId: String, paneId: String): Boolean

    /** Parks or unparks all Mosh sessions of [machineId]. */
    suspend fun setSuspended(machineId: String, suspended: Boolean)

    /** Notifies all Mosh sessions of [machineId] of a network change and returns the new roam count. */
    suspend fun notifyNetworkRoamed(machineId: String): Int

    /** Sets the machine ID that the screen currently shows, or null when no machine terminal is visible. */
    suspend fun setShownMachine(machineId: String?)

    /** Stops the Mosh session of [paneId] on [machineId]. */
    suspend fun stopPaneSession(machineId: String, paneId: String)

    /** Stops all Mosh sessions of [machineId]. */
    suspend fun stopSession(machineId: String)

    companion object {
        /** The fallback reason when `FeatureFlags.moshTransport` is off and a machine asks for Mosh only. */
        const val NOT_AVAILABLE: String = "Mosh is not available in this version"

        /** The fallback reason when `FeatureFlags.moshTransport` is off and the host has `mosh-server`. */
        const val MOSH_SERVER_FOUND: String = "The host has mosh-server, but Mosh is not available in this version"

        /**
         * Returns the fallback reason of the SSH endpoint backbone when `FeatureFlags.moshTransport` is off, or null.
         * [hasMoshServer] is true when the host has `mosh-server`. A [TransportMode.MoshOnly] machine always gets a
         * reason, because it asks for Mosh.
         */
        fun fallbackReasonFor(mode: TransportMode, hasMoshServer: Boolean): String? =
            when {
                hasMoshServer -> MOSH_SERVER_FOUND
                mode == TransportMode.MoshOnly -> NOT_AVAILABLE
                else -> null
            }
    }
}
