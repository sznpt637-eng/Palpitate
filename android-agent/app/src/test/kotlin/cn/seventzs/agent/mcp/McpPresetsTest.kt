package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import cn.seventzs.agent.Settings
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class McpPresetsTest {
    @Test fun publicEndpointsRequireOnlyTheDocumentedAuth() {
        val map = McpPreset.AMAP.blank()
        val search = McpPreset.EXA.blank()
        assertEquals("https://mcp.amap.com/mcp", map.url)
        assertEquals(Auth.QUERY_KEY,map.auth)
        assertTrue(map.secret.isEmpty())
        assertNotNull(endpointError(map))
        assertNull(endpointError(map.copy(secret="synthetic-web-key")))
        assertEquals("https://mcp.exa.ai/mcp",search.url)
        assertEquals(Auth.NONE,search.auth)
        assertNull(endpointError(search))
        assertNotNull(endpointError(search.copy(secret="accidental-secret")))
        assertNull(McpPreset.match(map.copy(url="https://different.invalid/mcp")))
        assertNull(McpPreset.match(search.copy(auth=Auth.BEARER)))
        assertNull(McpPreset.match(null))
    }

    @Test fun modelAndVisionCredentialsStayOutOfMcpRequests() {
        val settings=Settings(token="synthetic-model-key",visionToken="synthetic-vision-key",amapKey="example-weather-key")
        val map=McpPreset.AMAP.blank()
        for (secret in listOf(settings.token, settings.visionToken)) {
            for (e in listOf(map.copy(secret=secret),map.copy(label=secret),map.copy(url=map.url+"/"+secret))) {
                val error=assertThrows(Problem::class.java) { checkMcpCredentials(e,settings) }
                assertFalse(secret in error.hint)
            }
        }
        checkMcpCredentials(map.copy(secret=settings.amapKey),settings)
        checkMcpCredentials(McpPreset.EXA.blank(), settings)
        assertThrows(Problem::class.java) {
            checkMcpCredentials(map.copy(secret=settings.amapKey,url="https://not-amap.invalid/mcp"),settings)
        }
    }

    @Test fun localizedConfirmationKeepsEveryNameValueAndType() {
        val original = buildJsonObject {
            put("query","search \"exact\"")
            put("objective","only official")
            put("numResults",2)
            put("newFlag",false)
            put("newString","false")
        }
        val display = requireNotNull(McpPreset.EXA.reviewLines(original))
        assertEquals(original.size,display.lines().size)
        for ((key,value) in original) assertTrue(display.lines().any { key in it && it.endsWith(value.toString()) })
        assertTrue("搜索词（query）" in display && "返回条数（numResults）" in display)
        assertNull(McpPreset.AMAP.reviewLines(original))
        assertNull(McpPreset.EXA.reviewLines(buildJsonObject {}))
        assertTrue("起点（origin）" in requireNotNull(
            McpPreset.AMAP.reviewLines(buildJsonObject { put("origin","116.1,39.1") })))
    }

    @Test fun noCredentialsOrMisleadingFormattingInDisplayedFields() {
        val secret="demo-service-credential"
        val endpoint=McpPreset.AMAP.blank().copy(secret=secret)
        assertNotNull(endpointError(endpoint.copy(label=secret)))
        assertNotNull(endpointError(endpoint.copy(label="fake"+0x202e.toChar()+"moc")) )
        assertNotNull(endpointError(endpoint.copy(url=endpoint.url+"/"+secret)))
        assertNotNull(endpointError(endpoint.copy(url=endpoint.url+"?key="+secret)))
    }
}
