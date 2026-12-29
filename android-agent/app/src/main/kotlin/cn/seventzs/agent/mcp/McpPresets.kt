package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import cn.seventzs.agent.Settings
import kotlinx.serialization.json.JsonObject

/** Public connection templates only. Tool definitions always come from explicit
 * discovery. Selecting a template has no network, credential or permission side effects. */
internal enum class McpPreset(
    val label: String,
    val url: String,
    val auth: Auth,
    val use: String,
    val badge: String,
    val action: String,
    val help: String,
    val docs: String,
    val docsLabel: String,
    val suggestion: String,
    val sample: String
) {
    AMAP(
        "高德地图", "https://mcp.amap.com/mcp", Auth.QUERY_KEY,
        "查地点、找附近的餐厅、比较驾车和公交路线。", "需高德 Key", "选用高德",
        "在高德开放平台创建应用，添加 Key 时选择「Web 服务」。只填 Key，不填安全密钥或模型密钥。应用会自动添加 key 参数。",
        "https://lbs.amap.com/api/mcp-server/create-project-and-key", "查看高德申请步骤",
        "先核对地点搜索、地理编码和路径规划。查地铁时核对公交方案中的实际交通方式。不要授权叫车或其他操作。",
        "请用高德查询北京市的北京南站，告诉我地址。"
    ),
    EXA(
        "Exa 网页搜索", "https://mcp.exa.ai/mcp", Auth.NONE,
        "搜索公开网页和资料。不要输入私人信息。", "可免 Key 试用", "选用 Exa",
        "此预设使用 Exa 的匿名访问，可能限流。无需填写 Exa 密钥，聊天仍需配置支持工具调用的模型。",
        "https://github.com/exa-labs/exa-mcp-server", "查看 Exa 说明",
        "建议先核对网页搜索工具 web_search_exa。只发送公开关键词，先试 1 至 2 条结果。",
        "请用网页搜索查找国家自然博物馆的官方参观指南，返回两条结果并注明来源。"
    );

    fun blank() = Endpoint(label, url, auth, "")

    /** Presentation only. Every key and its serialized value remain visible, including unknown fields. */
    fun reviewLines(arguments: JsonObject): String? {
        if (arguments.isEmpty()) return null
        val labels = when (this) {
            EXA -> mapOf("query" to "搜索词", "objective" to "查询目的", "numResults" to "返回条数")
            AMAP -> mapOf("keywords" to "关键词", "city" to "城市", "location" to "坐标",
                "origin" to "起点", "destination" to "终点", "cityd" to "终点城市", "address" to "地址", "radius" to "范围")
        }
        if (arguments.keys.none { it in labels }) return null
        return arguments.entries.joinToString("\n") { (key, value) ->
            val name = labels[key]?.let { "$it（$key）" } ?: key
            "$name  $value"
        }
    }

    companion object {
        fun match(endpoint: Endpoint?) = entries.firstOrNull {
            it.url == endpoint?.url && it.auth == endpoint.auth && it.label == endpoint.label
        }
    }
}

internal fun checkMcpCredentials(endpoint: Endpoint, settings: Settings) {
    val fields = listOf(endpoint.secret, endpoint.url, endpoint.label)
    if (listOf(settings.token, settings.visionToken).any { key ->
            key.isNotBlank() && fields.any { key in it }
        }) throw Problem("请使用该 MCP 服务自己的密钥，不能发送模型密钥。")
    if (settings.amapKey.isNotBlank() && fields.any { settings.amapKey in it } &&
        (endpoint.url != McpPreset.AMAP.url || endpoint.auth != Auth.QUERY_KEY ||
            endpoint.secret != settings.amapKey))
        throw Problem("不能向此服务发送高德天气密钥。")
}
