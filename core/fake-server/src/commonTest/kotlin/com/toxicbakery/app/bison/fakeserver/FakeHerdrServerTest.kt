package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.SemanticNotificationBus
import com.toxicbakery.app.bison.ssh.SshDebugLog
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.MachineStore
import com.toxicbakery.app.bison.store.appJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FakeHerdrServerTest {

    @Test
    fun enableSeedsWorkboxAndGpuRigWithMoshBackboneSplitPanesAndBlockedClaudeAgent() = runTest {
        val stateManager = SshStateManager()
        val debugLog = SshDebugLog()
        val snapshotBus = EndpointSnapshotBus()
        val surfaceBus = PaneSurfaceBus()
        val notificationBus = SemanticNotificationBus()

        val fakeServer = FakeHerdrServer(
            machineStore = null,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = surfaceBus,
            semanticNotificationBus = notificationBus,
        )

        assertFalse(fakeServer.isEnabled)
        fakeServer.enable()
        assertTrue(fakeServer.isEnabled)

        assertTrue(stateManager.isMachineConnected("workbox"))
        assertTrue(stateManager.isMachineConnected("gpu-rig"))
        // This version has no Mosh transport (issue #22), so the demo machines use the SSH session backbone.
        assertTrue(stateManager.activeTransportBackbone.value["workbox"] is ActiveBackbone.SshEndpoint)
        assertTrue(stateManager.activeTransportBackbone.value["gpu-rig"] is ActiveBackbone.SshEndpoint)

        val workboxSnapshot = snapshotBus.snapshotFor("workbox")
        assertNotNull(workboxSnapshot)
        assertEquals(3, workboxSnapshot.workspaces.size)
        assertEquals(AgentStatus.Blocked, workboxSnapshot.agents.first { it.name == "claude" }.agentStatus)

        val workboxSurface = surfaceBus.surfaceFor("workbox")
        assertNotNull(workboxSurface)
        assertEquals(3, workboxSurface.panes.size)
        assertEquals(2, workboxSurface.splits.size)

        // Surface lease parking and unparking
        assertTrue(fakeServer.handleSetSurfaceLease("workbox", active = false))
        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value["workbox"])
        assertTrue(fakeServer.handleSetSurfaceLease("workbox", active = true))
        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value["workbox"])

        // Dragging split ratio updates PaneSurfaceFrame splits
        val ratioReq = HerdrRpcBuilder.layoutSetSplitRatio(path = emptyList(), ratio = 0.65f)
        assertNotNull(
            fakeServer.handleEndpointCommand("workbox", ratioReq.method, ratioReq.paramsJson),
        )
        val updatedSurface = surfaceBus.surfaceFor("workbox")
        assertNotNull(updatedSurface)
        assertEquals(0.65f, updatedSurface.splits.first().ratio)

        // Toggling pane zoom collapses splits to emptyList
        val zoomReq = HerdrRpcBuilder.paneZoom(paneId = "w1:p1", mode = "toggle")
        fakeServer.handleEndpointCommand("workbox", zoomReq.method, zoomReq.paramsJson)
        assertTrue(surfaceBus.surfaceFor("workbox")!!.splits.isEmpty())
        fakeServer.handleEndpointCommand("workbox", zoomReq.method, zoomReq.paramsJson)
        assertEquals(2, surfaceBus.surfaceFor("workbox")!!.splits.size)

        // Approving blocked Claude Code agent transitions it from Blocked to Working
        assertTrue(fakeServer.handlePaneInput("workbox", "w1:p1", """{"type":"key","code":"enter"}"""))
        val afterApprove = snapshotBus.snapshotFor("workbox")!!
        assertEquals(
            AgentStatus.Working,
            afterApprove.agents.first { it.name == "claude" }.agentStatus,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun isFakeMachineAcceptsOnlyTheMachinesThatTheServerMade() = runTest {
        val userMachine = HostMachine(
            id = "host-gpu-box-tailnet-ts-net-ian",
            name = "gpu-box",
            hostname = "gpu-box.tailnet.ts.net",
            username = "ian",
        )
        val store = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(
                mapOf(MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(userMachine))),
            ),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        store.awaitLoaded()
        val fakeServer = FakeHerdrServer(
            machineStore = store,
            sshStateManager = SshStateManager(),
            sshDebugLog = SshDebugLog(),
            endpointSnapshotBus = EndpointSnapshotBus(),
            paneSurfaceBus = PaneSurfaceBus(),
            semanticNotificationBus = SemanticNotificationBus(),
        )

        // The seeded demo machines are fake also before enable(). A .ts.net host name does not make a machine fake.
        assertTrue(fakeServer.isFakeMachine(FakeHerdrServer.WORKBOX_ID))
        assertTrue(fakeServer.isFakeMachine(FakeHerdrServer.GPU_RIG_ID))
        assertFalse(fakeServer.isFakeMachine(userMachine.id))

        fakeServer.enable()

        // The server simulates a stored user machine, but the server did not make that machine.
        assertTrue(fakeServer.handleConnect(userMachine.id))
        assertFalse(fakeServer.isFakeMachine(userMachine.id))

        // An id with no store entry gets an ad hoc machine that the server made.
        assertTrue(fakeServer.handleConnect("demo-adhoc"))
        assertTrue(fakeServer.isFakeMachine("demo-adhoc"))
    }

    @Test
    fun agentEndpointCommandsResolveTargetAndRejectInvalidParams() = runTest {
        val snapshotBus = EndpointSnapshotBus()
        val fakeServer = FakeHerdrServer(
            machineStore = null,
            sshStateManager = SshStateManager(),
            sshDebugLog = SshDebugLog(),
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = PaneSurfaceBus(),
            semanticNotificationBus = SemanticNotificationBus(),
        )
        fakeServer.enable()

        // Focus by agent pane ID switches focus from w1:p1 to w1:p3.
        val focusByPaneReq = HerdrRpcBuilder.agentFocus(target = "w1:p3")
        val focusByPaneResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", focusByPaneReq.method, focusByPaneReq.paramsJson),
        )
        assertEquals(
            "w1:p3",
            Json.parseToJsonElement(focusByPaneResp).jsonObject
                .getValue("result").jsonObject
                .getValue("pane_id").jsonPrimitive.content,
        )
        assertEquals("w1:p3", snapshotBus.snapshotFor("workbox")?.focusedPaneId)

        // Focus by agent name switches focus back to w1:p1 (claude).
        val focusByNameReq = HerdrRpcBuilder.agentFocus(target = "claude")
        val focusByNameResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", focusByNameReq.method, focusByNameReq.paramsJson),
        )
        assertEquals(
            "w1:p1",
            Json.parseToJsonElement(focusByNameResp).jsonObject
                .getValue("result").jsonObject
                .getValue("pane_id").jsonPrimitive.content,
        )
        assertEquals("w1:p1", snapshotBus.snapshotFor("workbox")?.focusedPaneId)

        // The old params form with no target fails with invalid_request and does not change the pane.
        val snapshotBeforeOldPrompt = assertNotNull(snapshotBus.snapshotFor("workbox"))
        val titleBeforeOldPrompt = snapshotBeforeOldPrompt.agents.first { it.paneId == "w1:p1" }.title
        val oldPromptResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", "agent.prompt", """{"pane_id":"w1:p1","prompt":"x"}"""),
        )
        assertEquals(
            "invalid_request",
            Json.parseToJsonElement(oldPromptResp).jsonObject
                .getValue("error").jsonObject
                .getValue("code").jsonPrimitive.content,
        )
        val snapshotAfterOldPrompt = assertNotNull(snapshotBus.snapshotFor("workbox"))
        assertEquals(snapshotBeforeOldPrompt.revision, snapshotAfterOldPrompt.revision)
        assertEquals(titleBeforeOldPrompt, snapshotAfterOldPrompt.agents.first { it.paneId == "w1:p1" }.title)

        // An empty text fails with empty_agent_prompt and does not change the pane.
        val emptyPromptReq = HerdrRpcBuilder.agentPrompt(target = "w1:p1", text = "")
        val emptyPromptResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", emptyPromptReq.method, emptyPromptReq.paramsJson),
        )
        assertEquals(
            "empty_agent_prompt",
            Json.parseToJsonElement(emptyPromptResp).jsonObject
                .getValue("error").jsonObject
                .getValue("code").jsonPrimitive.content,
        )
        val snapshotAfterEmptyPrompt = assertNotNull(snapshotBus.snapshotFor("workbox"))
        assertEquals(snapshotBeforeOldPrompt.revision, snapshotAfterEmptyPrompt.revision)
        assertEquals(titleBeforeOldPrompt, snapshotAfterEmptyPrompt.agents.first { it.paneId == "w1:p1" }.title)

        // An unknown target fails with agent_not_found and does not change the blocked agent.
        val missingTargetReq = HerdrRpcBuilder.agentSendKeys(target = "missing", keys = listOf("Enter"))
        val missingTargetResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", missingTargetReq.method, missingTargetReq.paramsJson),
        )
        assertEquals(
            "agent_not_found",
            Json.parseToJsonElement(missingTargetResp).jsonObject
                .getValue("error").jsonObject
                .getValue("code").jsonPrimitive.content,
        )
        assertEquals(
            AgentStatus.Blocked,
            snapshotBus.snapshotFor("workbox")?.agents?.first { it.name == "claude" }?.agentStatus,
        )
    }

    @Test
    fun agentPromptAcceptsTextOfOneSpace() = runTest {
        val fakeServer = FakeHerdrServer(
            machineStore = null,
            sshStateManager = SshStateManager(),
            sshDebugLog = SshDebugLog(),
            endpointSnapshotBus = EndpointSnapshotBus(),
            paneSurfaceBus = PaneSurfaceBus(),
            semanticNotificationBus = SemanticNotificationBus(),
        )
        fakeServer.enable()

        val spacePromptReq = HerdrRpcBuilder.agentPrompt(target = "w1:p1", text = " ")
        val spacePromptResp = assertNotNull(
            fakeServer.handleEndpointCommand("workbox", spacePromptReq.method, spacePromptReq.paramsJson),
        )
        val result = Json.parseToJsonElement(spacePromptResp).jsonObject
            .getValue("result").jsonObject
        assertEquals("agent_prompted", result.getValue("type").jsonPrimitive.content)
        assertEquals("w1:p1", result.getValue("pane_id").jsonPrimitive.content)
    }

    @Test
    fun smallFrameKeepsThePromptRowInViewAndWrapsLongLines() = runTest {
        val surfaceBus = PaneSurfaceBus()
        val fakeServer = FakeHerdrServer(
            machineStore = null,
            sshStateManager = SshStateManager(),
            sshDebugLog = SshDebugLog(),
            endpointSnapshotBus = EndpointSnapshotBus(),
            paneSurfaceBus = surfaceBus,
            semanticNotificationBus = SemanticNotificationBus(),
        )
        fakeServer.enable()

        assertTrue(fakeServer.handleResizeShell("workbox", cols = 40u, rows = 12u))

        val frame = assertNotNull(surfaceBus.surfaceFor("workbox"))
        val pane = frame.panes.first { it.paneId == "w1:p1" }
        val rows = frame.paneRowTexts("w1:p1")
        assertEquals(12, rows.size)

        // The pane has more rows of text than its height. The last row is the prompt, and the cursor is after it.
        assertTrue(rows.last().startsWith("Prompt > "))
        val cursor = assertNotNull(frame.frame.cursor)
        assertEquals(pane.rect.x.toInt() + "Prompt > ".length, cursor.x.toInt())
        assertEquals(pane.rect.y.toInt() + pane.rect.height.toInt() - 1, cursor.y.toInt())

        // A line that is longer than the pane continues on the next rows. No text goes into the next pane.
        assertTrue(pane.rect.width.toInt() < 60)
        assertTrue(rows.joinToString("").contains("[1] Approve (Enter)   [2] Always allow   [3] Cancel (Esc)"))
    }

    @Test
    fun frameShowsThePanesOfTheFocusedTab() = runTest {
        val fixture = FakeServerFixture()

        // The seeded gpu-rig machine has one pane, so its frame has one pane and no split.
        val gpuRigFrame = fixture.frame(FakeHerdrServer.GPU_RIG_ID)
        assertEquals(listOf("w1:p2"), gpuRigFrame.panes.map { it.paneId })
        assertTrue(gpuRigFrame.panes.single().focused)
        assertTrue(gpuRigFrame.splits.isEmpty())

        // The second tab of workbox has one pane. The pane gets the full frame.
        val focusTabReq = HerdrRpcBuilder.tabFocus("w1:t2")
        fixture.command(focusTabReq.method, focusTabReq.paramsJson)

        val frame = fixture.frame()
        val pane = frame.panes.single()
        assertEquals("w1:p4", pane.paneId)
        assertEquals("Gradle Runner", pane.title)
        assertTrue(pane.focused)
        assertEquals(SurfaceRect(0u, 0u, frame.cols, frame.rows), pane.rect)
        assertTrue(frame.splits.isEmpty())
        assertTrue(frame.paneRowTexts("w1:p4").first().contains("Gradle Runner"))
        val cursor = assertNotNull(frame.frame.cursor)
        assertTrue(pane.rect.contains(cursor.x.toInt(), cursor.y.toInt()))

        // The first tab shows its three panes again.
        val focusFirstTabReq = HerdrRpcBuilder.tabFocus("w1:t1")
        fixture.command(focusFirstTabReq.method, focusFirstTabReq.paramsJson)
        assertEquals(listOf("w1:p1", "w1:p2", "w1:p3"), fixture.frame().panes.map { it.paneId })
    }

    @Test
    fun splitShowsTheNewPaneInTheAreaOfItsTarget() = runTest {
        val fixture = FakeServerFixture()
        val areaBefore = fixture.frame().panes.first { it.paneId == "w1:p2" }.rect

        val splitReq = HerdrRpcBuilder.paneSplit(paneId = "w1:p2", direction = "right")
        val newPaneId = fixture.command(splitReq.method, splitReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("pane_id").jsonPrimitive.content

        val frame = fixture.frame()
        assertEquals(listOf("w1:p1", "w1:p2", newPaneId, "w1:p3"), frame.panes.map { it.paneId })
        assertEquals(3, frame.splits.size)
        assertEquals(newPaneId, fixture.snapshot().focusedPaneId)
        assertEquals(listOf(newPaneId), frame.panes.filter { it.focused }.map { it.paneId })

        // The target pane and the new pane divide the area of the target pane. One column is the divider.
        val target = frame.panes.first { it.paneId == "w1:p2" }.rect
        val created = frame.panes.first { it.paneId == newPaneId }.rect
        assertEquals(areaBefore.x, target.x)
        assertEquals(target.x.toInt() + target.width.toInt() + 1, created.x.toInt())
        assertEquals(areaBefore.width.toInt(), target.width.toInt() + 1 + created.width.toInt())
        assertEquals(listOf(areaBefore.y, areaBefore.y), listOf(target.y, created.y))
        assertEquals(listOf(areaBefore.height, areaBefore.height), listOf(target.height, created.height))

        // A split down puts the new pane below its target.
        val splitDownReq = HerdrRpcBuilder.paneSplit(paneId = "w1:p1", direction = "down")
        val lowerPaneId = fixture.command(splitDownReq.method, splitDownReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("pane_id").jsonPrimitive.content
        val upper = fixture.frame().panes.first { it.paneId == "w1:p1" }.rect
        val lower = fixture.frame().panes.first { it.paneId == lowerPaneId }.rect
        assertEquals(upper.x, lower.x)
        assertEquals(upper.y.toInt() + upper.height.toInt() + 1, lower.y.toInt())

        // A split of an unknown pane fails and changes nothing.
        val revisionBefore = fixture.snapshot().revision
        val missingReq = HerdrRpcBuilder.paneSplit(paneId = "w9:p9", direction = "right")
        assertEquals("pane_not_found", fixture.errorCode(missingReq.method, missingReq.paramsJson))
        assertEquals(revisionBefore, fixture.snapshot().revision)
        assertEquals(5, fixture.frame().panes.size)
    }

    @Test
    fun splitRatioChangesTheSplitAtThePath() = runTest {
        val fixture = FakeServerFixture()

        val ratioReq = HerdrRpcBuilder.layoutSetSplitRatio(path = listOf(true), ratio = 0.3f, tabId = "w1:t1")
        fixture.command(ratioReq.method, ratioReq.paramsJson)

        val frame = fixture.frame()
        assertEquals(listOf(0.56f, 0.3f), frame.splits.map { it.ratio })
        // The frame has 36 rows. The upper right pane gets 30 percent of them.
        assertEquals(11, frame.panes.first { it.paneId == "w1:p2" }.rect.height.toInt())
        assertEquals(12, frame.panes.first { it.paneId == "w1:p3" }.rect.y.toInt())
    }

    @Test
    fun typedTextShowsInThePromptOfTheFocusedPane() = runTest {
        val fixture = FakeServerFixture()

        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"text","text":"ls"}"""))
        assertTrue(fixture.frame().paneRowTexts("w1:p1").any { it.startsWith("Prompt > ls") })
        assertTrue(fixture.frame().paneRowTexts("w1:p2").none { it.startsWith("$ ls") })

        val focusReq = HerdrRpcBuilder.paneFocus("w1:p2")
        fixture.command(focusReq.method, focusReq.paramsJson)

        val frame = fixture.frame()
        assertTrue(frame.paneRowTexts("w1:p1").none { it.startsWith("Prompt > ls") })
        assertTrue(frame.paneRowTexts("w1:p2").any { it.startsWith("$ ls") })
        // The cursor is after the typed text in the focused pane.
        val pane = frame.panes.first { it.paneId == "w1:p2" }
        val cursor = assertNotNull(frame.frame.cursor)
        assertEquals(pane.rect.x.toInt() + "$ ls".length, cursor.x.toInt())
        assertTrue(pane.rect.contains(cursor.x.toInt(), cursor.y.toInt()))
    }
}

