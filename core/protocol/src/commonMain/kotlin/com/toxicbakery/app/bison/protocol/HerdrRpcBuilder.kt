package com.toxicbakery.app.bison.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Type-safe builders for Herdr JSON-RPC operations over both `ClientShellEndpointRequest`
 * (`herdr-client.sock`) and NDJSON API streams (`herdr.sock` / `herdr remote-api-bridge`).
 */
object HerdrRpcBuilder {

    private val compactJson = Json { encodeDefaults = true }

    fun clientShellSurfaceSet(
        active: Boolean,
        requestId: String = "surface_lease",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "client_shell.surface.set",
        params = buildJsonObject {
            put("active", active)
        },
    )

    fun workspaceFocus(
        workspaceId: String,
        requestId: String = "workspace_focus",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "workspace.focus",
        params = buildJsonObject {
            put("workspace_id", workspaceId)
        },
    )

    fun workspaceCreate(
        label: String? = null,
        cwd: String? = null,
        focus: Boolean = true,
        requestId: String = "workspace_create",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "workspace.create",
        params = buildJsonObject {
            label?.let { put("label", it) }
            cwd?.let { put("cwd", it) }
            put("focus", focus)
        },
    )

    /** Gives the workspace [workspaceId] the name [label]. Herdr also accepts a blank name, so check it first. */
    fun workspaceRename(
        workspaceId: String,
        label: String,
        requestId: String = "workspace_rename",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "workspace.rename",
        params = buildJsonObject {
            put("workspace_id", workspaceId)
            put("label", label)
        },
    )

    fun worktreeCreate(
        branch: String,
        workspaceId: String? = null,
        focus: Boolean = true,
        requestId: String = "worktree_create",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "worktree.create",
        params = buildJsonObject {
            put("branch", branch)
            workspaceId?.let { put("workspace_id", it) }
            put("focus", focus)
        },
    )

    fun tabFocus(
        tabId: String,
        requestId: String = "tab_focus",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "tab.focus",
        params = buildJsonObject {
            put("tab_id", tabId)
        },
    )

    fun tabCreate(
        workspaceId: String? = null,
        label: String? = null,
        cwd: String? = null,
        focus: Boolean = true,
        requestId: String = "tab_create",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "tab.create",
        params = buildJsonObject {
            workspaceId?.let { put("workspace_id", it) }
            label?.let { put("label", it) }
            cwd?.let { put("cwd", it) }
            put("focus", focus)
        },
    )

    /** Gives the tab [tabId] the name [label]. Herdr also accepts a blank name, so check it first. */
    fun tabRename(
        tabId: String,
        label: String,
        requestId: String = "tab_rename",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "tab.rename",
        params = buildJsonObject {
            put("tab_id", tabId)
            put("label", label)
        },
    )

    fun paneFocus(
        paneId: String,
        requestId: String = "pane_focus",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.focus",
        params = buildJsonObject {
            put("pane_id", paneId)
        },
    )

    /**
     * Splits [paneId], or the pane with the focus of the server when [paneId] is null. The parameter of Herdr is
     * `target_pane_id`. Herdr ignores `pane_id` here, and then splits the pane with its own focus.
     */
    fun paneSplit(
        paneId: String? = null,
        direction: String = "right",
        ratio: Float = 0.5f,
        focus: Boolean = true,
        requestId: String = "pane_split",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.split",
        params = buildJsonObject {
            paneId?.let { put("target_pane_id", it) }
            put("direction", direction)
            put("ratio", ratio)
            put("focus", focus)
        },
    )

    fun paneZoom(
        paneId: String? = null,
        mode: String = "toggle",
        requestId: String = "pane_zoom",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.zoom",
        params = buildJsonObject {
            paneId?.let { put("pane_id", it) }
            put("mode", mode)
        },
    )

    fun paneScroll(
        paneId: String,
        offsetFromBottom: Int,
        requestId: String = "pane_scroll",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.scroll",
        params = buildJsonObject {
            put("pane_id", paneId)
            put("offset_from_bottom", offsetFromBottom.coerceAtLeast(0))
        },
    )

    fun paneSendKeys(
        paneId: String,
        keys: List<String>,
        requestId: String = "pane_send_keys",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.send_keys",
        params = buildJsonObject {
            put("pane_id", paneId)
            put(
                "keys",
                buildJsonArray {
                    keys.forEach { add(JsonPrimitive(it)) }
                },
            )
        },
    )

    fun paneSendInput(
        paneId: String,
        text: String,
        keys: List<String> = listOf("Enter"),
        requestId: String = "pane_send_input",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.send_input",
        params = buildJsonObject {
            put("pane_id", paneId)
            put("text", text)
            put(
                "keys",
                buildJsonArray {
                    keys.forEach { add(JsonPrimitive(it)) }
                },
            )
        },
    )

    fun paneRead(
        paneId: String,
        source: String = "visible",
        requestId: String = "pane_read",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.read",
        params = buildJsonObject {
            put("pane_id", paneId)
            put("source", source)
        },
    )

    fun paneLayout(
        tabId: String? = null,
        requestId: String = "pane_layout",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.layout",
        params = buildJsonObject {
            tabId?.let { put("tab_id", it) }
        },
    )

