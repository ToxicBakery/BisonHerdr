package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Tests that the selection of [RealHerdrSshClient] goes to the pane that got the focus of Herdr from a request of the
 * user, and that a zoomed tab shows one pane. The answers have the form of the answers of Herdr 0.9.5.
 */
class ServerFocusTest {

    /**
     * A Herdr with the workspace `w1`. Its tab `w1:t1` has the panes `w1:p1` and `w1:p2`, one above the other. A
     * create request adds its pane, and [answer] is the answer to each request that is not a `pane.read`.
     */
    private class FakeHerdr(private val answer: String) {
        private val panes = mutableListOf(
            Triple("w1", "w1:t1", "w1:p1"),
            Triple("w1", "w1:t1", "w1:p2"),
        )

        /** The pane that the next create request adds: the IDs of its workspace, its tab, and itself. */
        var created: Triple<String, String, String>? = null

        @Volatile var zoomed = false

        /** When this is not null, Herdr holds its answer until the test completes it. */
        var answerGate: CompletableDeferred<Unit>? = null
        val requestArrived = CompletableDeferred<Unit>()

        suspend fun execute(commands: List<RealHerdrSshClient.RemoteShellCommand>): String = buildString {
            commands.forEach { command ->
                when (command) {
                    is RealHerdrSshClient.RemoteShellCommand.Exec -> appendLine(snapshotJson())
                    is RealHerdrSshClient.RemoteShellCommand.ApiBridgeLine -> appendLine(respond(command.ndjsonLine))
                }
            }
        }

        private suspend fun respond(line: String): String {
            if (line.contains("\"pane.read\"")) {
                val paneId = Regex("\"pane_id\":\"([^\"]+)\"").find(line)!!.groupValues[1]
                return """{"id":"r","result":{"type":"pane_read","read":{"pane_id":"$paneId","text":"text of $paneId"}}}"""
            }
            // The user can select a pane before the answer comes. That request gets its answer at once.
            if (!line.contains(".focus\"")) {
                requestArrived.complete(Unit)
                answerGate?.await()
                created?.let { panes += it }
            }
            return answer
        }

        private fun snapshotJson(): String {
            val workspaces = panes.map { it.first }.distinct().joinToString(",") { id ->
                """{"workspace_id":"$id","label":"$id"}"""
            }
            val tabs = panes.map { it.first to it.second }.distinct().joinToString(",") { (workspaceId, tabId) ->
                """{"tab_id":"$tabId","workspace_id":"$workspaceId","number":1,"label":"1"}"""
            }
            val paneList = panes.joinToString(",") { (workspaceId, tabId, paneId) ->
                """{"pane_id":"$paneId","workspace_id":"$workspaceId","tab_id":"$tabId"}"""
            }
            val layouts = panes.groupBy { it.first to it.second }.entries.joinToString(",") { (tab, tabPanes) ->
                val height = 40 / tabPanes.size
                val rects = tabPanes.withIndex().joinToString(",") { (index, pane) ->
                    """{"pane_id":"${pane.third}","rect":{"x":0,"y":${index * height},"width":120,"height":$height}}"""
                }
                """{"workspace_id":"${tab.first}","tab_id":"${tab.second}","zoomed":$zoomed,""" +
                    """"focused_pane_id":"${tabPanes.first().third}","panes":[$rects],"splits":[]}"""
            }
            return """{"id":"s","result":{"snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1",""" +
                """"focused_pane_id":"w1:p1","workspaces":[$workspaces],"tabs":[$tabs],"panes":[$paneList],""" +
                """"agents":[],"layouts":[$layouts]}}}"""
        }
    }

    private val machine = HostMachine(id = "box", name = "box", hostname = "192.168.1.42", username = "ian")
    private val route = ProxyJumpTunnel().resolveRoute(machine)
    private val snapshotBus = EndpointSnapshotBus()
    private val surfaceBus = PaneSurfaceBus()

