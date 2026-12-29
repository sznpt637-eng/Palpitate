package cn.seventzs.agent

import dev.xiaoman.api.ToolCall
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject

/** Kept by a single active task. No coordinates, addresses or raw result text are
 * copied into the public progress summary. A saved call never carries consent. */
internal class JourneyPlanner {
    private val completed = mutableSetOf<Pair<String,JsonObject>>()
    private var started:ZonedDateTime? = null
    var resumeCall: ToolCall? = null
        private set
    var modelRequests = 0
        private set
    var serviceRequests = 0
        private set
    var wantsTimes = false
        private set
    var localSchedule = false
        private set
    fun beginTurn(at:ZonedDateTime, text:String, changed:Boolean) {
        started = at
        completed.clear()
        resumeCall = null
        if (changed) {
            wantsTimes = false
            localSchedule = false
        }
        if (requestsTimes(text)) wantsTimes = true
    }

    fun expired(at:ZonedDateTime):Boolean {
        val start = started ?: return true
        return start.zone != at.zone || at.isBefore(start) || !at.isBefore(start.plusMinutes(15))
    }

    fun requestModel() { modelRequests++ }
    fun dispatch() { serviceRequests++ }
    fun rememberInterruption(call:ToolCall) { resumeCall = call }
    fun consumeRetry():ToolCall? = resumeCall.also { resumeCall = null }
    fun recordSuccess(alias:String, args:JsonObject) { completed += alias to args }
    fun checkUnique(alias:String,args:JsonObject) {
        if ((alias to args) in completed)
            throw Problem("模型重复请求了同一地点或路线，已停止，未再次发送。请补充更具体的地点。")
    }
    fun useLocalSchedule() {
        localSchedule=true
        wantsTimes=false
    }
    fun dismissSchedule() { wantsTimes=false }

    /** No service-specific invocation sequence. The actual next tool comes from
     * the filtered live directory and is checked again before each request. */
    fun nextHint(known:Int, verified:Boolean):String = when {
        verified -> "已核对一条路线。仅修改准备时间或提前量时不要重复查路线。"
        known>=2 -> "已有多个可追溯坐标，先核对方向。地点已明确时使用路线工具，不要再次查同一地点。"
        known==1 -> "已有一个地点的坐标，请复用已有结果，核对另一个地点。"
        else -> ""
    }

    companion object {
        private val wants = Regex("几点(?:钟)?(?:要|能|该|需要|可以|才能)?(?:起|走|出门|出发)|什么时候(?:起|出发|出门)|倒推|起床时间|出门时间|出发时间|按(?:这|该)个?时间叫我")
        private val negated = Regex("(?:别|不要|不用|无需|不必|取消|不想|暂不).{0,8}(?:算|起床|几点起|倒推|闹钟|出发时间|出门时间)")
        fun requestsTimes(input:String) = wants.containsMatchIn(input) && !negated.containsMatchIn(input)

        // A first arrival deadline may be added to a just-verified trip. Allow
        // only time vocabulary. A changed stop, mode or travel date must go
        // through a new query. The editor is local and requires explicit review.
        private val dateWord=Regex("""\d{4}-\d{2}-\d{2}|今天|今日|今晚|今早|明天|明早|明日|明晚|后天""")
        private val timingWords=Regex("上午|下午|凌晨|中午|晚上|早晨|抵达|到达|目标|要在|必须|我得|我|得|在|的车|车次|最迟|才能|能|应该|(?<=点)钟|(?<!提)前|大概|预估|预计|算一下|怎么安排|洗漱|请问")
        private val shortQuestion=Regex("^(?:那|好|我|请|帮我|应该|想知道|需要|，|,)*(?:几点(?:钟)?(?:要|能|该|需要|可以|才能)?(?:起床?|走|出门|出发)|什么时候(?:起床?|出发|出门)|倒推(?:一下)?(?:起床时间|出门时间|出发时间)?)(?:呢|啊|吧|[?？。！!])*$")
        fun timingFollowUp(text:String, fact:DurationFact, start:ZonedDateTime, prior:List<String>,
            planDate:LocalDate?=null, now:ZonedDateTime=start): Boolean {
            if (!requestsTimes(text)) return false
            if (shortQuestion.matches(text.filterNot { it.isWhitespace() })) return true
            if (!timePattern.containsMatchIn(text)) return false
            val withoutDate=dateWord.replace(text,"")
            val rest=timingWords.replace(timePattern.replace(withoutDate,""),"")
                .replace(Regex("或者|或|几点走"),"")
            if (!fact.canReuse(rest)) return false
            if (dateWord.containsMatchIn(text)) {
                val previous=planDate ?: prefill(prior,start).date
                val requested=try { journeyDay(text,now) } catch (_:Problem) { return false }
                if (requested==null || previous!=null && previous!=requested) return false
            }
            return true
        }
        // A parse failure is not an omitted field. Never resurrect a previous
        // alarm value in an ambiguous or invalid edit.
        fun revise(fields:JourneyTimes, edit:String, at:ZonedDateTime):JourneyTimes {
            val change=try { journeyTimes(listOf(edit),at) } catch (_:Problem) { return JourneyTimes() }
            return JourneyTimes(
                change.date ?: fields.date, change.clock ?: fields.clock,
                change.advance ?: fields.advance, change.preparation ?: fields.preparation)
        }
        fun prefill(inputs:List<String>, start:ZonedDateTime):JourneyTimes = try {
            journeyTimes(inputs,start)
        } catch (_: Problem) {
            JourneyTimes()
        }
    }
}

/** Form identity binds the review to the chosen route. Never save field contents
 * to preferences, the model history or a map request. */
internal class TimingReview(
    val fact:DurationFact, val proposed:JourneyTimes, val today:LocalDate
) {
    fun plan(day:String, time:String, early:String, prep:String):TimePlan {
        val date = day.trim().takeIf { it.matches(Regex("""\d{4}-\d{2}-\d{2}""")) }
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: throw Problem("请选择到达日期，或按年-月-日填写。")
        val hhmm=time.trim().replace('：',':')
        val display=when {
            hhmm.matches(Regex("""\d{3,4}""")) -> hhmm.dropLast(2)+":"+hhmm.takeLast(2)
            else -> hhmm
        }
        if (!display.matches(Regex("""\d{1,2}:\d{2}"""))) throw Problem("请填写目标时刻，例如 09:00。")
        val clock=parseTime(display.padStart(5,'0'))
        fun minutes(field:String,name:String):Int {
            if (!field.trim().matches(Regex("""[0-9]{1,3}""")))
                throw Problem("请填写"+name+"的分钟数，不需要时填 0。")
            return field.trim().toInt().takeIf { it in 0..720 }
                ?: throw Problem(name+"请填写 0 至 720 分钟。")
        }
        return TimePlan(fact,date.atTime(clock),minutes(early,"提前到达"),minutes(prep,"准备时间"))
    }
}

internal data class JourneyStatus(
    val current:String, val next:String, val modelRequests:Int, val serviceRequests:Int,
    val returned:Int, val coordinates:Int, val verified:Boolean, val scheduling:Boolean
)
