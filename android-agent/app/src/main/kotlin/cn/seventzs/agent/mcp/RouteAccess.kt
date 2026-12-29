package cn.seventzs.agent.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import dev.xiaoman.api.ToolSpec

/** Local preflight only. No discovery, credential access, grants or tool calls. */
internal enum class RoutePage { SERVICES, SAVED, CURRENT }

internal data class RouteIssue(val message: String, val action: String, val page: RoutePage)

internal enum class RouteKind(val title: String, val tools: Set<String>) {
    TRANSIT("公交路径规划（含地铁）", setOf("maps_direction_transit_integrated", "maps_direction_transit")),
    CAR("驾车路径规划", setOf("maps_direction_driving")),
    WALK("步行路径规划", setOf("maps_direction_walking")),
    BIKE("骑行路径规划", setOf("maps_direction_bicycling")),
    ANY("路径规划", emptySet());

    fun matches(name: String): Boolean =
        if (this == ANY) name.startsWith("maps_direction_") else name in tools

    fun priority(name: String): Int = when {
        matches(name) -> 0
        name == "maps_geo" -> 1
        name == "maps_text_search" || name == "maps_search_text" -> 2
        name == "maps_search_detail" -> 3
        else -> 4
    }

    companion object {
        fun forInput(input: String): RouteKind {
            val requested = listOfNotNull(
                TRANSIT.takeIf { "地铁" in input || "公交" in input || "轨道交通" in input },
                CAR.takeIf { "开车" in input || "驾车" in input || "打车" in input || "自驾" in input },
                BIKE.takeIf { "骑车" in input || "骑行" in input }
            )
            if (requested.isNotEmpty()) return requested.singleOrNull() ?: ANY
            return if ("步行" in input || "走路" in input) WALK else ANY
        }
    }
}

/** Use the live alias list as the upper bound. Never offer an unrelated Amap
 * permission to a route request, even if the user enabled it for other tasks. */
internal fun RemoteTools.forTask(kind: RouteKind?): List<ToolSpec> {
    val available = offered()
    if (kind == null || !state.endpoint.isAmap()) return available
    val eligible = state.entries.filter {
        it.blocked == null && (kind.priority(it.name) < 4 ||
            kind == RouteKind.ANY && it.name == "maps_distance")
    }.mapTo(mutableSetOf()) { it.spec.name }
    return available.filter { it.name in eligible }
}

internal fun ServiceState.statusLabel(available: Int): String = when {
    endpoint == null -> "未选择服务"
    !enabled -> "已停用"
    entries.isEmpty() && grants.isNotEmpty() -> "待刷新 · " + grants.size + " 项待复核"
    entries.isEmpty() -> "待刷新工具"
    available == 0 && grants.isNotEmpty() -> "待复核授权"
    available == 0 -> "已连接 · 尚未授权"
    else -> "已启用 " + available + " 个工具"
}

internal val ServiceState.savedAmap get() = inactive.any { it.isAmap() }

/** A preset is identified by its address, never by its editable display name.
 * Permission comes from offered(), never a cached count or an MCP description.
 * A custom provider may use arbitrary names and remains model-discoverable. */
internal fun RemoteTools?.routeIssue(kind: RouteKind, input: String = ""): RouteIssue? {
    val state = this?.state ?: ServiceState()
    val url = state.endpoint?.url
    if (url == null || url == McpPreset.EXA.url) {
        val reason = if (url == null) "当前没有选用服务。" else "当前是 Exa 网页搜索，不能规划路线。"
        return when {
            state.savedAmap -> RouteIssue(reason + "高德地图已保存在手机上，请切换并检查工具。",
                "查看已保存的高德", RoutePage.SAVED)
            url == null && state.inactive.isNotEmpty() -> RouteIssue(reason + "请选择已保存的路线服务。",
                "查看已保存的服务", RoutePage.SAVED)
            else -> RouteIssue(reason + "请在「能力」中添加高德地图或其他路线服务。", "添加路线服务", RoutePage.SERVICES)
        }
    }
    val amap = state.endpoint.isAmap()
    val service = if (amap) "高德地图" else "当前服务"
    fun current(text: String, button: String) = RouteIssue(text, button, RoutePage.CURRENT)
    if (!state.enabled) return current(service + "已停用。请点「启用并刷新」，再核对工具权限。", "管理服务")
    if (state.entries.isEmpty()) return current(service + "的工具清单待刷新。请点「刷新工具」后再查。",
        "前往刷新工具")
    val available = this?.offered().orEmpty().mapTo(mutableSetOf()) { it.name }
    if (!amap) {
        if (available.isNotEmpty()) return null
        return if (state.entries.all { it.blocked != null })
            current("当前服务的工具都不可启用，请查看原因或切换服务。", "查看工具状态")
        else current("当前服务没有可用的已授权工具。请核对路线工具权限，必要时刷新工具。", "核对工具权限")
    }
    val routes = state.entries.filter { kind.matches(it.name) }
    if (routes.isEmpty()) return current("这份高德清单中没有识别到" + kind.title + "工具。请刷新清单或换用其他服务。",
        "查看高德清单")
    if (routes.all { it.blocked != null }) return current("高德的" + kind.title + "工具不可启用，请查看工具卡片中的原因。",
        "查看不可用原因")
    if (routes.none { it.spec.name in available }) {
        return if (routes.any { it.fingerprint in state.grants })
            current("高德路线授权需要重新核对。请先刷新工具。", "前往刷新工具")
        else current("已连接高德地图，还没授权" + kind.title + "。请在对应工具下点「核对权限」。",
            "查看路线权限")
    }
    val needsLookup = routes.filter { it.spec.name in available }.all { it.requiresCoordinates() } &&
        coordinatePair.findAll(input).take(2).count() < 2
    if (needsLookup) {
        val lookup = state.entries.filter { kind.priority(it.name) in 1..2 && it.blocked == null }
        if (lookup.none { it.spec.name in available }) {
            val advice = if (lookup.isEmpty()) "当前清单没有可用的地名查询工具。请刷新清单，或提供起终点坐标。"
                else "请再核对地理编码或地点搜索权限，或提供起终点坐标。"
            return current("高德路线工具需要坐标。" + advice, "查看地点工具")
        }
    }
    return null
}

// Only require a POI lookup when the published schema explicitly expects two
// coordinate fields. Do not impose Amap-specific conventions on custom MCPs.
private val coordinatePair = Regex("""-?\d{1,3}\.\d+\s*[,，]\s*-?\d{1,2}\.\d+""")
private val coordinateHint = Regex("坐标|经纬度|经度|纬度|longitude|latitude|lng|coordinate", RegexOption.IGNORE_CASE)

private fun Entry.requiresCoordinates(): Boolean {
    val params = spec.parameters
    val fields = params["properties"] as? JsonObject ?: return false
    val required = (params["required"] as? JsonArray)?.mapNotNull { it.stringValue() } ?: return false
    return listOf("origin", "destination").all { key ->
        val description = (fields[key] as? JsonObject)?.get("description").stringValue().orEmpty()
        key in required && coordinateHint.containsMatchIn(description)
    }
}
