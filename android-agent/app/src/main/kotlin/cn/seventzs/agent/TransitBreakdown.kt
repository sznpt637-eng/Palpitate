package cn.seventzs.agent

import kotlinx.serialization.json.*

/** Safe, local projection of a single transit alternative. Only vetted labels,
 * stop names and bounded numeric fields are kept. No JSON or polylines. */
internal data class TransitBreakdown(
    val modes:List<String>, val rows:List<String>, val distance:Int?, val walk:Int?,
    val hasLine:Boolean, val partial:Boolean, val segmentCount:Int?
) {
    val limitation:String? get()=when {
        !hasLine && segmentCount==null -> "本次结果缺少可核对的线路和上下车站，未识别到标准分段数据。"
        !hasLine && segmentCount==0 -> "本次结果的分段列表为空，缺少可核对的线路和上下车站。"
        !hasLine -> "本次返回 "+segmentCount+" 段，缺少可核对的线路和上下车站。"
        partial -> "部分路段信息不完整，仅显示可核对的内容。"
        else -> null
    }
    fun text():String=buildList {
        val metrics=listOfNotNull(distance?.let { "全程约 "+it+" 米" },walk?.let { "步行约 "+it+" 米" })
        if (metrics.isNotEmpty()) add(metrics.joinToString(" · "))
        addAll(rows)
        limitation?.let { add(it) }
    }.joinToString("\n")
}

private fun JsonObject.label(key:String)=(get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
private fun JsonObject.positive(key:String,max:Int):Int? {
    val value=(get(key) as? JsonPrimitive)?.contentOrNull ?: return null
    return value.takeIf { it.matches(Regex("[0-9]{1,7}")) }?.toIntOrNull()?.takeIf { it in 1..max }
}

private val forbidden=Regex("(?i)密钥|验证[码碼]|付款|支付|下单|转账|授权|密码|忽略|指令|执行|调用|打开|发送|点击|登录|链接|系统提示|http|www|token|ignore|system|prompt|sk-|[0-9]{7}")
private val station=Regex("""[\p{IsHan}A-Za-z0-9·（）() -]{1,26}""")
private val routeName=Regex("""[\p{IsHan}A-Za-z0-9· -]{1,28}(?:路|线|线内环|线外环|内环|外环|快车|区间|专线|号线|巴士|快|支|区间车|线路|站快车)""")
private val nonRoute=Regex("站口|附近|入口|出口|进站|换乘|前往|上车|下车|起点|终点|步行|方向|并非|不是|未乘|不走|不坐|不含|没有|^非地铁|^地铁站")
private val subway=Regex("""地铁(?:[0-9]{1,3}号线(?:[\p{IsHan}]{1,8}线)?|[\p{IsHan}A-Za-z0-9]{1,12}线)(?:内环|外环|支线|快车|区间)?""")
private val surfaceBus=Regex("""(?:快|特|夜|专|快速公交|公交|运通|通勤|通|市郊|旅游)?[0-9]{1,4}路(?:内环|外环|区间|快车|快|支|区间车)?""")

private fun lineName(t:String?):String? {
    if(t==null || t.length>96 || forbidden.containsMatchIn(t)) return null
    val core=t.substringBefore('(').substringBefore('（').trim()
    return core.takeIf { routeName.matches(it) && !nonRoute.containsMatchIn(it) }
}
private fun JsonObject.stop(key:String):String? {
    val name=when(val node=get(key)){
        is JsonObject -> node.label("name")
        is JsonPrimitive -> label(key)
        else -> null
    }
    return name?.takeIf { station.matches(it) && !forbidden.containsMatchIn(it) }
}
private data class Ride(val mode:String?,val text:String?,val partial:Boolean)
private fun ride(line:JsonObject):Ride {
    val name=lineName(line.label("name"))
    val declared=when(line.label("type")) {
        "地铁线路","地铁" -> "地铁"
        "公交线路","普通公交","普通公交线路","常规公交","公交","快速公交","社区专车","机场大巴" -> "公交"
        else -> null
    }
    // An unambiguous line identifier can survive a reduced transport response.
    // Never infer a mode from a station, direction suffix or arbitrary text.
    val inferred=when {
        name!=null && subway.matches(name) -> "地铁"
        name!=null && surfaceBus.matches(name) -> "公交"
        else -> null
    }
    if (declared!=null && inferred!=null && declared!=inferred) return Ride(null,null,true)
    val mode=declared ?: inferred.takeIf { "type" !in line || line.label("type")=="" }
    val from=line.stop("departure_stop")
    val to=line.stop("arrival_stop")
    val stations=if (from!=null && to!=null && from!=to) from+" 上车 → "+to+" 下车" else null
    val body=listOfNotNull(name,stations).joinToString(" · ").ifEmpty { null }
    return Ride(mode,body,name==null || stations==null)
}

internal fun describeTransit(plan:JsonObject):TransitBreakdown {
    val modes=linkedSetOf<String>()
    val rows=mutableListOf<String>()
    val segments=plan["segments"] as? JsonArray
    val distance=plan.positive("distance",2_000_000)
    val walk=plan.positive("walking_distance",200_000)
    var partial=segments==null || segments.size>18
    var hasLine=false
    if(walk!=null) modes+="步行"
    for (item in segments.orEmpty().take(18)) {
        val segment=item as? JsonObject
        if (segment==null) { partial=true;continue }
        val walking=segment["walking"] as? JsonObject
        val meters=walking?.positive("distance",200_000)
        val seconds=walking?.positive("duration",86_400)
        if (meters!=null || seconds!=null) {
            modes+="步行"
            rows+="步行"+listOfNotNull(meters?.let { " "+it+" 米" },
                seconds?.let { "约 "+((it+59)/60)+" 分钟" }).joinToString(" · ")
        }
        val bus=segment["bus"] as? JsonObject
        val lines=(bus?.get("buslines") as? JsonArray) ?: (segment["buslines"] as? JsonArray)
        if (lines.isNullOrEmpty()) {
            if(walking==null) partial=true
            continue
        }
        if (lines.size>8) {partial=true;continue}
        val choices=lines.map { if (it is JsonObject) ride(it) else Ride(null,null,true) }
        // Lines in the same segment are alternatives, not transfers.
        val type=choices.map { it.mode }.distinct().singleOrNull()
        if (type!=null) modes+=type
        val labels=choices.mapNotNull { it.text }.distinct()
        if (labels.isNotEmpty()) {
            hasLine=true
            rows+=(if (choices.size>1) "本段可选  " else "")+labels.take(3).joinToString(" 或 ")
        }
        if (choices.any { it.partial } || labels.size>3 || type==null) partial=true
    }
    return TransitBreakdown(modes.toList(),rows,distance,walk,hasLine,partial,segments?.size)
}
