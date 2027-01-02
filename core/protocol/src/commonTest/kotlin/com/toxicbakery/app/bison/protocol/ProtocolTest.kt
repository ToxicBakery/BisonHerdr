package com.toxicbakery.app.bison.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class ProtocolTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    @Test
    fun agentStatusOrderingAndUnknownFallback() {
        val statuses = listOf(
            AgentStatus.Unknown,
            AgentStatus.Idle,
            AgentStatus.Working,
            AgentStatus.Done,
            AgentStatus.Blocked,
        )
        assertEquals(
            listOf(
                AgentStatus.Blocked,
                AgentStatus.Done,
                AgentStatus.Working,
                AgentStatus.Idle,
                AgentStatus.Unknown,
            ),
            statuses.sortedBy { it.priorityOrder },
        )

        val snapshotJson = """
            {
              "boot_id": "boot-v1",
              "revision": 7,
              "focused_workspace_id": "w1",
              "focused_tab_id": "w1:t1",
              "focused_pane_id": "w1:p1",
              "workspaces": [
                {
                  "workspace_id": "w1",
                  "label": "repo",
                  "agent_status": "future_status_from_new_server"
                }
              ],
              "agents": [
                {
                  "pane_id": "w1:p2",
                  "display_agent": "Codex",
                  "agent_status": "working"
                },
                {
                  "pane_id": "w1:p1",
                  "display_agent": "Claude",
                  "agent_status": "blocked"
                }
              ]
            }
        """.trimIndent()
        val decoded = json.decodeFromString<ClientShellSnapshot>(snapshotJson)
        assertEquals(AgentStatus.Unknown, decoded.workspaces.first().agentStatus)
        assertEquals(listOf("w1:p1", "w1:p2"), decoded.prioritizedAgents.map { it.paneId })
    }

    @Test
    fun deriveSplitsFromLayoutComputesBspPathsAndHitRectsAndRespectsZoom() {
        val layout = PaneLayoutSnapshot(
            workspaceId = "w1",
            tabId = "w1:t1",
            zoomed = false,
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 70u, 42u), focused = true),
                PaneLayoutPane("w1:p2", SurfaceRect(70u, 0u, 70u, 21u), focused = false),
                PaneLayoutPane("w1:p3", SurfaceRect(70u, 21u, 70u, 21u), focused = false),
            ),
            splits = listOf(
                PaneLayoutSplit(
                    id = "s0:root",
                    direction = PaneSurfaceSplitDirection.Vertical,
                    ratio = 0.5f,
                    rect = SurfaceRect(0u, 0u, 140u, 42u),
                ),
                PaneLayoutSplit(
                    id = "s1:r",
                    direction = PaneSurfaceSplitDirection.Horizontal,
                    ratio = 0.5f,
                    rect = SurfaceRect(70u, 0u, 70u, 42u),
                ),
                PaneLayoutSplit(
                    id = "s2:lr",
                    direction = PaneSurfaceSplitDirection.Vertical,
                    ratio = 0.5f,
                    rect = SurfaceRect(0u, 0u, 70u, 42u),
                ),
            ),
        )

        val splits = deriveSplitsFromLayout(layout)
        assertEquals(3, splits.size)

        assertEquals(emptyList(), splits[0].path)
        assertEquals(SurfaceRect(70u, 0u, 1u, 42u), splits[0].hitRect)

        assertEquals(listOf(true), splits[1].path)
        assertEquals(SurfaceRect(70u, 21u, 70u, 1u), splits[1].hitRect)

        assertEquals(listOf(false, true), splits[2].path)
        assertEquals(SurfaceRect(35u, 0u, 1u, 42u), splits[2].hitRect)

        val zoomedSplits = deriveSplitsFromLayout(layout.copy(zoomed = true))
        assertTrue(zoomedSplits.isEmpty())
    }

    @Test
    fun theVisibleLayoutOfAZoomedTabIsOnePaneWithTheAreaOfTheTab() {
        // Herdr 0.9.5 keeps the split sizes of all panes in the layout of a zoomed tab.
        val layout = PaneLayoutSnapshot(
            workspaceId = "w1",
            tabId = "w1:t1",
            zoomed = true,
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 120u, 20u), focused = true),
                PaneLayoutPane("w1:p5", SurfaceRect(0u, 20u, 120u, 20u), focused = false),
            ),
            splits = listOf(
                PaneLayoutSplit(
                    id = "split_0_root",
                    direction = PaneSurfaceSplitDirection.Horizontal,
                    ratio = 0.5f,
                    rect = SurfaceRect(0u, 0u, 120u, 40u),
                ),
            ),
        )
        val area = SurfaceRect(0u, 0u, 120u, 40u)

        val visible = layout.visibleLayout(zoomedPaneId = "w1:p5")
        assertEquals(listOf(PaneLayoutPane("w1:p5", area, focused = false)), visible.panes)
        assertTrue(visible.splits.isEmpty())

        // A pane of a different tab cannot fill this tab, so the pane with the focus fills it.
        assertEquals(listOf("w1:p1"), layout.visibleLayout(zoomedPaneId = "w2:p1").panes.map { it.paneId })
        assertEquals(listOf(area), layout.visibleLayout(zoomedPaneId = null).panes.map { it.rect })

        val notZoomed = layout.copy(zoomed = false)
        assertEquals(notZoomed, notZoomed.visibleLayout(zoomedPaneId = "w1:p5"))
        val empty = PaneLayoutSnapshot(zoomed = true)
        assertEquals(empty, empty.visibleLayout(zoomedPaneId = "w1:p1"))
    }

    @Test
    fun theNameRequestsAndTheSplitRequestUseTheParameterNamesOfHerdr() {
        val renameWorkspace = HerdrRpcBuilder.workspaceRename(workspaceId = "w1", label = "build")
        assertEquals("workspace.rename", renameWorkspace.method)
        assertEquals("""{"workspace_id":"w1","label":"build"}""", renameWorkspace.paramsJson)

        val renameTab = HerdrRpcBuilder.tabRename(tabId = "w1:t2", label = "logs")
        assertEquals("tab.rename", renameTab.method)
        assertEquals("""{"tab_id":"w1:t2","label":"logs"}""", renameTab.paramsJson)

        // Herdr ignores `pane_id` in a split request, and then splits the pane with its own focus.
        val split = HerdrRpcBuilder.paneSplit(paneId = "w1:p2", direction = "right")
        assertTrue(split.paramsJson.contains(""""target_pane_id":"w1:p2"""))
        assertFalse(split.paramsJson.contains(""""pane_id"""))
    }

    @Test
    fun surfaceDeltaAssemblerAppliesFullReuseScrollAndDeltaWithPresentationFence() {
        val assembler = SurfaceDeltaAssembler()
        assembler.onPresentationSync("workbox", 4u)

        val initialCells = List(4 * 3) { idx -> CellData(symbol = "${idx % 10}") }
        val baseFrame = PaneSurfaceFrame(
            bootId = "boot-1",
            revision = 1u,
            frame = FrameData(
                width = 4u,
                height = 3u,
                cells = initialCells,
                cursor = CursorState(x = 0u, y = 0u),
            ),
            presentationEpoch = 4u,
        )

        val committedResult = assembler.commitFullFrame("workbox", baseFrame)
        assertNotNull(committedResult.presentationReadyControl)
        assertEquals(
            "endpoint.presentation.ready.v1",
            committedResult.presentationReadyControl.kind,
        )
        assertEquals("""{"epoch":4}""", committedResult.presentationReadyControl.dataJson)

        // Reuse keeps cells while updating revision
        val reused = assembler.applySurfaceReuse(
            "workbox",
            baseFrame.copy(
                revision = 2u,
                frame = FrameData(width = 4u, height = 3u, cells = emptyList()),
            ),
        )
        assertEquals(2uL, reused.frame.revision)
        assertEquals("0", reused.frame.frame.cellAt(0, 0)?.symbol)
        assertNull(reused.presentationReadyControl)

        // Patch row 1 starting at col 1
        val patch = PaneSurfacePatch(
            bootId = "boot-1",
            revision = 3u,
            width = 4u,
            height = 3u,
            rows = listOf(
                PaneSurfacePatchRow(
                    y = 1u,
                    startX = 1u,
                    cells = listOf(CellData(symbol = "A"), CellData(symbol = "B")),
                ),
            ),
        )
        val patched = assembler.applySurfaceDelta("workbox", patch)
        assertNotNull(patched)
        assertEquals("A", patched.frame.frame.cellAt(1, 1)?.symbol)
        assertEquals("B", patched.frame.frame.cellAt(2, 1)?.symbol)

        // Scroll region up by 1 row (row 1 moves to row 0)
        val scrolled = assembler.applySurfaceScroll(
            machineId = "workbox",
            region = SurfaceRect(0u, 0u, 4u, 3u),
            deltaRows = 1,
        )
        assertNotNull(scrolled)
        assertEquals("A", scrolled.frame.frame.cellAt(1, 0)?.symbol)
        assertSame(CellData.EMPTY, scrolled.frame.frame.cellAt(1, 2))

        // Scroll region down by 1 row with an inline trailing patch on row 0
        val scrolledDownWithPatch = assembler.applySurfaceScroll(
            machineId = "workbox",
            region = SurfaceRect(0u, 0u, 4u, 3u),
            deltaRows = -1,
            patch = PaneSurfacePatch(
                bootId = "boot-1",
                revision = 4u,
                width = 4u,
                height = 3u,
                rows = listOf(
                    PaneSurfacePatchRow(
                        y = 0u,
                        startX = 0u,
                        cells = listOf(CellData(symbol = "Z")),
                    ),
                ),
            ),
        )
        assertNotNull(scrolledDownWithPatch)
        assertEquals(4uL, scrolledDownWithPatch.frame.revision)
        assertEquals("Z", scrolledDownWithPatch.frame.frame.cellAt(0, 0)?.symbol)
        assertEquals("A", scrolledDownWithPatch.frame.frame.cellAt(1, 1)?.symbol)
        assertEquals("B", scrolledDownWithPatch.frame.frame.cellAt(2, 1)?.symbol)
    }

    @Test
    fun cellDataSymbolLookupReusesAsciiAndFormatsUnicodeCodepoints() {
        assertSame(CellData.symbolForChar('A'), CellData.symbolForChar('A'))
        assertSame(CellData.symbolForChar(' '), CellData.symbolForCodepoint(32))
        assertEquals("❯", CellData.symbolForChar('❯'))
        assertEquals("❯", CellData.symbolForCodepoint(0x276F))
        assertEquals("🦬", CellData.symbolForCodepoint(0x1F9AC))
    }

    @Test
    fun herdrRpcBuilderBuildsExpectedPayloadsAndUsesVisibleForWorkingOrBlockedAgents() {
        val blockedRead = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Blocked,
        )
        assertTrue(blockedRead.paramsJson.contains(""""source":"visible""""))

        val workingRead = HerdrRpcBuilder.agentRead(
            target = "w1:p2",
            agentStatus = AgentStatus.Working,
        )
        assertTrue(workingRead.paramsJson.contains(""""source":"visible""""))

        val idleRead = HerdrRpcBuilder.agentRead(
            target = "w1:p3",
            agentStatus = AgentStatus.Idle,
        )
        assertTrue(idleRead.paramsJson.contains(""""source":"recent""""))

        val splitRatioReq = HerdrRpcBuilder.layoutSetSplitRatio(
            path = listOf(false, true),
            ratio = 0.65f,
            tabId = "w1:t1",
        )
        assertEquals("layout.set_split_ratio", splitRatioReq.method)
        assertTrue(splitRatioReq.paramsJson.contains(""""path":[false,true]"""))

        val ndjson = HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.clientShellSurfaceSet(active = false))
        assertTrue(ndjson.endsWith("\n"))
        assertTrue(ndjson.contains(""""method":"client_shell.surface.set""""))
    }

    @Test
    fun moshBootstrapConfigParsesUntaggedAndTaggedConnectBannersAndTerminalId() {
        val banner = """
            Warning: Permanently added '100.64.0.12' (ED25519) to the list of known hosts.

            MOSH CONNECT 60004 4k9X2vL8pQ1mN7zR3wT6yA
            mosh-server (mosh 1.4.0) [build mosh 1.4.0]
            [mosh-server detached, pid = 4242]
        """.trimIndent()

        val parsed = MoshBootstrapConfig.parseMoshConnectLine(banner)
        assertNotNull(parsed)
        assertEquals(60004, parsed.udpPort)
        assertEquals("4k9X2vL8pQ1mN7zR3wT6yA", parsed.sessionKey)
        assertNull(parsed.paneId)
        assertEquals(4242L, parsed.pid)
        assertNull(MoshBootstrapConfig.parseMoshConnectLine("no mosh connect here"))

        val taggedBatch = """
            ${MoshBootstrapConfig.PANE_TAG_PREFIX}	w1:p1	MOSH CONNECT 60001 AAAAAAAAAAAAAAAAAAAAAA
            ${MoshBootstrapConfig.PANE_TAG_PREFIX}	w1:p1	[mosh-server detached, pid = 1001]
            ${MoshBootstrapConfig.PANE_TAG_PREFIX}	w1:p2	mosh-server needs a UTF-8 native locale to run.
            ${MoshBootstrapConfig.PANE_TAG_PREFIX}	w1:p3	[mosh-server detached, pid = 1003]
            ${MoshBootstrapConfig.PANE_TAG_PREFIX}	w1:p3	MOSH CONNECT 60003 BBBBBBBBBBBBBBBBBBBBBB
        """.trimIndent()

        val pane1 = MoshBootstrapConfig.parseMoshConnectLine(taggedBatch, paneTag = "w1:p1")
        assertNotNull(pane1)
        assertEquals(60001, pane1.udpPort)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAA", pane1.sessionKey)
        assertEquals("w1:p1", pane1.paneId)
        assertEquals(1001L, pane1.pid)

        assertNull(MoshBootstrapConfig.parseMoshConnectLine(taggedBatch, paneTag = "w1:p2"))

        val pane3 = MoshBootstrapConfig.parseMoshConnectLine(taggedBatch, paneTag = "w1:p3")
        assertNotNull(pane3)
        assertEquals(60003, pane3.udpPort)
        assertEquals("BBBBBBBBBBBBBBBBBBBBBB", pane3.sessionKey)
        assertEquals("w1:p3", pane3.paneId)
        assertEquals(1003L, pane3.pid)

        val paneJson = """
            {"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-abc-123","focused":true}
        """.trimIndent()
        val decodedPane = json.decodeFromString<ClientShellPane>(paneJson)
        assertEquals("term-abc-123", decodedPane.terminalId)

        assertTrue(MoshBootstrapConfig.isFocusRpcRequiringApiSocketInMoshMode("workspace.focus"))
        assertTrue(MoshBootstrapConfig.isFocusRpcRequiringApiSocketInMoshMode("tab.focus"))
        assertTrue(MoshBootstrapConfig.isFocusRpcRequiringApiSocketInMoshMode("pane.focus"))
        assertTrue(MoshBootstrapConfig.isFocusRpcRequiringApiSocketInMoshMode("agent.focus"))
        assertFalse(MoshBootstrapConfig.isFocusRpcRequiringApiSocketInMoshMode("pane.scroll"))
        assertTrue(MoshBootstrapConfig.isClientShellSupportedMethod("client_shell.surface.set"))
        assertFalse(MoshBootstrapConfig.isClientShellSupportedMethod("agent.prompt"))
    }

    @Test
    fun clientKeyEventEncodesAndDecodesNewCodesAndLegacyJson() {
        val functionKeys = listOf(
            ClientKeyCode.F1,
            ClientKeyCode.F2,
            ClientKeyCode.F3,
            ClientKeyCode.F4,
            ClientKeyCode.F5,
            ClientKeyCode.F6,
            ClientKeyCode.F7,
            ClientKeyCode.F8,
            ClientKeyCode.F9,
            ClientKeyCode.F10,
            ClientKeyCode.F11,
            ClientKeyCode.F12,
        )
        for (code in functionKeys + ClientKeyCode.Space) {
            val event = ClientPaneInputEvent.Key(
                ClientKeyEvent(code = code, ctrl = true, alt = true, shift = true, superKey = true),
            )
            val encoded = json.encodeToString(ClientPaneInputEvent.serializer(), event)
            assertEquals(event, json.decodeFromString(ClientPaneInputEvent.serializer(), encoded))
            assertNull(event.event.resolvedCharacter)
        }

        val charEvent = ClientPaneInputEvent.Key(
            ClientKeyEvent(code = ClientKeyCode.Character, ctrl = true, shift = true, character = "a"),
        )
        val charJson = json.encodeToString(ClientPaneInputEvent.serializer(), charEvent)
        assertTrue(charJson.contains(""""code":"char""""))
        assertTrue(charJson.contains(""""character":"a""""))
        val decodedChar = json.decodeFromString(ClientPaneInputEvent.serializer(), charJson)
        assertEquals(charEvent, decodedChar)
        assertEquals("a", charEvent.event.resolvedCharacter)
        assertNull(ClientKeyEvent(code = ClientKeyCode.Character, character = "").resolvedCharacter)
        assertNull(ClientKeyEvent(code = ClientKeyCode.Character).resolvedCharacter)

        // Old JSON without the character field and with legacy character codes still decodes.
        val legacyCodes = mapOf(
            "char_c" to (ClientKeyCode.CharC to "c"),
            "char_b" to (ClientKeyCode.CharB to "b"),
            "char_d" to (ClientKeyCode.CharD to "d"),
            "char_z" to (ClientKeyCode.CharZ to "z"),
            "char_y" to (ClientKeyCode.CharY to "y"),
            "char_n" to (ClientKeyCode.CharN to "n"),
        )
        for ((serialName, expected) in legacyCodes) {
            val oldJson = """{"type":"key","event":{"code":"$serialName","ctrl":true}}"""
            val decoded = json.decodeFromString(ClientPaneInputEvent.serializer(), oldJson)
            val expectedEvent = ClientKeyEvent(code = expected.first, ctrl = true)
            assertEquals(ClientPaneInputEvent.Key(expectedEvent), decoded)
            assertEquals(expected.second, expectedEvent.resolvedCharacter)
        }

        val legacyChord = json.decodeFromString(
            ClientPaneInputEvent.serializer(),
            """{"type":"key_chord","chord":"ctrl+a"}""",
        )
        assertEquals(ClientPaneInputEvent.KeyChord("ctrl+a"), legacyChord)
    }

    @Test
    fun herdrLimitsMatchesSerializedPasteRequestBytesAndBoundary() {
        assertEquals(1_048_576, HerdrLimits.MAX_REQUEST_BYTES)
        assertFalse(HerdrLimits.exceedsRequestLimit(HerdrLimits.MAX_REQUEST_BYTES))
        assertTrue(HerdrLimits.exceedsRequestLimit(HerdrLimits.MAX_REQUEST_BYTES + 1))

        val samples = listOf(
            "",
            "hello world",
            "line1\nline2\t\"quoted\"\\slash\r\b\u000C",
            "\u0000\u0001\u0002\u001B[201~\u001F",
            "café 日本語 🦬",
        )
        for (sample in samples) {
            val request = HerdrRpcBuilder.paneSendInput(
                paneId = "w1:p1",
                text = sample,
                keys = emptyList(),
                requestId = HerdrLimits.MAX_PASTE_REQUEST_ID,
            )
            val expectedBytes = HerdrRpcBuilder.toNdjsonLine(request).trimEnd('\n').encodeToByteArray().size
            assertEquals(expectedBytes, HerdrLimits.pasteRequestLineBytes("w1:p1", sample), "sample=$sample")
        }
    }

    @Test
    fun scalePaneLayoutScalesPanesSplitsAndFallbackViewport() {
        val snapshot = ClientShellSnapshot(focusedPaneId = "w1:p1")
        val fallback = scalePaneLayout(snapshot, layout = null)
        assertEquals(120, fallback.totalCols)
        assertEquals(40, fallback.totalRows)
        assertEquals(listOf(PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 120u, 40u), focused = true)), fallback.panes)
        assertNull(fallback.layout)

        val layout = PaneLayoutSnapshot(
            panes = listOf(
                PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 60u, 40u), focused = true),
                PaneLayoutPane("w1:p2", SurfaceRect(60u, 0u, 60u, 40u), focused = false),
            ),
            splits = listOf(
                PaneLayoutSplit(
                    id = "s0:root",
                    direction = PaneSurfaceSplitDirection.Vertical,
                    ratio = 0.5f,
                    rect = SurfaceRect(0u, 0u, 120u, 40u),
                ),
            ),
        )
        val scaled = scalePaneLayout(snapshot, layout, viewportCols = 80, viewportRows = 20)
        assertEquals(80, scaled.totalCols)
        assertEquals(20, scaled.totalRows)
        assertEquals(120, scaled.rawTotalCols)
        assertEquals(40, scaled.rawTotalRows)
        assertEquals(SurfaceRect(0u, 0u, 40u, 20u), scaled.panes[0].rect)
        assertEquals(SurfaceRect(40u, 0u, 40u, 20u), scaled.panes[1].rect)
        assertEquals(SurfaceRect(0u, 0u, 80u, 20u), scaled.layout?.splits?.single()?.rect)
    }

    @Test
    fun rowBackedCellListExposesRowsForFastFrameLookup() {
        val rows = Array(2) { row ->
            Array(3) { col -> CellData(symbol = "${row * 3 + col}") }
        }
        val list = rowBackedCellList(width = 3, height = 2, rows = rows)
        val frame = FrameData(width = 3u, height = 2u, cells = list)
        assertEquals(6, list.size)
        assertEquals("0", frame.cellAt(0, 0)?.symbol)
        assertEquals("5", frame.cellAt(2, 1)?.symbol)
        assertNull(frame.cellAt(3, 0))
    }
}
