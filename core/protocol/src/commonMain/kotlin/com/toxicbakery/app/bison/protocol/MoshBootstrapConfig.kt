package com.toxicbakery.app.bison.protocol

import kotlinx.serialization.Serializable

/**
 * The UDP port, 128-bit AES-OCB session key, optional pane identifier, and optional server PID from
 * `mosh-server` output (`MOSH CONNECT <port> <key>` and `[mosh-server detached, pid = <pid>]`).
 */
@Serializable
data class MoshConnectInfo(
    val udpPort: Int,
    val sessionKey: String,
    val paneId: String? = null,
    val pid: Long? = null,
)

/**
 * Mosh UDP banner parser and sideband rules for unmodified upstream Herdr servers.
 */
object MoshBootstrapConfig {

    /** Prefix of each tagged pane output line emitted by the Mosh start script. */
    const val PANE_TAG_PREFIX: String = "BISON_PANE"

    private val MOSH_CONNECT_REGEX = Regex("""^MOSH\s+CONNECT\s+(\d{1,5})\s+([A-Za-z0-9/+_=.-]+)$""")
    private val DETACHED_PID_REGEX = Regex("""^\[mosh-server detached, pid = (\d+)]$""")

    private val FOCUS_METHODS_REQUIRING_API_SOCKET_IN_MOSH_MODE = setOf(
        "workspace.focus",
        "tab.focus",
        "pane.focus",
        "pane.focus_direction",
        "agent.focus",
        "workspace.create",
        "worktree.create",
        "worktree.open",
        "tab.create",
    )

    private val CLIENT_SHELL_SUPPORTED_METHODS = setOf(
        "client_shell.surface.set",
        "command.invoke",
        "integration.install",
        "integration.list",
        "layout.set_split_ratio",
        "pane.clear",
        "pane.close",
        "pane.copy_motion",
        "pane.copy_search",
        "pane.edit_scrollback",
        "pane.focus",
        "pane.focus_direction",
        "pane.input.set",
        "pane.link.activate",
        "pane.link.resolve",
        "pane.rename",
        "pane.resize",
        "pane.scroll",
        "pane.selection.read",
        "pane.split",
        "pane.swap",
        "pane.zoom",
        "product_announcement.dismiss",
        "release_notes.dismiss",
        "server.reload_config",
        "tab.close",
        "tab.create",
        "tab.focus",
        "tab.move",
        "tab.rename",
        "workspace.close",
        "workspace.create",
        "workspace.focus",
        "workspace.move",
        "workspace.move_block",
        "workspace.rename",
        "worktree.create",
        "worktree.list",
        "worktree.open",
        "worktree.remove",
    )

    /**
     * Parses `MOSH CONNECT <udp_port> <base64_aes_ocb_key>` and `[mosh-server detached, pid = <pid>]` from
     * `mosh-server` output.
     */
    fun parseMoshConnectLine(output: String): MoshConnectInfo? =
        parseMoshConnectLine(output = output, paneTag = null)

    /**
     * Parses `MOSH CONNECT <udp_port> <base64_aes_ocb_key>` and `[mosh-server detached, pid = <pid>]` from
     * `mosh-server` output.
     *
     * When [paneTag] is non-null, reads only lines prefixed with that pane tag (`BISON_PANE\t<paneTag>\t<line>` or
     * `<paneTag>\t<line>`). When [paneTag] is null, reads untagged lines or the first tagged connect line.
     */
    fun parseMoshConnectLine(output: String, paneTag: String?): MoshConnectInfo? {
        var foundPort: Int? = null
        var foundKey: String? = null
        var foundPaneId: String? = paneTag
        var foundPid: Long? = null

        for (rawLine in output.lineSequence()) {
            val (lineTag, payload) = splitPaneTag(rawLine)
            if (paneTag != null && lineTag != paneTag) continue
            if (paneTag == null && foundPaneId != null && lineTag != null && lineTag != foundPaneId) continue
            val trimmed = payload.trim()
            if (foundPort == null) {
                val connect = MOSH_CONNECT_REGEX.matchEntire(trimmed)
                if (connect != null) {
                    val port = connect.groupValues[1].toIntOrNull()
                    val key = connect.groupValues[2].trim()
                    if (port != null && port in 1..65535 && key.isNotEmpty()) {
                        foundPort = port
                        foundKey = key
                        if (foundPaneId == null) foundPaneId = lineTag
                    }
                    continue
                }
            }
            if (foundPid == null) {
                val detached = DETACHED_PID_REGEX.matchEntire(trimmed)
                if (detached != null && (paneTag != null || foundPaneId == null || lineTag == foundPaneId)) {
                    foundPid = detached.groupValues[1].toLongOrNull()
                }
            }
        }

        val port = foundPort ?: return null
        val key = foundKey ?: return null
        return MoshConnectInfo(
            udpPort = port,
            sessionKey = key,
            paneId = foundPaneId,
            pid = foundPid,
        )
    }

    /**
     * Groups the tagged output lines of a multi-pane start script by pane identifier. Untagged lines are ignored.
     */
    fun splitTaggedPaneLines(output: String): Map<String, List<String>> {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (rawLine in output.lineSequence()) {
            val (tag, payload) = splitPaneTag(rawLine)
            if (tag == null) continue
            grouped.getOrPut(tag) { mutableListOf() }.add(payload)
        }
        return grouped
    }

    /**
     * Splits a tagged line (`BISON_PANE\t<paneId>\t<payload>` or `<paneId>\t<payload>`) into its pane tag and payload.
     * Returns `(null, line)` when [line] has no pane tag.
     */
    internal fun splitPaneTag(line: String): Pair<String?, String> {
        val cleaned = line.trimEnd('\r')
        val firstTab = cleaned.indexOf('\t')
        if (firstTab <= 0) return null to cleaned
        val firstPart = cleaned.substring(0, firstTab)
        if (firstPart == PANE_TAG_PREFIX) {
            val secondTab = cleaned.indexOf('\t', startIndex = firstTab + 1)
            if (secondTab <= firstTab + 1) return null to cleaned
            val tag = cleaned.substring(firstTab + 1, secondTab)
            val payload = cleaned.substring(secondTab + 1)
            return tag to payload
        }
        val payload = cleaned.substring(firstTab + 1)
        return firstPart to payload
    }

    /**
     * Returns `true` when [method] is a focus/navigation RPC that must be routed over
     * `herdr remote-api-bridge` (`herdr.sock`) in Mosh mode so `focus_all_shell_clients_on_default_target()`
     * switches the Mosh `herdr` client's active workspace/tab/pane.
     */
    fun isFocusRpcRequiringApiSocketInMoshMode(method: String): Boolean =
        method in FOCUS_METHODS_REQUIRING_API_SOCKET_IN_MOSH_MODE

    /**
     * Returns `true` when [method] is permitted on `ClientMessage::ClientShellEndpointRequest` (`client_shell == true`).
     */
    fun isClientShellSupportedMethod(method: String): Boolean =
        method in CLIENT_SHELL_SUPPORTED_METHODS
}
