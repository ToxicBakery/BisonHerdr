package com.toxicbakery.app.bison.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Deterministic time and correctness checks for the hot paths of `:core:protocol`.
 */
class ProtocolHotPathBenchmarkTest {

    @Test
    fun hotPathTimingsAndCorrectness() {
        val width = 200
        val height = 60
        val fullCells = List(width * height) { index ->
            CellData(
                symbol = CellData.symbolForChar((' ' + (index % 95))),
                fg = CellData.rgbColor(0xEB, 0xDB, 0xB2),
            )
        }
        val baseFrame = PaneSurfaceFrame(
            bootId = "boot-bench",
            revision = 1u,
            frame = FrameData(
                width = width.toUShort(),
                height = height.toUShort(),
                cells = fullCells,
                cursor = CursorState(x = 0u, y = 59u),
            ),
        )
        val rowA = List(width) { col ->
            CellData(
                symbol = CellData.symbolForChar(('A' + (col % 26))),
                fg = CellData.rgbColor(0xB8, 0xBB, 0x26),
            )
        }
        val rowB = List(width) { col ->
            CellData(
                symbol = CellData.symbolForChar(('a' + (col % 26))),
                fg = CellData.rgbColor(0xD7, 0x99, 0x21),
            )
        }
        val twoRowPatch = PaneSurfacePatch(
            bootId = "boot-bench",
            revision = 2u,
            width = width.toUShort(),
            height = height.toUShort(),
            rows = listOf(
                PaneSurfacePatchRow(y = 0u, startX = 0u, cells = rowA),
                PaneSurfacePatchRow(y = 59u, startX = 0u, cells = rowB),
            ),
        )
        val singleBottomRowPatch = PaneSurfacePatch(
            bootId = "boot-bench",
            revision = 3u,
            width = width.toUShort(),
            height = height.toUShort(),
            rows = listOf(
                PaneSurfacePatchRow(y = 59u, startX = 0u, cells = rowB),
            ),
        )

        val deltaAssembler = SurfaceDeltaAssembler()
        deltaAssembler.commitFullFrame("bench", baseFrame)
        val deltaNanos = measureMedianNanos(warmup = 5_000, iterations = 2_000) { iter ->
            val result = deltaAssembler.applySurfaceDelta(
                "bench",
                twoRowPatch.copy(revision = (iter + 2).toULong()),
            )
            assertNotNull(result)
            result.frame.frame.cellAt(10, 59)?.symbol?.length ?: 0
        }

        val fullScrollAssembler = SurfaceDeltaAssembler()
        fullScrollAssembler.commitFullFrame("bench", baseFrame)
        val fullRegion = SurfaceRect(0u, 0u, width.toUShort(), height.toUShort())
        val fullScrollNanos = measureMedianNanos(warmup = 5_000, iterations = 2_000) { iter ->
            val result = fullScrollAssembler.applySurfaceScroll(
                machineId = "bench",
                region = fullRegion,
                deltaRows = 1,
                patch = singleBottomRowPatch.copy(revision = (iter + 2).toULong()),
            )
            assertNotNull(result)
            result.frame.frame.cellAt(0, 59)?.symbol?.length ?: 0
        }

        val partialScrollAssembler = SurfaceDeltaAssembler()
        partialScrollAssembler.commitFullFrame("bench", baseFrame)
        val partialRegion = SurfaceRect(0u, 0u, 100u, height.toUShort())
        val partialScrollNanos = measureMedianNanos(warmup = 2_000, iterations = 1_000) { iter ->
            val result = partialScrollAssembler.applySurfaceScroll(
                machineId = "bench",
                region = partialRegion,
                deltaRows = 1,
                patch = singleBottomRowPatch.copy(revision = (iter + 2).toULong()),
            )
            assertNotNull(result)
            result.frame.frame.cellAt(0, 59)?.symbol?.length ?: 0
        }

        val frameA = assertNotNull(deltaAssembler.applySurfaceDelta("bench", twoRowPatch)).frame.frame
        val diffBottomPatch = twoRowPatch.copy(
            revision = 9999u,
            rows = listOf(
                PaneSurfacePatchRow(
                    y = 59u,
                    startX = 199u,
                    cells = listOf(CellData(symbol = "!")),
                ),
            ),
        )
        val frameB = assertNotNull(deltaAssembler.applySurfaceDelta("bench", diffBottomPatch)).frame.frame
        assertFalse(frameA == frameB)

        val cellScanNanos = measureMedianNanos(warmup = 500, iterations = 500) {
            var count = 0
            for (r in 0..<height) {
                for (c in 0..<width) {
                    if (frameA.cellAt(c, r) != null) count++
                }
            }
            count
        }

        val frameEqNanos = measureMedianNanos(warmup = 5_000, iterations = 5_000) {
            if (frameA == frameB) 1 else 0
        }

        val layout = PaneLayoutSnapshot(
            workspaceId = "w1",
            tabId = "w1:t1",
            zoomed = false,
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 100u, 60u), focused = true),
                PaneLayoutPane("w1:p2", SurfaceRect(100u, 0u, 100u, 30u), focused = false),
                PaneLayoutPane("w1:p3", SurfaceRect(100u, 30u, 50u, 30u), focused = false),
                PaneLayoutPane("w1:p4", SurfaceRect(150u, 30u, 50u, 30u), focused = false),
            ),
            splits = listOf(
                PaneLayoutSplit("s0:root", PaneSurfaceSplitDirection.Vertical, 0.5f, SurfaceRect(0u, 0u, 200u, 60u)),
                PaneLayoutSplit("s1:r", PaneSurfaceSplitDirection.Horizontal, 0.5f, SurfaceRect(100u, 0u, 100u, 60u)),
                PaneLayoutSplit("s2:rl", PaneSurfaceSplitDirection.Vertical, 0.5f, SurfaceRect(100u, 30u, 100u, 30u)),
            ),
        )
        val zoomedLayout = layout.copy(zoomed = true)
        val layoutNanos = measureMedianNanos(warmup = 10_000, iterations = 20_000) {
            val splits = deriveSplitsFromLayout(layout)
            val visible = zoomedLayout.visibleLayout("w1:p3")
            splits.size + visible.panes.size
        }

        val paneIds = listOf("w1:p1", "w1:p2", "w1:p3", "w1:p4")
        val splitPath = listOf(false, true)
        val rpcNanos = measureMedianNanos(warmup = 10_000, iterations = 10_000) { iter ->
            val r1 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.paneRead("w1:p1"))
            val r2 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.paneScroll("w1:p1", iter and 63))
            val r3 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.paneSendInput("w1:p1", "cargo test --all"))
            val r4 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.layoutSetSplitRatio(splitPath, 0.5f, "w1:t1"))
            val r5 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.agentStatusSubscribe(paneIds))
            val r6 = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.clientShellSurfaceSet(active = true))
            r1.length + r2.length + r3.length + r4.length + r5.length + r6.length
        }

        val agents = listOf(
            ClientShellAgent(paneId = "w1:p1", agent = "claude", displayAgent = "Claude", agentStatus = AgentStatus.Working, focused = true),
            ClientShellAgent(paneId = "w1:p2", agent = "codex", displayAgent = "Codex", agentStatus = AgentStatus.Idle),
            ClientShellAgent(paneId = "w1:p3", agent = "claude", displayAgent = "Claude", agentStatus = AgentStatus.Blocked),
            ClientShellAgent(paneId = "w1:p4", agent = "gemini", displayAgent = "Gemini", agentStatus = AgentStatus.Done),
            ClientShellAgent(paneId = "w2:p1", agent = "claude", displayAgent = "Claude", agentStatus = AgentStatus.Working),
            ClientShellAgent(paneId = "w2:p2", agent = "codex", displayAgent = "Codex", agentStatus = AgentStatus.Idle),
        )
        val snapshot = ClientShellSnapshot(revision = 42u, agents = agents)
        val initialKnown = AgentStatusTransitions.fromSnapshot(null, agents).known
        val noOpEvent = ClientShellAgent(paneId = "w1:p1", agent = "claude", displayAgent = "Claude", agentStatus = AgentStatus.Working)
        val snapshotNanos = measureMedianNanos(warmup = 10_000, iterations = 20_000) {
            val s1 = AgentStatus.fromWireName("working")
            val s2 = AgentStatus.fromWireName("blocked")
            val s3 = AgentStatus.fromWireName("unknown_future_status")
            val ordered = snapshot.prioritizedAgents
            val snapUpdate = AgentStatusTransitions.fromSnapshot(initialKnown, agents)
            val eventUpdate = AgentStatusTransitions.fromEvent(initialKnown, noOpEvent)
            s1.priorityOrder + s2.priorityOrder + s3.priorityOrder + ordered.size + snapUpdate.alerts.size + eventUpdate.alerts.size
        }

        assertEquals(6, snapshot.prioritizedAgents.size)
        assertTrue(deltaNanos > 0L)
        println(
            "PROTOCOL_BENCH " +
                "delta2rows_us=${deltaNanos / 1_000} " +
                "fullScroll_us=${fullScrollNanos / 1_000} " +
                "partialScroll_us=${partialScrollNanos / 1_000} " +
                "cellScan_us=${cellScanNanos / 1_000} " +
                "frameEq_us=${frameEqNanos / 1_000} " +
                "layout_us=${layoutNanos / 1_000} " +
                "rpc_us=${rpcNanos / 1_000} " +
                "snapshot_us=${snapshotNanos / 1_000}",
        )
    }

    private inline fun measureMedianNanos(
        warmup: Int,
        iterations: Int,
        trials: Int = 5,
        block: (Int) -> Int,
    ): Long {
        var sink = 0
        for (i in 0..<warmup) {
            sink = sink xor block(i)
        }
        val samples = LongArray(trials)
        for (t in 0..<trials) {
            val mark = TimeSource.Monotonic.markNow()
            for (i in 0..<iterations) {
                sink = sink xor block(i)
            }
            samples[t] = mark.elapsedNow().inWholeNanoseconds
        }
        samples.sort()
        // Keep the loop result live so the runtime cannot remove the work.
        if (sink == Int.MIN_VALUE) println(sink)
        return samples[trials / 2]
    }
}
