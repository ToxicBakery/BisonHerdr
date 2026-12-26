package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.CursorState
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
import kotlin.test.assertNull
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
    fun typedTextStaysWithItsPane() = runTest {
        val fixture = FakeServerFixture()

        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"text","text":"ls"}"""))
        assertTrue(fixture.frame().paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > ls" })

        // The focus moves to pane 2. The text stays in pane 1, and the prompt of pane 2 has no text.
        val focusReq = HerdrRpcBuilder.paneFocus("w1:p2")
        fixture.command(focusReq.method, focusReq.paramsJson)
        var frame = fixture.frame()
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > ls" })
        assertTrue(frame.paneRowTexts("w1:p2").any { it.trimEnd() == "$" })
        assertTrue(frame.paneRowTexts("w1:p2").none { it.startsWith("$ ls") })

        // The text for pane 2 shows only in pane 2. The cursor is after it.
        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p2", """{"type":"text","text":"pwd"}"""))
        frame = fixture.frame()
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > ls" })
        assertTrue(frame.paneRowTexts("w1:p2").any { it.trimEnd() == "$ pwd" })
        val pane = frame.panes.first { it.paneId == "w1:p2" }
        val cursor = assertNotNull(frame.frame.cursor)
        assertEquals(pane.rect.x.toInt() + "$ pwd".length, cursor.x.toInt())
        assertTrue(pane.rect.contains(cursor.x.toInt(), cursor.y.toInt()))

        // Backspace removes one character of the pane that gets the input.
        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p2", """{"type":"key","code":"backspace"}"""))
        frame = fixture.frame()
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > ls" })
        assertTrue(frame.paneRowTexts("w1:p2").any { it.trimEnd() == "$ pw" })
    }

    @Test
    fun closedPaneDoesNotGiveItsTypedTextToADifferentPane() = runTest {
        val fixture = FakeServerFixture()
        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"text","text":"ls"}"""))

        fixture.command("pane.close", """{"pane_id":"w1:p1"}""")

        // Pane 2 gets the focus. Its prompt has no text.
        assertEquals("w1:p2", fixture.snapshot().focusedPaneId)
        assertTrue(fixture.frame().paneRowTexts("w1:p2").any { it.trimEnd() == "$" })
        assertTrue(fixture.frame().paneRowTexts("w1:p2").none { it.startsWith("$ ls") })

        // Text for the closed pane shows in no pane.
        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"text","text":"zz"}"""))
        val frame = fixture.frame()
        assertTrue(frame.panes.all { pane -> frame.paneRowTexts(pane.paneId).none { it.contains("zz") } })
    }

    @Test
    fun paneCloseGivesTheAreaOfThePaneToTheOtherPaneOfItsSplit() = runTest {
        val fixture = FakeServerFixture()
        val rightArea = fixture.frame().splits.first { it.id == "s1:r" }.workspaceRect

        val answer = fixture.command("pane.close", """{"pane_id":"w1:p2"}""")

        assertEquals("ok", answer.getValue("result").jsonObject.getValue("type").jsonPrimitive.content)
        val snapshot = fixture.snapshot()
        assertTrue(snapshot.panes.none { it.paneId == "w1:p2" })
        // The closed pane did not have the focus, so the focus does not change.
        assertEquals("w1:p1", snapshot.focusedPaneId)
        assertEquals("w1:t1", snapshot.focusedTabId)

        val frame = fixture.frame()
        assertEquals(listOf("w1:p1", "w1:p3"), frame.panes.map { it.paneId })
        assertEquals(listOf("s0:root"), frame.splits.map { it.id })
        assertEquals(rightArea, frame.panes.first { it.paneId == "w1:p3" }.rect)
        assertEquals(listOf("w1:p1"), frame.panes.filter { it.focused }.map { it.paneId })
    }

    @Test
    fun closeOfTheFocusedPaneMovesTheFocusAndRemovesTheAgentOfThePane() = runTest {
        val fixture = FakeServerFixture()
        assertEquals(AgentStatus.Blocked, fixture.notificationBus.statusNeedingUser("workbox", "w1:p1"))

        fixture.command("pane.close", """{"pane_id":"w1:p1"}""")

        // The panes 2 and 3 were the other node of the split of pane 1. The first of them gets the focus.
        val snapshot = fixture.snapshot()
        assertEquals("w1:p2", snapshot.focusedPaneId)
        assertEquals(listOf("w1:p2"), snapshot.panes.filter { it.focused }.map { it.paneId })
        assertTrue(snapshot.agents.none { it.paneId == "w1:p1" })

        // The agent of pane 3 stays. It gives its status to the tab and to the workspace.
        assertEquals(AgentStatus.Done, snapshot.tabs.first { it.tabId == "w1:t1" }.agentStatus)
        assertEquals(AgentStatus.Done, snapshot.workspaces.first { it.workspaceId == "w1" }.agentStatus)
        assertNull(fixture.notificationBus.statusNeedingUser("workbox", "w1:p1"))

        val frame = fixture.frame()
        assertEquals(listOf("w1:p2", "w1:p3"), frame.panes.map { it.paneId })
        assertEquals(listOf("w1:p2"), frame.panes.filter { it.focused }.map { it.paneId })
        assertEquals(1, frame.splits.size)
        val upper = frame.panes.first { it.paneId == "w1:p2" }.rect
        assertEquals(SurfaceRect(0u, 0u, frame.cols, 19u), upper)
        val cursor = assertNotNull(frame.frame.cursor)
        assertTrue(upper.contains(cursor.x.toInt(), cursor.y.toInt()))
    }

    @Test
    fun paneCloseStopsTheZoomOfItsTab() = runTest {
        val fixture = FakeServerFixture()
        val zoomReq = HerdrRpcBuilder.paneZoom(paneId = "w1:p1", mode = "on")
        fixture.command(zoomReq.method, zoomReq.paramsJson)
        assertEquals(listOf("w1:p1"), fixture.frame().panes.map { it.paneId })

        fixture.command("pane.close", """{"pane_id":"w1:p1"}""")

        assertFalse(fixture.snapshot().tabs.first { it.tabId == "w1:t1" }.zoomed)
        val frame = fixture.frame()
        assertEquals(listOf("w1:p2", "w1:p3"), frame.panes.map { it.paneId })
        assertTrue(frame.panes.none { it.zoomed })
    }

    @Test
    fun closeOfTheLastPaneOfATabClosesTheTab() = runTest {
        val fixture = FakeServerFixture()

        fixture.command("pane.close", """{"pane_id":"w1:p4"}""")

        val snapshot = fixture.snapshot()
        assertTrue(snapshot.panes.none { it.paneId == "w1:p4" })
        assertEquals(listOf("w1:t1"), snapshot.tabs.filter { it.workspaceId == "w1" }.map { it.tabId })
        // The closed tab did not have the focus, so the focus does not change.
        assertEquals("w1:t1", snapshot.focusedTabId)
        assertEquals("w1:p1", snapshot.focusedPaneId)
        assertEquals(3, fixture.frame().panes.size)
    }

    @Test
    fun renameChangesOnlyTheLabelOfItsWorkspaceOrTab() = runTest {
        val fixture = FakeServerFixture()
        val before = fixture.snapshot()

        val workspaceReq = HerdrRpcBuilder.workspaceRename(workspaceId = "w1", label = "build")
        fixture.command(workspaceReq.method, workspaceReq.paramsJson)
        val tabReq = HerdrRpcBuilder.tabRename(tabId = "w1:t1", label = "logs")
        fixture.command(tabReq.method, tabReq.paramsJson)

        val after = fixture.snapshot()
        assertEquals(
            before.workspaces.map { if (it.workspaceId == "w1") "build" else it.label },
            after.workspaces.map { it.label },
        )
        assertEquals(before.tabs.map { if (it.tabId == "w1:t1") "logs" else it.label }, after.tabs.map { it.label })
        assertEquals(before.focusedPaneId, after.focusedPaneId)

        val noWorkspace = HerdrRpcBuilder.workspaceRename(workspaceId = "w9", label = "x")
        assertEquals("workspace_not_found", fixture.errorCode(noWorkspace.method, noWorkspace.paramsJson))
        val noTab = HerdrRpcBuilder.tabRename(tabId = "w9:t1", label = "x")
        assertEquals("tab_not_found", fixture.errorCode(noTab.method, noTab.paramsJson))
        assertEquals("invalid_request", fixture.errorCode("tab.rename", """{"tab_id":"w1:t1"}"""))
    }

    @Test
    fun tabCloseRemovesThePanesOfTheTabAndMovesTheFocus() = runTest {
        val fixture = FakeServerFixture()

        val answer = fixture.command("tab.close", """{"tab_id":"w1:t1"}""")

        assertEquals("ok", answer.getValue("result").jsonObject.getValue("type").jsonPrimitive.content)
        val snapshot = fixture.snapshot()
        assertEquals(listOf("w1:t2"), snapshot.tabs.filter { it.workspaceId == "w1" }.map { it.tabId })
        assertEquals(listOf("w1:p4"), snapshot.panes.filter { it.workspaceId == "w1" }.map { it.paneId })
        assertTrue(snapshot.agents.isEmpty())
        assertNull(fixture.notificationBus.statusNeedingUser("workbox", "w1:p1"))

        // The closed tab was the first tab of its workspace, so the tab after it gets the focus.
        assertEquals("w1", snapshot.focusedWorkspaceId)
        assertEquals("w1:t2", snapshot.focusedTabId)
        assertEquals("w1:p4", snapshot.focusedPaneId)
        val workspace = snapshot.workspaces.first { it.workspaceId == "w1" }
        assertEquals("w1:t2", workspace.activeTabId)
        assertEquals(AgentStatus.Idle, workspace.agentStatus)
        assertTrue(snapshot.tabs.first { it.tabId == "w1:t2" }.focused)

        val frame = fixture.frame()
        assertEquals(listOf("w1:p4"), frame.panes.map { it.paneId })
        assertTrue(frame.splits.isEmpty())
    }

    @Test
    fun tabCloseGivesTheFocusToTheTabBeforeTheClosedTab() = runTest {
        val fixture = FakeServerFixture()
        val createReq = HerdrRpcBuilder.tabCreate(workspaceId = "w1", label = "third")
        val thirdTabId = fixture.command(createReq.method, createReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("tab_id").jsonPrimitive.content
        assertEquals("w1:t3", thirdTabId)
        assertEquals(thirdTabId, fixture.snapshot().focusedTabId)

        fixture.command("tab.close", """{"tab_id":"w1:t3"}""")

        val snapshot = fixture.snapshot()
        assertEquals("w1:t2", snapshot.focusedTabId)
        assertEquals("w1:p4", snapshot.focusedPaneId)
        assertEquals("w1:t2", snapshot.workspaces.first { it.workspaceId == "w1" }.activeTabId)

        // A new tab does not get the id or the number of the closed tab.
        val nextTabId = fixture.command(createReq.method, createReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("tab_id").jsonPrimitive.content
        assertEquals("w1:t4", nextTabId)
        assertEquals(4, fixture.snapshot().tabs.first { it.tabId == nextTabId }.number)
        assertEquals(fixture.snapshot().panes.size, fixture.snapshot().panes.map { it.paneId }.toSet().size)
    }

    @Test
    fun closeOfATabThatDoesNotHaveTheFocusKeepsTheFocus() = runTest {
        val fixture = FakeServerFixture()

        fixture.command("tab.close", """{"tab_id":"w1:t2"}""")

        val snapshot = fixture.snapshot()
        assertEquals(listOf("w1:t1"), snapshot.tabs.filter { it.workspaceId == "w1" }.map { it.tabId })
        assertEquals("w1:t1", snapshot.focusedTabId)
        assertEquals("w1:p1", snapshot.focusedPaneId)
        assertEquals(AgentStatus.Blocked, snapshot.workspaces.first { it.workspaceId == "w1" }.agentStatus)
        assertEquals(3, fixture.frame().panes.size)
    }

    @Test
    fun closeOfTheLastTabOfAWorkspaceClosesTheWorkspace() = runTest {
        val fixture = FakeServerFixture()

        // Workspace 2 does not have the focus, so the focus does not change.
        fixture.command("tab.close", """{"tab_id":"w2:t1"}""")
        assertEquals(listOf("w1", "w3"), fixture.snapshot().workspaces.map { it.workspaceId })
        assertTrue(fixture.snapshot().panes.none { it.workspaceId == "w2" })
        assertEquals("w1", fixture.snapshot().focusedWorkspaceId)

        // Workspace 1 has the focus and is the first workspace, so the workspace after it gets the focus.
        fixture.command("tab.close", """{"tab_id":"w1:t2"}""")
        fixture.command("tab.close", """{"tab_id":"w1:t1"}""")
        val snapshot = fixture.snapshot()
        assertEquals(listOf("w3"), snapshot.workspaces.map { it.workspaceId })
        assertEquals("w3", snapshot.focusedWorkspaceId)
        assertEquals("w3:t1", snapshot.focusedTabId)
        assertEquals("w3:p1", snapshot.focusedPaneId)
        assertTrue(snapshot.workspaces.single().focused)
        assertEquals(listOf("w3:p1"), fixture.frame().panes.map { it.paneId })

        // The close of the last pane closes its tab and its workspace. The snapshot is then empty.
        fixture.command("pane.close", """{"pane_id":"w3:p1"}""")
        val empty = fixture.snapshot()
        assertTrue(empty.workspaces.isEmpty())
        assertTrue(empty.tabs.isEmpty())
        assertTrue(empty.panes.isEmpty())
        assertNull(empty.focusedWorkspaceId)
        assertNull(empty.focusedTabId)
        assertNull(empty.focusedPaneId)

        // The frame then has the fallback pane of the real client: one pane with the focus, the full frame, and no
        // text. The id of the fallback pane is not in the snapshot, so a close of it fails.
        val frame = fixture.frame()
        val fallback = frame.panes.single()
        assertEquals("w1:p1", fallback.paneId)
        assertEquals("w1:p1", fallback.title)
        assertEquals(SurfaceRect(0u, 0u, frame.cols, frame.rows), fallback.rect)
        assertTrue(fallback.focused)
        assertFalse(fallback.zoomed)
        assertEquals(AgentStatus.Unknown, fallback.agentStatus)
        assertTrue(frame.splits.isEmpty())
        assertTrue(frame.paneRowTexts("w1:p1").all { it.isBlank() })
        assertEquals(CursorState(x = 1u, y = 0u), frame.frame.cursor)
        assertEquals("pane_not_found", fixture.errorCode("pane.close", """{"pane_id":"w1:p1"}"""))

        // A new workspace does not get the id of a closed workspace.
        val createReq = HerdrRpcBuilder.workspaceCreate(label = "again", cwd = null, focus = true)
        fixture.command(createReq.method, createReq.paramsJson)
        assertEquals(listOf("w4"), fixture.snapshot().workspaces.map { it.workspaceId })
        assertEquals(listOf("w4:p1"), fixture.frame().panes.map { it.paneId })
    }

    @Test
    fun newPaneDoesNotGetTheIdOfAClosedPane() = runTest {
        val fixture = FakeServerFixture()
        val splitReq = HerdrRpcBuilder.paneSplit(paneId = "w1:p1", direction = "right")
        val firstPaneId = fixture.command(splitReq.method, splitReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("pane_id").jsonPrimitive.content
        assertEquals("w1:p5", firstPaneId)

        fixture.command("pane.close", """{"pane_id":"w1:p5"}""")
        // The closed pane had the focus. The pane that it came from gets its area and the focus.
        assertEquals("w1:p1", fixture.snapshot().focusedPaneId)
        assertEquals(3, fixture.frame().panes.size)

        val secondPaneId = fixture.command(splitReq.method, splitReq.paramsJson)
            .getValue("result").jsonObject
            .getValue("pane_id").jsonPrimitive.content
        assertEquals("w1:p6", secondPaneId)
    }

    @Test
    fun closeCommandsRejectAnUnknownIdAndAMissingId() = runTest {
        val fixture = FakeServerFixture()
        val before = fixture.snapshot()

        assertEquals("tab_not_found", fixture.errorCode("tab.close", """{"tab_id":"w9:t9"}"""))
        assertEquals("pane_not_found", fixture.errorCode("pane.close", """{"pane_id":"w9:p9"}"""))
        assertEquals("invalid_request", fixture.errorCode("tab.close", "{}"))
        assertEquals("invalid_request", fixture.errorCode("pane.close", "{}"))
        // The id of a pane is not the id of a tab.
        assertEquals("tab_not_found", fixture.errorCode("tab.close", """{"tab_id":"w1:p1"}"""))

        assertEquals(before, fixture.snapshot())
        assertEquals(3, fixture.frame().panes.size)
    }

    @Test
    fun frameSizeHasTheLimitsOfTheRealClient() = runTest {
        val fixture = FakeServerFixture()

        assertTrue(fixture.server.handleResizeShell("workbox", cols = 10u, rows = 4u))
        val small = fixture.frame()
        assertEquals(20, small.cols.toInt())
        assertEquals(8, small.rows.toInt())
        assertEquals(20 * 8, small.frame.cells.size)

        // Each of the three panes has an area in the frame, and the cursor is in the focused pane.
        assertEquals(3, small.panes.size)
        small.panes.forEach { pane ->
            assertTrue(pane.rect.width.toInt() > 0 && pane.rect.height.toInt() > 0)
            assertTrue(pane.rect.x.toInt() + pane.rect.width.toInt() <= 20)
            assertTrue(pane.rect.y.toInt() + pane.rect.height.toInt() <= 8)
        }
        val cursor = assertNotNull(small.frame.cursor)
        assertTrue(small.panes.first { it.focused }.rect.contains(cursor.x.toInt(), cursor.y.toInt()))

        assertTrue(fixture.server.handleResizeShell("workbox", cols = 500u, rows = 500u))
        val large = fixture.frame()
        assertEquals(300, large.cols.toInt())
        assertEquals(150, large.rows.toInt())
    }

    @Test
    fun newConnectionGivesAMachineWithNoWorkspaceItsFirstStateAgain() = runTest {
        val fixture = FakeServerFixture()
        val gpuRig = FakeHerdrServer.GPU_RIG_ID
        val firstSnapshot = fixture.snapshot(gpuRig)

        // The gpu-rig machine has one workspace, one tab, and one pane. One pane close gives the empty state.
        fixture.command("pane.close", """{"pane_id":"w1:p2"}""", gpuRig)
        val empty = fixture.snapshot(gpuRig)
        assertTrue(empty.workspaces.isEmpty())
        assertTrue(empty.panes.isEmpty())
        assertTrue(empty.agents.isEmpty())
        assertEquals(listOf("w1:p1"), fixture.frame(gpuRig).panes.map { it.paneId })

        // The empty state has no target for a new tab or a new split.
        val tabReq = HerdrRpcBuilder.tabCreate(workspaceId = null, label = null)
        assertEquals("workspace_not_found", fixture.errorCode(tabReq.method, tabReq.paramsJson, gpuRig))
        val splitReq = HerdrRpcBuilder.paneSplit(paneId = null, direction = "right")
        assertEquals("pane_not_found", fixture.errorCode(splitReq.method, splitReq.paramsJson, gpuRig))

        // A new connection finds the first workspace, tab, pane, and agent of the machine.
        assertTrue(fixture.server.handleConnect(gpuRig))
        val restored = fixture.snapshot(gpuRig)
        assertEquals(firstSnapshot.workspaces, restored.workspaces)
        assertEquals(firstSnapshot.tabs, restored.tabs)
        assertEquals(firstSnapshot.panes, restored.panes)
        assertEquals(firstSnapshot.agents, restored.agents)
        assertEquals("w1:p2", restored.focusedPaneId)
        assertTrue(restored.revision > empty.revision)
        val frame = fixture.frame(gpuRig)
        assertEquals(listOf("w1:p2"), frame.panes.map { it.paneId })
        assertEquals(restored.revision, frame.revision)

        // A split has a target again.
        assertEquals(
            "w1:p3",
            fixture.command(splitReq.method, splitReq.paramsJson, gpuRig)
                .getValue("result").jsonObject
                .getValue("pane_id").jsonPrimitive.content,
        )
    }

    @Test
    fun newConnectionDoesNotChangeAMachineThatHasAWorkspace() = runTest {
        val fixture = FakeServerFixture()
        fixture.command("pane.close", """{"pane_id":"w1:p2"}""")
        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"text","text":"ls"}"""))
        val before = fixture.snapshot()

        assertTrue(fixture.server.handleConnect(FakeHerdrServer.WORKBOX_ID))

        assertEquals(before, fixture.snapshot())
        val frame = fixture.frame()
        assertEquals(listOf("w1:p1", "w1:p3"), frame.panes.map { it.paneId })
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > ls" })
    }

    @Test
    fun adHocMachineStartsWithTheFirstFrameOfWorkbox() = runTest {
        val fixture = FakeServerFixture()
        val firstFrame = fixture.frame()
        // A change of workbox has no effect on a machine that connects later.
        fixture.command("pane.close", """{"pane_id":"w1:p2"}""")

        assertTrue(fixture.server.handleConnect("demo-adhoc"))

        val snapshot = fixture.snapshot("demo-adhoc")
        assertEquals("boot-demo-adhoc", snapshot.bootId)
        assertEquals(6, snapshot.panes.size)
        val frame = fixture.frame("demo-adhoc")
        assertEquals("boot-demo-adhoc", frame.bootId)
        assertEquals(firstFrame.panes.map { it.paneId to it.rect }, frame.panes.map { it.paneId to it.rect })
        assertEquals(firstFrame.splits, frame.splits)
        assertEquals(firstFrame.frame.cursor, frame.frame.cursor)
        // The panes have the demo texts of workbox, with the name of the new machine.
        assertTrue(frame.paneRowTexts("w1:p1").any { it.contains("Host: demo-adhoc") })
        assertTrue(frame.paneRowTexts("w1:p2").any { it.startsWith("$ herdr api snapshot") })

        // A close on the ad hoc machine has no effect on workbox.
        fixture.command("pane.close", """{"pane_id":"w1:p3"}""", "demo-adhoc")
        assertEquals(listOf("w1:p1", "w1:p2"), fixture.frame("demo-adhoc").panes.map { it.paneId })
        assertEquals(listOf("w1:p1", "w1:p3"), fixture.frame().panes.map { it.paneId })
    }

    @Test
    fun typedCodePointAboveTheBasicPlaneIsOneCellAndOneBackspace() = runTest {
        val fixture = FakeServerFixture()
        // U+1F600 is the surrogate pair D83D DE00.
        val input = "{\"type\":\"text\",\"text\":\"a\uD83D\uDE00\"}"

        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", input))

        var frame = fixture.frame()
        val pane = frame.panes.first { it.paneId == "w1:p1" }
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > a\uD83D\uDE00" })
        // The prompt has 9 cells, and the typed text has 2 cells.
        assertEquals(pane.rect.x.toInt() + 11, assertNotNull(frame.frame.cursor).x.toInt())

        assertTrue(fixture.server.handlePaneInput("workbox", "w1:p1", """{"type":"key","code":"backspace"}"""))
        frame = fixture.frame()
        assertTrue(frame.paneRowTexts("w1:p1").any { it.trimEnd() == "Prompt > a" })
        assertEquals(pane.rect.x.toInt() + 10, assertNotNull(frame.frame.cursor).x.toInt())
    }

    @Test
    fun paneTitleIsTheAgentNameThenThePaneLabel() = runTest {
        val fixture = FakeServerFixture()

        // Panes 1 and 3 have an agent. Pane 2 has no agent, so its title is its label.
        assertEquals(
            listOf("Claude Code", "SSH Session · Pane #2", "Gemini CLI"),
            fixture.frame().panes.map { it.title },
        )
        assertEquals(listOf("Codex CLI"), fixture.frame(FakeHerdrServer.GPU_RIG_ID).panes.map { it.title })

        // After the close of the pane of an agent, no pane has the name of that agent.
        fixture.command("pane.close", """{"pane_id":"w1:p1"}""")
        assertEquals(listOf("SSH Session · Pane #2", "Gemini CLI"), fixture.frame().panes.map { it.title })
    }

    @Test
    fun secondCloseOfTheSameIdFailsAndChangesNothing() = runTest {
        val fixture = FakeServerFixture()

        fixture.command("pane.close", """{"pane_id":"w1:p2"}""")
        val afterPaneClose = fixture.snapshot()
        assertEquals("pane_not_found", fixture.errorCode("pane.close", """{"pane_id":"w1:p2"}"""))
        assertEquals(afterPaneClose, fixture.snapshot())
        assertEquals(listOf("w1:p1", "w1:p3"), fixture.frame().panes.map { it.paneId })

        fixture.command("tab.close", """{"tab_id":"w1:t2"}""")
        val afterTabClose = fixture.snapshot()
        assertEquals("tab_not_found", fixture.errorCode("tab.close", """{"tab_id":"w1:t2"}"""))
        // The pane of the closed tab closed with it.
        assertEquals("pane_not_found", fixture.errorCode("pane.close", """{"pane_id":"w1:p4"}"""))
        assertEquals(afterTabClose, fixture.snapshot())
        assertEquals(listOf("w1:p1", "w1:p3"), fixture.frame().panes.map { it.paneId })
    }

    @Test
    fun closeOfAPaneThatIsNotInViewStopsTheZoomAndKeepsTheFocus() = runTest {
        val fixture = FakeServerFixture()
        val zoomReq = HerdrRpcBuilder.paneZoom(paneId = "w1:p1", mode = "on")
        fixture.command(zoomReq.method, zoomReq.paramsJson)
        assertEquals(listOf("w1:p1"), fixture.frame().panes.map { it.paneId })

        // Pane 3 is not in view while pane 1 has the zoom.
        fixture.command("pane.close", """{"pane_id":"w1:p3"}""")

        val snapshot = fixture.snapshot()
        assertFalse(snapshot.tabs.first { it.tabId == "w1:t1" }.zoomed)
        assertEquals("w1:p1", snapshot.focusedPaneId)
        assertTrue(snapshot.panes.none { it.paneId == "w1:p3" })
        val frame = fixture.frame()
        assertEquals(listOf("w1:p1", "w1:p2"), frame.panes.map { it.paneId })
        assertEquals(listOf("w1:p1"), frame.panes.filter { it.focused }.map { it.paneId })
        assertTrue(frame.panes.none { it.zoomed })
        assertEquals(listOf("s0:root"), frame.splits.map { it.id })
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

    /** Sends a command to a machine and returns the answer. The default machine is workbox. */
    suspend fun command(
        method: String,
        paramsJson: String,
        machineId: String = FakeHerdrServer.WORKBOX_ID,
    ): JsonObject =
        Json.parseToJsonElement(
            assertNotNull(server.handleEndpointCommand(machineId, method, paramsJson)),
        ).jsonObject

    /** Sends a command to a machine and returns the error code of the answer. The default machine is workbox. */
    suspend fun errorCode(
        method: String,
        paramsJson: String,
        machineId: String = FakeHerdrServer.WORKBOX_ID,
    ): String =
        command(method, paramsJson, machineId)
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