    private fun client(fake: FakeHerdr) = RealHerdrSshClient(
        localNetworkGuard = permittedLocalNetwork(),
        sshDebugLog = SshDebugLog(),
        endpointSnapshotBus = snapshotBus,
        paneSurfaceBus = surfaceBus,
        semanticNotificationBus = SemanticNotificationBus(),
        knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()),
        secretStore = InMemorySecretStore(),
        remoteBatchExecutor = { _, _, _, commands -> fake.execute(commands) },
    )

    private fun snapshot(): ClientShellSnapshot = assertNotNull(snapshotBus.snapshotFor("box"))

    private fun visiblePanes(): Map<String, SurfaceRect> =
        assertNotNull(surfaceBus.surfaceFor("box")).panes.associate { it.paneId to it.rect }

    /** Sends [request] to [fake] after a first poll, and checks that the client selected and shows [pane]. */
    private fun assertFollows(
        fake: FakeHerdr,
        request: ClientShellEndpointRequest,
        pane: Triple<String, String, String>,
    ) = runBlocking {
        fake.created = pane
        val client = client(fake)
        assertTrue(client.refreshSnapshotAndSurface(machine, route))
        assertEquals("w1:p1", snapshot().focusedPaneId)

        client.executeEndpointRpc(machine, route, request)

        val snapshot = snapshot()
        assertEquals(
            pane,
            Triple(snapshot.focusedWorkspaceId, snapshot.focusedTabId, snapshot.focusedPaneId),
            "The client must select the new pane",
        )
        assertTrue(pane.third in visiblePanes(), "The frame must show the new pane")
    }

    @Test
    fun aNewWorkspaceGetsTheSelection() = assertFollows(
        fake = FakeHerdr(
            """{"id":"a","result":{"type":"workspace_created","workspace":{"workspace_id":"w2"},""" +
                """"tab":{"tab_id":"w2:t1"},"root_pane":{"pane_id":"w2:p1","workspace_id":"w2","tab_id":"w2:t1"}}}""",
        ),
        request = HerdrRpcBuilder.workspaceCreate(label = "build"),
        pane = Triple("w2", "w2:t1", "w2:p1"),
    )

    @Test
    fun aNewTabGetsTheSelection() = assertFollows(
        fake = FakeHerdr(
            """{"id":"a","result":{"type":"tab_created","tab":{"tab_id":"w1:t2"},""" +
                """"root_pane":{"pane_id":"w1:p3","workspace_id":"w1","tab_id":"w1:t2"}}}""",
        ),
        request = HerdrRpcBuilder.tabCreate(workspaceId = "w1", label = "logs"),
        pane = Triple("w1", "w1:t2", "w1:p3"),
    )

    @Test
    fun theNewPaneOfASplitGetsTheSelection() = assertFollows(
        fake = FakeHerdr(
            """{"id":"a","result":{"type":"pane_info",""" +
                """"pane":{"pane_id":"w1:p3","workspace_id":"w1","tab_id":"w1:t1"}}}""",
        ),
        request = HerdrRpcBuilder.paneSplit(paneId = "w1:p1"),
        pane = Triple("w1", "w1:t1", "w1:p3"),
    )

    @Test
    fun aRequestWithNoFocusOrWithAnErrorKeepsTheSelection() = runBlocking {
        val created = """{"id":"a","result":{"root_pane":{"pane_id":"w2:p1","workspace_id":"w2","tab_id":"w2:t1"}}}"""
        val refused = """{"id":"a","error":{"code":"workspace_not_found","message":"workspace w9 not found"}}"""
        val requests = listOf(
            created to HerdrRpcBuilder.workspaceCreate(label = "build", focus = false),
            refused to HerdrRpcBuilder.tabCreate(workspaceId = "w9"),
        )
        requests.forEach { (answer, request) ->
            val client = client(FakeHerdr(answer))
            assertTrue(client.refreshSnapshotAndSurface(machine, route))

            client.executeEndpointRpc(machine, route, request)

            assertEquals("w1:p1", snapshot().focusedPaneId)
        }
    }

    @Test
    fun aSelectionOfTheUserBeforeTheAnswerStays() = runBlocking {
        val fake = FakeHerdr(
            """{"id":"a","result":{"root_pane":{"pane_id":"w2:p1","workspace_id":"w2","tab_id":"w2:t1"}}}""",
        )
        fake.created = Triple("w2", "w2:t1", "w2:p1")
        val gate = CompletableDeferred<Unit>()
        fake.answerGate = gate
        val client = client(fake)
        assertTrue(client.refreshSnapshotAndSurface(machine, route))

        val create = async { client.executeEndpointRpc(machine, route, HerdrRpcBuilder.workspaceCreate(label = "b")) }
        withTimeout(TIMEOUT_MS) { fake.requestArrived.await() }
        // The client selects the pane at once. The focus request then waits for the lane that the create request holds.
        val focus = async { client.executeEndpointRpc(machine, route, HerdrRpcBuilder.paneFocus("w1:p2")) }
        withTimeout(TIMEOUT_MS) { snapshotBus.snapshots.first { it["box"]?.focusedPaneId == "w1:p2" } }
        gate.complete(Unit)
        withTimeout(TIMEOUT_MS) {
            create.await()
            focus.await()
        }

        assertEquals("w1:p2", snapshot().focusedPaneId, "The newer selection of the user must stay")
    }

    @Test
    fun aZoomSelectsItsPaneAndShowsOnlyThatPaneInAllOfTheArea() = runBlocking {
        val fake = FakeHerdr(
            """{"id":"a","result":{"type":"pane_zoom","zoom":{"zoomed":true,"focused_pane_id":"w1:p2",""" +
                """"layout":{"workspace_id":"w1","tab_id":"w1:t1","zoomed":true,"focused_pane_id":"w1:p2"}}}}""",
        )
        val client = client(fake)
        assertTrue(client.refreshSnapshotAndSurface(machine, route))
        assertEquals(setOf("w1:p1", "w1:p2"), visiblePanes().keys)

        fake.zoomed = true
        client.executeEndpointRpc(machine, route, HerdrRpcBuilder.paneZoom(paneId = "w1:p2"))

        assertEquals(mapOf("w1:p2" to SurfaceRect(0u, 0u, 120u, 40u)), visiblePanes())
        assertEquals("w1:p2", snapshot().focusedPaneId, "The keys must go to the zoomed pane")
        // The other pane is open, so the pane list of the HUD still has it.
        assertEquals(listOf("w1:p1", "w1:p2"), snapshot().panes.map { it.paneId })

        fake.zoomed = false
        client.executeEndpointRpc(machine, route, HerdrRpcBuilder.paneZoom(paneId = "w1:p2"))
        assertEquals(setOf("w1:p1", "w1:p2"), visiblePanes().keys)
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