    fun paneSelectionRead(
        paneId: String,
        startRow: Int,
        startCol: Int,
        endRow: Int,
        endCol: Int,
        contentRevision: ULong? = null,
        requestId: String = "pane_selection_read",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.selection.read",
        params = buildJsonObject {
            put("pane_id", paneId)
            put(
                "anchor",
                buildJsonObject {
                    put("row", startRow)
                    put("col", startCol)
                },
            )
            put(
                "cursor",
                buildJsonObject {
                    put("row", endRow)
                    put("col", endCol)
                },
            )
            contentRevision?.let { put("content_revision", it.toLong()) }
        },
    )

    fun paneCopySearch(
        paneId: String,
        query: String,
        requestId: String = "pane_copy_search",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "pane.copy_search",
        params = buildJsonObject {
            put("pane_id", paneId)
            put("query", query)
        },
    )

    fun layoutSetSplitRatio(
        path: List<Boolean>,
        ratio: Float,
        tabId: String? = null,
        requestId: String = "layout_set_split_ratio",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "layout.set_split_ratio",
        params = buildJsonObject {
            tabId?.let { put("tab_id", it) }
            put(
                "path",
                buildJsonArray {
                    path.forEach { add(JsonPrimitive(it)) }
                },
            )
            put("ratio", ratio.coerceIn(0.1f, 0.9f))
        },
    )

    /**
     * Builds an `agent.focus` request (`AgentTarget`).
     *
     * [target] is the public pane ID of an agent pane or the Herdr name of the agent. Herdr 0.9.1 to 0.9.5 does not
     * accept a terminal ID.
     */
    fun agentFocus(
        target: String,
        requestId: String = "agent_focus",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "agent.focus",
        params = buildJsonObject {
            put("target", target)
        },
    )

    /**
     * Builds an `agent.send_keys` request (`AgentSendKeysParams`).
     *
     * [target] is the public pane ID of an agent pane or the Herdr name of the agent. Herdr 0.9.1 to 0.9.5 does not
     * accept a terminal ID.
     */
    fun agentSendKeys(
        target: String,
        keys: List<String>,
        requestId: String = "agent_send_keys",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "agent.send_keys",
        params = buildJsonObject {
            put("target", target)
            put(
                "keys",
                buildJsonArray {
                    keys.forEach { add(JsonPrimitive(it)) }
                },
            )
        },
    )

    /**
     * Builds an `events.subscribe` request for the agent status of each pane of [paneIds], and for
     * `pane.agent_detected`.
     *
     * Herdr 0.9.0 to 0.9.5 has no status subscription for all panes. A `pane.agent_status_changed` subscription
     * names one pane, and the request fails when a pane does not exist. A `pane.agent_detected` event tells that an
     * agent started or stopped in a pane, so that the client can subscribe again with the new panes.
     */
    fun agentStatusSubscribe(
        paneIds: Collection<String>,
        requestId: String = "agent_status_watch",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "events.subscribe",
        params = buildJsonObject {
            put(
                "subscriptions",
                buildJsonArray {
                    add(buildJsonObject { put("type", "pane.agent_detected") })
                    paneIds.forEach { paneId ->
                        add(
                            buildJsonObject {
                                put("type", "pane.agent_status_changed")
                                put("pane_id", paneId)
                            },
                        )
                    }
                },
            )
        },
    )

    /**
     * Builds an `agent.prompt` request (`AgentPromptParams`).
     *
     * [target] is the public pane ID of an agent pane or the Herdr name of the agent. Herdr 0.9.1 to 0.9.5 does not
     * accept a terminal ID. Herdr waits 300 ms between the paste of [text] and Enter.
     */
    fun agentPrompt(
        target: String,
        text: String,
        requestId: String = "agent_prompt",
    ): ClientShellEndpointRequest = buildRequest(
        id = requestId,
        method = "agent.prompt",
        params = buildJsonObject {
            put("target", target)
            put("text", text)
        },
    )

    /**
     * Builds an `agent.read` request (`AgentReadParams`).
     *
     * [target] is the public pane ID of an agent pane or the Herdr name of the agent. Herdr 0.9.1 to 0.9.5 does not
     * accept a terminal ID. When [sourceOverride] is null, this function sets `source` to `"visible"` for
     * [AgentStatus.Working] and [AgentStatus.Blocked], and to `"recent"` for each other status. Thus alternate-screen
     * agent TUIs do not fail with `agent_not_idle`.
     */
    fun agentRead(
        target: String,
        agentStatus: AgentStatus = AgentStatus.Working,
        sourceOverride: String? = null,
        requestId: String = "agent_read",
    ): ClientShellEndpointRequest {
        val resolvedSource = sourceOverride ?: when (agentStatus) {
            AgentStatus.Working, AgentStatus.Blocked -> "visible"
            else -> "recent"
        }
        return buildRequest(
            id = requestId,
            method = "agent.read",
            params = buildJsonObject {
                put("target", target)
                put("source", resolvedSource)
            },
        )
    }

    /**
     * Formats [request] as a single newline-delimited JSON line for `herdr.sock` (`herdr remote-api-bridge`).
     */
    fun toNdjsonLine(request: ClientShellEndpointRequest): String =
        """{"id":${compactJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(request.id))},"method":${compactJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(request.method))},"params":${request.paramsJson}}""" + "\n"

    private fun buildRequest(
        id: String,
        method: String,
        params: JsonObject,
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = id,
        method = method,
        paramsJson = compactJson.encodeToString(JsonObject.serializer(), params),
    )
}
