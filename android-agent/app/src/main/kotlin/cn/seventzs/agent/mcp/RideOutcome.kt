package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.serialization.json.*
import java.util.Locale

/** Prices are integer fen. Never compare the order context or a bare number of unknown units. */
internal data class RideFare(val name:String,val fromFen:Int,val toFen:Int) {
    private fun amount(fen:Int)=if (fen%100==0) (fen/100).toString()
        else String.format(Locale.ROOT,"%d.%02d",fen/100,fen%100)
    val priceLabel get()=if (toFen==fromFen) amount(fromFen) else amount(fromFen)+"–"+amount(toFen)
}

internal sealed interface RideOutcome {
    data class Prices(val items:List<RideFare>):RideOutcome {
        val clearWinner:Boolean get()=items.size>1 && items.first().toFen<items[1].fromFen
    }
    data object Places:RideOutcome
}

// Use only known car types and explicitly denominated fares. Never render untrusted prose,
// order IDs, address lists, links or opaque businessData, even in a diagnostic message.
private const val cars="经济快车|经济型|经济|特惠快车|特惠|优享|商务|豪华|专车|快车|出租车|无人车|顺风车|拼车|舒适型|舒适|普通快车|一口价|包车"
private val category=Regex(cars)
private const val amountPattern="""(?:0|[1-9]\d{0,4})(?:\.\d{1,2})?"""
private val farePattern=Regex("""^(?:(?:预估(?:价(?:格)?)?|约|预计|价格|费用|参考价|为|[:：])\s*){0,5}([¥￥]?)\s*($amountPattern)\s*(元)?(?:\s*(?:-|~|～|—|–|至|到)\s*([¥￥]?)\s*($amountPattern)\s*(元)?)?$""")
private val textPattern=Regex("""^(?:[-•·*]\s*|\d{1,2}[.、]\s*)?(?:\*{0,2})($cars)(?:\*{0,2})[：: \t]*(.{1,60})$""")
private fun fen(raw:String):Int? {
    val whole=raw.substringBefore('.').toIntOrNull() ?: return null
    val part=raw.substringAfter('.',"").padEnd(2,'0').toIntOrNull() ?: return null
    return (whole*100+part).takeIf { it in 1..9_999_999 }
}

private fun price(name:String,amount:String):RideFare? {
    if(!category.matches(name) || amount.length>72) return null
    val m=farePattern.matchEntire(amount.trim())?.groupValues ?: return null
    val range=m[5].isNotEmpty()
    if (m[1].isEmpty() && m[3].isEmpty() && (!range || m[6].isEmpty())) return null
    if (range && m[3].isNotEmpty() && m[4].isEmpty() && m[6].isEmpty()) return null
    val low=fen(m[2]) ?: return null
    val high=if(range) fen(m[5]) ?: return null else low
    return if(high>=low) RideFare(name,low,high) else null
}

private fun noPrice():Nothing=throw Problem("未能核实车型和人民币预估价。未下单，请核对地点或到高德查看。")

internal fun rideOutcome(raw:String):RideOutcome {
    if(raw.isBlank() || raw.length>65_536) noPrice()
    val options=mutableSetOf<RideFare>()
    val scenes=mutableSetOf<String>()
    fun lines(text:String) {
        for(line in text.split('\n','；',';','，',',')) {
            if(line.length>100) continue
            val m=textPattern.matchEntire(line.trim().trimEnd('。')) ?: continue
            price(m.groupValues[1],m.groupValues[2])?.let(options::add)
        }
    }
    fun visit(element:JsonElement,depth:Int) {
        if(depth>10) noPrice()
        when(element) {
            is JsonObject -> {
                element["cardScene"]?.let { scenes+=it.stringValue() ?: noPrice() }
                if(element["isError"]==JsonPrimitive(true) || element["success"]==JsonPrimitive(false) ||
                    element["error"]?.let { it!=JsonNull && it!=JsonPrimitive("") }==true) noPrice()
                val name=sequenceOf("vehicleName","vehicleType","productName","carName","carType","name","title","车型")
                    .mapNotNull { element[it].stringValue() }.firstOrNull { category.matches(it) }
                if(name!=null) {
                    val v=sequenceOf("priceText","priceRange","estimatePrice","estimatePriceText","price","预估价","预估价格")
                        .mapNotNull { element[it].stringValue() }.firstOrNull()
                    if(v!=null) price(name,v)?.let(options::add)
                }
                for ((key,child) in element) when(key) {
                    "data","result","content","structuredContent","plan","cars","vehicles","vehicleList",
                    "priceList","items","list","options","carList","productList","products","carTypes",
                    "vehicleTypes","text","message","msg","description","answer","summary","displayText","cardData" ->
                        visit(child,depth+1)
                }
            }
            is JsonArray -> element.forEach { visit(it,depth+1) }
            is JsonPrimitive -> element.stringValue()?.let { text ->
                val clean=text.trim()
                if(clean.startsWith("{")) {
                    val nested=try { checkedJsonObject(clean) } catch (_:Exception) { noPrice() }
                    visit(nested,depth+1)
                } else lines(clean)
            }
        }
    }
    val text=raw.trim()
    if(text.startsWith("{")) {
        val obj=try { checkedJsonObject(text) } catch (_:Exception) { noPrice() }
        visit(obj,0)
    } else {
        if (text.contains("businessData") || text.contains("cardScene") || text.contains("订单")) noPrice()
        lines(text)
    }
    if(scenes.size>1) noPrice()
    when(scenes.singleOrNull()) {
        "amap_car_point" -> return RideOutcome.Places
        "amap_car_plan",null -> Unit
        "amap_car_abnormal" -> throw Problem("高德未返回可用方案，请核对城市、地点和打车服务授权。")
        else -> noPrice()
    }
    if(options.size !in 1..32) noPrice()
    return RideOutcome.Prices(options.sortedWith(compareBy({it.fromFen},{it.toFen},{it.name})))
}
