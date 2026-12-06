package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tests [RealHerdrSshClient.submitPrompt] and [RealSshBackend.submitPrompt] on the real SSH shell path.
 *
 * Each test runs against [TestSshServer] with the fake Herdr of [TestHerdr.FAKE_HERDR_SCRIPT].
 */
class PromptSubmitTest {

    /** One pane input request from the fake log: its method, its text, and its key names. */
    private data class InputRequest(
        val method: String,
        val text: String = "",
        val keys: List<String> = emptyList(),
    )

    @Test
    fun submitPromptPastesWaitsOnTheHostAndThenSendsEnter() = runBlocking {
        withRealShellClient { home, backend, _, machine, route ->
            val answer = withTimeout(TIMEOUT) {
                backend.submitPrompt(machine, route, PANE, "hello", isMoshActive = false)
            }

            assertNotNull(answer)
            assertEquals(
                listOf(
                    InputRequest(method = "pane.send_input", text = "hello"),
                    InputRequest(method = "pane.send_keys", keys = listOf("Enter")),
                ),
                inputRequests(File(home, "input.log")),
            )

            val times = File(home, "input-times.log").readLines().map { it.substringBefore(' ').toLong() }
            assertEquals(2, times.size)
            val gapNanos = times[1] - times[0]
            assertTrue(
                gapNanos >= PromptSubmission.ENTER_DELAY.inWholeNanoseconds,
                "The gap between paste and Enter was ${gapNanos / 1_000_000} ms",
            )
        }
    }

    @Test
    fun typedInputWaitsUntilThePromptAndItsEnterFinish() = runBlocking {
        withRealShellClient { home, backend, _, machine, route ->
            val client = backend.client
            File(home, "hold-patterns").writeText("\"text\":\"held-prompt\"\n")

            val prompt = async(Dispatchers.IO) {
                client.submitPrompt(machine, route, PANE, "held-prompt")
            }
            awaitFile(File(home, "held-1"))

            assertTrue(client.sendPaneInput(machine, route, PANE, ClientPaneInputEvent.TextCommit("x")))
            delay(INPUT_WAIT)
            assertTrue(File(home, "release-1").createNewFile())

            assertNotNull(withTimeout(TIMEOUT) { prompt.await() })
            withTimeout(TIMEOUT) { client.awaitInputFlush(machine.id) }
            awaitRealTime { inputRequests(File(home, "input.log")).size >= 3 }

            assertEquals(
                listOf(
                    InputRequest(method = "pane.send_input", text = "held-prompt"),
                    InputRequest(method = "pane.send_keys", keys = listOf("Enter")),
                    InputRequest(method = "pane.send_text", text = "x"),
                ),
                inputRequests(File(home, "input.log")),
            )
        }
    }

    @Test
    fun refusedPasteSendsNoEnterRequest() = runBlocking {
        withRealShellClient { home, backend, _, machine, route ->
            File(home, "refuse-methods").writeText("pane.send_input\n")

            val answer = withTimeout(TIMEOUT) {
                backend.client.submitPrompt(machine, route, PANE, "hello")
            }

            assertNotNull(answer)
            assertFalse(PromptSubmission.accepted(PromptSubmission.pasteRequest(PANE, "hello"), answer))
            val accepted = inputRequests(File(home, "input.log"))
            assertTrue(accepted.none { it.method == "pane.send_keys" }, "The client sent Enter: $accepted")
            assertEquals(
                listOf(InputRequest(method = "pane.send_input", text = "hello")),
                inputRequests(File(home, "not-accepted.log")),
            )
        }
    }

    @Test
    fun promptOverTheHerdrLimitSendsNothingAndRecordsAnError() = runBlocking {
        withRealShellClient { home, backend, debugLog, machine, route ->
            val tooLong = "x".repeat(RealHerdrSshClient.MAX_HERDR_REQUEST_BYTES + 1)

            val answer = withTimeout(TIMEOUT) {
                backend.client.submitPrompt(machine, route, PANE, tooLong)
            }

            assertNull(answer)
            val inputLog = File(home, "input.log")
            assertTrue(!inputLog.exists() || inputLog.readText().isEmpty(), "The fake got a request")
            assertTrue(debugLog.entries.value.any { it.isError && it.message.contains("did not send it") })
        }
    }

    /**
     * Runs [block] with a backend that is logged in to a [TestSshServer] with the fake Herdr of
     * [TestHerdr.FAKE_HERDR_SCRIPT]. The block gets the home of the fake, where the fake reads and writes its files.
     */
    private suspend fun withRealShellClient(
        block: suspend CoroutineScope.(
            home: File,
            backend: RealSshBackend,
            debugLog: SshDebugLog,
            machine: HostMachine,
            route: ResolvedSshRoute,
        ) -> Unit,
    ) {
        TestSshServer().start().use { server ->
            val fakeHerdr = server.installHerdr(TestHerdr.FAKE_HERDR_SCRIPT)
            val debugLog = SshDebugLog()
            val backend = realBackend(server, debugLog)
            val machine = server.machine(
                id = "prompt-submit",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
            )
            val route = ProxyJumpTunnel().resolveRoute(machine)
            try {
                assertEquals(SshAuthResult.Success, backend.authenticate(machine, route))
                val herdrPath = backend.client.runCommand(machine, route, "command -v herdr").trim()
                assertEquals(fakeHerdr.absolutePath, herdrPath)
                coroutineScope { block(server.commandHome, backend, debugLog, machine, route) }
            } finally {
                backend.disconnect(machine.id)
            }
        }
    }

    /** Returns a [RealSshBackend] that knows the host key of [server] and logs in with its key. */
    private fun realBackend(server: TestSshServer, debugLog: SshDebugLog) = RealSshBackend(
        sshStateManager = SshStateManager(),
        sshDebugLog = debugLog,
        endpointSnapshotBus = EndpointSnapshotBus(),
        paneSurfaceBus = PaneSurfaceBus(),
        semanticNotificationBus = SemanticNotificationBus(),
        keystoreKeyManager = server.keyManager,
        knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()).apply { runBlocking { put(server.knownHost()) } },
        secretStore = InMemorySecretStore(),
        localNetworkGuard = permittedLocalNetwork(),
    )

    /** Waits in real time until [file] exists, and then asserts it. */
    private suspend fun awaitFile(file: File) {
        awaitRealTime { file.exists() }
        assertTrue(file.exists(), "The fake did not write ${file.name}")
    }

    /** Waits in real time, for [TIMEOUT] at most, until [condition] is true. */
    private suspend fun awaitRealTime(condition: () -> Boolean) {
        withTimeoutOrNull(TIMEOUT) {
            while (!condition()) delay(10.milliseconds)
        }
    }

    private companion object {
        const val PANE = "w1:p1"
        val TIMEOUT = 10.seconds
        val INPUT_WAIT = 100.milliseconds

        fun inputRequests(log: File): List<InputRequest> =
            if (!log.exists()) emptyList() else log.readLines().map(::parseInputRequest)

        fun parseInputRequest(line: String): InputRequest {
            val request = Json.parseToJsonElement(line).jsonObject
            val params = request.getValue("params").jsonObject
            return InputRequest(
                method = request.getValue("method").jsonPrimitive.content,
                text = params["text"]?.jsonPrimitive?.content.orEmpty(),
                keys = params["keys"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        }
    }
}
