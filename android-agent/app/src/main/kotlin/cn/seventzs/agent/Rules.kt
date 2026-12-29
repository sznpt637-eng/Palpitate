package cn.seventzs.agent

import java.time.*

private val digits = "零一二三四五六七八九"
internal fun number(raw: String): Int {
    raw.toIntOrNull()?.let { return it }
    val s = raw.replace('两','二').replace('〇','零')
    if ('十' in s) {
        val units = s.split("十")
        if (units.size != 2) return -1
        return 10 * (units[0].ifEmpty { "一" }.let { digits.indexOf(it) }) +
            digits.indexOf(units[1].ifEmpty { "零" })
    }
    return s.fold(0) { n,c -> n*10 + digits.indexOf(c) }
}

internal val timePattern = Regex("""([凌晨上午下午晚上早晨夜里中傍明今]{0,4})([0-9零〇一二两三四五六七八九十]{1,3})(?:点钟?|时|:|：)(半|一刻|三刻|[0-9零〇一二两三四五六七八九十]{1,3}分?)?""")
private val negative = Regex("不(?:要|用|必|能)|别|禁止|取消|无需|停止|关掉|关闭")
private val useAlarm = Regex("闹钟|叫醒|叫我|喊我|起床|唤醒|叫一下我")
private val rainCondition = Regex("下雨|有雨|无雨|没雨|雨天|晴天|天气|预报|不下雨|雨就")
private val dry = Regex("不下雨|没雨|没有雨|无雨|晴天?|不降雨|否则|不然")
private val wet = Regex("下雨|有雨|雨天|降雨|雨")
private val tomorrow = Regex("明天|明早|明日|明晚|明儿")
private val unsupported = Regex("后天|每天|每周|下周|星期|周[一二三四五六日天末]|工作日|分钟后|小时后|定期|重复")


fun parseTime(s: String): LocalTime {
    if (!s.matches(Regex("[0-2][0-9]:[0-5][0-9]"))) throw Problem("时间格式无效。")
    return runCatching { LocalTime.parse(s) }.getOrNull() ?: throw Problem("时间超出范围。")
}

fun nextDate(time: LocalTime, now: LocalDateTime = LocalDateTime.now()): LocalDate =
    if (time > now.toLocalTime()) now.toLocalDate() else now.toLocalDate().plusDays(1)

internal fun extract(m: MatchResult): LocalTime? {
    val (part,hour,min) = m.destructured
    var h = number(hour)
    val minute = when (min) {
        "半" -> 30
        "一刻" -> 15
        "三刻" -> 45
        else -> number(min.removeSuffix("分"))
    }
    if (h in 1..11 && Regex("下午|晚|傍|夜|中午").containsMatchIn(part)) h += 12
    if (h == 12 && "凌晨" in part) h = 0
    return runCatching { LocalTime.of(h, minute) }.getOrNull()
}


private val today = Regex("今天|今早|今日|今晚|今儿")
private val explicit = Regex("""(?:(\d{4})[-/年])?(\d{1,2})[-/月](\d{1,2})(?:日|号)?""")
private val answerNeeded = Regex("建议|适合|适不适|要不要|需要|带伞|穿什么|注意|分析|影响|出门|出行|怎么穿|比较")
private val conditionWords = Regex("下雨|有雨|无雨|没雨|雨天|晴天|雨就|降雨|不下雨|雨的话")
private fun rainLabel(text: String): Rain? {
    val lastDry = dry.findAll(text).lastOrNull()
    val lastWet = wet.findAll(text).lastOrNull()
    return when {
        lastDry != null && (lastWet == null || lastDry.range.last >= lastWet.range.last) -> Rain.NO
        lastWet != null -> Rain.YES
        else -> null
    }
}

enum class Waiting { NONE, RAIN_TIME, DRY_TIME, BOTH, FIXED_TIME, OTHER, CONFIRMATION }

class AlarmPlan(val start: ZonedDateTime) {
    var target: LocalDate? = null
        private set
    var rain: LocalTime? = null
        private set
    var dryTime: LocalTime? = null
        private set
    var fixed: LocalTime? = null
        private set
    var waiting = Waiting.NONE
    var conditional = false
        private set

    fun missing() = when {
        !conditional -> Waiting.OTHER
        rain == null && dryTime == null -> Waiting.BOTH
        rain == null -> Waiting.RAIN_TIME
        dryTime == null -> Waiting.DRY_TIME
        else -> Waiting.OTHER
    }
    fun expected(status: Rain?): LocalTime? = when {
        !conditional -> fixed
        rain == null || dryTime == null -> null
        status == Rain.YES -> rain
        status == Rain.NO -> dryTime
        else -> null
    }

