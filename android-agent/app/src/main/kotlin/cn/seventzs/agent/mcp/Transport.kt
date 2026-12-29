package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import cn.seventzs.agent.network
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

fun endpointError(endpoint: Endpoint): String? {
    val raw = endpoint.url
    val url = raw.toHttpUrlOrNull()
    val authority = raw.substringAfter("://", "").substringBefore('/')
    return when {
        endpoint.label.isBlank() -> "请填写服务名称。"
        endpoint.label.length > 80 || endpoint.label.any {
            it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
        } -> "请使用不含控制字符的简短服务名称。"
        endpoint.secret.length >= 6 && (endpoint.secret in endpoint.label || endpoint.secret in raw) ->
            "请将密钥仅填入服务密钥栏。"
        url == null || !url.isHttps || !raw.startsWith("https://", ignoreCase = true) ||
            authority.isBlank() || '@' in authority ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null ||
            raw.any { it.isISOControl() || it == '\\' || it.isWhitespace() } ->
            "请填写 HTTPS 地址，不含账号、查询参数或片段。凭据请单独填写。"
        endpoint.auth == Auth.NONE && endpoint.secret.isNotEmpty() -> "无认证模式请清空凭据。"
        endpoint.auth != Auth.NONE && (endpoint.secret.isEmpty() || endpoint.secret.any { it.code !in 33..126 }) ->
            "请填写有效的服务凭据，不能包含空格或换行。"
        else -> null
    }
}

private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")
private const val SESSION = "MCP-Session-Id"
private const val VERSION = "MCP-Protocol-Version"
private class Session(val protocol: String, val id: String?)
private class Reply(val result: JsonObject, val sessionId: String?)

// Mark every POST one-shot. OkHttp may otherwise replay even a non-idempotent POST
// after a 503 with Retry-After: 0, independently of retryOnConnectionFailure(false).
private class Message(json: JsonObject) : RequestBody() {
    private val bytes = json.toString().encodeToByteArray()
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

/** Foreground Streamable HTTP only. Rediscovery, never a business request, starts a new session. */
class HttpMcpClient(
    private val endpoint: Endpoint,
    http: OkHttpClient = network
) : McpClient {
    private val client = http.newBuilder()
        .callTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE).build()
    private val gate = Mutex()
    private var serial = 0L
    @Volatile private var active: Session? = null
    override val needsRefresh get() = active == null

    override suspend fun discover(): List<JsonObject> = exchange {
        active = null
        endpointError(endpoint)?.let { throw Problem(it) }
        val start = post(null, "initialize", buildJsonObject {
            put("protocolVersion",versions.first())
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name","SeventAgent"); put("version","0.6.0") }
        })
        val protocol = versions.find { start.result["protocolVersion"] == JsonPrimitive(it) }
            ?: throw Problem("不支持此 MCP 协议版本，请更换服务或检查地址。")
        if ((start.result["capabilities"] as? JsonObject)?.get("tools") !is JsonObject)
            throw Problem("此 MCP 服务没有声明工具能力。")
        val session = Session(protocol,start.sessionId)
        post(session,"notifications/initialized",null, notification = true)

        val tools = mutableListOf<JsonObject>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var size = 0
        do {
            val page = post(session,"tools/list",buildJsonObject {
                cursor?.let { put("cursor", it) }
            }).result
            for (tool in page["tools"] as? JsonArray ?: malformedMcp()) {
                if (tool !is JsonObject) malformedMcp()
                size += tool.toString().length
                if (tools.size >= 128 || size > 512 * 1024) throw Problem("服务工具目录过大，请精简后重试。")
                checkSensitive(tool,session)
                tools += tool
            }
            cursor = when (val next = page["nextCursor"]) {
                null -> null
                is JsonPrimitive -> next.takeIf { it.isString }?.content ?: malformedMcp()
                else -> malformedMcp()
            }
            if (cursor != null && (cursor.length > 4096 || !cursors.add(cursor) || cursors.size >= 32))
                throw Problem("工具清单分页重复或超过限制，请检查服务。")
        } while (cursor != null)
        currentCoroutineContext().ensureActive()
        active = session
        tools
    }

