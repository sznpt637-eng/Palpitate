package cn.seventzs.agent.mcp

import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.JsonObject

enum class Auth { NONE, BEARER, QUERY_KEY }
data class Endpoint(val label: String, val url: String, val auth: Auth, val secret: String) {
    override fun toString() = "Endpoint(redacted)"
}

// Discover and call on the same initialized session. Keep credentials out of model schemas.
interface McpClient {
    val needsRefresh: Boolean get() = false
    suspend fun discover(): List<JsonObject>
    suspend fun call(name: String, arguments: JsonObject): String
}

data class Entry(val name: String, val spec: ToolSpec, val fingerprint: String,
    val blocked: String? = null, val needsReview: Boolean = true)
data class ServiceState(
    val endpoint: Endpoint? = null,
    val enabled: Boolean = false,
    val grants: Set<String> = emptySet(), // exact fingerprints, never bare tool names
    val entries: List<Entry> = emptyList(),
    val refreshed: Long = 0L,
    // Saved but inactive profiles have no session, cached definitions or grants.
    val inactive: List<Endpoint> = emptyList(),
    // An explicit snapshot, never a wildcard for grants made in the future.
    val autoGrants: Set<String> = emptySet()
) {
    internal val profiles get() = listOfNotNull(endpoint) + inactive
    internal fun containsSecret(text: String) =
        profiles.any { it.secret.isNotEmpty() && it.secret in text }
}

interface RemoteTools {
    val state: ServiceState
    val revision: Long
    fun offered(): List<ToolSpec>
    suspend fun invoke(alias: String, args: JsonObject, expectedRevision: Long): String
}

private fun RemoteTools.automaticEntries(): List<Entry> {
    val current = state
    if (!current.enabled || current.endpoint == null || current.autoGrants.isEmpty()) return emptyList()
    val available = offered()
    return current.entries.filter {
        it.blocked == null && it.fingerprint in current.grants &&
            it.fingerprint in current.autoGrants && it.spec in available
    }
}

internal val RemoteTools.automaticCount: Int get() = automaticEntries().size

internal fun RemoteTools.canAutoInvoke(alias: String, expectedRevision: Long): Boolean {
    if (revision != expectedRevision) return false
    val entry = state.entries.singleOrNull { it.spec.name == alias } ?: return false
    return entry in automaticEntries()
}
