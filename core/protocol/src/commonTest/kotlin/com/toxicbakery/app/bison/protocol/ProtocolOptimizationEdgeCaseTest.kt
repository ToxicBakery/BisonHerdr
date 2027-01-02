package com.toxicbakery.app.bison.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Edge-case tests for the optimized paths of `:core:protocol`.
 */
class ProtocolOptimizationEdgeCaseTest {

    private val json = Json { encodeDefaults = true }

    @Test
    fun surfaceDeltaAssemblerKeepsEarlierFramesImmutableAcrossPatchesAndScrolls() {
        val assembler = SurfaceDeltaAssembler()
        val initialCells = List(6 * 4) { idx -> CellData(symbol = CellData.symbolForChar('a' + (idx % 26))) }
        val base = PaneSurfaceFrame(
            bootId = "b1",
            revision = 1u,
            frame = FrameData(width = 6u, height = 4u, cells = initialCells),
        )
        val f1 = assembler.commitFullFrame("m1", base).frame
        val f1Snapshot = f1.frame.cells.toList()

        // Apply two patch rows to the same row y = 1.
        val f2 = assertNotNull(
            assembler.applySurfaceDelta(
                "m1",
                PaneSurfacePatch(
                    bootId = "b1",
                    revision = 2u,
                    width = 6u,
                    height = 4u,
                    rows = listOf(
                        PaneSurfacePatchRow(y = 1u, startX = 0u, cells = listOf(CellData("X"), CellData("Y"))),
                        PaneSurfacePatchRow(y = 1u, startX = 1u, cells = listOf(CellData("Z"), CellData("W"))),
                        PaneSurfacePatchRow(y = 99u, startX = 0u, cells = listOf(CellData("!"))),
                        PaneSurfacePatchRow(y = 0u, startX = 5u, cells = listOf(CellData("E"), CellData("O"))),
                        PaneSurfacePatchRow(y = 0u, startX = 9u, cells = listOf(CellData("!"))),
                        PaneSurfacePatchRow(y = 2u, startX = 0u, cells = emptyList()),
                    ),
                ),
            ),
        ).frame
        val f2Snapshot = f2.frame.cells.toList()

        assertEquals("X", f2.frame.cellAt(0, 1)?.symbol)
        assertEquals("Z", f2.frame.cellAt(1, 1)?.symbol)
        assertEquals("W", f2.frame.cellAt(2, 1)?.symbol)
        assertEquals("E", f2.frame.cellAt(5, 0)?.symbol)

        // Full-width scroll up by 1 row with a bottom patch.
        val f3 = assertNotNull(
            assembler.applySurfaceScroll(
                machineId = "m1",
                region = SurfaceRect(0u, 0u, 6u, 4u),
                deltaRows = 1,
                patch = PaneSurfacePatch(
                    bootId = "b1",
                    revision = 3u,
                    width = 6u,
                    height = 4u,
                    rows = listOf(PaneSurfacePatchRow(y = 3u, startX = 0u, cells = listOf(CellData("N")))),
                ),
            ),
        ).frame
        val f3Snapshot = f3.frame.cells.toList()

        assertEquals("X", f3.frame.cellAt(0, 0)?.symbol)
        assertEquals("Z", f3.frame.cellAt(1, 0)?.symbol)
        assertEquals("N", f3.frame.cellAt(0, 3)?.symbol)
        assertSame(CellData.EMPTY, f3.frame.cellAt(1, 3))

        // Partial-width scroll down by 1 row in the right half (cols 3..5, rows 0..3).
        val f4 = assertNotNull(
            assembler.applySurfaceScroll(
                machineId = "m1",
                region = SurfaceRect(3u, 0u, 3u, 4u),
                deltaRows = -1,
            ),
        ).frame

        // Left half stays identical to f3.
        for (r in 0..<4) {
            for (c in 0..<3) {
                assertEquals(f3.frame.cellAt(c, r), f4.frame.cellAt(c, r))
            }
        }
        // Top row of the right half clears to EMPTY, and row 0 moves to row 1.
        for (c in 3..<6) {
            assertSame(CellData.EMPTY, f4.frame.cellAt(c, 0))
            assertEquals(f3.frame.cellAt(c, 0), f4.frame.cellAt(c, 1))
        }

        // Wide partial-width scroll (cols 1..4 of width 6) shifts inner cols and keeps cols 0 and 5 intact.
        val f5 = assertNotNull(
            assembler.applySurfaceScroll(
                machineId = "m1",
                region = SurfaceRect(1u, 0u, 4u, 4u),
                deltaRows = 1,
            ),
        ).frame
        for (r in 0..<4) {
            assertEquals(f4.frame.cellAt(0, r), f5.frame.cellAt(0, r))
            assertEquals(f4.frame.cellAt(5, r), f5.frame.cellAt(5, r))
        }
        for (c in 1..<5) {
            assertEquals(f4.frame.cellAt(c, 1), f5.frame.cellAt(c, 0))
            assertSame(CellData.EMPTY, f5.frame.cellAt(c, 3))
        }

        // Wide partial-width clearAll clears only the region and keeps outer columns intact.
        val f6 = assertNotNull(
            assembler.applySurfaceScroll(
                machineId = "m1",
                region = SurfaceRect(1u, 0u, 4u, 4u),
                deltaRows = 10,
            ),
        ).frame
        for (r in 0..<4) {
            assertEquals(f5.frame.cellAt(0, r), f6.frame.cellAt(0, r))
            assertEquals(f5.frame.cellAt(5, r), f6.frame.cellAt(5, r))
            for (c in 1..<5) {
                assertSame(CellData.EMPTY, f6.frame.cellAt(c, r))
            }
        }

        // Earlier frames stay completely unchanged.
        assertEquals(f1Snapshot, f1.frame.cells.toList())
        assertEquals(f2Snapshot, f2.frame.cells.toList())
        assertEquals(f3Snapshot, f3.frame.cells.toList())
    }

