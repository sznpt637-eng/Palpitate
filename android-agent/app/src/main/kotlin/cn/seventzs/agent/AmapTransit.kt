package cn.seventzs.agent

import cn.seventzs.agent.mcp.RouteKind
import cn.seventzs.agent.mcp.checkedJsonObject
import kotlinx.serialization.json.*
import java.time.ZonedDateTime

/** Evidence from previously approved location lookups belongs to one task only.
 * An address, an echoed query, a model message or a marker in free text is not a coordinate. */
private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private val pointPattern = Regex("""(?<![\d.])(-?\d{1,3}(?:\.\d{1,12})?)\s*[,，]\s*(-?\d{1,2}(?:\.\d{1,12})?)(?![\d.])""")

private fun point(value: String?): String? {
    val match=pointPattern.matchEntire(value?.trim() ?: return null) ?: return null
    val x=match.groupValues[1].toBigDecimal()
    val y=match.groupValues[2].toBigDecimal()
    if (x.abs()>180.toBigDecimal() || y.abs()>90.toBigDecimal()) return null
    return x.stripTrailingZeros().toPlainString()+","+y.stripTrailingZeros().toPlainString()
}

private fun mapObject(raw:String):JsonObject? {
    val text=raw.trim()
    if (!text.startsWith('{') && !text.startsWith('[')) return null
    return try {
        if (text.startsWith('{')) checkedJsonObject(text) else {
            val root=checkedJsonObject("""{"items":$text}""")
            if(root.size!=1) return null
            (root["items"] as? JsonArray)?.singleOrNull() as? JsonObject
        }
    } catch (_:Exception) {
        throw Problem("高德返回的结构不完整，无法核对地点或路线。")
    }
}

private val placeFields = setOf("id","name","label","address","formatted_address","location","level",
    "province","city","cityname","district","adname","adcode","citycode","type","township")
private val placeLists = setOf("pois","candidates","matches","geocodes","return","results","tips")
private val wrappers = setOf("data","result","route")
private val placeTools = setOf("maps_geo","maps_text_search","maps_search_text","maps_search_detail")

internal class AmapPoints {
    private val points = mutableSetOf<String>()
    val knownCount: Int get() = points.size
    private val labels = mutableMapOf<String,String>()
    private fun record(location:String, label:String?) {
        points += location
        val name=label?.trim()?.takeIf { it.matches(Regex("""[\p{L}\p{N} ·.（）()#-]{1,40}""")) }
        if (name!=null) labels[location]=name else labels.remove(location)
    }
    private var candidates = emptyList<Pair<String,String?>>()
    fun clear() { points.clear(); labels.clear(); candidates=emptyList() }

    // Only a numbered candidate the user actually saw, or its exact displayed label, can
    // contribute a location. Consume the list on this reply even if selection was unclear.
    fun acceptPlace(input:String) {
        val offered=candidates
        candidates=emptyList()
        val exact=offered.singleOrNull { it.first==input }
        val index=selectedNumber(input)?.minus(1)
        val selected=index?.let { offered.getOrNull(it) }
        if (selected!=null && exact!=null && selected!=exact) return
        val accepted=selected ?: exact ?: return
        accepted.second?.let { record(it,accepted.first) }
    }

