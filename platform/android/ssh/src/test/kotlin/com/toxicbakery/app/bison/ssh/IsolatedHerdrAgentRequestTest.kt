package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.BeforeClass

/**
 * Tests the four `agent.*` requests of [HerdrRpcBuilder] against an unmodified Herdr 0.9.1 to 0.9.5 server.
 *
 * This suite verifies that Herdr accepts `agent.prompt`, `agent.send_keys`, `agent.focus`, and `agent.read` with
 * `target`, and refuses the old params form. It starts one Herdr server under `env -i` with a temporary `HOME`, so it
 * never reaches the Herdr of the developer.
 *
 * The suite needs Herdr and Python 3 on a Linux developer computer. CI has no Herdr, so CI skips these tests with
 * JUnit `Assume`. Set `BISON_TEST_HERDR` to an absolute path to select a specific Herdr program. When
 * `BISON_TEST_HERDR` is not set, the helper uses the first executable `herdr` on `PATH`.
 */
class IsolatedHerdrAgentRequestTest {

    private fun herdr(): IsolatedHerdr = checkNotNull(isolatedHerdr) { "IsolatedHerdr did not start." }

    @Test
    fun agentPromptByPaneIdPastesTextAndWaitsBeforeEnter() {
        val h = herdr()
        val mark = h.inputMark()

        val response = h.request(HerdrRpcBuilder.agentPrompt(target = h.paneId, text = "hello"))
        assertEquals(
            "agent_prompted",
            response.getValue("result").jsonObject.getValue("type").jsonPrimitive.content,
        )

        val expectedPaste = bracketedPaste("hello")
        val chunks = h.awaitAgentInput(mark) { current ->
            val pasteEndIndex = indexOfPasteEnd(current, expectedPaste)
            pasteEndIndex >= 0 && indexOfEnterAfter(current, pasteEndIndex) >= 0
        }

        val pasteEndIndex = indexOfPasteEnd(chunks, expectedPaste)
        assertTrue(
            pasteEndIndex >= 0,
            "Agent did not receive bracketed paste of hello. Observed: ${formatChunks(chunks)}",
        )

        val enterIndex = indexOfEnterAfter(chunks, pasteEndIndex)
        assertTrue(
            enterIndex > pasteEndIndex,
            "Agent did not receive CR in a later read. Observed: ${formatChunks(chunks)}",
        )

        val delaySeconds = chunks[enterIndex].seconds - chunks[pasteEndIndex].seconds
        assertTrue(
            delaySeconds >= MIN_ENTER_DELAY_SECONDS,
            "Enter arrived after ${delaySeconds}s, less than ${MIN_ENTER_DELAY_SECONDS}s. " +
                "Observed: ${formatChunks(chunks)}",
        )
    }

    @Test
    fun agentPromptByNameDeliversBracketedPaste() {
        val h = herdr()
        val mark = h.inputMark()

        val renameResponse = h.request(
            """{"id":"rename","method":"agent.rename","params":{"target":"${h.paneId}","name":"reviewer"}}""",
        )
        assertNull(renameResponse["error"], "agent.rename failed: $renameResponse")
        assertNotNull(renameResponse["result"], "agent.rename returned no result: $renameResponse")

        val promptResponse = h.request(HerdrRpcBuilder.agentPrompt(target = "reviewer", text = "by name"))
        assertEquals(
            "agent_prompted",
            promptResponse.getValue("result").jsonObject.getValue("type").jsonPrimitive.content,
        )

        val expectedPaste = bracketedPaste("by name")
        val chunks = h.awaitAgentInput(mark) { current ->
            val pasteEndIndex = indexOfPasteEnd(current, expectedPaste)
            pasteEndIndex >= 0 && indexOfEnterAfter(current, pasteEndIndex) >= 0
        }

        val pasteEndIndex = indexOfPasteEnd(chunks, expectedPaste)
        assertTrue(
            pasteEndIndex >= 0,
            "Agent did not receive bracketed paste of 'by name'. Observed: ${formatChunks(chunks)}",
        )
    }

    @Test
    fun agentSendKeysDeliversEscapeByte() {
        val h = herdr()
        val mark = h.inputMark()

        val response = h.request(HerdrRpcBuilder.agentSendKeys(target = h.paneId, keys = listOf("Esc")))
        assertEquals(
            "ok",
            response.getValue("result").jsonObject.getValue("type").jsonPrimitive.content,
        )

        val escape = byteArrayOf(0x1b)
        val chunks = h.awaitAgentInput(mark) { current ->
            concatBytes(current).containsBytes(escape)
        }
        assertTrue(
            concatBytes(chunks).containsBytes(escape),
            "Agent did not receive 0x1b. Observed: ${formatChunks(chunks)}",
        )
    }

