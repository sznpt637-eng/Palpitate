package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val amapAddress = McpPreset.AMAP.url.toHttpUrl()

/** For query filtering and result interpretation only. Never authorizes or imports a credential. */
internal fun Endpoint?.isAmap(): Boolean {
    val raw = this?.url ?: return false
    // HttpUrl normalizes dot segments, backslashes and empty userinfo. Reject those spellings
    // before canonical comparison so only the literal preset path can match.
    if (!raw.startsWith("https://", ignoreCase = true) ||
        raw.any { it.isWhitespace() || it.isISOControl() || it in "@\\?#" }) return false
    val authorityAndPath = raw.substringAfter("://")
    val authority = authorityAndPath.substringBefore('/')
    if (authority.isEmpty() || '%' in authority ||
        authorityAndPath.removePrefix(authority) != amapAddress.encodedPath) return false
    return raw.toHttpUrlOrNull() == amapAddress
}

private fun JsonObject.scalar(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()

// A successful MCP call may still contain a business failure. Only inspect explicit
// response envelopes, never POI/leg status fields or free text. Do not echo server messages.
internal fun checkAmapResponse(text: String) {
    val raw = text.trim()
    if (!raw.startsWith('{') && !raw.startsWith('[')) return
    val root = try {
        if (raw.startsWith('[')) checkedJsonObject("""{"item":$raw}""")["item"] else checkedJsonObject(raw)
    } catch (_: Exception) {
        // A text block is not guaranteed to be JSON. Existing evidence checks still apply.
        return
    }
    fun inspect(node: JsonElement?) {
        // The duration reader also accepts a single wrapped result.
        if (node is JsonArray) return inspect(node.singleOrNull())
        val body = node as? JsonObject ?: return
        val code = body.scalar("infocode")
        val failed = (code != null && code != "10000") ||
            body.scalar("status") in setOf("0", "false", "error", "failed", "failure") ||
            body.scalar("success") in setOf("false", "0") || body.scalar("isError") == "true"
        if (failed) {
            val info = body.scalar("info")
            throw Problem(when {
                code == "10001" || info == "invalid_user_key" ->
                    "高德未接受服务密钥。请在「能力」中核对高德 Web 服务密钥。"
                code == "10003" || code == "10004" || info == "daily_query_over_limit" ||
                    info == "access_too_frequent" ->
                    "高德查询已受限。请检查服务额度，稍后手动重试。"
                code == "10002" || info == "service_not_available" ->
                    "高德服务不可用。请核对该密钥的接口权限。"
                code == "20000" || code == "20001" || info == "invalid_params" ||
                    info == "missing_required_params" ->
                    "高德未接受查询参数。请核对地点、城市和必填字段后重试。"
                else -> "高德查询失败。请核对查询参数和服务权限后重试。"
            })
        }
        inspect(body["data"])
        inspect(body["result"])
    }
    inspect(root)
}