/** A simulated server with the seeded demo machines, and the buses that it writes to. */
private class FakeServerFixture {
    val snapshotBus = EndpointSnapshotBus()
    val surfaceBus = PaneSurfaceBus()
    val notificationBus = SemanticNotificationBus()
    val server = FakeHerdrServer(
        machineStore = null,
        sshStateManager = SshStateManager(),
        sshDebugLog = SshDebugLog(),
        endpointSnapshotBus = snapshotBus,
        paneSurfaceBus = surfaceBus,
        semanticNotificationBus = notificationBus,
    ).also { it.enable() }

    fun snapshot(machineId: String = FakeHerdrServer.WORKBOX_ID): ClientShellSnapshot =
        assertNotNull(snapshotBus.snapshotFor(machineId))

    fun frame(machineId: String = FakeHerdrServer.WORKBOX_ID): PaneSurfaceFrame =
        assertNotNull(surfaceBus.surfaceFor(machineId))

    /** Sends a command to the workbox machine and returns the answer. */
    suspend fun command(method: String, paramsJson: String): JsonObject =
        Json.parseToJsonElement(
            assertNotNull(server.handleEndpointCommand(FakeHerdrServer.WORKBOX_ID, method, paramsJson)),
        ).jsonObject

    /** Sends a command to the workbox machine and returns the error code of the answer. */
    suspend fun errorCode(method: String, paramsJson: String): String =
        command(method, paramsJson)
            .getValue("error").jsonObject
            .getValue("code").jsonPrimitive.content
}

/** Returns the text of each row of the pane [paneId] of this frame. Each row has the width of the pane. */
private fun PaneSurfaceFrame.paneRowTexts(paneId: String): List<String> {
    val rect = panes.first { it.paneId == paneId }.rect
    return (0 until rect.height.toInt()).map { row ->
        (0 until rect.width.toInt()).joinToString("") { col ->
            frame.cellAt(rect.x.toInt() + col, rect.y.toInt() + row)?.symbol.orEmpty()
        }
    }
}
