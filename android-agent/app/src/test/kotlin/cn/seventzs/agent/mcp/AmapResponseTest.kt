package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AmapResponseTest {
    private val map = McpPreset.AMAP.blank().copy(secret = "offline-fixture-value")
    private val alias = map.copy(label = "自选查询", url = "HTTPS://MCP.AMAP.COM:443/mcp")
    private val transit = "maps_direction_transit_integrated"
    private val geo = "maps_geo"
    private var reply = ""

    private suspend fun connected(endpoint: Endpoint): ToolDirectory {
        val server = object : McpClient {
            override suspend fun discover() = listOf(transit, geo, "maps_weather").map { name ->
                buildJsonObject {
                    put("name", name)
                    put("description", "查询公开信息")
                    putJsonObject("inputSchema") { put("type", "object") }
                }
            }
            override suspend fun call(name: String, arguments: JsonObject) = reply
        }
        return ToolDirectory(ServiceState(), {}, { server }) {}.also { it.add(endpoint) }
    }

    private fun ToolDirectory.allow(name: String) =
        grant(state.entries.single { it.name == name }.fingerprint, true)

    private suspend fun ToolDirectory.query() =
        invoke(state.entries.single { it.name == transit }.spec.name, buildJsonObject {}, revision)

    @Test fun onlyEquivalentHttpsAddressesReceiveAmapResultHandling() {
        assertTrue(map.isAmap())
        assertTrue(alias.isAmap())
        assertTrue(map.copy(url = "https://mcp.amap.com:443/mcp").isAmap())
        // Matching a provider for filtering never turns a custom profile into a preset.
        assertNull(McpPreset.match(alias))
        assertFalse((null as Endpoint?).isAmap())
        for (raw in listOf("http://mcp.amap.com/mcp", "https://mcp.amap.com:8443/mcp",
            "https://mcp.amap.com.invalid/mcp", "https://other.invalid/mcp",
            "https://user@mcp.amap.com/mcp", "https://@mcp.amap.com/mcp",
            "https://mcp.amap.com/mcp?", "https://mcp.amap.com/mcp?key=example",
            "https://mcp.amap.com/mcp#fragment", "https://mcp.amap.com/MCP",
            "https://mcp.amap.com/mcp/", "https://mcp.amap.com/other/../mcp",
            "https://mcp.amap.com/%2e/mcp", "https://mcp.amap.com\\mcp",
            " https://mcp.amap.com/mcp", "https://mcp.amap.com/mcp\n")) {
            assertFalse(raw, map.copy(url = raw).isAmap())
        }
    }

    @Test fun equivalentAddressStillRestrictsTheRouteMenuAndPreflight() = runTest {
        val directory = connected(alias)
        directory.allow("maps_weather")
        val kind = RouteKind.TRANSIT
        assertNotNull(directory.routeIssue(kind))
        assertTrue(directory.forTask(kind).isEmpty())
        directory.allow(transit)
        directory.allow(geo)
        assertNull(directory.routeIssue(kind))
        assertEquals(2, directory.forTask(kind).size)
        assertEquals(3, directory.offered().size)
        assertTrue(ServiceState(inactive = listOf(alias)).savedAmap)
    }

    @Test fun businessFailuresNeverBecomeEvidenceOrExposeServiceDetails() = runTest {
        val directory = connected(alias)
        directory.allow(transit)
        val original = directory.revision
        for ((error, expected) in listOf(
            """{"status":"0","infocode":"10001","info":"INVALID_USER_KEY","detail":"private-note"}""" to "密钥",
            """{"status":0,"duration_seconds":2461,"info":"private-note"}""" to "高德",
            """{"infocode":10003,"info":"private-note"}""" to "额度",
            """{"status":"1","infocode":"99999","info":"private-note"}""" to "高德",
            """{"success":false,"detail":"private-note"}""" to "高德",
            """{"data":{"result":{"success":"false","info":"private-note"}}}""" to "高德",
            """[{"infocode":"10001","duration_seconds":2461}]""" to "密钥",
            """{"data":[{"infocode":"10001","duration_seconds":2461}]}""" to "密钥",
            """{"isError":true,"message":"private-note"}""" to "高德"
        )) {
            reply = error
            val problem = runCatching { directory.query() }.exceptionOrNull() as? Problem
            val hint = requireNotNull(problem).hint
            assertTrue(hint, expected in hint)
            assertFalse("private-note" in hint || "INVALID_USER_KEY" in hint)
            assertEquals(original, directory.revision)
            assertEquals(1, directory.offered().size)
        }
        reply = """{"status":"1","infocode":"10000","transits":[{"duration":"2461"}]}"""
        assertEquals(reply, directory.query())
    }

    @Test fun unrelatedStatusesTextAndCustomMcpRemainUntouched() = runTest {
        val directory = connected(map)
        directory.allow(transit)
        for (data in listOf("""{"status":1,"infocode":10000,"success":true}""",
            """{"route":{"steps":[{"status":"0"}]},"mode":"地铁","duration_minutes":48}""",
            """{"note":"服务返回 status=0 的说明"}""", "提示 status=0", "地铁约48分钟")) {
            reply = data
            assertEquals(data, directory.query())
        }
        val custom = connected(map.copy(url = "https://other.invalid/mcp"))
        custom.allow(transit)
        reply = """{"status":"0","infocode":"10001","success":false}"""
        assertEquals(reply, custom.query())
    }

    @Test fun directoryCredentialScreenRunsBeforeProviderSpecificDiagnostics() = runTest {
        val directory = connected(map)
        directory.allow(transit)
        reply = buildJsonObject { put("status", "0"); put("infocode", "10001"); put("note", map.secret) }.toString()
        val problem = runCatching { directory.query() }.exceptionOrNull() as? Problem
        val hint = requireNotNull(problem).hint
        assertTrue("敏感" in hint)
        assertFalse(map.secret in hint)
    }
}
