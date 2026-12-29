package cn.seventzs.agent

import java.time.*
import cn.seventzs.agent.mcp.checkedJsonObject
import kotlinx.serialization.json.*

/** A clock value is never supplied by a remote tool. Only unambiguous durations
 * with an explicit unit can enter the phone's deterministic time calculation. */
private val explicitDuration = Regex(
    """(?<![\d.,+\-])([1-9]\d{0,5})\s*(分钟|秒钟?|minutes?\b|mins?\b|seconds?\b|secs?\b|s\b)""",
    RegexOption.IGNORE_CASE
)
private fun unitKind(unit:String) = when(unit.lowercase()) {
    "minutes","minute","min","mins","分钟" -> "minutes"
    "seconds","second","sec","secs","s","秒钟","秒" -> "seconds"
    else -> null
}

private fun convertDuration(value: String, unit: String): Int? {
    val n=value.toIntOrNull()?.takeIf { it in 1..86400 } ?: return null
    return when(unitKind(unit)) {
        "minutes" -> n.takeIf { it<=1440 }
        "seconds" -> (n+59)/60
        else -> null
    }
}

private val failedText=Regex("""(?i)出错|失败|错误|超时|稍后|重试|限流|请等待|频繁|无权限|error|retry|try again|forbidden|timed out""")
internal val durationTotals=setOf("duration_minutes","duration_seconds","duration","total_duration","durationMinutes","durationSeconds","耗时","总耗时")
internal val durationEnvelopes=setOf("data","result","route","routes","paths","transit","transits","options")
internal val modeFields=setOf("mode","travel_mode","travelMode","transport","transport_mode",
    "transportMode","交通方式","出行方式","方式")

// Visit only possible total-bearing branches. A route's steps or legs can have
// their own durations without competing with a clearly labelled journey total.
private fun competingTotal(node:JsonElement, depth:Int):Boolean {
    if (depth>8) return true
    return when(node) {
        is JsonArray -> node.size>1 || node.singleOrNull()?.let { competingTotal(it,depth+1) }==true
        is JsonObject -> node.any { (key,value) ->
            key in durationTotals || key in durationEnvelopes && competingTotal(value,depth+1)
        }
        else -> false
    }
}