    fun applyInput(text: String, clock: ZonedDateTime, alarm: Boolean, weather: Boolean) {
        if (!alarm && !weather) return
        val date = explicit.find(text)
        val requested = when {
            date != null -> {
                val (year,month,day) = date.destructured
                runCatching { LocalDate.of(year.toIntOrNull() ?: clock.year,month.toInt(),day.toInt()) }
                    .getOrNull() ?: throw Problem("请检查日期是否存在。")
            }
            tomorrow.containsMatchIn(text) -> clock.toLocalDate().plusDays(1)
            today.containsMatchIn(text) -> clock.toLocalDate()
            else -> null
        }
        if (requested != null) target = requested
        if (!alarm) return
        val timing = explicit.replace(text, " ")
        val times = timePattern.findAll(timing).toList()
        if (times.size > 2) throw Problem("请只指定一个闹钟，或分别说明有雨、无雨的时间。")
        if (conditionWords.containsMatchIn(text) || (weather && times.size == 2)) conditional = true
        if (times.isEmpty()) return
        val values = times.map { extract(it) ?: throw Problem("请检查时间，例如早上七点半。") }
        val first = rainLabel(timing.substring(0,times.first().range.first))
        val second = if (times.size == 2) rainLabel(timing.substring(times[0].range.last+1,times[1].range.first)) else null
        if (times.size == 2) {
            if (!conditional || first != null && first == second) throw Problem("请分别说明有雨和无雨时的时间。")
            val wetFirst = first ?: when(second) {
                Rain.YES -> Rain.NO
                Rain.NO -> Rain.YES
                else -> throw Problem("请在时间前说明有雨还是无雨。")
            }
            rain = if (wetFirst == Rain.YES) values[0] else values[1]
            dryTime = if (wetFirst == Rain.NO) values[0] else values[1]
            fixed = null
        } else {
            val value = values.single()
            val explicitOverride = Regex("直接|不管天气|不用看天气|不看天气|不论天气|无论天气").containsMatchIn(text)
            val branch = first ?: if (explicitOverride) null else when (waiting) {
                Waiting.RAIN_TIME -> Rain.YES
                Waiting.DRY_TIME -> Rain.NO
                else -> null
            }
            when {
                conditional && branch == Rain.YES -> rain = value
                conditional && branch == Rain.NO -> dryTime = value
                conditional && !explicitOverride && waiting == Waiting.BOTH -> return
                conditional && !explicitOverride && waiting !in setOf(Waiting.CONFIRMATION, Waiting.FIXED_TIME) -> return
                else -> {
                    conditional = false
                    fixed = value
                    rain = null
                    dryTime = null
                }
            }
        }
        if (conditional) fixed = null
        if (!conditional && target == null) target = nextDate(values.single(),clock.toLocalDateTime())
        waiting = Waiting.NONE
    }

    fun describe() = buildString {
        append("任务开始时间 $start。手机核对的目标日期为 "+(target?.toString() ?: "待确定")+"。")
        if (conditional) append("条件闹钟，有雨 "+(rain ?: "待补充")+"，无雨 "+(dryTime ?: "待补充")+"。")
        else if (fixed != null) append("用户指定固定时间 $fixed。")
    }
}

class RequestRules(private val inputs: List<String>) {
    private val all = inputs.joinToString("，").replace(Regex("\\s+"),"")
    val latest = inputs.last().replace(Regex("\\s+"),"")
    val app = cn.seventzs.agent.semantic.SemanticParser.isDouyin(latest)
    val alarm = useAlarm.containsMatchIn(all) && !negative.containsMatchIn(latest.replace("不用看天气",""))
    val wantsWeather = rainCondition.containsMatchIn(all) || Regex("气温|带伞|降雨|会不会下雨").containsMatchIn(all)
    val advice = answerNeeded.containsMatchIn(all)
    val canceled = latest.matches(Regex("(取消|算了|停止|不用了|别设了|不要了)[吧啦。！!]*"))
    val unsupportedDate = unsupported.containsMatchIn(latest)
    // Only reuse a city's forecast when the follow-up is entirely a time edit.
    val onlyTimeEdit = timePattern.containsMatchIn(latest) && timePattern.replace(latest,"")
        .replace(Regex("如果|不下雨|没有雨|无雨|没雨|有雨|下雨|雨天|晴天|就|时|请|改为|改成|改到|调整到|不变|其他|保持|叫我|还是|为|改|，|,|。"),"").isEmpty()
    fun mentions(city: String) = city.removeSuffix("市").let { it.length >= 2 && it in all }
}
