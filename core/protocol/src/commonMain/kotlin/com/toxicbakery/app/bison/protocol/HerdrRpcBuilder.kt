package com.toxicbakery.app.bison.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Type-safe builders for Herdr JSON-RPC operations over both `ClientShellEndpointRequest`
 * (`herdr-client.sock`) and NDJSON API streams (`herdr.sock` / `herdr remote-api-bridge`).
 */
object HerdrRpcBuilder {

    private val compactJson = Json { encodeDefaults = true }

    private const val PARAMS_EMPTY = "{}"
    private const val PARAMS_ACTIVE_TRUE = """{"active":true}"""
    private const val PARAMS_ACTIVE_FALSE = """{"active":false}"""
    private const val HEX_DIGITS = "0123456789abcdef"
    private val DEFAULT_ENTER_KEYS: List<String> = listOf("Enter")

    fun clientShellSurfaceSet(
        active: Boolean,
        requestId: String = "surface_lease",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "client_shell.surface.set",
        paramsJson = if (active) PARAMS_ACTIVE_TRUE else PARAMS_ACTIVE_FALSE,
    )

    fun workspaceFocus(
        workspaceId: String,
        requestId: String = "workspace_focus",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "workspace.focus",
        paramsJson = buildString(workspaceId.length + 20) {
            append("""{"workspace_id":""")
            appendJsonString(workspaceId)
            append('}')
        },
    )

    fun workspaceCreate(
        label: String? = null,
        cwd: String? = null,
        focus: Boolean = true,
        requestId: String = "workspace_create",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "workspace.create",
        paramsJson = buildString((label?.length ?: 0) + (cwd?.length ?: 0) + 40) {
            append('{')
            var hasField = false
            if (label != null) {
                append(""""label":""")
                appendJsonString(label)
                hasField = true
            }
            if (cwd != null) {
                if (hasField) append(',')
                append(""""cwd":""")
                appendJsonString(cwd)
                hasField = true
            }
            if (hasField) append(',')
            append(""""focus":""")
            append(focus)
            append('}')
        },
    )

    /** Gives the workspace [workspaceId] the name [label]. Herdr also accepts a blank name, so check it first. */
    fun workspaceRename(
        workspaceId: String,
        label: String,
        requestId: String = "workspace_rename",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "workspace.rename",
        paramsJson = buildString(workspaceId.length + label.length + 32) {
            append("""{"workspace_id":""")
            appendJsonString(workspaceId)
            append(""","label":""")
            appendJsonString(label)
            append('}')
        },
    )

    fun worktreeCreate(
        branch: String,
        workspaceId: String? = null,
        focus: Boolean = true,
        requestId: String = "worktree_create",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "worktree.create",
        paramsJson = buildString(branch.length + (workspaceId?.length ?: 0) + 44) {
            append("""{"branch":""")
            appendJsonString(branch)
            if (workspaceId != null) {
                append(""","workspace_id":""")
                appendJsonString(workspaceId)
            }
            append(""","focus":""")
            append(focus)
            append('}')
        },
    )

    fun tabFocus(
        tabId: String,
        requestId: String = "tab_focus",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "tab.focus",
        paramsJson = buildString(tabId.length + 16) {
            append("""{"tab_id":""")
            appendJsonString(tabId)
            append('}')
        },
    )

    fun tabCreate(
        workspaceId: String? = null,
        label: String? = null,
        cwd: String? = null,
        focus: Boolean = true,
        requestId: String = "tab_create",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "tab.create",
        paramsJson = buildString((workspaceId?.length ?: 0) + (label?.length ?: 0) + (cwd?.length ?: 0) + 56) {
            append('{')
            var hasField = false
            if (workspaceId != null) {
                append(""""workspace_id":""")
                appendJsonString(workspaceId)
                hasField = true
            }
            if (label != null) {
                if (hasField) append(',')
                append(""""label":""")
                appendJsonString(label)
                hasField = true
            }
            if (cwd != null) {
                if (hasField) append(',')
                append(""""cwd":""")
                appendJsonString(cwd)
                hasField = true
            }
            if (hasField) append(',')
            append(""""focus":""")
            append(focus)
            append('}')
        },
    )

