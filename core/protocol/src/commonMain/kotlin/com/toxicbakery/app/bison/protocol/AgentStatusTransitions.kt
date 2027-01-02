package com.toxicbakery.app.bison.protocol

/**
 * The result of [AgentStatusTransitions]: the agents that the client knows now, and the alerts of the step.
 */
data class AgentStatusUpdate(
    /** The last known agent of each pane, by pane id. The client keeps it for the next step. */
    val known: Map<String, ClientShellAgent>,
    /** The agents that went to a status that needs the user in this step, in the order of the input. */
    val alerts: List<ClientShellAgent>,
)

/**
 * Finds the status transitions of the coding agents of one machine (issue #53).
 *
 * The client keeps the last known agent of each pane. It gives each new snapshot to [fromSnapshot] and each status
 * event to [fromEvent], and keeps [AgentStatusUpdate.known] for the next step. An agent gets an alert only when its
 * status changes to a status that needs the user ([AgentStatus.requiresAttention]). Thus each transition gives one
 * alert. The same status in the next snapshot or event gives no alert.
 */
object AgentStatusTransitions {

    /**
     * Compares the [agents] of a new snapshot with the [known] agents.
     *
     * - When [known] is null, this snapshot is the first snapshot after a connect. It gives no alert, because the
     *   client does not know when the status started. The user sees the status in the app.
     * - An agent of a pane that is not in [known] is a new agent. It gets an alert when its first status needs the
     *   user.
     * - A pane that is not in [agents] has no agent now, so the result does not keep it.
     */
    fun fromSnapshot(known: Map<String, ClientShellAgent>?, agents: List<ClientShellAgent>): AgentStatusUpdate {
        val count = agents.size
        if (count == 0) {
            return AgentStatusUpdate(known = emptyMap(), alerts = emptyList())
        }
        if (known != null && known.size == count) {
            var unchanged = true
            var index = 0
            for ((paneId, previous) in known) {
                val current = agents[index++]
                if (paneId != current.paneId || (previous !== current && previous != current)) {
                    unchanged = false
                    break
                }
            }
            if (unchanged) {
                return AgentStatusUpdate(known = known, alerts = emptyList())
            }
        }
        if (count == 1) {
            val only = agents[0]
            val next = mapOf(only.paneId to only)
            val alerts = if (known != null && isTransition(known[only.paneId], only.agentStatus)) {
                listOf(only)
            } else {
                emptyList()
            }
            return AgentStatusUpdate(known = next, alerts = alerts)
        }

        val next = LinkedHashMap<String, ClientShellAgent>(mapCapacity(count))
        var hasAnyAttention = false
        var hadDuplicate = false
        for (i in 0..<count) {
            val agent = agents[i]
            if (agent.agentStatus.requiresAttention) {
                hasAnyAttention = true
            }
            if (next.put(agent.paneId, agent) != null) {
                hadDuplicate = true
            }
        }
        if (known == null || !hasAnyAttention) {
            return AgentStatusUpdate(known = next, alerts = emptyList())
        }

        var alerts: ArrayList<ClientShellAgent>? = null
        if (!hadDuplicate) {
            for (i in 0..<count) {
                val agent = agents[i]
                if (isTransition(known[agent.paneId], agent.agentStatus)) {
                    (alerts ?: ArrayList<ClientShellAgent>(2).also { alerts = it }).add(agent)
                }
            }
        } else {
            for (agent in next.values) {
                if (isTransition(known[agent.paneId], agent.agentStatus)) {
                    (alerts ?: ArrayList<ClientShellAgent>(2).also { alerts = it }).add(agent)
                }
            }
        }
        return AgentStatusUpdate(known = next, alerts = alerts ?: emptyList())
    }

    /**
     * Applies the status [event] of one pane to the [known] agents. The other panes keep their agents. A field that
     * the event does not have comes from the known agent of the pane, for example [ClientShellAgent.name].
     */
    fun fromEvent(known: Map<String, ClientShellAgent>, event: ClientShellAgent): AgentStatusUpdate {
        val previous = known[event.paneId]
        val merged = if (previous == null) {
            event
        } else {
            val nextAgent = event.agent.ifBlank { previous.agent }
            val nextDisplayAgent = event.displayAgent.ifBlank { previous.displayAgent }
            val nextTitle = event.title ?: previous.title
            if (
                previous.agentStatus == event.agentStatus &&
                previous.agent == nextAgent &&
                previous.displayAgent == nextDisplayAgent &&
                previous.title == nextTitle
            ) {
                previous
            } else {
                previous.copy(
                    agentStatus = event.agentStatus,
                    agent = nextAgent,
                    displayAgent = nextDisplayAgent,
                    title = nextTitle,
                )
            }
        }
        val alerts = if (isTransition(previous, event.agentStatus)) listOf(merged) else emptyList()
        val nextKnown = when {
            merged === previous -> known
            known.isEmpty() -> mapOf(event.paneId to merged)
            else -> LinkedHashMap<String, ClientShellAgent>(mapCapacity(known.size + 1)).apply {
                putAll(known)
                put(event.paneId, merged)
            }
        }
        return AgentStatusUpdate(known = nextKnown, alerts = alerts)
    }

    /** Returns true when [status] needs the user, and [previous] had a different status or no status. */
    private fun isTransition(previous: ClientShellAgent?, status: AgentStatus): Boolean =
        status.requiresAttention && previous?.agentStatus != status

    private fun mapCapacity(expectedSize: Int): Int = when {
        expectedSize < 3 -> expectedSize + 1
        expectedSize < Int.MAX_VALUE / 2 -> (expectedSize / 0.75f + 1f).toInt()
        else -> Int.MAX_VALUE
    }
}