    @Test
    fun surfaceDeltaAssemblerHandlesResizeEmptyScrollAndExtremeDeltaRows() {
        val assembler = SurfaceDeltaAssembler()
        // Under-sized grid pads with CellData.EMPTY.
        val padded = assembler.commitFullFrame(
            "m1",
            PaneSurfaceFrame(
                revision = 1u,
                frame = FrameData(width = 3u, height = 2u, cells = listOf(CellData("A"), CellData("B"))),
            ),
        ).frame
        assertEquals(6, padded.frame.cells.size)
        assertEquals("A", padded.frame.cellAt(0, 0)?.symbol)
        assertEquals("B", padded.frame.cellAt(1, 0)?.symbol)
        assertSame(CellData.EMPTY, padded.frame.cellAt(2, 0))
        assertSame(CellData.EMPTY, padded.frame.cellAt(0, 1))

        // Over-sized grid truncates to width * height.
        val truncated = assembler.commitFullFrame(
            "m1",
            PaneSurfaceFrame(
                revision = 2u,
                frame = FrameData(width = 2u, height = 2u, cells = List(10) { CellData("$it") }),
            ),
        ).frame
        assertEquals(4, truncated.frame.cells.size)
        assertEquals("3", truncated.frame.cellAt(1, 1)?.symbol)

        // No-op patch with empty rows keeps cells intact.
        val emptyPatch = assertNotNull(
            assembler.applyPatch(
                "m1",
                PaneSurfacePatch(revision = 3u, width = 2u, height = 2u, rows = emptyList()),
            ),
        ).frame
        assertEquals(truncated.frame.cells, emptyPatch.frame.cells)

        // No-op scroll with deltaRows == 0 returns the same frame.
        val noOpScroll = assertNotNull(
            assembler.applySurfaceScroll("m1", SurfaceRect(0u, 0u, 2u, 2u), deltaRows = 0),
        ).frame
        assertSame(emptyPatch, noOpScroll)

        // Extreme deltaRows clears the region without integer overflow.
        val clearedFull = assertNotNull(
            assembler.applySurfaceScroll("m1", SurfaceRect(0u, 0u, 2u, 2u), deltaRows = Int.MIN_VALUE),
        ).frame
        for (r in 0..<2) {
            for (c in 0..<2) {
                assertSame(CellData.EMPTY, clearedFull.frame.cellAt(c, r))
            }
        }

        // Scroll with a resize patch discards the old grid and applies the patch cleanly.
        val resizedViaScroll = assertNotNull(
            assembler.applySurfaceScroll(
                machineId = "m1",
                region = SurfaceRect(0u, 0u, 2u, 2u),
                deltaRows = 1,
                patch = PaneSurfacePatch(
                    revision = 4u,
                    width = 4u,
                    height = 3u,
                    rows = listOf(PaneSurfacePatchRow(y = 2u, startX = 1u, cells = listOf(CellData("R")))),
                ),
            ),
        ).frame
        assertEquals(12, resizedViaScroll.frame.cells.size)
        assertEquals("R", resizedViaScroll.frame.cellAt(1, 2)?.symbol)
        assertSame(CellData.EMPTY, resizedViaScroll.frame.cellAt(0, 0))

        // Zero-dimension resize works without divide-by-zero or index errors.
        val zeroGrid = assertNotNull(
            assembler.applyPatch(
                "m1",
                PaneSurfacePatch(revision = 5u, width = 0u, height = 3u),
            ),
        ).frame
        assertEquals(0, zeroGrid.frame.cells.size)
        assertNull(zeroGrid.frame.cellAt(0, 0))
        assertEquals(emptyList(), zeroGrid.frame.cells)
        assertEquals(1, zeroGrid.frame.cells.hashCode())
        assertFalse(zeroGrid.frame.cells.iterator().hasNext())
    }

