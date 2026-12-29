package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.serialization.json.*

internal const val RIDE_URL="https://mcp.amap.com/rest/amap_car/dev/mcp"
internal const val RIDE_TOOL="get_taxi_service"
internal const val RIDE_TITLE="高德打车"
internal const val RIDE_SAMPLE="从北京市北邮西门到北京市北京南站，打车多少钱？"

internal fun rideEndpointFor(key:String) = Endpoint(RIDE_TITLE,RIDE_URL,Auth.QUERY_KEY,key.trim())

private val municipality=Regex("""^([\p{IsHan}]{2,10})(?:市|地区|自治州|盟)$""")
private val forbidden=Regex("""[\p{Cc}\p{Cf}\p{Cs}<>\\{}]|://|[?&]key=|(?i:sk-[a-z\d_-]{8,})|[0-9a-fA-F]{24,}""")
private val aliases=setOf("家","我家","家里","公司","单位","学校","这里","这儿","那里","当前位置","我的位置","我现在的位置","我这里","当前定位","附近","现在的位置")
internal fun cityName(raw:String):String {
    val name=raw.trim()
    return if (name.matches(Regex("""[\p{IsHan}]{2,9}""")) && !municipality.matches(name) &&
        !name.endsWith("省") && !name.endsWith("区") && !name.endsWith("县")) name+"市" else name
}

internal data class RideTrip(val city:String="",val origin:String="",val endCity:String="",val destination:String="") {
    fun normalized()=RideTrip(cityName(city),origin.trim(),cityName(endCity),destination.trim())
    fun issue():String? {
        val trip=normalized()
        return when {
            listOf(city,endCity,origin,destination).any { it.length>80 || forbidden.containsMatchIn(it) } ->
                "请只填城市和地点，不要填写链接、凭据或多行文字。"
            !municipality.matches(trip.city) || !municipality.matches(trip.endCity) ->
                "请填起点城市和终点城市，例如北京市。"
            trip.origin.isBlank() || trip.origin in aliases -> "请填具体的上车地点，不会读取定位。"
            trip.destination.isBlank() || trip.destination in aliases -> "请填具体的目的地。"
            trip.origin==trip.destination && trip.city==trip.endCity -> "起点与终点相同，请核对。"
            else -> null
        }
    }
    override fun toString()="RideTrip(redacted)"
}

private fun incompatible():Nothing=throw Problem("高德询价工具的参数或权限与支持的版本不一致，未发出询价。")
private fun JsonElement?.objectOrFail()=this as? JsonObject ?: incompatible()
private val mandatory=setOf("agent_name","origin","origin_city","destination","destination_city")
private val optionalText=setOf("businessData","departure_time","arrival_time","price_reference","power_source")
private val lists=setOf("vehicle_type","vehicle_brands","price_range","vehicle_body","incar_environment",
    "driver_requirements","route_requirements","waypoints")
private val known=mandatory+optionalText+lists

/**
 * Fixed planner, separate from the model's general-purpose tool menu. A provider never supplies
 * argument values, a tool name to execute, order context, a callback URL, or a new destination.
 */
internal class RideContract private constructor(
    val fingerprint:String,private val fields:JsonObject,private val required:Set<String>
) {
    companion object {
        fun discover(tools:List<JsonObject>):RideContract {
            val tool=tools.singleOrNull { it["name"]==JsonPrimitive(RIDE_TOOL) }
                ?: throw Problem("未找到唯一的高德行前规划工具，请检查打车服务和 Key 的权限。")
            if(tools.size>128 || tool.toString().length>65_536 || tool["description"].stringValue().isNullOrBlank())
                incompatible()
            val hints=tool["annotations"]?.objectOrFail()
            if(hints!=null && (hints["readOnlyHint"]?.let { it!=JsonPrimitive(true) }==true ||
                hints["destructiveHint"]?.let { it!=JsonPrimitive(false) }==true)) incompatible()
            if(tool["execution"]?.objectOrFail()?.get("taskSupport")?.stringValue()=="required") incompatible()
            val schema=tool["inputSchema"].objectOrFail()
            if(schema["type"].stringValue()!="object" || schema.keys.any {
                it !in setOf("type","properties","required","description","title","additionalProperties","\$schema","\$defs","definitions")
            }) incompatible()
            val fields=schema["properties"].objectOrFail()
            val keys=(schema["required"] ?: JsonArray(emptyList())) as? JsonArray ?: incompatible()
            val required=keys.map { it.stringValue() ?: incompatible() }.toSet()
            if(keys.size!=required.size || !fields.keys.containsAll(mandatory+required) || !known.containsAll(required) ||
                fields.size>64) incompatible()
            for((key,value) in fields) {
                if(key !in known) continue // Unknown, optional fields are never submitted.
                val field=value.objectOrFail()
                if(key in lists) {
                    if(field["type"].stringValue()!="array" ||
                        field["items"].objectOrFail()["type"].stringValue()!="string") incompatible()
                } else if(field["type"].stringValue()!="string") incompatible()
            }
            return RideContract(toolFingerprint(RIDE_URL+"\n"+RIDE_TOOL+"\n",tool),fields,required)
        }
    }

    fun arguments(input:RideTrip):JsonObject {
        input.issue()?.let { throw Problem(it) }
        val trip=input.normalized()
        val strings=mapOf("agent_name" to "SeventAgent","origin" to trip.origin,"destination" to trip.destination,
            "origin_city" to trip.city,"destination_city" to trip.endCity)
        return buildJsonObject {
            for ((key,field) in fields) {
                if (key !in known) continue
                val constraint=field.objectOrFail()
                val value=when (key) {
                    "price_range" -> JsonArray(listOf(JsonPrimitive(""),JsonPrimitive("")))
                    in lists -> JsonArray(emptyList())
                    else -> JsonPrimitive(strings[key].orEmpty())
                }
                if (!accepts(constraint,value)) {
                    if (key in required || key in mandatory) incompatible()
                    continue
                }
                put(key,value)
            }
        }
    }

    private fun accepts(field:JsonObject,value:JsonElement):Boolean {
        fun bound(key:String, fallback:Int):Int {
            val raw=field[key] ?: return fallback
            return (raw as? JsonPrimitive)?.intOrNull?.takeIf { it>=0 } ?: incompatible()
        }
        if (field["enum"]?.let { it !is JsonArray || value !in it }==true) return false
        if (field["const"]?.let { it!=value }==true) return false
        if (field.keys.any { it !in setOf("type","items","minLength","maxLength","minItems","maxItems","default","enum","const",
                "examples","description","title","uniqueItems") }) return false
        return if(value is JsonArray) {
            value.size in bound("minItems",0)..bound("maxItems",Int.MAX_VALUE) &&
                (field["uniqueItems"]!=JsonPrimitive(true) || value.size==value.distinct().size) &&
                value.all { accepts(field["items"].objectOrFail(),it) }
        } else {
            val text=value.jsonPrimitive.content
            text.codePointCount(0,text.length) in bound("minLength",0)..bound("maxLength",Int.MAX_VALUE)
        }
    }
}
