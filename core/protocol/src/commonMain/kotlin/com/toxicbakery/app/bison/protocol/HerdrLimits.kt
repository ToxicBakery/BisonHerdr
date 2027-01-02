package com.toxicbakery.app.bison.protocol

/**
 * Request size limits of the Herdr JSON-RPC server (`herdr.sock` and `herdr remote-api-bridge`).
 */
object HerdrLimits {

    /**
     * The maximum bytes of one request line, with no line end, that Herdr reads (`MAX_INITIAL_REQUEST_BYTES` in
     * `src/api/server.rs` of Herdr 0.9.5). Herdr drops a line whose size is greater than this constant with no error.
     */
    const val MAX_REQUEST_BYTES: Int = 1024 * 1024

    /**
     * The longest request ID used when the app checks the size of a paste request line before send.
     */
    const val MAX_PASTE_REQUEST_ID: String = "in_${Long.MAX_VALUE}"

    /** Returns true when [requestBytes] is greater than [MAX_REQUEST_BYTES], as Herdr compares. */
    fun exceedsRequestLimit(requestBytes: Int): Boolean = requestBytes > MAX_REQUEST_BYTES

    /**
     * Returns the UTF-8 byte count of one `pane.send_input` JSON-RPC line with no line end for [paneId] and [text].
     *
     * The count matches `HerdrRpcBuilder.toNdjsonLine(HerdrRpcBuilder.paneSendInput(paneId, text, emptyList(), requestId))`
     * without the trailing newline, and allocates no intermediate string.
     */
    fun pasteRequestLineBytes(
        paneId: String,
        text: String,
        requestId: String = MAX_PASTE_REQUEST_ID,
    ): Int {
        // Fixed envelope:
        // {"id":<id>,"method":"pane.send_input","params":{"pane_id":<paneId>,"text":<text>,"keys":[]}}
        var total = PASTE_ENVELOPE_FIXED_BYTES
        total += jsonStringUtf8Bytes(requestId)
        total += jsonStringUtf8Bytes(paneId)
        total += jsonStringUtf8Bytes(text)
        return total
    }

    /** Returns the UTF-8 byte count of [value] encoded as a JSON string with surrounding quotes. */
    fun jsonStringUtf8Bytes(value: String): Int {
        var bytes = 2 // opening and closing quotes
        var index = 0
        val length = value.length
        while (index < length) {
            val ch = value[index]
            val code = ch.code
            if (code < 0x80) {
                bytes += when (ch) {
                    '"', '\\', '\b', '\u000C', '\n', '\r', '\t' -> 2
                    else -> if (code < 0x20) 6 else 1
                }
                index++
            } else if (code in 0xD800..0xDBFF && index + 1 < length && value[index + 1].code in 0xDC00..0xDFFF) {
                bytes += 4
                index += 2
            } else if (code < 0x800) {
                bytes += 2
                index++
            } else {
                bytes += 3
                index++
            }
        }
        return bytes
    }

    private const val PASTE_ENVELOPE_FIXED_BYTES =
        """{"id":,"method":"pane.send_input","params":{"pane_id":,"text":,"keys":[]}}""".length
}
