package cn.seventzs.agent

/** Only the active task owns these alternatives. Nothing here is a model tool.
 * Only the chosen total and mode can enter model history, never a route detail. */
internal class TransitMemory(
    val options:List<TransitOption>, val historySize:Int, val inputSize:Int
) {
    var current:TransitOption?=null
    fun find(n:Int?)=if(n==null) current else options.singleOrNull { it.number==n }
    private fun missing(n:Int?)=when {
        n==null -> "想看哪一条？可以说「方案一具体怎么走」。"
        else -> "没有方案 "+n+"。本次返回 "+options.size+" 条，请核对编号。"
    }
    private fun fastest(list:List<TransitOption>):String {
        val best=list.minOf { it.fact.minutes }
        val same=list.filter { it.fact.minutes==best }
        val label=when {
            list.size==1 -> "，参考耗时 "
            same.size==1 -> " 耗时最短，约 "
            else -> " 按显示分钟数并列最短，约 "
        }
        return same.joinToString("、") { "方案 "+it.number }+label+best+" 分钟。"+
            if(same.any { it.fact.confirmedModes.isEmpty() }) "交通方式尚未核实。" else ""
    }

    fun explain(q:TransitQuestion):String {
        val target=find(q.number)
        val message=when(q.kind) {
            TransitKind.SHOW -> target?.description() ?: missing(q.number)
            TransitKind.PICK -> missing(q.number)
            TransitKind.TIME -> when {
                target==null -> missing(q.number)
                target!==current -> "请先"+(if(current==null) "选用" else "改选")+"方案 "+target.number+"，再点「倒推时间」。"
                else -> "请点「倒推时间」核对到达日期和时间。如需更换行程，请重新查询。"
            }
            TransitKind.LIST -> options.joinToString("\n") { it.label }
            TransitKind.FAST -> fastest(options)
            TransitKind.METRO,TransitKind.BUS,TransitKind.FAST_METRO,TransitKind.FAST_BUS -> {
                val mode=if(q.kind==TransitKind.BUS || q.kind==TransitKind.FAST_BUS) "公交" else "地铁"
                val matches=options.filter { it.fact.confirmedModes.any { m -> m.first()==mode } }
                if(matches.isEmpty()) "本次结果无法确认哪些方案包含"+mode+"。"
                else if(q.kind==TransitKind.FAST_METRO || q.kind==TransitKind.FAST_BUS) "已核实含"+mode+"的方案中，"+fastest(matches)
                else "已核实含"+mode+"的方案\n"+matches.joinToString("\n") { it.label }
            }
            TransitKind.COMPARE -> {
                val pair=q.numbers.map { n -> find(n) ?: return missing(n) }.distinct()
                val compared=pair.ifEmpty { options }
                val delta=if(compared.size==2)
                    "按显示的耗时相差 "+kotlin.math.abs(compared[0].fact.minutes-compared[1].fact.minutes)+" 分钟。"
                else ""
                compared.joinToString("\n") { it.label }+"\n"+fastest(compared)+delta
            }
            TransitKind.CLARIFY -> "可以说「方案一具体是什么」「哪个最快」或「改选方案三」。要重新查询，请说明新起点、终点或方式。"
        }
        val selected=current
        val keep=when {
            selected==null -> "\n尚未选择方案。"
            q.kind==TransitKind.SHOW && selected===target -> ""
            else -> "\n仍按方案 "+selected.number+" 计算，未改选。"
        }
        return message+keep+"\n仅查看本次结果，未重新查询。"
    }
}

internal enum class TransitKind { PICK, SHOW, LIST, FAST, METRO, FAST_METRO, BUS, FAST_BUS, COMPARE, CLARIFY, TIME }

internal data class TransitQuestion(
    val kind:TransitKind, val number:Int?=null, val numbers:List<Int> = emptyList(), val edit:String=""
)

/** A bounded local intent resolver for looking at existing public-transit
 * alternatives. Unrelated messages and changes to the actual journey retain
 * the normal preflight checks. A request for details never selects by itself. */