    /** Gives the tab [tabId] the name [label]. Herdr also accepts a blank name, so check it first. */
    fun tabRename(
        tabId: String,
        label: String,
        requestId: String = "tab_rename",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "tab.rename",
        paramsJson = buildString(tabId.length + label.length + 28) {
            append("""{"tab_id":""")
            appendJsonString(tabId)
            append(""","label":""")
            appendJsonString(label)
            append('}')
        },
    )

    fun paneFocus(
        paneId: String,
        requestId: String = "pane_focus",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.focus",
        paramsJson = buildString(paneId.length + 16) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append('}')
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.split",
        paramsJson = buildString((paneId?.length ?: 0) + direction.length + 64) {
            append('{')
            if (paneId != null) {
                append(""""target_pane_id":""")
                appendJsonString(paneId)
                append(',')
            }
            append(""""direction":""")
            appendJsonString(direction)
            append(""","ratio":""")
            appendJsonFloat(ratio)
            append(""","focus":""")
            append(focus)
            append('}')
        },
    )

    fun paneZoom(
        paneId: String? = null,
        mode: String = "toggle",
        requestId: String = "pane_zoom",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.zoom",
        paramsJson = buildString((paneId?.length ?: 0) + mode.length + 32) {
            append('{')
            if (paneId != null) {
                append(""""pane_id":""")
                appendJsonString(paneId)
                append(',')
            }
            append(""""mode":""")
            appendJsonString(mode)
            append('}')
        },
    )

