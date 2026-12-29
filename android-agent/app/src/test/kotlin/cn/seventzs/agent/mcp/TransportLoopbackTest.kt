package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okio.buffer
import okio.sink
import okio.source
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Socket-level exercise for chunked SSE and HTTP follow-ups using only an ephemeral loopback port. */
class TransportLoopbackTest {
    @Test fun streamCompletesWithoutEofAndFailuresAreNotReplayed() = runBlocking {
        val finished = CountDownLatch(1)
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val worker = Executors.newSingleThreadExecutor()
            val fixture = worker.submit {
                for (method in listOf("initialize","notifications/initialized","tools/list",
                    "tools/call","tools/call","tools/call").withIndex()) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.source().buffer()
                        val output = socket.sink().buffer()
                        assertEquals("POST /mcp?key=fake%2B%26 HTTP/1.1",input.readUtf8LineStrict(2048))
                        val headers = generateSequence { input.readUtf8LineStrict(2048) }
                            .takeWhile { it.isNotEmpty() }
                            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        assertNull(headers["authorization"])
                        if (method.index != 0) {
                            assertEquals("fixture-session",headers["mcp-session-id"])
                            assertEquals("2025-11-25",headers["mcp-protocol-version"])
                        }
                        val raw = input.readUtf8(headers.getValue("content-length").toLong())
                        val rpc = Json.parseToJsonElement(raw).jsonObject
                        assertEquals(method.value,rpc.getValue("method").jsonPrimitive.content)
                        val id = rpc["id"]
                        fun wrap(data:String) = """{"jsonrpc":"2.0","id":$id,"result":$data}"""
                        fun header(status:String, fields:String) {
                            output.writeUtf8("HTTP/1.1 $status\r\nConnection: close\r\n$fields\r\n\r\n")
                        }
                        fun json(result:String) {
                            val bytes = wrap(result).encodeToByteArray()
                            header("200 OK", "Mcp-Session-Id: fixture-session\r\nContent-Type: application/json\r\nContent-Length: "+bytes.size)
                            output.write(bytes)
                        }
                        when (method.index) {
                            0 -> json("""{"capabilities":{"tools":{}},"serverInfo":{"name":"loopback","version":"1"},"protocolVersion":"2025-11-25"}""")
                            1 -> header("202 Accepted","Content-Length: 0")
                            2 -> json("""{"tools":[{"name":"sample","inputSchema":{"type":"object"}}]}""")
                            3 -> {
                                header("200 OK","Content-Type: text/event-stream\r\nTransfer-Encoding: chunked")
                                val result = wrap("""{"structuredContent":{"result":"测试"}}""")
                                for (bytes in (":comment\n\ndata: " + result + "\n\n").encodeToByteArray().asList().chunked(7)) {
                                    output.writeUtf8(bytes.size.toString(16)+"\r\n")
                                    output.write(bytes.toByteArray()).writeUtf8("\r\n").flush()
                                }
                                assertTrue("Waited for EOF",finished.await(4,TimeUnit.SECONDS))
                            }
                            4 -> header("503 Unavailable","Retry-After: 0\r\nContent-Length: 0")
                            5 -> header("307 Temporary Redirect","Location: /mcp\r\nContent-Length: 0")
                        }
                        output.flush()
                    }
                }
            }
            try {
                // Inject an HTTP/1.1-only test fixture. No production HTTP exception or system TLS change.
                val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
                    val request = chain.request()
                    check(request.url.isHttps && request.url.host == "127.0.0.1" && request.url.port == server.localPort)
                    chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
                }.build()
                val endpoint = Endpoint("Loopback","https://127.0.0.1:" + server.localPort + "/mcp",Auth.QUERY_KEY,"fake+&")
                val client = HttpMcpClient(endpoint,http)
                assertEquals(1,client.discover().size)
                val args = buildJsonObject {}
                assertEquals("""{"result":"测试"}""",client.call("sample",args))
                finished.countDown()
                val first = runCatching {client.call("sample",args)}.exceptionOrNull() as? Problem
                assertTrue(first?.hint?.contains("503") == true)
                val next = runCatching {client.call("sample",args)}.exceptionOrNull() as? Problem
                assertTrue(next?.hint?.contains("重定向") == true)
                assertTrue(client.needsRefresh)
                fixture.get(5,TimeUnit.SECONDS)
            } finally {
                finished.countDown()
                worker.shutdownNow()
            }
        }
        Unit
    }
}
