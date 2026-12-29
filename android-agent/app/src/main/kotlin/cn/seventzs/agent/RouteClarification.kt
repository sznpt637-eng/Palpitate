package cn.seventzs.agent

/** Local, short-lived slot filling for an incomplete trip. It never resolves places,
 * assumes a current position, has a provider, or initiates a request. */
@ConsistentCopyVisibility
internal data class RouteClarification private constructor(
    private val mode: String,
    private val wantsTime: Boolean,
    private val origin: String? = null,
    private val destination: String? = null,
    private val hint: String = ""
) {
    val placeholder: String get() = when {
        origin != null -> "输入目的地"
        destination != null -> "输入出发地"
        else -> "输入起点，或一次说出两个地点"
    }

    val prompt: String get() {
        val question = when {
            origin != null -> "从「$origin」出发，接下来去哪里？"
            destination != null -> "去「$destination」，从哪里出发？"
            else -> "从哪里出发，要去哪里？先发起点就行，也可以一起说「从北邮西门到北京南站」。"
        }
        return hint + question
    }

    val draft: String? get() {
        if (origin == null || destination == null) return null
        val goal = if (wantsTime) "要多久" else "怎么走"
        return "从" + origin + "到" + destination + "，" + mode + goal + "？"
    }

    /** Empty and ambiguous responses keep the pending request open. */
    fun reply(raw: String): RouteClarification {
        val text = clean(raw)
        fun retry(message: String) = copy(hint = message)
        if (text in listOf("重来","重新填写","重填起终点","重新开始")) return RouteClarification(mode, wantsTime)
        if (text.length > 180) return retry("请只提供地点名称。")
        if (selfLocation.containsMatchIn(text)) {
            val parts = splitPoints(text)
            val end = if (parts.size == 2 && selfLocation.containsMatchIn(parts.first()))
                point(parts.last())?.name else null
            return copy(origin=null, destination=end ?: destination, hint="我不会自动读取定位，请手动填写地点。")
        }
        if (text in setOf("换一下","反过来","反过来吧","交换起终点","起终点互换"))
            return copy(origin=destination, destination=origin, hint="")
        val change = text.removePrefix("改成").removePrefix("换成").removePrefix("改为")
        val nextMode = modeFor(change)
        if (nextMode != null && stripLeft(change).isEmpty())
            return copy(mode=nextMode, wantsTime=wantsTime || asksTime(change), hint="")
        val answer = text.replace(travelTail, "").trim().trimEnd('，', ',')
        if (answer.isBlank() || stripLeft(answer).isEmpty() || notPlace.containsMatchIn(answer))
            return retry("还需要具体的地点。")

        // Explicit roles take precedence over order. A lone unlabelled reply fills
        // the point just requested. Never assume a historic chat or device location.
        var start = origin
        var end = destination
        val parts = splitPoints(answer)
        if (parts.size !in 1..2) return retry("请只给出起点和终点。")
        val parsed = parts.map { point(it) ?: return retry("请用具体地点，例如车站名或学校门口。") }
        if (parsed.size == 2) {
            val (a, b) = parsed
            if (a.role != Role.UNKNOWN && a.role == b.role) return retry("请区分起点和终点。")
            val reverse = a.role == Role.END || b.role == Role.START
            start = if (reverse) b.name else a.name
            end = if (reverse) a.name else b.name
        } else {
            val p = parsed.single()
            when (p.role) {
                Role.START -> start = p.name
                Role.END -> end = p.name
                Role.UNKNOWN -> if (start == null) start = p.name else end = p.name
            }
        }
        if (start != null && start == end) return retry("这两个地点相同，请核对。")
        val revisedMode = if (text != answer) nextMode ?: mode else mode
        return copy(mode=revisedMode, origin=start, destination=end,
            wantsTime=wantsTime || asksTime(text), hint="")
    }

    private enum class Role { START, END, UNKNOWN }
    private data class Point(val role: Role, val name: String)

    companion object {
        // Only short, recognisable route requests enter the local dialogue.
        // Complete journeys, existing route follow-ups and general questions
        // continue through the regular agent.
        private val transport = listOf(
            "地铁" to "坐地铁", "轨道交通" to "坐地铁", "公交" to "坐公交",
            "步行" to "步行", "走路" to "步行", "开车" to "开车", "驾车" to "驾车",
            "骑行" to "骑行", "骑车" to "骑车", "自驾" to "自驾"
        )
        private val tokens = (listOf(
            "可以帮我","麻烦你","麻烦","能不能","能否","请问","请你","请","帮我","帮忙","给我",
            "我想要","我想","我要","想要","想","可以","帮","一下","一下子","一条","一个","个",
            "查询","查一查","查查","查下","查看","查","规划","规划下","搜一下","搜索","搜","找找","找","看一下","看看","看下",
            "看","搜下","找下","帮我找","查找","查一条","查询一条","规划一条","看一看","查个","帮我看","规划个","查询下","给出","设计","推荐","请帮忙","请给我","帮我规划",
            "告诉我","请规划","算一下","算算","安排","导航","路线","线路","路径","路程","出行","换乘","方案","最短","最快",
            "怎么走","怎么坐","怎么搭","怎么去","如何坐","如何走","多久","多长时间","多少分钟","几分钟","多远",
            "时间","耗时","用时","需要","要","怎么","如何","乘坐","坐","乘","搭","公交车","一下吧",
            "吧","呢","吗","啊","可以吗","好吗","的","，",","
        ) + transport.map { it.first }).sortedByDescending { it.length }
        private val startMarker = Regex("""^(?:我想从|我要从|我从|从|我现在在|我在|出发地|出发点|起点)(?:改成|改为|改到|换成|是|为|在|[:：])?""")
        private val endMarker = Regex("""^(?:我想去|我要去|想去|要去|我去|前往|去|到|目的地|终点)(?:改成|改为|改到|换成|是|为|在|[:：])?""")
        private val selfLocation = Regex("当前位置|当前定位|我的位置|所在位置|我这里|我这儿|从这里|^这里$|^这儿$|直接定位|我现在的位置")
        private val notPlace = Regex("""^(?:嗯|好|好的|是|行|对|没错|不知道|我不知道|随便|都行|确定|确认|继续|现在|今天|明天|后天|好吧|谢谢|无|我|家|公司|学校|上一个|起点|终点|出发地|目的地)$|(?:今天|明天|后天|早上|上午|下午|晚上|凌晨)?[零〇一二两三四五六七八九十0-9]{1,3}(?:点|分钟|小时|[:：]\d\d)|(?:闹钟|叫醒|天气|付款|下单|取消查询|https?://|怎么|为什么|请问|不查了|不知道|自动定位|打开|启动|多少分钟)""")
        private val validPoint = Regex("""[\p{L}\p{N}（）()·.－\-# ]{1,80}""")
        private val travelTail = Regex("""(?:[，, ]*(?:坐地铁|乘地铁|搭地铁|乘坐地铁|坐公交车?|开车|驾车|步行|骑车|骑行))?(?:要多久|要多长时间|需要多久|多少分钟|几分钟|怎么走|怎么坐|如何走)$|[，, ]+(?:坐地铁|乘地铁|乘坐地铁|坐公交车?|开车|驾车|步行|骑车|骑行)$""")
        private val pairConnector = Regex("""(?:->|→|，|,|、|；|;)+""")
        private val join = Regex("前往|去|到|至")
        private fun clean(raw: String) = raw.trim().trimEnd('。','?','？','！','!','吧','呢','吗').trim()
        private fun modeFor(text: String) = transport.firstOrNull { it.first in text }?.second
        private fun asksTime(text: String) = listOf("多久","时间","耗时","分钟","用时").any { it in text }

        private fun stripLeft(text: String): String {
            var rest = text.trim()
            while (rest.isNotEmpty()) {
                val token = tokens.firstOrNull { rest.startsWith(it) } ?: break
                rest = rest.drop(token.length).trimStart()
            }
            return rest
        }

        private fun splitPoints(text: String): List<String> {
            val separated = text.split(pairConnector).map { it.trim() }.filter { it.isNotEmpty() }
            if (separated.size != 1) return separated
            val t = separated.single()
            val marker = join.findAll(t).firstOrNull { it.range.first > 0 && it.range.last < t.lastIndex &&
                !t.take(it.range.first).endsWith("改") && t.take(it.range.first) !in listOf("我","我想","我要","想","要") }
                ?: return listOf(t)
            return listOf(t.substring(0, marker.range.first), t.substring(marker.range.last + 1))
        }

        private fun point(raw: String): Point? {
            val t=raw.trim().removeSuffix("坐地铁").removeSuffix("乘地铁").removeSuffix("坐公交")
            val role = when {
                startMarker.containsMatchIn(t) || t.endsWith("出发") -> Role.START
                endMarker.containsMatchIn(t) -> Role.END
                else -> Role.UNKNOWN
            }
            val name = when (role) {
                Role.START -> t.replaceFirst(startMarker,"").removeSuffix("出发")
                Role.END -> t.replaceFirst(endMarker,"")
                Role.UNKNOWN -> t
            }.trim()
            if (!validPoint.matches(name) || name.none { it.isLetter() } || notPlace.containsMatchIn(name) ||
                selfLocation.containsMatchIn(name) || stripLeft(name).isEmpty()) return null
            return Point(role, name)
        }

        fun cancel(raw: String) = clean(raw) in listOf("不查了","别查了","不用查了","结束查询","取消查询","停止查询","取消路线","算了不查了")

        fun begin(input: String): RouteClarification? {
            if (input.length !in 2..100) return null
            val t=clean(input)
            val mode=modeFor(t)
            val routeWord = listOf("路线","路径","路程","线路","换乘").any { it in t }
            if (!routeWord && mode == null) return null
            if (t.contains("到明天") || t.contains("倒计时") || t.contains("闹钟")) return null
            if (listOf("不要","不用","不查","别查","取消","路线图","线路图","原理","介绍","怎么修","为什么","多远","最短","最快").any { it in t })
                return null
            val rest=stripLeft(t)
            val initial=RouteClarification(mode.orEmpty(), asksTime(t))
            if (rest.isEmpty()) return initial
            // A marked place at either end, e.g. 从北邮西门出发，查地铁路线.
            if (!startMarker.containsMatchIn(rest) && !endMarker.containsMatchIn(rest)) return null
            var location=rest
            while (location.isNotEmpty()) {
                val suffix=tokens.firstOrNull { location.endsWith(it) } ?: break
                location=location.dropLast(suffix.length).trimEnd()
            }
            val parts=splitPoints(location)
            if (parts.size == 2 && selfLocation.containsMatchIn(parts.first())) {
                val end=point(parts.last())?.name ?: return null
                return initial.copy(destination=end, hint="我不会自动读取定位，请手动填写地点。")
            }
            if (parts.size > 1) return null
            if (location in listOf("从这里","从这里出发","从当前位置","从当前位置出发","从我的位置出发"))
                return initial.copy(hint="我不会自动读取定位，请手动填写地点。")
            val p=point(location) ?: return null
            return when(p.role) {
                Role.START -> initial.copy(origin=p.name)
                Role.END -> initial.copy(destination=p.name)
                else -> null
            }
        }
    }
}
