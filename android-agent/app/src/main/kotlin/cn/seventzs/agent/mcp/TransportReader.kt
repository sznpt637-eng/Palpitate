package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.serialization.json.*
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource

private const val MAX_BYTES = 2 * 1024 * 1024
internal fun malformedMcp(): Nothing = throw Problem("MCP 返回格式不符合协议，请检查服务。")
private fun overLimit(): Nothing = throw Problem("MCP 响应超过大小限制，请缩小查询范围。")

internal fun readMcpResult(body: ResponseBody, id: Long, listChanged: () -> Nothing): JsonObject {
    val type = body.contentType() ?: malformedMcp()
    val source = body.source()
    val response = when (type.type + "/" + type.subtype) {
        "application/json" -> {
            if (body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1L)) overLimit()
            parseMessage(source.readByteArray().decodeToString(throwOnInvalidSequence = true))
        }
        "text/event-stream" -> readEvents(source, listChanged)
        else -> throw Problem("MCP 响应不是 JSON 或事件流，请检查服务地址。")
    }
    if (response["id"] != JsonPrimitive(id) || "method" in response) malformedMcp()
    if ("error" in response) throw Problem("MCP 服务拒绝了此次请求，请核对参数和工具版本。")
    return response["result"] as? JsonObject ?: malformedMcp()
}

private val number = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

// Cap nesting and element count before allocating a remote JSON tree. Counting
// object fields independently also detects keys silently overwritten by the parser.
private fun parseMessage(text: String): JsonObject {
    val msg = checkedJsonObject(text)
    if (msg["jsonrpc"] != JsonPrimitive("2.0")) malformedMcp()
    return msg
}

internal fun checkedJsonObject(text:String):JsonObject {
    var depth = 0
    var fields = 0
    var separators = 0
    var quoted = false
    var escape = false
    for (c in text) when {
        quoted && c.code < 32 -> malformedMcp()
        escape -> escape = false
        quoted && c == '\\' -> escape = true
        c == '"' -> quoted = !quoted
        !quoted && (c == '{' || c == '[') -> if (++depth > 48) overLimit()
        !quoted && (c == '}' || c == ']') -> if (--depth < 0) malformedMcp()
        !quoted && c == ':' -> if (++fields > 32768) overLimit()
        !quoted && c == ',' -> if (++separators > 65536) overLimit()
    }
    val msg = Json.parseToJsonElement(text) as? JsonObject ?: malformedMcp()
    fun verify(value: JsonElement) {
        when (value) {
            is JsonObject -> {
                fields -= value.size
                value.values.forEach { verify(it) }
            }
            is JsonArray -> value.forEach { verify(it) }
            is JsonPrimitive -> if (!value.isString) {
                val raw = value.content
                if (raw != "null" && raw != "true" && raw != "false" &&
                    (raw.length > 128 || !number.matches(raw))) malformedMcp()
            }
        }
    }
    verify(msg)
    if (fields != 0) malformedMcp()
    return msg
}

// SSE can remain open after the matching reply. Count *all* bytes, including comments
// and keep-alives, and stop on the event boundary, not at EOF or the next message.
private fun readEvents(source: BufferedSource, listChanged: () -> Nothing): JsonObject {
    val data = StringBuilder()
    val buffer = Buffer()
    var afterCr = false
    var first = true
    repeat(MAX_BYTES) {
        if (source.exhausted()) throw Problem("MCP 事件流提前结束，未收到完整回复。")
        val byte = source.readByte().toInt()
        val crlf = afterCr && byte == 10
        afterCr = byte == 13
        if (crlf) return@repeat
        if (byte != 10 && byte != 13) {
            buffer.writeByte(byte)
            return@repeat
        }
        val raw = buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
        val line = if (first) raw.removePrefix("\uFEFF") else raw
        first = false
        if (line == "data" || line.startsWith("data:")) {
            data.append(line.substringAfter(':',"").removePrefix(" ")).append('\n')
        } else if (line.isEmpty() && data.isNotEmpty()) {
            val event = data.toString()
            data.clear()
            if (event.isBlank()) return@repeat
            val msg = parseMessage(event)
            if ("method" !in msg) return msg
            if ("id" in msg || "error" in msg || "result" in msg) malformedMcp()
            if (msg["method"] == JsonPrimitive("notifications/tools/list_changed")) listChanged()
        }
    }
    overLimit()
}