    @Test
    fun rowBackedCellListPreservesListContractAndJsonRoundTrip() {
        val assembler = SurfaceDeltaAssembler()
        val flat = List(5 * 3) { idx -> CellData(symbol = CellData.symbolForChar('0' + (idx % 10))) }
        val base = PaneSurfaceFrame(
            bootId = "boot-json",
            revision = 1u,
            frame = FrameData(width = 5u, height = 3u, cells = flat),
        )
        assembler.commitFullFrame("m1", base)
        val patched = assertNotNull(
            assembler.applyPatch(
                "m1",
                PaneSurfacePatch(
                    bootId = "boot-json",
                    revision = 2u,
                    width = 5u,
                    height = 3u,
                    rows = listOf(PaneSurfacePatchRow(y = 1u, startX = 2u, cells = listOf(CellData("Q")))),
                ),
            ),
        ).frame

        val expectedFlat = flat.toMutableList().apply { this[1 * 5 + 2] = CellData("Q") }
        val cells = patched.frame.cells
        assertEquals(expectedFlat.size, cells.size)
        assertEquals(expectedFlat, cells)
        assertEquals(cells, expectedFlat)
        assertEquals(expectedFlat.hashCode(), cells.hashCode())
        for (i in expectedFlat.indices) {
            assertEquals(expectedFlat[i], cells[i])
        }
        assertFailsWith<IndexOutOfBoundsException> { cells[-1] }
        assertFailsWith<IndexOutOfBoundsException> { cells[cells.size] }
        assertNull(patched.frame.cellAt(-1, 0))
        assertNull(patched.frame.cellAt(0, -1))
        assertNull(patched.frame.cellAt(5, 0))
        assertNull(patched.frame.cellAt(0, 3))

        // Different cell on the last element breaks equality.
        val diffEnd = assertNotNull(
            assembler.applyPatch(
                "m1",
                PaneSurfacePatch(
                    bootId = "boot-json",
                    revision = 3u,
                    width = 5u,
                    height = 3u,
                    rows = listOf(PaneSurfacePatchRow(y = 2u, startX = 4u, cells = listOf(CellData("!")))),
                ),
            ),
        ).frame
        assertNotEquals(patched.frame, diffEnd.frame)

        // JSON wire serialization matches an equivalent flat FrameData.
        val encoded = json.encodeToString(PaneSurfaceFrame.serializer(), patched)
        val decoded = json.decodeFromString(PaneSurfaceFrame.serializer(), encoded)
        assertEquals(patched, decoded)
    }

