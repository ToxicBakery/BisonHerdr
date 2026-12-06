package com.toxicbakery.app.bison.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HerdrAgentRequestTest {

    @Test
    fun agentFocusBuildsTargetParams() {
        val request = HerdrRpcBuilder.agentFocus(target = "w1:p1")

        assertEquals("agent_focus", request.id)
        assertEquals("agent.focus", request.method)
        assertEquals("""{"target":"w1:p1"}""", request.paramsJson)

        val params = Json.parseToJsonElement(request.paramsJson).jsonObject
        assertEquals(setOf("target"), params.keys)
        assertEquals("w1:p1", params.getValue("target").jsonPrimitive.content)
    }

    @Test
    fun agentSendKeysBuildsTargetAndKeysParams() {
        val request = HerdrRpcBuilder.agentSendKeys(
            target = "w1:p1",
            keys = listOf("Enter"),
        )

        assertEquals("agent_send_keys", request.id)
        assertEquals("agent.send_keys", request.method)
        assertEquals("""{"target":"w1:p1","keys":["Enter"]}""", request.paramsJson)

        val params = Json.parseToJsonElement(request.paramsJson).jsonObject
        assertEquals(setOf("target", "keys"), params.keys)
        assertEquals("w1:p1", params.getValue("target").jsonPrimitive.content)
        assertEquals(
            listOf("Enter"),
            params.getValue("keys").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun agentPromptBuildsTargetAndTextParamsForPaneIdAndAgentName() {
        val paneRequest = HerdrRpcBuilder.agentPrompt(
            target = "w1:p1",
            text = "hello",
        )
        assertEquals("agent_prompt", paneRequest.id)
        assertEquals("agent.prompt", paneRequest.method)
        assertEquals("""{"target":"w1:p1","text":"hello"}""", paneRequest.paramsJson)

        val paneParams = Json.parseToJsonElement(paneRequest.paramsJson).jsonObject
        assertEquals(setOf("target", "text"), paneParams.keys)
        assertEquals("w1:p1", paneParams.getValue("target").jsonPrimitive.content)
        assertEquals("hello", paneParams.getValue("text").jsonPrimitive.content)

        val nameRequest = HerdrRpcBuilder.agentPrompt(
            target = "reviewer",
            text = "hello",
        )
        assertEquals("agent_prompt", nameRequest.id)
        assertEquals("agent.prompt", nameRequest.method)
        assertEquals("""{"target":"reviewer","text":"hello"}""", nameRequest.paramsJson)

        val nameParams = Json.parseToJsonElement(nameRequest.paramsJson).jsonObject
        assertEquals(setOf("target", "text"), nameParams.keys)
        assertEquals("reviewer", nameParams.getValue("target").jsonPrimitive.content)
        assertEquals("hello", nameParams.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun agentReadBuildsTargetAndSourceParams() {
        val workingRequest = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Working,
        )
        assertEquals("agent_read", workingRequest.id)
        assertEquals("agent.read", workingRequest.method)
        assertEquals("""{"target":"w1:p1","source":"visible"}""", workingRequest.paramsJson)

        val blockedRequest = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Blocked,
        )
        assertEquals("""{"target":"w1:p1","source":"visible"}""", blockedRequest.paramsJson)

        val idleRequest = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Idle,
        )
        assertEquals("""{"target":"w1:p1","source":"recent"}""", idleRequest.paramsJson)

        val overrideForWorking = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Working,
            sourceOverride = "recent",
        )
        assertEquals("""{"target":"w1:p1","source":"recent"}""", overrideForWorking.paramsJson)

        val overrideForIdle = HerdrRpcBuilder.agentRead(
            target = "w1:p1",
            agentStatus = AgentStatus.Idle,
            sourceOverride = "visible",
        )
        assertEquals("""{"target":"w1:p1","source":"visible"}""", overrideForIdle.paramsJson)
    }

    @Test
    fun agentRequestsOmitOldKeys() {
        val forbiddenKeys = setOf("pane_id", "name", "prompt", "until", "timeout_ms")
        val requests = listOf(
            HerdrRpcBuilder.agentFocus(target = "w1:p1"),
            HerdrRpcBuilder.agentSendKeys(target = "w1:p1", keys = listOf("Enter")),
            HerdrRpcBuilder.agentPrompt(target = "w1:p1", text = "hello"),
            HerdrRpcBuilder.agentRead(target = "w1:p1", agentStatus = AgentStatus.Working),
        )

        requests.forEach { request ->
            val keys = Json.parseToJsonElement(request.paramsJson).jsonObject.keys
            assertTrue(
                keys.none { it in forbiddenKeys },
                "Found a forbidden key in ${request.method}: $keys",
            )
        }
    }

    @Test
    fun agentPromptNdjsonLinePreservesSpecialCharacters() {
        val originalText = "say \"hi\" \\ line1\nline2"
        val request = HerdrRpcBuilder.agentPrompt(
            target = "w1:p1",
            text = originalText,
        )
        val line = HerdrRpcBuilder.toNdjsonLine(request)

        assertTrue(line.endsWith("\n"))
        assertFalse(line.dropLast(1).contains('\n'))

        val parsed = Json.parseToJsonElement(line.dropLast(1)).jsonObject
        assertEquals("agent_prompt", parsed.getValue("id").jsonPrimitive.content)
        assertEquals("agent.prompt", parsed.getValue("method").jsonPrimitive.content)

        val params = parsed.getValue("params").jsonObject
        assertEquals("w1:p1", params.getValue("target").jsonPrimitive.content)
        assertEquals(originalText, params.getValue("text").jsonPrimitive.content)
    }
}