internal object TransitQuestions {
    private const val numeral="(?:[0-9]{1,2}|[一二两]?十[一二三四五六七八九]?|[零〇一二两三四五六七八九])"
    private val ref=Regex("""(?:第($numeral)(?:个|种|条|号|项)(?:方案|路线|线路)?|(?:方案|路线|线路)第?($numeral)(?:号|条|个)?)""")
    private val joined=Regex("""^(?:和|跟|与|、|及|还是|或|比)($numeral)(?![0-9一二三四五六七八九十号路点分])""")
    private val choice=Regex("""^(?:那就|那|我想|我要|我|请|帮我|给我|就)*+(?:改选|换成|换到|改用|改成|换用|使用|选择|选用|选|用|要)?(?:方案|路线|线路)?第?($numeral)(?:个|种|条|号|项)?(?:方案|路线|线路)?(?:了|吧|好)?$""")
    private val question=Regex("[?？]|(?:吗|么|呢|如何|怎么样|好不好)$")
    private val look=Regex("""^(?:请|帮我|给我|想|我|要|再)*+(?:查看|看看|看下|看一下|看|预览|展开|说说|讲讲)第?($numeral)(?:个|种|条|号|项)?(?:呢|吧|吗)?$""")
    private val change=Regex("""重新查|重查|再查|再搜|重新规划|重规划|刷新|改去|改到|改坐|改乘|换乘方式|换地点|换个地方|换个方向|返程|回程|(?:换|改)(?:到|成|为)(?:坐|乘|开|骑|步行|打车|地铁|公交|驾车)|(?:从|出发地|起点).{1,35}(?:到|去|至|改|换)|(?:终点|目的地)(?:改|换)|(?:前往|去往|开车|骑车|打车|驾车|自驾|骑行)|(?<!怎么)(?<!如何)去(?=[\p{IsHan}A-Za-z0-9]{2})|(?<!点)(?<![0-9])到(?!达|站|底|了|哪|终点|我|要|需|方案|应该|几点|提前|然后|怎么|$)[\p{IsHan}A-Za-z]{2,}""")
    private val scheduling=Regex("""闹钟|起床|提前|预留|准备|洗漱|收拾|叫我|叫醒|倒推|几点出门|几点走|明天|后天|今天|明早|[0-9一二三四五六七八九十]点|[0-9]+[:：][0-9]+""")
    private val fast=Regex("最快|最短|最省时|最少时间|哪[个条种]更?快|用时少|耗时少|最省时间|时间最少|时间最短")
    private val compare=Regex("""比较|对比|区别|差别|差多少|哪个更|哪个好|怎么选|哪条好|哪个省时""")
    private val separateNumbers=Regex("""(?<=[0-9一二三四五六七八九十])[,，](?=[0-9一二三四五六七八九十])""")
    private val which=Regex("""哪[个条些一种]|有没有|有无|几条|都是|全部|全是|有(?:地铁|公交)吗""")
    private val list=Regex("""^(?:看下|看一下|查看|列出|还有|看看|再看|所有|其他|剩下的|全部的?|这几条?|那几|有哪些|有几条|有哪几种|有哪几条|之前的|刚才的|换个|其他的|候选|备选|原来|原来的)*+(?:方案|路线|线路)(?:列表|有哪些|还有哪些|能再看下|呢|吗|有几个)?$""")
    private val general=Regex("""(?:详细信息|详细步骤|详情|细节|具体内容|详细路线|具体路线|路线|线路|换乘|怎么去|怎么走|怎么坐车?|怎么乘车|怎么换乘|怎么转车|如何走|如何坐|如何换乘|如何乘车|从哪上车|哪里上车|坐几号线|坐哪条线|坐哪条地铁|走哪条线|(?:在|从)?哪一?(?:里|站|个站|儿)?[上下]车|[上下]车站(?:是哪里|在哪)?|换乘几次|途经哪些站|多远|多久|步行多久|步行多远|方式是什么|交通方式|为什么方式待核对|方式待核对是什么意思|具体是什么|具体是怎样的|具体怎么回事|具体说说|详细点|说详细点|详细说说|展开说说)(?:一下|一点|点|呢|啊|吗|呀|吧|是什么|的)?$""")
    private val fillers=Regex("上面那条|能不能|能否|可以|麻烦|给我|我想|帮我|再|看看|看下|查看|说明|说说|讲讲|详细|具体|这个|这条|这次|刚才的|上面的|选中的|当前的|当前|乘车|出行|换乘|路线|方案|线路|地铁|公交|坐车|乘坐|那|请|能|它|该|这|的")
    private val comparisonWords=Regex("所有|所有的|一共|推荐|一下|刚才|这些|哪些|哪个|哪条|哪种|哪一|含有|包含|有没有|有无|可以|时间|用时|耗时|需要|路程|分钟|最少|最短|最快|省时|节省|参考|全部|上面|当中|怎么|选择|几个|这几|一点|一个|[一二两三四五六七八九十0-9条种个最更快慢多少选好坐有含为是都吗呢吧呀啊么里中和与跟几哪]")
    private val removeTimingPrefix=Regex("^(?:请|帮我|那|如果|要是|按照|按|用|选择了|选择|选用|走|采用|根据|就|我|，|,|的|话)*+")
    private fun asksDetails(text:String):Boolean {
        val tail=general.find(text) ?: return false
        return fillers.replace(text.take(tail.range.first),"").isEmpty()
    }
    private fun identifiers(text:String):List<Int> {
        val result=mutableListOf<Int>()
        for(match in ref.findAll(text)) {
            result+=number(match.groupValues[1].ifEmpty { match.groupValues[2] })
            var after=text.substring(match.range.last+1)
            while(true) {
                val other=joined.find(after) ?: break
                result+=number(other.groupValues[1])
                after=after.drop(other.value.length)
            }
        }
        return result.distinct()
    }