    /** Keep the fields needed for disambiguation, not polylines and unrelated detail.
     * Never silently choose the first of several geocoding candidates. */
    fun remember(tool:String, raw:String, args:JsonObject?=null):String {
        if (tool !in placeTools) return raw
        candidates=emptyList()
        val label=args?.field("address") ?: args?.field("keywords")
        val body=mapObject(raw) ?: return point(raw)?.let {
            record(it,label)
            buildJsonObject { put("location",it) }.toString()
        } ?: raw
        fun entries(obj:JsonObject,depth:Int):List<JsonObject>? {
            if(depth>5) return null
            val candidates=obj.keys.filter { it in placeLists || it=="data" || it=="result" || it=="poi" }
            if (candidates.isEmpty()) return if ("location" in obj || "id" in obj) listOf(obj) else null
            val key=candidates.singleOrNull() ?: return null
            return when (val data=obj[key]) {
                is JsonArray -> data.filterIsInstance<JsonObject>().takeIf { it.size==data.size }
                is JsonObject -> entries(data,depth+1)
                else -> null
            }
        }
        val found=entries(body,0) ?: return raw
        if(found.isEmpty()) throw Problem("高德没有找到匹配地点，请补充城市、校区或具体出入口。")
        if(found.size>20) throw Problem("匹配地点过多，请补充城市、校区或具体出入口。")
        val compact = found.map { place ->
            val fields=place.filter { (k,v) -> k in placeFields && v is JsonPrimitive && v !is JsonNull && v.content.length<=256 }
            val label=(fields["formatted_address"] ?: fields["address"]) as? JsonPrimitive
            if ("name" !in fields && label!=null && label.isString)
                JsonObject(fields + ("name" to label)) else JsonObject(fields)
        }
        if(compact.any { it.isEmpty() }) return raw
        if (compact.size==1) {
            val entry=compact.single()
            point(entry.field("location"))?.let { record(it,entry.field("name") ?: label) }
            return entry.toString()
        }
        val choices=JsonArray(compact)
        candidates=choiceLabels(choices)?.mapIndexed { index, name ->
            name to point(compact[index].field("location"))
        }.orEmpty()
        return buildJsonObject { put("candidates",choices) }.toString()
    }

    fun verify(tool:String, args:JsonObject, inputs:List<String>):String? {
        if (!RouteKind.TRANSIT.matches(tool)) return null
        if ("origin" !in args && "destination" !in args) return null
        val userPoints=inputs.flatMap { text -> pointPattern.findAll(text).mapNotNull { point(it.value) } }.toSet()
        val origin=point(args.field("origin"))
        val destination=point(args.field("destination"))
        if (origin==null || destination==null || origin==destination ||
            listOf(origin,destination).any { it !in points && it !in userPoints }) {
            throw Problem("未能从本次地点结果或你给出的坐标核对起终点，已停止。请补充具体校区或出入口后再查。")
        }
        val from=labels[origin] ?: return null
        val to=labels[destination] ?: return null
        // Both coordinates can be genuine yet reversed. Reject only a clear
        // contradiction of the user's latest explicit pair. POI names are
        // external data, so match literal names, never provider-supplied regex.
        if (from!=to && inputs.isNotEmpty()) {
            val latest=inputs.last().filterNot { it.isWhitespace() }
            fun requested(a:String,b:String):Boolean {
                val start=Regex.escape(a.filterNot { it.isWhitespace() })
                val end=Regex.escape(b.filterNot { it.isWhitespace() })
                val direct="(?:从|^|[，,。])"+start+"(?:出发)?[，,]?(?:(?:坐|乘坐|乘|搭)地铁|坐公交车?)?(?:到|去|至|前往|→|->)"+end
                val labeled="(?:起点|出发地)(?:是|为|[：:])?"+start+"[，,]?(?:终点|目的地)(?:是|为|[：:])?"+end
                return Regex("(?:$direct|$labeled)").containsMatchIn(latest)
            }
            if (requested(to,from) && !requested(from,to))
                throw Problem("起终点方向与原话相反，未发送路线请求。请核对出发地和目的地。")
        }
        return "$from → $to"
    }
}

/** No untrusted name, geometry or instruction is rendered as a plan label. */
internal class TransitOption(val number:Int, val fact:DurationFact, val breakdown:TransitBreakdown) {
    val label get() = "方案 $number · "+fact.modeLabel+" · "+fact.minutes+" 分钟"
    fun description()=label+"\n"+breakdown.text()+
        (if (fact.confirmedModes.isEmpty()) "\n交通方式缺少明确依据，无法确认是否含地铁。" else "")+
        "\n"+fact.provider+" · "+fact.at.toLocalTime().format(clockFormat)+" 查询"
}

private val selection=Regex("""^(?:我想|我要|我|就|请)?(?:选用|选择|选|用|看|要)?(?:方案)?第?([0-9]{1,2}|[一二三四五六七八九十])(?:条|个|种|项)?(?:方案|路线)?[吧。！!？?]?$""")
internal fun selectedNumber(input:String):Int? {
    val number=selection.matchEntire(input.filterNot(Char::isWhitespace))?.groupValues?.get(1) ?: return null
    return number.toIntOrNull() ?: ("一二三四五六七八九十".indexOf(number)+1)
}

private fun invalidTransit():Nothing =
    throw Problem("高德返回的方案缺少可核对的总耗时，或字段互相矛盾。未使用分段时间，请核对查询详情。")