    fun paneScroll(
        paneId: String,
        offsetFromBottom: Int,
        requestId: String = "pane_scroll",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.scroll",
        paramsJson = buildString(paneId.length + 44) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","offset_from_bottom":""")
            append(offsetFromBottom.coerceAtLeast(0))
            append('}')
        },
    )

    fun paneSendKeys(
        paneId: String,
        keys: List<String>,
        requestId: String = "pane_send_keys",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.send_keys",
        paramsJson = buildString(paneId.length + keys.size * 10 + 28) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","keys":""")
            appendJsonStringArray(keys)
            append('}')
        },
    )

    fun paneSendInput(
        paneId: String,
        text: String,
        keys: List<String> = DEFAULT_ENTER_KEYS,
        requestId: String = "pane_send_input",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.send_input",
        paramsJson = buildString(paneId.length + text.length + keys.size * 10 + 40) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","text":""")
            appendJsonString(text)
            append(""","keys":""")
            appendJsonStringArray(keys)
            append('}')
        },
    )

    fun paneRead(
        paneId: String,
        source: String = "visible",
        requestId: String = "pane_read",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.read",
        paramsJson = buildString(paneId.length + source.length + 32) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","source":""")
            appendJsonString(source)
            append('}')
        },
    )

    fun paneLayout(
        tabId: String? = null,
        requestId: String = "pane_layout",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.layout",
        paramsJson = if (tabId == null) {
            PARAMS_EMPTY
        } else {
            buildString(tabId.length + 16) {
                append("""{"tab_id":""")
                appendJsonString(tabId)
                append('}')
            }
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.selection.read",
        paramsJson = buildString(paneId.length + 112) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","anchor":{"row":""")
            append(startRow)
            append(""","col":""")
            append(startCol)
            append("""},"cursor":{"row":""")
            append(endRow)
            append(""","col":""")
            append(endCol)
            append('}')
            if (contentRevision != null) {
                append(""","content_revision":""")
                append(contentRevision.toLong())
            }
            append('}')
        },
    )

    fun paneCopySearch(
        paneId: String,
        query: String,
        requestId: String = "pane_copy_search",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "pane.copy_search",
        paramsJson = buildString(paneId.length + query.length + 32) {
            append("""{"pane_id":""")
            appendJsonString(paneId)
            append(""","query":""")
            appendJsonString(query)
            append('}')
        },
    )

    fun layoutSetSplitRatio(
        path: List<Boolean>,
        ratio: Float,
        tabId: String? = null,
        requestId: String = "layout_set_split_ratio",
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "layout.set_split_ratio",
        paramsJson = buildString((tabId?.length ?: 0) + path.size * 6 + 44) {
            append('{')
            if (tabId != null) {
                append(""""tab_id":""")
                appendJsonString(tabId)
                append(',')
            }
            append(""""path":[""")
            for (i in 0..<path.size) {
                if (i > 0) append(',')
                append(path[i])
            }
            append("""],"ratio":""")
            appendJsonFloat(ratio.coerceIn(0.1f, 0.9f))
            append('}')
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "agent.focus",
        paramsJson = buildString(target.length + 16) {
            append("""{"target":""")
            appendJsonString(target)
            append('}')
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "agent.send_keys",
        paramsJson = buildString(target.length + keys.size * 10 + 28) {
            append("""{"target":""")
            appendJsonString(target)
            append(""","keys":""")
            appendJsonStringArray(keys)
            append('}')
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "events.subscribe",
        paramsJson = buildString(64 + paneIds.size * 56) {
            append("""{"subscriptions":[{"type":"pane.agent_detected"}""")
            for (paneId in paneIds) {
                append(""",{"type":"pane.agent_status_changed","pane_id":""")
                appendJsonString(paneId)
                append('}')
            }
            append("]}")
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
    ): ClientShellEndpointRequest = ClientShellEndpointRequest(
        id = requestId,
        method = "agent.prompt",
        paramsJson = buildString(target.length + text.length + 28) {
            append("""{"target":""")
            appendJsonString(target)
            append(""","text":""")
            appendJsonString(text)
            append('}')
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
        return ClientShellEndpointRequest(
            id = requestId,
            method = "agent.read",
            paramsJson = buildString(target.length + resolvedSource.length + 28) {
                append("""{"target":""")
                appendJsonString(target)
                append(""","source":""")
                appendJsonString(resolvedSource)
                append('}')
            },
        )
    }

    /**
     * Formats [request] as a single newline-delimited JSON line for `herdr.sock` (`herdr remote-api-bridge`).
     */
    fun toNdjsonLine(request: ClientShellEndpointRequest): String =
        buildString(request.id.length + request.method.length + request.paramsJson.length + 34) {
            append("""{"id":""")
            appendJsonString(request.id)
            append(""","method":""")
            appendJsonString(request.method)
            append(""","params":""")
            append(request.paramsJson)
            append("}\n")
        }

    private fun StringBuilder.appendJsonStringArray(items: List<String>) {
        append('[')
        for (i in 0..<items.size) {
            if (i > 0) append(',')
            appendJsonString(items[i])
        }
        append(']')
    }

    private fun StringBuilder.appendJsonFloat(value: Float) {
        if (value.isFinite()) {
            append(value)
        } else {
            append(compactJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value)))
        }
    }

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        var lastCopied = 0
        val length = value.length
        for (i in 0..<length) {
            val ch = value[i]
            val code = ch.code
            if (code >= 0x20 && ch != '"' && ch != '\\') continue
            if (i > lastCopied) {
                append(value, lastCopied, i)
            }
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    append("\\u00")
                    append(HEX_DIGITS[(code ushr 4) and 0xF])
                    append(HEX_DIGITS[code and 0xF])
                }
            }
            lastCopied = i + 1
        }
        if (lastCopied == 0) {
            append(value)
        } else if (lastCopied < length) {
            append(value, lastCopied, length)
        }
        append('"')
    }
}