    fun parse(input:String):TransitQuestion? {
        val raw=input.filterNot(Char::isWhitespace)
        if(raw.isEmpty() || raw.length>100) return null
        val t=separateNumbers.replace(raw,"、").filterNot { it in "，。！？?!,；;：:" }
        if (change.containsMatchIn(t)) return null
        val ids=identifiers(t)
        val timing=JourneyPlanner.requestsTimes(raw)
        if (timing || scheduling.containsMatchIn(raw)) {
            if (ids.size!=1 || !timing) return null
            val remaining=removeTimingPrefix.replaceFirst(ref.replace(raw,""),"")
            return TransitQuestion(TransitKind.TIME,ids.single(),edit=remaining)
        }
        choice.matchEntire(t)?.let {
            val kind=if(question.containsMatchIn(raw)) TransitKind.SHOW else TransitKind.PICK
            return TransitQuestion(kind,number(it.groupValues[1]))
        }
        look.matchEntire(t)?.let { return TransitQuestion(TransitKind.SHOW,number(it.groupValues[1])) }
        if (ids.size>1) return TransitQuestion(TransitKind.COMPARE,numbers=ids)
        if (ids.size==1) return TransitQuestion(TransitKind.SHOW,ids.single())
        if (list.matches(t)) return TransitQuestion(TransitKind.LIST)
        if (asksDetails(t)) return TransitQuestion(TransitKind.SHOW)
        // General superlatives alone must not hijack a new destination or topic.
        val rest=fillers.replace(fast.replace(compare.replace(t,""),""),"")
        if(comparisonWords.replace(rest,"").isNotEmpty()) return null
        val asksWhich=which.containsMatchIn(t)
        val wantsFast=fast.containsMatchIn(t)
        return when {
            "地铁" in t && "公交" in t -> TransitQuestion(TransitKind.COMPARE)
            "地铁" in t && wantsFast -> TransitQuestion(TransitKind.FAST_METRO)
            "公交" in t && wantsFast -> TransitQuestion(TransitKind.FAST_BUS)
            "地铁" in t && asksWhich -> TransitQuestion(TransitKind.METRO)
            "公交" in t && asksWhich -> TransitQuestion(TransitKind.BUS)
            wantsFast -> TransitQuestion(TransitKind.FAST)
            compare.containsMatchIn(t) -> TransitQuestion(TransitKind.COMPARE)
            "方案" in t || t=="地铁" || t=="公交" -> TransitQuestion(TransitKind.CLARIFY)
            else -> null
        }
    }
}

internal class TransitPage(val memory:TransitMemory,val initial:TransitOption)