private fun JsonObject.requireSuccess() {
    if (field("status")?.lowercase() in setOf("0","false","error","failure","failed") ||
        field("success") in setOf("false","0") || field("isError")=="true" ||
        ("infocode" in this && field("infocode")!="10000") ||
        get("error")?.let { it!=JsonNull && it!=JsonPrimitive(false) }==true) invalidTransit()
}

private fun JsonObject.transitList(args:JsonObject, depth:Int=0):JsonArray? {
    if(depth>5) invalidTransit()
    requireSuccess()
    for (key in listOf("origin","destination")) if (key in this) {
        val returned=point(field(key))
        if (returned==null || returned!=point(args.field(key)))
            throw Problem("高德返回的起终点与本次确认的坐标不一致，已停止使用该路线。")
    }
    val containers=keys.filter { it in wrappers || it=="transits" }
    if(containers.isEmpty()) return null
    val key=containers.singleOrNull() ?: invalidTransit()
    if (keys.any { it in durationTotals } && key=="transits") invalidTransit()
    if (key=="transits") return get(key) as? JsonArray ?: invalidTransit()
    val child=when (val nested=get(key)) {
        is JsonObject -> nested
        is JsonArray -> nested.singleOrNull() as? JsonObject
        else -> null
    }
    return child?.transitList(args,depth+1)
}

// Only the Amap transit tools at the exact Amap endpoint enter this adapter.
// Web Service v3 transits[].duration and v5 transits[].cost.duration are seconds.
// Bare numbers on other response shapes still require an explicit unit.
private fun transitOption(number:Int,plan:JsonObject, provider:String, at:ZonedDateTime):TransitOption {
    plan.requireSuccess()
    val cost=plan["cost"] as? JsonObject
    val body=if (cost!=null && cost.keys.any { it in durationTotals }) {
        cost.requireSuccess()
        if(plan.keys.any { it in durationTotals || it=="unit" || it=="duration_unit" }) invalidTransit()
        cost
    } else plan
    if (plan.keys.any { it in durationEnvelopes }) invalidTransit()
    val total=body.keys.singleOrNull { it in durationTotals } ?: invalidTransit()
    val value=body.field(total) ?: invalidTransit()
    val declared=body.filterKeys { it=="unit" || it=="duration_unit" }
    val numericSeconds=total=="duration" && value.all { it in '0'..'9' }
    val clockField=if(numericSeconds) "duration_seconds" else total
    val duration=JsonObject(declared + (clockField to JsonPrimitive(value)))
    val minutes=durationMinutes(duration.toString()) ?: invalidTransit()

    // Do not infer a subway from a stop/POI name, an instruction or the user's intent.
    val explicit=plan.filterKeys { it in modeFields }
    if (explicit.size>1) invalidTransit()
    val stated=confirmedModeLabels((explicit.values.singleOrNull() as? JsonPrimitive)?.content.orEmpty())
        .mapTo(linkedSetOf()) { it.first() }
    val breakdown=describeTransit(plan)
    val modes=breakdown.modes.toCollection(linkedSetOf())
    val transitModes=modes-"步行"
    if (transitModes.isNotEmpty() && stated.isNotEmpty() && transitModes!=stated-"步行") invalidTransit()
    modes+=stated
    // Walking to a stop alone is not proof that a whole transit plan is on foot.
    if (modes==setOf("步行") && stated.isEmpty()) modes.clear()
    val evidence=buildJsonObject {
        put("duration_minutes",minutes)
        put("mode",modes.joinToString("、"))
    }.toString()
    return TransitOption(number,DurationFact(provider,evidence,minutes,at),breakdown)
}

internal fun amapTransits(tool:String, raw:String, args:JsonObject, provider:String,
                          at:ZonedDateTime):List<TransitOption>? {
    if(!RouteKind.TRANSIT.matches(tool)) return null
    val plans=mapObject(raw)?.transitList(args) ?: return null
    if(plans.isEmpty()) throw Problem("高德没有返回公交或地铁方案，请核对两个地点和城市。")
    if(plans.size>20) throw Problem("高德返回的方案太多，请缩小查询范围后重试。")
    return plans.mapIndexed { index, item ->
        transitOption(index+1,item as? JsonObject ?: invalidTransit(),provider,at)
    }
}
