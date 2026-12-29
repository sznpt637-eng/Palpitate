package cn.seventzs.agent

import cn.seventzs.agent.mcp.RemoteTools
import cn.seventzs.agent.mcp.McpPreset
import cn.seventzs.agent.mcp.recipient
import kotlinx.serialization.json.*
import cn.seventzs.agent.mcp.checkedJsonObject

/** Only used as a fail-closed guard for trip questions. It neither extracts
 * places nor selects providers, tools, or the order of calls. */
internal fun needsRoute(input:String):Boolean {
    val moving = listOf("出发","路上","行程","路程","路况","路线","打车","乘车","开车","坐车","地铁","公交","骑车","骑行","步行","交通","通勤","驾车","换乘","导航","开到","赶车")
    val duration = listOf("多久","多长时间","多少分钟","几分钟","用时","耗时","多远","几点走","几点到","怎么走","多长的时间")
    if (moving.none { it in input } && listOf("充电","电量","下载","上传","到明天","到后天","到今天","到明年","到下周","到年底","到月底","到周末","倒计时","煮熟").any { it in input }) return false
    if (moving.none { it in input } && Regex("""到\s*(?:早上|上午|下午|晚上)?[0-9零一二两三四五六七八九十]{1,3}(?:点|时|:|：|月|日|号)""").containsMatchIn(input)) return false
    return (moving.any { it in input } && listOf("多久","时间","分钟","到","去","几点","路线","路程","怎么","多远","费用","多少","用时","耗时").any { it in input }) ||
        (duration.any { it in input } && listOf("去","到","前往","抵达").any { it in input })
}

internal fun lacksOrigin(input:String):Boolean {
    val compact=input.filterNot { it.isWhitespace() }
        .replace(Regex("^(?:请问|想知道|请|想|我|你|能|帮我|还有多久|还要多久|还要多长时间|查一下|查下|帮忙|查查|看看|查询|给我|从这里|现在|问一下|要|打车|开车|步行|坐地铁|坐公交)+"),"")
    return compact.startsWith("去") || compact.startsWith("到") || compact.startsWith("前往") ||
        listOf("当前位置","我的位置","我这里","我这儿","当前定位").any { it in input }
}

internal fun blocksTransaction(text:String):Boolean =
    Regex("(?:直接|给我|帮我|替我|帮忙|我要|现在|^)(?:打个车|叫车|叫辆车|打辆车|下单|订餐|付款|支付(?!宝)|转账|买票|购买|提交订单)").containsMatchIn(text)

internal const val REFERENCE_WARNING="这是查询时的参考耗时，无法预测未来路况。"

class QueryReview internal constructor(val provider:String, val tool:String, val arguments:String,
    internal val displayArguments:String? = null, internal val localRoute:String? = null,
    internal val isRetry:Boolean = false)

internal fun RemoteTools.review(alias:String, args:JsonObject):QueryReview {
    val recipient=state.endpoint?.url?.let(::recipient) ?: throw Problem("服务地址不可用，请重新检查。")
    val entry=state.entries.singleOrNull { it.spec.name==alias } ?: throw Problem("工具已变更，请刷新。")
    if(args.toString().length>2048 || args.values.any {
        it.jsonPrimitive.content.any { c -> c.isISOControl() || Character.getType(c)==Character.FORMAT.toInt() }
    }) throw Problem("无法安全展示所有参数，已拦截本次查询。")
    return QueryReview(recipient,entry.name,args.toString(),McpPreset.match(state.endpoint)?.reviewLines(args))
}

private val timeMentions=Regex(
    """(?i)(?:[+-]?\d+(?:[.,]\d+)?|[零一二两三四五六七八九十半]+)\s*(?:分钟?|秒钟?|小时|点钟?|时(?:刻)?|[：:]\d\d|mins?\b|minutes?\b|seconds?\b|hours?\b|[hms]\b)"""
)
private val modes=listOf(listOf("地铁","轨道交通","subway","metro"),listOf("公交","巴士","bus"),
    listOf("驾车","开车","自驾","driving","打车"),listOf("步行","walking"),listOf("骑行","骑车","cycling"))

