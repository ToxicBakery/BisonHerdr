package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Tests that a `pane.read` answer becomes the cell styles and the line breaks that the terminal uses. */
class PaneTextStyleTest {

    private val surfaceBus = PaneSurfaceBus()

    @Volatile
    private var paneText = ""

    private val client = RealHerdrSshClient(
        sshDebugLog = SshDebugLog(),
        endpointSnapshotBus = EndpointSnapshotBus(),
        paneSurfaceBus = surfaceBus,
        semanticNotificationBus = SemanticNotificationBus(),
        knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()),
        secretStore = InMemorySecretStore(),
        localNetworkGuard = permittedLocalNetwork(),
        remoteBatchExecutor = { _, _, _, commands ->
            buildString {
                commands.forEach { command ->
                    when (command) {
                        is RealHerdrSshClient.RemoteShellCommand.Exec -> appendLine(SNAPSHOT_JSON)
                        is RealHerdrSshClient.RemoteShellCommand.ApiBridgeLine ->
                            if ("\"pane.read\"" in command.ndjsonLine) appendLine(paneReadAnswer(paneText))
                    }
                }
            }
        },
    )

    private val machine = HostMachine(id = "box", name = "box", hostname = "192.168.1.42", username = "ian")

    @AfterTest
    fun tearDown() {
        client.disconnect(machine.id)
    }

    @Test
    fun theTextOfAPasteInBashIsReverseVideoAndHasNoLineThroughIt() = runTest {
        // The answer of a real Herdr 0.9.5 after a bracketed paste of "ab" at the prompt of bash.
        val cells = cellsOf("s$ \u001b[0m\u001b[7mab\u001b[0m")

        assertTrue(cells[3].isReverse && cells[4].isReverse)
        assertTrue(cells.none { it.isStrikethrough })
        assertEquals(listOf(false, false, false), cells.take(3).map { it.isReverse })
    }

    @Test
    fun strikethroughTextHasALineThroughItAndIsNotReverseVideo() = runTest {
        val cells = cellsOf("\u001b[9ma\u001b[29mb")

        assertEquals(listOf(true, false), cells.map { it.isStrikethrough })
        assertTrue(cells.none { it.isReverse })
    }

    @Test
    fun theCodesThatEndAStyleEndOnlyThatStyle() = runTest {
        val cells = cellsOf("\u001b[7;9ma\u001b[27mb\u001b[7;29mc")

        assertEquals(listOf(true, false, true), cells.map { it.isReverse })
        assertEquals(listOf(true, true, false), cells.map { it.isStrikethrough })
    }

    @Test
    fun aLineThatIsLongerThanTheScreenContinuesOnTheNextRow() = runTest {
        client.resizeViewport(machine.id, cols = 20u, rows = 24u)

        assertEquals(mapOf(0 to 20, 1 to 20), continuedRowsOf("a".repeat(30) + "b".repeat(15) + "\r\nnext"))
    }

    @Test
    fun aLineThatHerdrBrokeAtTheWidthOfItsPaneContinuesOnTheNextRow() = runTest {
        // The pane has 80 columns in the layout. The scrollbar uses one of them, so the shell has 79.
        val url = "https://example.com/?q=" + "0123456789".repeat(8)

        assertEquals(mapOf(0 to 79), continuedRowsOf("${url.take(79)}\r\n${url.drop(79)}\r\ns$ "))
    }

    @Test
    fun aLineThatIsNotAsWideAsThePaneDoesNotContinue() = runTest {
        assertEquals(emptyMap(), continuedRowsOf("a word" + "x".repeat(60) + "\r\nnext"))
    }

    @Test
    fun aRuleOrABoxAsWideAsThePaneDoesNotContinue() = runTest {
        assertEquals(emptyMap(), continuedRowsOf("-".repeat(79) + "\r\ntext"))
        assertEquals(emptyMap(), continuedRowsOf("│ a" + " ".repeat(75) + "│\r\n│ b" + " ".repeat(75) + "│"))
    }

    @Test
    fun aFullLineBeforeABlankOrAnIndentDoesNotContinue() = runTest {
        val full = "ab".repeat(39) + "c"

        assertEquals(emptyMap(), continuedRowsOf("$full\r\n\r\ntext"))
        assertEquals(emptyMap(), continuedRowsOf("$full\r\n  text"))
    }

    /** Runs one poll that reads [text] from the pane, and returns the rows that continue on the next row. */
    private suspend fun continuedRowsOf(text: String): Map<Int, Int> {
        paneText = text
        assertTrue(client.refreshSnapshotAndSurface(machine, ProxyJumpTunnel().resolveRoute(machine)))
        return assertNotNull(surfaceBus.surfaceFor(machine.id)).panes.single().continuedRows
    }

    /** Runs one poll that reads [text] from the pane, and returns the cells of the first row that have text. */
    private suspend fun cellsOf(text: String): List<CellData> {
        paneText = text
        assertTrue(client.refreshSnapshotAndSurface(machine, ProxyJumpTunnel().resolveRoute(machine)))
        val frame = assertNotNull(surfaceBus.surfaceFor(machine.id)).frame
        val length = text.replace(Regex("\u001b\\[[0-9;]*m"), "").length
        return (0 until length).map { assertNotNull(frame.cellAt(it, 0)) }
    }

    private companion object {
        /** The answer of `herdr api snapshot` for a host with one pane of 80 by 24 cells. */
        const val SNAPSHOT_JSON =
            """{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1",""" +
                """"focused_tab_id":"w1:t1","focused_pane_id":"w1:p1",""" +
                """"workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],""" +
                """"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],""" +
                """"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","focused":true}],"agents":[],""" +
                """"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1",""" +
                """"rect":{"x":0,"y":0,"width":80,"height":24},"focused":true}],"splits":[]}]}}}"""

        fun paneReadAnswer(text: String): String = buildJsonObject {
            put("id", "read_w1:p1")
            putJsonObject("result") {
                put("type", "pane_read")
                putJsonObject("read") {
                    put("pane_id", "w1:p1")
                    put("text", text)
                }
            }
        }.toString()
    }
}
