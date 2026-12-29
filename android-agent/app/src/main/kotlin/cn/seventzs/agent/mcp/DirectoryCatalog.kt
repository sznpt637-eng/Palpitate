package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.*
import java.security.MessageDigest

private val toolName = Regex("""[\p{L}\p{N}_.-]{1,128}""")
private val unsafeText = Regex("""[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f\u202a-\u202e\u2066-\u2069]""")

// Conservative extra denial for obvious mutations. A provider's prose or hint cannot establish
// trust. Every positive grant still requires the user to verify a read-only service/credential.
private val mutation = Regex(
    """(?i)(?:^|[^a-z0-9])(?:delete|remove|drop|create|write|update|insert|submit|upload|pay|purchase|send|execute|transfer[ _-](?:money|funds)|place[ _-]order)(?:$|[^a-z0-9])|下单|付款|转账|删除|提交|写入|发消息|发起支付|支付订单"""
)

// A link that initiates another app action is outside the read-only query contract.
// Keep ordinary fare, transit and duration searches eligible for manual review.
private val externalAction = Regex(
    """(?i)(?:^|[^a-z0-9])(?:(?:book|request|hail|order|call)[ _-]+(?:a[ _-]+)?(?:ride|cab|taxi)|start[ _-]+navigation|save[ _-]+(?:address|route|place))(?:$|[^a-z0-9])""" +
        """|发起(?:打车|叫车)|呼叫(?:车辆|网约车|出租车)|预约用车|启动导航|开始导航|生成专属地图|导入高德地图|保存到(?:常用地址|收藏夹)"""
)

// Ordering and cancellation are never read-only, even under optimistic server metadata.
private val orderAction = Regex(
    """(?i)(?:^|[^a-z0-9])(?:(?:confirm|cancel|place|book|create|submit|pay|accept|modify|revoke)[ _.-]*(?:taxi[ _.-]*)?(?:order|ride|trip|taxi|booking)|(?:taxi|ride|trip|booking|order)[ _.-]*(?:cancel|confirm|book|submit|pay|create)|taxi_generate_ride_app_link|get_taxi_service)(?:$|[^a-z0-9])|取消(?:订单|行程|叫车|用车)|确认(?:叫车|用车|订单)|发单|呼叫网约车"""
)

private fun canonical(e: JsonElement): JsonElement = when (e) {
    is JsonObject -> JsonObject(e.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(e.map(::canonical))
    else -> e
}

private fun digest(text: String): String {
    val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (b in hash) {
            append(hex[(b.toInt() ushr 4) and 15])
            append(hex[b.toInt() and 15])
        }
    }
}

internal fun toolFingerprint(identity: String, tool: JsonObject) = digest(identity + canonical(tool))

private fun JsonObject.hint(key: String): Boolean? = when (get(key)) {
    null -> null
    JsonPrimitive(true) -> true
    JsonPrimitive(false) -> false
    else -> throw Problem("工具的权限声明格式不正确。")
}

private fun describe(endpoint: Endpoint, tool: JsonObject, index: Int, duplicate: Boolean): Entry {
    val raw = tool["name"].stringValue().orEmpty()
    val name = raw.takeIf { toolName.matches(it) } ?: "无效工具名 #$index"
    val service = endpoint.url + "\n" + endpoint.auth.name
    val slug = name.replace(Regex("[^A-Za-z0-9_-]"), "_").take(36)
    val alias = "mcp_" + digest("$service\n$name").take(16) + "_" + slug
    val identity = "$service\n$name\n"
    return try {
        if (raw != name) throw Problem("工具名称缺失或格式不受支持。")
        if (duplicate) throw Problem("服务返回了多个同名工具，无法区分。")
        if (tool.toString().length > 16_384) throw Problem("工具定义过长，已停用。")
        val description = tool["description"].stringValue()?.trim().orEmpty()
        if (description.isBlank() || description.length > 2048 || unsafeText.containsMatchIn(description))
            throw Problem("工具用途未说明或描述不受支持。")
        // Foreground clients cannot start or poll MCP tasks.
        tool["execution"]?.let {
            val execution = it as? JsonObject ?: throw Problem("工具执行方式声明错误。")
            when (execution["taskSupport"]) {
                null, JsonPrimitive("forbidden"), JsonPrimitive("optional") -> Unit
                else -> throw Problem("此工具要求后台任务或未知执行方式，暂不可用。")
            }
        }
        val hints = (tool["annotations"] ?: JsonObject(emptyMap())) as? JsonObject
            ?: throw Problem("工具的权限声明格式不正确。")
        // Amap's schema tools create deep links into another app, including
        // taxi and navigation entry points. A read-only hint cannot scope those actions.
        if (name.startsWith("maps_schema_", ignoreCase = true))
            throw Problem("此工具生成应用跳转链接，不属于本助手支持的只读查询。")
        val readOnly = hints.hint("readOnlyHint")
        if (readOnly == false || hints.hint("destructiveHint") == true ||
            orderAction.containsMatchIn(name) || orderAction.containsMatchIn(description) ||
            mutation.containsMatchIn(name) || mutation.containsMatchIn(description) ||
            externalAction.containsMatchIn(name) || externalAction.containsMatchIn(description))
            throw Problem("该工具可能修改外部数据，当前仅支持只读查询。")
        val schema = tool["inputSchema"] as? JsonObject ?: throw Problem("未提供可用的参数定义。")
        val checked = checkedSchema(schema)
        if (unsafeText.containsMatchIn(checked.toString())) throw Problem("参数含有不受支持的控制字符。")
        // Include descriptions, constraints, annotations and vendor metadata. Sort map keys so
        // ordinary JSON serialization order is immaterial. Do not hash or expose credentials.
        val fingerprint = toolFingerprint(identity, tool)
        Entry(name, ToolSpec(alias, description, checked), fingerprint, needsReview = readOnly != true)
    } catch (e: Problem) {
        Entry(name, ToolSpec(alias, "", JsonObject(emptyMap())), digest(identity + "blocked"), e.hint)
    }
}

internal fun catalog(endpoint: Endpoint, tools: List<JsonObject>): List<Entry> {
    if (tools.isEmpty()) throw Problem("服务未提供任何工具，请检查权限后刷新。")
    if (tools.size > 128) throw Problem("服务工具目录过大，请精简后重试。")
    var remaining = 512 * 1024
    for (tool in tools) {
        val raw = tool.toString()
        remaining -= raw.length
        if (remaining < 0) throw Problem("服务工具目录过大，请精简后重试。")
        if (endpoint.secret.length >= 6 && endpoint.secret in raw)
            throw Problem("工具定义含有敏感凭据，已阻止此清单。")
    }
    val counts = tools.groupingBy { it["name"].stringValue() }.eachCount()
    val entries = tools.mapIndexed { i, tool ->
        describe(endpoint, tool, i + 1, counts[tool["name"].stringValue()] != 1)
    }.distinctBy { it.name }
    if (entries.distinctBy { it.spec.name }.size != entries.size)
        throw Problem("工具别名冲突，已阻止此清单。")
    return entries
}