    @Test
    fun parseBspPathAndVisibleLayoutHandleAllEdgeCases() {
        assertEquals(emptyList(), parseBspPathFromSplitId(""))
        assertEquals(emptyList(), parseBspPathFromSplitId("   "))
        assertEquals(emptyList(), parseBspPathFromSplitId("root"))
        assertEquals(emptyList(), parseBspPathFromSplitId("s0:root"))
        assertEquals(emptyList(), parseBspPathFromSplitId("s0:ROOT"))
        assertEquals(emptyList(), parseBspPathFromSplitId("s0:  Root  "))
        assertEquals(listOf(false), parseBspPathFromSplitId("s1:l"))
        assertEquals(listOf(false), parseBspPathFromSplitId("s1:L"))
        assertEquals(listOf(false), parseBspPathFromSplitId("s1:0"))
        assertEquals(listOf(true), parseBspPathFromSplitId("s1:r"))
        assertEquals(listOf(true), parseBspPathFromSplitId("s1:R"))
        assertEquals(listOf(true), parseBspPathFromSplitId("s1:1"))
        assertEquals(listOf(false, false), parseBspPathFromSplitId("s2:ll"))
        assertEquals(listOf(false, true), parseBspPathFromSplitId("s2:lr"))
        assertEquals(listOf(true, false), parseBspPathFromSplitId("s2:rl"))
        assertEquals(listOf(true, true), parseBspPathFromSplitId("s2:rr"))
        assertEquals(listOf(false, true, false, true), parseBspPathFromSplitId("s4:01LR"))
        assertEquals(listOf(false, true), parseBspPathFromSplitId("s2:l:r"))
        assertEquals(listOf(false, false, true), parseBspPathFromSplitId("split_0_root"))
        assertEquals(emptyList(), parseBspPathFromSplitId("s1:xyz"))

        // Single zoomed pane with no splits returns the same instance.
        val singleZoomed = PaneLayoutSnapshot(
            zoomed = true,
            panes = listOf(PaneLayoutPane("w1:p1", SurfaceRect(2u, 3u, 80u, 24u), focused = true)),
            splits = emptyList(),
        )
        assertSame(singleZoomed, singleZoomed.visibleLayout("w1:p1"))

        // Non-zero origin outer box across two panes with no focused pane falls back to the first pane.
        val offsetZoomed = PaneLayoutSnapshot(
            zoomed = true,
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(10u, 5u, 40u, 20u), focused = false),
                PaneLayoutPane("w1:p2", SurfaceRect(50u, 5u, 60u, 30u), focused = false),
            ),
        )
        val visible = offsetZoomed.visibleLayout(zoomedPaneId = "missing")
        assertEquals(listOf(PaneLayoutPane("w1:p1", SurfaceRect(10u, 5u, 100u, 30u), focused = false)), visible.panes)
        assertTrue(deriveSplitsFromLayout(PaneLayoutSnapshot(zoomed = false, splits = emptyList())).isEmpty())
    }

    @Test
    fun herdrRpcBuilderMatchesJsonWireFormatForAllMethodsAndEscapesControlChars() {
        val special = buildString {
            append("quote\"slash\\tab\tcr\rnl\nbs\bff\u000C")
            for (code in 0..0x1F) {
                append(code.toChar())
            }
            append("🦬日本語")
        }

        // Check that string escape output matches kotlinx.serialization.json for every control char.
        val promptReq = HerdrRpcBuilder.agentPrompt(target = "w1:p1", text = special, requestId = special)
        val expectedQuotedSpecial = json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(special))
        assertEquals("""{"target":"w1:p1","text":$expectedQuotedSpecial}""", promptReq.paramsJson)
        val ndjson = HerdrRpcBuilder.toNdjsonLine(promptReq)
        assertTrue(ndjson.endsWith("\n"))
        val envelope = json.parseToJsonElement(ndjson.dropLast(1)).jsonObject
        assertEquals(special, envelope.getValue("id").jsonPrimitive.content)
        assertEquals("agent.prompt", envelope.getValue("method").jsonPrimitive.content)
        assertEquals(special, envelope.getValue("params").jsonObject.getValue("text").jsonPrimitive.content)

        // Verify every RPC builder method produces valid, exact JSON.
        assertEquals("""{"active":true}""", HerdrRpcBuilder.clientShellSurfaceSet(true).paramsJson)
        assertEquals("""{"active":false}""", HerdrRpcBuilder.clientShellSurfaceSet(false).paramsJson)
        assertEquals("""{"workspace_id":"w1"}""", HerdrRpcBuilder.workspaceFocus("w1").paramsJson)
        assertEquals("""{"focus":true}""", HerdrRpcBuilder.workspaceCreate().paramsJson)
        assertEquals(
            """{"label":"dev","cwd":"/tmp","focus":false}""",
            HerdrRpcBuilder.workspaceCreate(label = "dev", cwd = "/tmp", focus = false).paramsJson,
        )
        assertEquals(
            """{"branch":"feat/x","workspace_id":"w1","focus":true}""",
            HerdrRpcBuilder.worktreeCreate(branch = "feat/x", workspaceId = "w1").paramsJson,
        )
        assertEquals("""{"tab_id":"w1:t1"}""", HerdrRpcBuilder.tabFocus("w1:t1").paramsJson)
        assertEquals("""{"focus":true}""", HerdrRpcBuilder.tabCreate().paramsJson)
        assertEquals(
            """{"workspace_id":"w1","label":"term","cwd":"/home","focus":false}""",
            HerdrRpcBuilder.tabCreate(workspaceId = "w1", label = "term", cwd = "/home", focus = false).paramsJson,
        )
        assertEquals("""{"pane_id":"w1:p1"}""", HerdrRpcBuilder.paneFocus("w1:p1").paramsJson)
        assertEquals("""{"mode":"toggle"}""", HerdrRpcBuilder.paneZoom().paramsJson)
        assertEquals("""{"pane_id":"w1:p1","mode":"on"}""", HerdrRpcBuilder.paneZoom("w1:p1", "on").paramsJson)
        assertEquals("""{"pane_id":"w1:p1","offset_from_bottom":0}""", HerdrRpcBuilder.paneScroll("w1:p1", -5).paramsJson)
        assertEquals("""{"pane_id":"w1:p1","offset_from_bottom":12}""", HerdrRpcBuilder.paneScroll("w1:p1", 12).paramsJson)
        assertEquals(
            """{"pane_id":"w1:p1","keys":["Ctrl+C","Enter"]}""",
            HerdrRpcBuilder.paneSendKeys("w1:p1", listOf("Ctrl+C", "Enter")).paramsJson,
        )
        assertEquals(
            """{"pane_id":"w1:p1","text":"hi","keys":["Enter"]}""",
            HerdrRpcBuilder.paneSendInput("w1:p1", "hi").paramsJson,
        )
        assertEquals("""{"pane_id":"w1:p1","source":"visible"}""", HerdrRpcBuilder.paneRead("w1:p1").paramsJson)
        assertEquals("""{}""", HerdrRpcBuilder.paneLayout().paramsJson)
        assertEquals("""{"tab_id":"w1:t1"}""", HerdrRpcBuilder.paneLayout("w1:t1").paramsJson)

        val sel = json.parseToJsonElement(
            HerdrRpcBuilder.paneSelectionRead("w1:p1", 1, 2, 3, 4, contentRevision = 99uL).paramsJson,
        ).jsonObject
        assertEquals("w1:p1", sel.getValue("pane_id").jsonPrimitive.content)
        assertEquals(1, sel.getValue("anchor").jsonObject.getValue("row").jsonPrimitive.int)
        assertEquals(2, sel.getValue("anchor").jsonObject.getValue("col").jsonPrimitive.int)
        assertEquals(3, sel.getValue("cursor").jsonObject.getValue("row").jsonPrimitive.int)
        assertEquals(4, sel.getValue("cursor").jsonObject.getValue("col").jsonPrimitive.int)
        assertEquals(99L, sel.getValue("content_revision").jsonPrimitive.long)

        assertEquals(
            """{"pane_id":"w1:p1","query":"err"}""",
            HerdrRpcBuilder.paneCopySearch("w1:p1", "err").paramsJson,
        )

        val ratioObj = json.parseToJsonElement(
            HerdrRpcBuilder.layoutSetSplitRatio(listOf(true, false), 1.5f, tabId = "w1:t1").paramsJson,
        ).jsonObject
        assertEquals("w1:t1", ratioObj.getValue("tab_id").jsonPrimitive.content)
        assertEquals(listOf(true, false), ratioObj.getValue("path").jsonArray.map { it.jsonPrimitive.boolean })
        assertEquals(0.9f, ratioObj.getValue("ratio").jsonPrimitive.float)
    }

    @Test
    fun agentStatusFromWireNamePrioritizedAgentsAndDuplicateSnapshotTransitions() {
        assertEquals(AgentStatus.Unknown, AgentStatus.fromWireName(null))
        assertEquals(AgentStatus.Unknown, AgentStatus.fromWireName(""))
        assertEquals(AgentStatus.Blocked, AgentStatus.fromWireName("blocked"))
        assertEquals(AgentStatus.Blocked, AgentStatus.fromWireName("BLOCKED"))
        assertEquals(AgentStatus.Done, AgentStatus.fromWireName("done"))
        assertEquals(AgentStatus.Done, AgentStatus.fromWireName("Done"))
        assertEquals(AgentStatus.Working, AgentStatus.fromWireName("working"))
        assertEquals(AgentStatus.Working, AgentStatus.fromWireName("WoRkInG"))
        assertEquals(AgentStatus.Idle, AgentStatus.fromWireName("idle"))
        assertEquals(AgentStatus.Idle, AgentStatus.fromWireName("IDLE"))
        assertEquals(AgentStatus.Unknown, AgentStatus.fromWireName("unknown"))
        assertEquals(AgentStatus.Unknown, AgentStatus.fromWireName("busy"))
        assertEquals(AgentStatus.Unknown, AgentStatus.fromWireName("pending"))

        // Already-sorted snapshot returns the exact list with no new sort.
        val sortedAgents = listOf(
            ClientShellAgent(paneId = "w1:p1", agentStatus = AgentStatus.Blocked, focused = true),
            ClientShellAgent(paneId = "w1:p2", agentStatus = AgentStatus.Blocked, focused = false),
            ClientShellAgent(paneId = "w1:p3", agentStatus = AgentStatus.Done),
        )
        val sortedSnapshot = ClientShellSnapshot(agents = sortedAgents)
        assertSame(sortedAgents, sortedSnapshot.prioritizedAgents)

        // Duplicate paneId in one snapshot uses the last entry for transition checks.
        val initial = AgentStatusTransitions.fromSnapshot(
            null,
            listOf(ClientShellAgent(paneId = "w1:p1", agentStatus = AgentStatus.Working)),
        ).known
        val dupToWorking = AgentStatusTransitions.fromSnapshot(
            initial,
            listOf(
                ClientShellAgent(paneId = "w1:p1", agentStatus = AgentStatus.Blocked),
                ClientShellAgent(paneId = "w1:p1", agentStatus = AgentStatus.Working),
            ),
        )
        assertTrue(dupToWorking.alerts.isEmpty())
        assertEquals(AgentStatus.Working, dupToWorking.known.getValue("w1:p1").agentStatus)

        // No-op event returns the same known map instance and zero alerts.
        val noOp = AgentStatusTransitions.fromEvent(
            initial,
            ClientShellAgent(paneId = "w1:p1", agentStatus = AgentStatus.Working),
        )
        assertSame(initial, noOp.known)
        assertTrue(noOp.alerts.isEmpty())
    }
}
