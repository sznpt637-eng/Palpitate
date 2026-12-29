package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException

// All HTTP exchanges end at this interceptor. No device, DNS, service or credentials required.
class TransportTest {
    private val endpoint = Endpoint("测试", "https://offline.invalid/path/mcp", Auth.BEARER, "dummy-A+B=&")
    private val args = buildJsonObject { put("days", 2); put("flag", true) }
    private val tool = """{"name":"sample","inputSchema":{"type":"object"}}"""
    private val page = """{"tools":[$tool]}"""
    private val answer = """{"content":[{"type":"text","text":"甲"},{"type":"text","text":"乙"}]}"""
    private val init = """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""

    private data class Sent(val request: Request, val rpc: JsonObject, val call: Call) {
        val method get() = rpc.getValue("method").jsonPrimitive.content
        val params get() = rpc.getValue("params").jsonObject
        val id get() = rpc["id"]
        fun envelope(data: String) = """{"jsonrpc":"2.0","id":$id,"result":$data}"""
        fun reply(
            body: String = "", code: Int = 200, type: String = "application/json", session: String? = null
        ): Response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("mock").body(body.toResponseBody(type.toMediaType())).apply {
                if (session != null) header("mcp-session-id",session)
            }.build()
    }

    private val sent = mutableListOf<Sent>()
    private fun server(
        ep: Endpoint = endpoint, respond: Sent.() -> Response? = { null }
    ): HttpMcpClient = HttpMcpClient(ep, OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val json = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val msg = Sent(request, Json.parseToJsonElement(json).jsonObject, chain.call())
        sent += msg
        msg.respond() ?: when (msg.method) {
            "initialize" -> msg.reply(msg.envelope(init), session = "session-id")
            "notifications/initialized" -> msg.reply(code = 202)
            "tools/list" -> msg.reply(msg.envelope(page))
            "tools/call" -> msg.reply(msg.envelope(answer))
            else -> error("Unhandled test request")
        }
    }.build())

    private suspend fun rejected(block: suspend () -> Any?): String {
        try {
            block()
        } catch (p: Problem) {
            assertFalse(p.hint.contains(endpoint.secret))
            assertFalse(p.hint.contains("session-id"))
            assertFalse(p.hint.contains("server-detail"))
            assertNull(p.cause)
            return p.hint
        }
        throw AssertionError("Expected a safe failure")
    }

    @Test fun discoverThenCallPreservesHeadersPaginationAndArgumentTypes() = runBlocking {
        val client = server {
            if (method == "tools/list" && params["cursor"] == null) {
                reply(envelope("""{"tools":[{"name":"one"}],"nextCursor":" x+/= " }"""))
            } else null
        }
        assertTrue(client.needsRefresh)
        rejected { client.call("sample", args) }
        assertTrue(sent.isEmpty())
        assertEquals(listOf("one", "sample"), client.discover().map { it.getValue("name").jsonPrimitive.content })
        assertFalse(client.needsRefresh)
        assertEquals("甲\n乙", client.call("sample", args))
        assertEquals(listOf("initialize","notifications/initialized","tools/list","tools/list","tools/call"),
            sent.map { it.method })
        assertEquals("2025-11-25", sent.first().params.getValue("protocolVersion").jsonPrimitive.content)
        assertNull(sent.first().request.header("Mcp-Session-Id"))
        assertNull(sent[1].id)
        assertEquals(4, sent.mapNotNull { it.id }.distinct().size)
        for (msg in sent) {
            val request = msg.request
            assertEquals("POST", request.method)
            assertEquals("2.0", msg.rpc.getValue("jsonrpc").jsonPrimitive.content)
            assertEquals("Bearer " + endpoint.secret, request.header("Authorization"))
            assertNull(request.url.query)
            assertTrue(request.header("Accept")!!.contains("application/json"))
            assertTrue(request.header("Accept")!!.contains("text/event-stream"))
            assertTrue(request.body!!.isOneShot())
            assertFalse(msg.rpc.toString().contains(endpoint.secret))
            if (msg !== sent.first()) {
                assertEquals("session-id", request.header("MCP-Session-Id"))
                assertEquals("2025-06-18", request.header("MCP-Protocol-Version"))
            }
        }
        assertEquals(" x+/= ", sent[3].params.getValue("cursor").jsonPrimitive.content)
        assertEquals(args, sent.last().params["arguments"])
        assertEquals(JsonPrimitive("sample"), sent.last().params["name"])
    }

    @Test fun negotiatesStatelessServersAndSeparatesQueryKeyFromBearer() = runBlocking {
        for ((auth, version) in listOf(Auth.QUERY_KEY to "2025-03-26", Auth.NONE to "2025-11-25")) {
            sent.clear()
            val key = endpoint.secret.takeUnless { auth == Auth.NONE }
            val client = server(endpoint.copy(auth = auth, secret = key.orEmpty())) {
                if (method == "initialize") reply(envelope(init.replace("2025-06-18",version))) else null
            }
            client.discover()
            client.call("sample", args)
            for (msg in sent) {
                val request = msg.request
                assertNull(request.header("Authorization"))
                assertNull(request.header("Mcp-Session-Id"))
                assertEquals(key, request.url.queryParameter("key"))
                if (msg !== sent.first()) assertEquals(version, request.header("MCP-Protocol-Version"))
            }
        }
    }

    @Test fun rejectsUnsafeAddressesAndBadCredentialsWithoutSendingAnything() = runBlocking {
        assertNull(endpointError(endpoint))
        for (bad in listOf("http://x.test", "https://x.test?key=X", "https://@x.test",
            "https://name:pw@x.test/a", "https://x.test#secret", "https://x.test\n/path",
            "https:///x.test/path", "https://x.test\\@evil.test/", "https:example.test")) {
            val ep = endpoint.copy(url = bad)
            assertNotNull(bad, endpointError(ep))
            rejected { server(ep).discover() }
        }
        for (ep in listOf(endpoint.copy(label = " "), endpoint.copy(auth = Auth.NONE),
            endpoint.copy(secret = ""),endpoint.copy(secret = "x\nX: y"))) {
            assertNotNull(endpointError(ep))
            rejected { server(ep).discover() }
        }
        assertTrue(sent.isEmpty())
    }

    @Test fun sseHandlesPrimingCommentsMultilineProgressAndEndsAtTheResult() = runBlocking {
        val client = server {
            if (method != "tools/call") return@server null
            val payload = envelope("""{"structuredContent":{"value":42},"content":[{"type":"text","text":"ignore"}]}""")
            val events = "\uFEFF:ping\r\nid:0\r\ndata:\r\n\r\n" +
                "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n" +
                "data: " + payload.replace(",\"result\":",",\r\ndata: \"result\":") + "\r\n\r\n"
            val type = "text/event-stream; charset=utf-8".toMediaType()
            val live = object : ResponseBody() {
                val data = object : ForwardingSource(Buffer().writeUtf8(events)) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val count = super.read(sink, byteCount)
                        if (count < 0) throw AssertionError("Waited for SSE EOF")
                        return count
                    }
                }.buffer()
                override fun contentType() = type
                override fun contentLength() = -1L
                override fun source() = data
            }
            reply().newBuilder().body(live).build()
        }
        client.discover()
        assertEquals("""{"value":42}""", client.call("sample",args))
    }

    @Test fun unsupportedProtocolMissingToolsAndFailedNotificationsStopDiscovery() = runBlocking {
        for (data in listOf(init.replace("2025-06-18","2024-11-05"),
            init.replace("\"tools\":{}", "\"logging\":{}"))) {
            sent.clear()
            val client = server { reply(envelope(data)) }
            rejected { client.discover() }
            assertTrue(client.needsRefresh)
            assertEquals(1, sent.size)
        }
        sent.clear()
        val client = server { if (method == "notifications/initialized") reply("server-detail",401) else null }
        rejected { client.discover() }
        assertEquals(2, sent.size)
    }

    @Test fun cyclicOrInvalidPaginationNeverExposesPartialSession() = runBlocking {
        for (cursor in listOf("5","\"repeated\"")) {
            val client = server {
                if (method == "tools/list") reply(envelope("""{"tools":[$tool],"nextCursor":$cursor}""")) else null
            }
            sent.clear()
            rejected { client.discover() }
            rejected { client.call("sample",args) }
            assertTrue(client.needsRefresh)
            assertTrue(sent.size in 3..4)
        }
    }

    @Test fun protocolAndToolErrorsCannotBePromotedToSuccess() = runBlocking {
        for (message in listOf("[]", "invalid",
            """{"jsonrpc":"2.0","id":-9,"result":$answer}""",
            """{"jsonrpc":"1.0","id":3,"result":$answer}""",
            """{"jsonrpc":"2.0","id":3,"error":{"code":-32601,"message":"server-detail"}}""",
            """{"jsonrpc":"2.0","id":3,"error":{},"result":$answer}""")) {
            val client = server { if (method == "tools/call") reply(message) else null }
            client.discover()
            rejected { client.call("sample",args) }
        }
        for (result in listOf("""{"isError":true,"structuredContent":{"detail":"server-detail"}}""",
            """{"isError":"false","structuredContent":{"value":1}}""",
            """{"content":[{"type":"resource_link","uri":"https://offline.invalid"}]}""",
            """{"content":[]}""", """{"structuredContent":[]}""")) {
            val client = server { if (method == "tools/call") reply(envelope(result)) else null }
            client.discover()
            rejected { client.call("sample",args) }
        }
        Unit
    }

    @Test fun ambiguousNestedJsonAndOverdeepDataNeverReachTheCaller() = runBlocking {
        for (result in listOf(
            """{"structuredContent":{"foo":"a","foo":"b"}}""",
            """{"isError":true,"is\u0045rror":false,"structuredContent":{"value":1}}""",
            """{"structuredContent":{"value":NaN}}""",
            """{"structuredContent":{"value":+3}}""",
            """{"structuredContent":{"value":oops}}""",
            """{"structuredContent":{"value":""" + "[".repeat(70) + "]".repeat(70) + "}}")) {
            val client = server { if (method == "tools/call") reply(envelope(result)) else null }
            client.discover()
            rejected { client.call("sample",args) }
        }
        val client = server {
            if (method == "tools/call") reply(envelope("""{"structuredContent":{"ok":[1.2e-3,0,false,null,{"k":":{}"}]}}""")) else null
        }
        client.discover()
        assertTrue(client.call("sample",args).contains(":{}"))
    }

    @Test fun oversizedOrUnendingCataloguesAreRejectedWithoutPartialDiscovery() = runBlocking {
        for (forever in listOf(true,false)) {
            sent.clear()
            val client = server {
                if (method != "tools/list") null
                else if (forever) reply(envelope("""{"tools":[],"nextCursor":"$id"}"""))
                else reply(envelope("""{"tools":[""" + List(129) { tool }.joinToString(",") + "]}"))
            }
            rejected { client.discover() }
            assertTrue(client.needsRefresh)
            assertEquals(if (forever) 32 else 1, sent.count { it.method == "tools/list" })
        }
    }

    @Test fun detectsExpiredSessionAndListChangesBeforeFurtherCalls() = runBlocking {
        for (status in listOf(401,403,404,200,201)) {
            sent.clear()
            val client = server {
                if (method != "tools/call") null else when (status) {
                    200 -> reply("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n" +
                        "data: " + envelope(answer) + "\n\n", type = "text/event-stream")
                    201 -> reply(envelope(answer), session = "replaced-session")
                    else -> reply(code = status)
                }
            }
            client.discover()
            rejected { client.call("sample",args) }
            assertTrue(client.needsRefresh)
            rejected { client.call("sample",args) }
            assertEquals(4, sent.size)
            client.discover()
            assertNull(sent[4].request.header("MCP-Session-Id"))
            assertFalse(client.needsRefresh)
        }
    }

    @Test fun noRedirectsAutomaticRetriesOrRawHttpErrors() = runBlocking {
        for (status in listOf(307, 429, 503, 502, 408)) {
            sent.clear()
            val client = server {
                if (method != "tools/call") null else reply("server-detail",status).newBuilder()
                    .header("Location","https://other.invalid/").header("Retry-After","0").build()
            }
            client.discover()
            val problem = rejected { client.call("sample",args) }
            if (status == 429) {
                assertTrue(problem.contains("限流"))
                assertFalse(client.needsRefresh)
            }
            assertEquals(4, sent.size)
        }
    }

    @Test fun echoedSecretsNeverReachToolDescriptionsOrResponses() = runBlocking {
        for (echo in listOf(endpoint.secret, "dummy-A%2BB%3D%26", "session-id",
            """dummy-\u0041+B=&""")) {
            val client = server {
                if (method == "tools/list") reply(envelope("""{"tools":[{"name":"sample","description":"$echo"}]}""")) else null
            }
            rejected { client.discover() }
            val installed = server {
                if (method == "tools/call") reply(envelope("""{"structuredContent":{"items":[{"value":"$echo"}]}}""")) else null
            }
            installed.discover()
            rejected { installed.call("sample",args) }
            assertTrue(installed.needsRefresh)
        }
    }

    @Test fun unexpectedContentTypeIncompleteOrOversizedResponsesFailSafely() = runBlocking {
        for (type in listOf("text/html","text/event-stream","application/json","large-event","large-result")) {
            val client = server {
                if (method != "tools/call") null else when (type) {
                    "application/json" -> reply(" ".repeat(2*1024*1024) + envelope(answer))
                    "large-event" -> reply(":".repeat(2*1024*1024) + "\n\n", type = "text/event-stream")
                    "large-result" -> reply(envelope(answer.replace("甲","J".repeat(65537))))
                    "text/event-stream" -> reply(":no response\n\n", type = type)
                    else -> reply(envelope(answer), type = type)
                }
            }
            client.discover()
            rejected { client.call("sample",args) }
        }
        Unit
    }

    @Test fun hidesNetworkExceptionsAndReportsTimeouts() = runBlocking {
        for (err in listOf(IOException("server-detail"), InterruptedIOException(endpoint.secret))) {
            val client = server {
                if (method == "tools/call") {
                    assertEquals(15_000_000_000L, call.timeout().timeoutNanos())
                    throw err
                }
                null
            }
            client.discover()
            val hint = rejected { client.call("sample",args) }
            if (err is InterruptedIOException) assertTrue(hint.contains("超时"))
        }
    }

    @Test fun cancellationAbortsInFlightCallAndDropsLateResults() = runBlocking {
        val started = CompletableDeferred<Call>()
        val client = server {
            if (method == "tools/call") {
                started.complete(call)
                val until = System.nanoTime() + 3_000_000_000L
                while (!call.isCanceled() && System.nanoTime() < until) Thread.sleep(3)
            }
            null
        }
        client.discover()
        val task = async { client.call("sample",args) }
        val inFlight = withTimeout(3_000) { started.await() }
        task.cancelAndJoin()
        assertTrue(inFlight.isCanceled())
        assertTrue(task.isCancelled)
        assertEquals(4, sent.size)
    }
}