// Keep the total and its mode together. An envelope can echo the requested mode
// even when the service actually returns a different option inside it.
internal data class DurationEvidence(val minutes:Int, val modes:List<List<String>>)
internal fun durationMinutes(raw:String):Int? = durationEvidence(raw)?.minutes
internal fun durationEvidence(raw:String):DurationEvidence? {
    if (raw.length>24000) return null
    fun fromText(s:String):Int? {
        if (failedText.containsMatchIn(s) ||
            Regex("""(?i)小时|钟头|\d\s*(?:h|hrs?|hours?)(?![a-z])|\d\s*(?:[-~～至到或—]|或者)\s*\d|等车|候车|一段|首段|末段|换乘等待|[?？]""").containsMatchIn(s)) return null
        val match=explicitDuration.findAll(s).singleOrNull() ?: return null
        if (s.take(match.range.first).trimEnd().lastOrNull() in listOf('+','-','−')) return null
        return convertDuration(match.groupValues[1],match.groupValues[2])
    }
    fun JsonObject.value(k:String)=(get(k) as? JsonPrimitive)?.contentOrNull
    fun parse(node:JsonElement, depth:Int):DurationEvidence? {
        if(depth>8) return null
        // An individual leg or an error message is not evidence of a total duration.
        if(node is JsonArray) return node.singleOrNull()?.let { parse(it,depth+1) }
        val obj=node as? JsonObject ?: return null
        if (obj["error"]?.let { it!=JsonNull && it!=JsonPrimitive(false) }==true ||
            obj.value("status")?.lowercase() in setOf("0","failed","error","failure","false") ||
            obj.value("success")=="false" || obj.value("isError")=="true") return null
        val known=obj.keys.filter { it in durationTotals }
        if(known.isEmpty()) {
            val wrapper=obj.keys.singleOrNull { it in durationEnvelopes } ?: return null
            return parse(obj.getValue(wrapper),depth+1)
        }
        if (obj.any { (key,value) -> key in durationEnvelopes && competingTotal(value,depth+1) })
            return null
        val key=known.singleOrNull() ?: return null
        val v=obj.value(key) ?: return null
        val declared=mutableSetOf<String>()
        if(key.endsWith("minutes",true)) declared+="minutes"
        if(key.endsWith("seconds",true)) declared+="seconds"
        for(name in listOf("duration_unit","unit")) {
            if(name in obj) declared+=unitKind(obj.value(name) ?: return null) ?: return null
        }
        val minutes=if(declared.isEmpty()) fromText(v) else convertDuration(v,declared.singleOrNull() ?: return null)
        val labels=obj.filterKeys { it in modeFields }.values
        if (labels.size>1) return null
        val label=(labels.singleOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        return DurationEvidence(minutes ?: return null, confirmedModeLabels(label))
    }
    val s=raw.trim()
    if (!s.startsWith('{') && !s.startsWith('[')) {
        if(s.length>500) return null
        val minutes=fromText(s) ?: return null
        val confirmed=confirmedModeLabels(s)
        if(confirmed.isEmpty() && !Regex("路程|行程|交通|时长|总计|耗时|用时|^约?[0-9]").containsMatchIn(s)) return null
        return DurationEvidence(minutes,confirmed)
    }
    val obj=runCatching { checkedJsonObject("""{"r":$s}""") }.getOrNull() ?: return null
    if (obj.size!=1) return null
    return obj["r"]?.let { parse(it,0) }
}

private const val digitsPart = "[零〇一二两三四五六七八九十0-9]"
private val minutePattern=Regex("""(?<![.零〇一二两三四五六七八九十0-9])(?:(?:($digitsPart{1,3})个?(半)?小时(?:($digitsPart{1,3})分钟)?|半个?小时)|($digitsPart{1,3})分钟)""")
private val ambiguousDuration=Regex("""[0-9零〇一二两三四五六七八九十半](?:分钟|个?小时)?\s*(?:[.～~至到或\-]|或者)\s*[0-9零〇一二两三四五六七八九十半]|小时(?:又|零|多|半|\s+[0-9零〇一二两三四五六七八九十])""")

private fun asMinutes(match:MatchResult):Int {
    if(match.value.startsWith("半")) return 30
    val (hours,half,minutes,standalone)=match.destructured
    if(standalone.isNotEmpty()) return number(standalone)
    if(half.isNotEmpty() && minutes.isNotEmpty()) throw Problem("请用整数分钟说明时长。")
    return number(hours)*60 + if(half.isNotEmpty()) 30 else number(minutes)
}

private val advanceLabel=Regex("提前|预留|留出")
private val prepLabel=Regex("洗漱|准备|整理|收拾|起床后")
private val alarmRequest=Regex("""^(?:好的?|那就|就|麻烦|请|帮我|给我|按这个时间|按这个|按建议|把闹钟|把它|为我|再|来)*(?:设上|定上|设置|设|定|订)(?:一下|个|一个|闹钟|起床闹钟|吧|好|上|了|。|！|!)*$""")
internal fun requestsSuggestedAlarm(text:String) = alarmRequest.matches(text.filterNot { it.isWhitespace() })

internal data class DurationFact(
    val provider:String, val evidence:String, val minutes:Int, val at:ZonedDateTime
) {
    val confirmedModes by lazy { verifiedModes(evidence) }
    val modeLabel get()=confirmedModes.joinToString("、") { it.first() }.ifBlank { "方式待核对" }
    /** Keep a duration only for an explicit time-only edit or a follow-up on the same option.
     * Anything else, including a new date or destination, requires a fresh lookup. */
    fun canReuse(input:String):Boolean {
        val compact=input.filterNot { it.isWhitespace() }
        if(requestsSuggestedAlarm(compact)) return true
        val rest=minutePattern.replace(compact,"")
            .replace(Regex("^(?:就|那就)(?:坐|选|用|乘坐)?([^，,。]{1,10})[，,]")) {
                if (supportsChoice(it.groupValues[1])) "" else it.value
            }
            .replace(advanceLabel,"").replace(prepLabel,"")
            .replace(Regex("起床|几点|什么时候|出发|出门|到站|改为|改成|改到|需要|只要|时间|按这个|按参考值|倒推|叫我|闹钟|帮我|计算|算算|不变|其他|早上|应该|[的起好到要改我那再是呢吗吧了就请多少用留共、，,。？?！!]"),"")
        return rest.isEmpty()
    }
    fun fresh(now:ZonedDateTime) = at.zone==now.zone && !now.isBefore(at) && now.isBefore(at.plusMinutes(15))
}

internal data class TimePlan(
    val fact:DurationFact, val target:LocalDateTime, val advance:Int, val preparation:Int
) {
    val arrive=target.minusMinutes(advance.toLong())
    val depart=arrive.minusMinutes(fact.minutes.toLong())
    val wake=depart.minusMinutes(preparation.toLong())
    fun summary() = buildString {
        append("目标 ${target.toLocalDate()} ${target.toLocalTime()}\n")
        append("提前 $advance 分钟到达 · 准备 $preparation 分钟\n")
        append("最迟 ${arrive.toLocalTime()} 到达 · 参考耗时 ${fact.minutes} 分钟\n")
        append("${depart.toLocalDate()} ${depart.toLocalTime()} 出发\n")
        append("建议 ${wake.toLocalDate()} ${wake.toLocalTime()} 起床\n")
        append("${fact.modeLabel} · ${fact.provider} · ${fact.at.toLocalTime().format(clockFormat)} 查询")
    }
}

/** The model assigns the roles. The phone verifies the user's actual numbers
 * and their latest edits. A missing or ambiguous field must be clarified. */
internal fun planTime(
    inputs:List<String>, start:ZonedDateTime, fact:DurationFact,
    date:String, time:String, advance:Int, preparation:Int
):TimePlan {
    val day=runCatching { LocalDate.parse(date) }.getOrNull() ?: throw Problem("请核对目标日期。")
    val clock=parseTime(time)
    val given=journeyTimes(inputs,start)
    if(day!=given.date || clock!=given.clock) throw Problem("请明确目标日期和时刻，例如明天上午九点。")
    if (advance !in 0..720 || preparation !in 0..720 || given.advance!=advance || given.preparation!=preparation)
        throw Problem("提前量或准备时间与原话不符。请说明两项时长，例如提前 15 分钟，准备 20 分钟。")
    return TimePlan(fact,day.atTime(clock),advance,preparation)
}

internal data class JourneyTimes(
    val date:LocalDate?=null, val clock:LocalTime?=null,
    val advance:Int?=null, val preparation:Int?=null
)

private val explicitDate=Regex("""\d{4}-\d\d-\d\d""")
private val relativeDate=Regex("今天|今日|今晚|今早|明天|明早|明日|明晚|后天")
private val otherDay=Regex("大后天|星期|周[一二三四五六日天末]|下周|下月|月底|下个月|[0-9]+月[0-9]+")
private val signedDuration=Regex("""[+−负\-]\s*[0-9零〇一二两三四五六七八九十]+\s*(?:分钟|个?小时)""")

internal fun journeyDay(text:String,start:ZonedDateTime):LocalDate? {
    val explicit=explicitDate.findAll(text).toList()
    val relative=relativeDate.findAll(text).toList()
    if (otherDay.containsMatchIn(text) || explicit.size+relative.size>1)
        throw Problem("请只说明一个日期，例如明天或具体的年-月-日。")
    val day=explicit.singleOrNull()?.value
    if (day!=null) return runCatching { LocalDate.parse(day) }.getOrNull() ?: throw Problem("请核对目标日期。")
    return when(relative.singleOrNull()?.value) {
        "后天" -> start.toLocalDate().plusDays(2)
        "明天","明早","明日","明晚" -> start.toLocalDate().plusDays(1)
        "今天","今日","今晚","今早" -> start.toLocalDate()
        else -> null
    }
}

/** Only user statements contribute numbers. Both work_back verification and the
 * optional local editor use these roles. An omitted field must never become zero. */
internal fun journeyTimes(inputs:List<String>,start:ZonedDateTime):JourneyTimes {
    var target:LocalDate?=null
    var deadline:LocalTime?=null
    var givenAdvance:Int?=null
    var givenPrep:Int?=null
    for (s in inputs) {
        val withoutDate=explicitDate.replace(s,"")
        if ((ambiguousDuration.containsMatchIn(withoutDate) || signedDuration.containsMatchIn(withoutDate)) &&
            (advanceLabel.containsMatchIn(s) || prepLabel.containsMatchIn(s)))
            throw Problem("时长有多种理解，请用整数分钟说明提前量与准备时间。")
        target=journeyDay(s,start) ?: target
        val times=timePattern.findAll(minutePattern.replace(s,"")).toList()
        if (times.size>1) throw Problem("有多个时刻，请只说明要到达的目标时间。")
        times.singleOrNull()?.let { deadline=extract(it) ?: throw Problem("请核对目标时刻。") }
        var leadInTurn:Int?=null
        var prepInTurn:Int?=null
        var last=0
        for (m in minutePattern.findAll(s)) {
            val before=s.substring(last,m.range.first)
            val n=asMinutes(m)
            val lead=advanceLabel.findAll(before).lastOrNull()?.range?.first ?: -1
            val prep=prepLabel.findAll(before).lastOrNull()?.range?.first ?: -1
            if (n !in 0..720) throw Problem("请用 0 至 720 之间的整数分钟说明时长。")
            if (lead>prep) {
                if (leadInTurn!=null) throw Problem("请只说明一个提前量。")
                leadInTurn=n
            } else if (prep>lead) {
                if (prepInTurn!=null) throw Problem("请只说明一个准备时长。")
                prepInTurn=n
            }
            last=m.range.last+1
        }
        if ("不用提前" in s || "不提前" in s || "无需提前" in s) {
            if (leadInTurn!=null) throw Problem("请核对提前量。")
            leadInTurn=0
        }
        if ("不用准备" in s || "无需准备" in s) {
            if (prepInTurn!=null) throw Problem("请核对准备时长。")
            prepInTurn=0
        }
        givenAdvance=leadInTurn ?: givenAdvance
        givenPrep=prepInTurn ?: givenPrep
    }
    return JourneyTimes(target,deadline,givenAdvance,givenPrep)
}