    override suspend fun call(name: String, arguments: JsonObject): String = exchange {
        val session = active ?: throw Problem("请先刷新 MCP 工具清单。")
        val result = post(session, "tools/call", buildJsonObject {
            put("name",name)
            put("arguments",arguments)
        }).result
        when (result["isError"]) {
            null, JsonPrimitive(false) -> Unit
            JsonPrimitive(true) -> throw Problem("远端工具执行失败，请核对输入或稍后重试。")
            else -> malformedMcp()
        }
        val data = when (val structured = result["structuredContent"]) {
            is JsonObject -> structured
            null -> result["content"] as? JsonArray ?: malformedMcp()
            else -> malformedMcp()
        }
        checkSensitive(data, session)
        val text = if (data is JsonObject) data.toString() else data.jsonArray.joinToString("\n") { part ->
            if (part !is JsonObject || part["type"] != JsonPrimitive("text"))
                throw Problem("只支持文本或结构化工具结果。")
            (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformedMcp()
        }
        if (text.isBlank()) throw Problem("远端工具没有返回可用结果。")
        if (text.length > 64 * 1024) throw Problem("远端工具返回过长，请缩小查询范围。")
        text
    }

    private val encodedSecret by lazy {
        endpoint.url.toHttpUrlOrNull()!!.newBuilder().addQueryParameter("key",endpoint.secret)
            .build().encodedQuery!!.substringAfter('=')
    }

    // Check decoded JSON strings and field names before returning any data to the model or UI.
    private fun checkSensitive(data: JsonElement, session: Session) {
        val secret = endpoint.secret
        fun checkValue(value: String) {
            val id = session.id
            val hasKey = secret.isNotEmpty() && (secret in value ||
                (encodedSecret != secret && value.contains(encodedSecret, ignoreCase = true)))
            if (hasKey || (id != null && (value == id || (id.length >= 6 && id in value))))
                invalidate("服务响应包含敏感凭据，已拦截。请检查服务。")
        }
        fun visit(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) -> checkValue(key); visit(value) }
                is JsonArray -> element.forEach { visit(it) }
                is JsonPrimitive -> checkValue(element.content)
            }
        }
        visit(data)
    }

    private suspend fun <T> exchange(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        gate.withLock {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Problem) { throw e }
            catch (_: InterruptedIOException) { throw Problem("MCP 请求超时，请检查网络后重试。", interruptedRead = true) }
            catch (_: IOException) { throw Problem("MCP 连接中断，请检查网络或服务地址。", interruptedRead = true) }
            catch (_: Exception) { malformedMcp() }
        }
    }

    private suspend fun post(session: Session?, method: String, params: JsonObject?, notification: Boolean = false): Reply {
        currentCoroutineContext().ensureActive()
        val id = if (notification) null else ++serial
        val message = buildJsonObject {
            put("jsonrpc","2.0")
            if (id != null) put("id",id)
            put("method",method)
            if (params != null) put("params",params)
        }
        val target = endpoint.url.toHttpUrlOrNull()!!.newBuilder().apply {
            if (endpoint.auth == Auth.QUERY_KEY) addQueryParameter("key",endpoint.secret)
        }.build()
        val request = Request.Builder().url(target).post(Message(message))
            .header("Accept","application/json, text/event-stream").apply {
                if (endpoint.auth == Auth.BEARER) header("Authorization","Bearer " + endpoint.secret)
                if (session != null) header(VERSION, session.protocol)
                session?.id?.let { header(SESSION,it) }
            }.build()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            if (cont.isActive) try {
                cont.resume(call.execute().use { response -> parse(response, session, id) })
            } catch (e: Exception) {
                cont.resumeWithException(e)
            }
        }
    }

    private fun invalidate(message: String): Nothing {
        active = null
        throw Problem(message)
    }

    private fun parse(response: Response, session: Session?, id: Long?): Reply {
        when (response.code) {
            401,403 -> invalidate("MCP 服务拒绝访问，请检查服务凭据和权限。")
            404 -> invalidate(if (session?.id == null) "MCP 服务地址不存在。" else "MCP 会话已失效，请刷新工具清单。")
            429 -> throw Problem("MCP 服务限流，请稍后手动重试。")
            in 300..399 -> invalidate("已阻止 MCP 服务重定向，请核对服务地址。")
            !in 200..299 -> throw Problem("MCP 请求失败（HTTP " + response.code + "）。")
        }
        val sessions = response.headers(SESSION)
        val header = sessions.singleOrNull()
        if (sessions.size > 1 || (header != null && (header.length !in 1..4096 ||
                header.any { it.code !in 33..126 } || (session != null && session.id != header))))
            invalidate("MCP 会话标识异常，请刷新工具清单。")
        if (id == null) {
            if (response.code != 202 || (response.body?.contentLength() ?: 0L) > 0L) malformedMcp()
            return Reply(JsonObject(emptyMap()), header)
        }
        if (response.code != 200) malformedMcp()
        val result = readMcpResult(response.body ?: malformedMcp(),id) {
            invalidate("MCP 服务已变更工具清单，请刷新后重新核对授权。")
        }
        return Reply(result,header)
    }
}
