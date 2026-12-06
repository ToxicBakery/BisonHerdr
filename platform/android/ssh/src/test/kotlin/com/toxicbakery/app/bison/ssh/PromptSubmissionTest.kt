package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Tests [PromptSubmission] and the default [SshBackend.submitPrompt] implementation. */
@OptIn(ExperimentalCoroutinesApi::class)
class PromptSubmissionTest {

    private val machine = HostMachine(
        id = "host-studio-local-ian",
        name = "studio",
        hostname = "studio.local",
        username = "ian",
    )
    private val route = ProxyJumpTunnel().resolveRoute(machine)

    @Test
    fun pasteRequestHasPaneIdTextAndNoKeys() {
        val text = "fix the test\nwith two lines"
        val request = PromptSubmission.pasteRequest(paneId = "w1:p2", text = text)

        assertEquals(PromptSubmission.PASTE_REQUEST_ID, request.id)
        assertEquals("pane.send_input", request.method)

        val params = Json.parseToJsonElement(request.paramsJson).jsonObject
        assertEquals("w1:p2", params["pane_id"]?.jsonPrimitive?.content)
        assertEquals(text, params["text"]?.jsonPrimitive?.content)
        val keys = params["keys"]?.jsonArray
        assertTrue(keys == null || keys.isEmpty(), "The paste request must have no keys: $keys")
    }

    @Test
    fun enterRequestHasPaneIdAndEnterKey() {
        val request = PromptSubmission.enterRequest(paneId = "w1:p2")

        assertEquals(PromptSubmission.ENTER_REQUEST_ID, request.id)
        assertEquals("pane.send_keys", request.method)

        val params = Json.parseToJsonElement(request.paramsJson).jsonObject
        assertEquals("w1:p2", params["pane_id"]?.jsonPrimitive?.content)
        assertEquals(listOf("Enter"), params["keys"]?.jsonArray?.map { it.jsonPrimitive.content })
    }

    @Test
    fun acceptedMatchesOnlyAResultObjectWithTheRequestId() {
        val request = PromptSubmission.pasteRequest(paneId = "w1:p1", text = "hello")

        assertTrue(PromptSubmission.accepted(request, """{"id":"${request.id}","result":{"type":"ok"}}"""))
        assertFalse(
            PromptSubmission.accepted(
                request,
                """{"id":"${request.id}","error":{"code":"invalid_pane","message":"missing"}}""",
            ),
        )
        assertFalse(PromptSubmission.accepted(request, """{"id":"other","result":{"type":"ok"}}"""))
        assertFalse(PromptSubmission.accepted(request, """{"id":"${request.id}","result":"ok"}"""))
        assertFalse(PromptSubmission.accepted(request, """{"id":"${request.id}","result":null}"""))

        val mixedOutput = listOf(
            "warning from shell",
            "{not valid json",
            """{"id":"other","result":{"type":"ok"}}""",
            """{"id":"${request.id}","result":{"type":"ok"}}""",
            "done",
        ).joinToString("\n")
        assertTrue(PromptSubmission.accepted(request, mixedOutput))

        assertFalse(PromptSubmission.accepted(request, ""))
        assertFalse(PromptSubmission.accepted(request, null))
    }

    @Test
    fun hostSleepCommandFormatsEnterDelayInSeconds() {
        assertEquals("sleep 0.300", PromptSubmission.hostSleepCommand())
    }

    @Test
    fun defaultSubmitPromptPastesWaitsAndThenSendsEnter() = runTest {
        val backend = ScriptedEndpointBackend(currentTimeMs = { testScheduler.currentTime }) { request ->
            """{"id":"${request.id}","result":{"type":"ok"}}"""
        }

        val answer = backend.submitPrompt(
            machine = machine,
            route = route,
            paneId = "w1:p1",
            text = "hello",
            isMoshActive = true,
        )

        assertEquals(2, backend.sent.size)
        assertEquals(PromptSubmission.pasteRequest(paneId = "w1:p1", text = "hello"), backend.sent[0].request)
        assertEquals(PromptSubmission.enterRequest(paneId = "w1:p1"), backend.sent[1].request)
        assertTrue(backend.sent[0].isMoshActive)
        assertTrue(backend.sent[1].isMoshActive)
        val elapsedMs = backend.sent[1].timeMs - backend.sent[0].timeMs
        assertTrue(
            elapsedMs >= PromptSubmission.ENTER_DELAY.inWholeMilliseconds,
            "The delay between paste and Enter was $elapsedMs ms",
        )
        assertEquals("""{"id":"${PromptSubmission.ENTER_REQUEST_ID}","result":{"type":"ok"}}""", answer)
    }

    @Test
    fun defaultSubmitPromptStopsWhenHerdrRefusesThePaste() = runTest {
        val errorAnswer = """{"id":"${PromptSubmission.PASTE_REQUEST_ID}","error":{"code":"invalid_pane","message":"missing"}}"""
        val backend = ScriptedEndpointBackend(currentTimeMs = { testScheduler.currentTime }) { errorAnswer }

        val answer = backend.submitPrompt(
            machine = machine,
            route = route,
            paneId = "w1:p1",
            text = "hello",
            isMoshActive = false,
        )

        assertEquals(1, backend.sent.size)
        assertEquals(PromptSubmission.pasteRequest(paneId = "w1:p1", text = "hello"), backend.sent[0].request)
        assertEquals(errorAnswer, answer)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun defaultSubmitPromptStopsWhenThePasteGetsNoAnswer() = runTest {
        val backend = ScriptedEndpointBackend(currentTimeMs = { testScheduler.currentTime }) { null }

        val answer = backend.submitPrompt(
            machine = machine,
            route = route,
            paneId = "w1:p1",
            text = "hello",
            isMoshActive = false,
        )

        assertEquals(1, backend.sent.size)
        assertEquals(PromptSubmission.pasteRequest(paneId = "w1:p1", text = "hello"), backend.sent[0].request)
        assertNull(answer)
        assertEquals(0L, testScheduler.currentTime)
    }

    private data class SentCommand(
        val request: ClientShellEndpointRequest,
        val timeMs: Long,
        val isMoshActive: Boolean,
    )

    private class ScriptedEndpointBackend(
        private val currentTimeMs: () -> Long,
        private val respond: (ClientShellEndpointRequest) -> String?,
    ) : SshBackend {

        val sent = mutableListOf<SentCommand>()

        override suspend fun authenticate(machine: HostMachine, route: ResolvedSshRoute): SshAuthResult =
            SshAuthResult.Success

        override suspend fun negotiateBackbone(machine: HostMachine, route: ResolvedSshRoute): ActiveBackbone =
            ActiveBackbone.SshEndpoint(rttMs = 1)

        override suspend fun openSurface(
            machine: HostMachine,
            route: ResolvedSshRoute,
            backbone: ActiveBackbone,
            isSurfaceActive: () -> Boolean,
        ) = Unit

        override suspend fun sendEndpointCommand(
            machine: HostMachine,
            route: ResolvedSshRoute,
            request: ClientShellEndpointRequest,
            isMoshActive: Boolean,
        ): String? {
            sent += SentCommand(request = request, timeMs = currentTimeMs(), isMoshActive = isMoshActive)
            return respond(request)
        }

        override suspend fun sendInput(
            machine: HostMachine,
            route: ResolvedSshRoute,
            paneId: String,
            event: ClientPaneInputEvent,
        ): Boolean = true

        override fun resize(machineId: String, cols: UShort, rows: UShort) = Unit

        override fun disconnect(machineId: String) = Unit
    }
}