// Match whole affirmative phrases. A station name, a negation or an unrelated
// English word containing "bus" or "metro" must not certify a transport mode.
private val modeHead=Regex("""^(?:(?:出行方式|交通方式|方式)[：:]?)?(?:全程|仅|含|包含|包括)?(?:改乘|改坐|乘坐|搭乘|坐|乘|搭|采用)?""")
private val modeTail=Regex(
    """(?i)(?:全程|参考)?(?:预计|总计|合计|共计|共|总)?(?:用时|耗时|时长|需要|约需|需)?(?:约|为|:|：)?[1-9]\d{0,5}(?:分钟|秒钟?|minutes?|mins?|seconds?|secs?|s)(?:左右)?$"""
)
private val modeSeparator=Regex("""(?:[、+＋及与和]|换乘|转乘|转|包含|包括|含)""")
internal fun confirmedModeLabels(text:String):List<List<String>> {
    if (text.isBlank() || text.length>500) return emptyList()
    val found = mutableSetOf<List<String>>()
    for (clause in text.split('，',',','。','；',';','\n')) {
        val phrase=clause.filterNot(Char::isWhitespace).lowercase()
            .replace(modeTail,"").replaceFirst(modeHead,"")
        val parts=phrase.split(modeSeparator)
        val recognized=parts.mapNotNull { part -> modes.firstOrNull { part in it } }
        if (recognized.size==parts.size) found.addAll(recognized)
    }
    return modes.filter { it in found }
}

internal fun verifiedModes(evidence:String):List<List<String>> = durationEvidence(evidence)?.modes.orEmpty()

internal fun DurationFact.supportsChoice(choice:String):Boolean =
    confirmedModes.any { choice in it }

internal fun rejectUnverifiedTime(reply:String, fact:DurationFact?) {
    val wrongTime=timeMentions.findAll(reply).any {
        fact==null || it.value.filterNot(Char::isWhitespace)!=fact.minutes.toString()+"分钟"
    }
    val wrongMode=fact!=null && modes.any { group ->
        group.any { reply.contains(it,ignoreCase=true) } && group !in fact.confirmedModes
    }
    if(wrongTime || wrongMode || Regex("保证准时|肯定能赶上|保证到达").containsMatchIn(reply))
        throw Problem("无法核对答复中的时间或交通方式，请查看工具结果或补充信息。")
}

/** Stop before the next model step if a service explicitly presents alternatives. */
internal fun choicePrompt(raw:String):String? {
    if(!raw.trimStart().startsWith('{')) return null
    val data=runCatching { checkedJsonObject(raw) }.getOrNull() ?: return null
    fun alternatives(obj:JsonObject,depth:Int):JsonArray? {
        if(depth>8) return null
        for(key in listOf("candidates","pois","matches")) {
            val list=obj[key] as? JsonArray
            if(list!=null && list.size>1) return list
        }
        for(key in listOf("data","result")) {
            val wrapped=obj[key] as? JsonObject ?: continue
            alternatives(wrapped,depth+1)?.let { return it }
        }
        return null
    }
    val choices=alternatives(data,0) ?: return null
    val labels=choiceLabels(choices)
        ?: return "有多个匹配结果。请补充城市、校区或更具体的名称后再查。"
    return "服务返回多个候选，请说明选择哪一个。\n"+labels.mapIndexed { i,text -> "${i+1}. 「$text」" }.joinToString("\n")
}

internal fun choiceLabels(choices: JsonArray): List<String>? {
    val labels=choices.take(5).mapNotNull {
        val field=if(it is JsonObject) it["name"] ?: it["label"] else it
        (field as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.trim()
            ?.takeIf { text -> text.isNotEmpty() && text.length<=60 &&
                text.none { c -> c.isISOControl() || Character.getType(c)==Character.FORMAT.toInt() } }
    }
    return labels.takeIf { choices.size in 2..5 && it.size==choices.size && it.distinct().size==it.size }
}
