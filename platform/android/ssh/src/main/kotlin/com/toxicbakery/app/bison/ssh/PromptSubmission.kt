package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Builds and checks the two Herdr requests of a prompt submission (issue #68).
 *
 * When a client sends the prompt text and `Enter` in one `pane.send_input` request, Herdr writes the paste and
 * `Enter` together. Claude Code then keeps the text in its input box and does not start a turn (Herdr issue 1878).
 * Thus the client sends the text in one paste request and waits at least [ENTER_DELAY] after Herdr accepts it. Then
 * the client sends `Enter` in a separate `pane.send_keys` request.
 */
internal object PromptSubmission {

    /** The minimum time between the paste and `Enter`. Herdr `agent.prompt` uses the same time. */
    val ENTER_DELAY: Duration = 300.milliseconds

    /** The JSON-RPC request id of the paste request. */
    const val PASTE_REQUEST_ID: String = "prompt_paste"

    /** The JSON-RPC request id of the `Enter` request. */
    const val ENTER_REQUEST_ID: String = "prompt_enter"

    private const val MILLIS_PER_SECOND: Long = 1_000L

    /** Returns a `pane.send_input` request with [text] and no keys for [paneId]. */
    fun pasteRequest(paneId: String, text: String): ClientShellEndpointRequest =
        HerdrRpcBuilder.paneSendInput(
            paneId = paneId,
            text = text,
            keys = emptyList(),
            requestId = PASTE_REQUEST_ID,
        )

    /** Returns a `pane.send_keys` request with `"Enter"` for [paneId]. */
    fun enterRequest(paneId: String): ClientShellEndpointRequest =
        HerdrRpcBuilder.paneSendKeys(
            paneId = paneId,
            keys = listOf("Enter"),
            requestId = ENTER_REQUEST_ID,
        )

    /**
     * Returns true when [output] has a JSON line with the id of [request] and a `result` object.
     *
     * Returns false for an `error`, for no line with that id, and for a null [output]. [output] can have more than
     * one line, such as other answers or text lines.
     */
    fun accepted(request: ClientShellEndpointRequest, output: String?): Boolean {
        if (output == null) return false
        return output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") }
            .any { line ->
                runCatching {
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val id = obj["id"]?.jsonPrimitive?.takeIf { it.isString }?.content
                    val hasError = obj["error"]?.let { it !is JsonNull } == true
                    id == request.id && obj["result"] is JsonObject && !hasError
                }.getOrDefault(false)
            }
    }

    /** Returns the POSIX shell command that waits [ENTER_DELAY] on the host, for example `sleep 0.300`. */
    fun hostSleepCommand(): String {
        val totalMs = ENTER_DELAY.inWholeMilliseconds
        val seconds = totalMs / MILLIS_PER_SECOND
        val millis = (totalMs % MILLIS_PER_SECOND).toString().padStart(3, '0')
        return "sleep $seconds.$millis"
    }
}