    @Test
    fun agentFocusReturnsAgentInfo() {
        val h = herdr()

        val response = h.request(HerdrRpcBuilder.agentFocus(target = h.paneId))
        assertEquals(
            "agent_info",
            response.getValue("result").jsonObject.getValue("type").jsonPrimitive.content,
        )
    }

    @Test
    fun agentReadReturnsFakeAgentOutput() {
        val h = herdr()

        val response = h.request(HerdrRpcBuilder.agentRead(target = h.paneId, agentStatus = AgentStatus.Idle))
        val result = response.getValue("result").jsonObject
        assertEquals("pane_read", result.getValue("type").jsonPrimitive.content)

        val text = result.getValue("read").jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(text.contains("fake claude ready"), "agent.read text did not contain ready line: $text")
    }

    @Test
    fun oldAgentPromptParamsFailAndSendNoBytes() {
        val h = herdr()
        val mark = h.inputMark()

        val response = h.request(
            """{"id":"old","method":"agent.prompt","params":{"prompt":"x","pane_id":"${h.paneId}","name":"claude"}}""",
        )
        assertEquals(
            "invalid_request",
            response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content,
        )

        Thread.sleep(NO_INPUT_OBSERVATION_MS)
        val chunks = h.agentInputSince(mark)
        assertTrue(
            chunks.isEmpty(),
            "Old params form must send no bytes. Observed: ${formatChunks(chunks)}",
        )
    }

    companion object {
        private const val MIN_ENTER_DELAY_SECONDS = 0.25
        private const val NO_INPUT_OBSERVATION_MS = 500L
        private val PASTE_START = byteArrayOf(0x1b, 0x5b, 0x32, 0x30, 0x30, 0x7e)
        private val PASTE_END = byteArrayOf(0x1b, 0x5b, 0x32, 0x30, 0x31, 0x7e)

        private var isolatedHerdr: IsolatedHerdr? = null

        @JvmStatic
        @BeforeClass
        fun startServer() {
            isolatedHerdr = IsolatedHerdr.startOrSkip()
        }

        @JvmStatic
        @AfterClass
        fun stopServer() {
            isolatedHerdr?.close()
            isolatedHerdr = null
        }

        private fun bracketedPaste(text: String): ByteArray =
            PASTE_START + text.toByteArray(Charsets.UTF_8) + PASTE_END

        private fun concatBytes(chunks: List<IsolatedHerdr.AgentInputChunk>): ByteArray {
            val totalSize = chunks.sumOf { it.bytes.size }
            val result = ByteArray(totalSize)
            var offset = 0
            for (chunk in chunks) {
                chunk.bytes.copyInto(result, destinationOffset = offset)
                offset += chunk.bytes.size
            }
            return result
        }

        private fun indexOfPasteEnd(
            chunks: List<IsolatedHerdr.AgentInputChunk>,
            expectedPaste: ByteArray,
        ): Int {
            for (endIndex in chunks.indices) {
                if (concatBytes(chunks.subList(0, endIndex + 1)).containsBytes(expectedPaste)) {
                    return endIndex
                }
            }
            return -1
        }

        private fun indexOfEnterAfter(
            chunks: List<IsolatedHerdr.AgentInputChunk>,
            pasteEndIndex: Int,
        ): Int {
            val cr = byteArrayOf(0x0d)
            for (index in (pasteEndIndex + 1) until chunks.size) {
                if (chunks[index].bytes.containsBytes(cr)) {
                    return index
                }
            }
            return -1
        }

        private fun ByteArray.containsBytes(needle: ByteArray): Boolean {
            if (needle.isEmpty()) return true
            if (size < needle.size) return false
            for (start in 0..(size - needle.size)) {
                var matched = true
                for (offset in needle.indices) {
                    if (this[start + offset] != needle[offset]) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            return false
        }

        private fun formatChunks(chunks: List<IsolatedHerdr.AgentInputChunk>): String =
            chunks.joinToString(separator = ", ") { chunk ->
                val hex = chunk.bytes.joinToString(separator = "") { byte ->
                    ((byte.toInt() and 0xff) + 0x100).toString(16).substring(1)
                }
                "${chunk.seconds}:$hex"
            }
    }
}
