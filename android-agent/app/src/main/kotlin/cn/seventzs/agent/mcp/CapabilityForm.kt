package cn.seventzs.agent.mcp

import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The password field is always empty when editing an existing connection. */
@ConsistentCopyVisibility
internal data class CapabilityForm private constructor(
    val draft: Endpoint,
    val useSaved: Boolean,
    val rejectedAddress: Boolean = false
) {
    companion object {
        fun edit(saved: Endpoint?) = CapabilityForm(
            saved?.copy(secret = "") ?: Endpoint("", "", Auth.NONE, ""),
            !saved?.secret.isNullOrEmpty()
        )
    }

    fun label(text: String) = copy(draft = draft.copy(label = text))

    fun address(text: String): CapabilityForm {
        val url = text.trim()
        if (url == draft.url && !rejectedAddress) return this
        // Never echo a pasted URL containing a key or userinfo into the address field.
        val invalid = '?' in url || '#' in url || '@' in url.substringAfter("://").substringBefore('/')
            || url.any(Char::isISOControl)
        return CapabilityForm(draft.copy(url = if (invalid) "" else url, secret = ""), false, invalid)
    }

    fun auth(mode: Auth) = if (mode == draft.auth) this else
        copy(draft = draft.copy(auth = mode, secret = ""), useSaved = false)

    fun credential(text: String) = copy(draft = draft.copy(secret = text.trim()), useSaved = false)

    fun resolve(saved: Endpoint?): Endpoint {
        val secret = when {
            draft.auth == Auth.NONE -> ""
            useSaved && saved != null && saved.url == draft.url && saved.auth == draft.auth -> saved.secret
            else -> draft.secret
        }
        return draft.copy(label = draft.label.trim(), secret = secret)
    }
}

internal fun recipient(url: String): String? {
    val parsed = url.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() &&
        it.password.isEmpty() && it.query == null && it.fragment == null } ?: return null
    val host = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
    return if (parsed.port == 443) host else "$host:${parsed.port}"
}

private val limits = mapOf(
    "minimum" to "≥", "maximum" to "≤", "exclusiveMinimum" to ">", "exclusiveMaximum" to "<",
    "minLength" to "最短长度 ", "maxLength" to "最长长度 "
)

internal fun permittedFields(spec: ToolSpec): String {
    val fields = spec.parameters["properties"] as? JsonObject ?: return "未提供字段信息"
    val required = (spec.parameters["required"] as? JsonArray).orEmpty()
    if (fields.isEmpty()) return "无需业务参数"
    return fields.entries.joinToString("\n") { (name, value) ->
        val field = value as? JsonObject ?: return@joinToString "$name · 未知类型"
        val type = when ((field["type"] as? JsonPrimitive)?.content) {
            "string" -> "文本"
            "integer" -> "整数"
            "number" -> "数值"
            "boolean" -> "是或否"
            else -> "未知类型"
        }
        val presence = if (JsonPrimitive(name) in required) "必填" else "可选"
        buildString {
            append("$name · $presence · $type")
            (field["enum"] as? JsonArray)?.let { append(" · 允许值 $it") }
            field["multipleOf"]?.let { append(" · 必须是 $it 的倍数") }
            limits.forEach { (key, label) ->
                field[key]?.let { append(" · $label$it") }
            }
            (field["description"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?.let { append(" · $it") }
        }
    }
}
