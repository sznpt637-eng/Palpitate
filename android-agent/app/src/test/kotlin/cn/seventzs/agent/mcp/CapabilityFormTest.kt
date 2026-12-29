package cn.seventzs.agent.mcp

import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CapabilityFormTest {
    private val saved = Endpoint("测试", "https://mcp.example.org/tools", Auth.BEARER, "local-secret")

    @Test fun savedCredentialIsNeverPrefilledOrReusedAtChangedDestination() {
        val current = CapabilityForm.edit(saved)
        assertEquals("", current.draft.secret)
        assertEquals(saved, current.resolve(saved))
        assertFalse(current.toString().contains(saved.secret))
        val changed = current.address("https://mcp.example.org/new")
        assertEquals("", changed.resolve(saved).secret)
        assertEquals("", changed.address(saved.url).resolve(saved).secret)
        assertEquals("", current.resolve(saved.copy(url = "https://other.example.org")).secret)
        assertEquals("", current.auth(Auth.QUERY_KEY).auth(Auth.BEARER).resolve(saved).secret)
        assertEquals("", current.auth(Auth.NONE).resolve(saved).secret)
    }

    @Test fun editingSecretOrAddressNeverResurrectsAPreviousKey() {
        val replacement = CapabilityForm.edit(saved).credential("test-replacement")
        assertEquals("test-replacement", replacement.resolve(saved).secret)
        assertEquals("", replacement.credential("").resolve(saved).secret)
        assertEquals("", replacement.address("https://new.example.org").resolve(saved).secret)
        for (address in listOf("https://x.org/?key=hidden","https://u:hidden@x.org/mcp","https://x.org/#hidden")) {
            val draft = replacement.address(address)
            assertFalse(draft.draft.url.contains("hidden"))
            assertEquals("", draft.resolve(saved).secret)
        }
        assertEquals("mcp.example.org:8443", recipient("https://mcp.example.org:8443/path"))
        assertEquals("mcp.example.org", recipient(saved.url))
    }

    @Test fun reviewNamesRequiredAndOptionalFieldsAndEnumValues() {
        val schema = Json.parseToJsonElement("""
            {"type":"object","properties":{
              "quantity":{"type":"integer","description":"数量","minimum":1,"maximum":99},
              "unit":{"type":"string","enum":["m","km"]}},"required":["quantity"]}
        """).jsonObject
        val text = permittedFields(ToolSpec("x", "x", schema))
        assertTrue(text.contains("quantity") && text.contains("必填") && text.contains("数量"))
        assertTrue(text.contains("≥1") && text.contains("≤99"))
        assertTrue(text.contains("unit") && text.contains("可选") && text.contains("km"))
    }
}
