package cn.seventzs.agent.semantic

internal object SemanticParser {
    private const val num="[0-9零〇一二两三四五六七八九十百]{1,5}"
    private val clock=Regex("(凌晨|早上|上午|下午|晚上|中午|傍晚|明早|明晚)?($num)(?:点钟?|时(?!间)|:|：)(半|一刻|三刻|$num)?分?")
    private val price=Regex("($num)(?:块钱?|元)")
    private val duration=Regex("($num)分钟")
    private val city=Regex("北京|上海|广州|深圳|杭州|天津|成都|南京|武汉|西安|苏州|重庆|长沙|济南|青岛|厦门|郑州|沈阳|哈尔滨|福州|昆明|合肥|宁波|大连|珠海|石家庄")
    private val open=Regex("(?:请|麻烦|帮我|请帮我|我想|给我|我想要|请你帮我|我要|能不能帮我)?(?:打开|启动|进入)(?:一下)?([^，。,！!?？]{1,42}?)(?:吧|好吗|可以吗)?")
    private val douyin=Regex("(?:请|麻烦|能否|可以|能不能|帮我|给我|我想|我要|现在|去|一下|请你|想|我|来){0,5}(?:打开|启动|刷刷|刷|看|看看|进入)(?:一下|下|个|会儿|一会儿|一会|会)?抖音(?:吧|呀|吗|啦|啊|一下|好吗|视频|可以吗){0,3}")
    private val follow=Regex("(?:换成|改成|改为|改到|换个|哪个|选个|优先|还是|选)?(?:时间最短|最快|最便宜|便宜一点|便宜点|低价|快一点|快点)(?:的|吧|一个)?")
    private val ordinal=Regex("(?:我|那)?(?:就选|选|就要|就|我要)?第([一二三四五六七八九0-9])(?:个|家|项)(?:吧)?")
    private val cancel=Regex("(?:取消|取消任务|停止|停止操作|不用了|算了|别设了|不要了|刚刚那个不要了|取消当前任务|停止任务)(?:吧|啦)?")
    private val alarm=Regex("闹钟|叫醒|叫我|喊我|起床|唤醒|叫一下我")
    private val rain=Regex("不下雨|没有雨|无雨|没雨|晴天|否则|不然|下雨|有雨|雨天|降雨")
    private val ride=Regex("打车|叫(?:一)?[辆个台]?车|网约车|车费|车价|叫辆快车|打(?:一)?辆车|打个车|元以内的车|块钱以内的车")
    private val meal=Regex("外卖|点餐|想吃|找(?:一)?份|点(?:一)?份|点个|牛肉面|黄焖鸡|奶茶")
    private val dest=Regex("(?:去|前往|到|送到|目的地(?:改成|换成|改到|是)?)([^，,。；;？?]{1,32})")
    private val soft=Regex("最好|希望|尽量|优先")
    private fun number(s:String):Int? {
        s.toIntOrNull()?.let { return it }
        val v=s.replace('两','二').replace('〇','零')
        fun digit(c:Char)="零一二三四五六七八九".indexOf(c)
        if(v.length==1 && digit(v[0])>=0) return digit(v[0])
        if(v.matches(Regex("[一二三四五六七八九]?十[一二三四五六七八九]?"))) {
            return (if(v.first()=='十') 1 else digit(v.first()))*10+if(v.last()=='十') 0 else digit(v.last())
        }
        if(v.matches(Regex("[一二三四五六七八九]百"))) return digit(v.first())*100
        if(v.length==2 && v.all { digit(it)>=0 }) return digit(v.first())*10+digit(v.last())
        return null
    }
    private fun readClock(m:MatchResult):String? {
        val (part,h,min)=m.destructured
        var hour=number(h) ?: return null
        val minute=when(min) {
            "" -> 0
            "半" -> 30
            "一刻" -> 15
            "三刻" -> 45
            else -> number(min) ?: return null
        }
        if(hour !in 0..23 || minute !in 0..59 || (part.isNotBlank() && hour>12)) return null
        if(part in listOf("下午","晚上","中午","傍晚","明晚") && hour in 1..11) hour+=12
        if(part=="凌晨" && hour==12) hour=0
        return hour.toString().padStart(2,'0')+":"+minute.toString().padStart(2,'0')
    }
    private fun clean(s:String)=s.trim().replace(Regex("\\s+"),"").trimEnd('。','！','!','？','?',',','，')
    fun isCancel(s:String)=s.length<=240 && cancel.matches(clean(s))
    fun isDouyin(s:String)=s.length<=70 && douyin.matches(clean(s))
    fun appTarget(raw:String):String? {
        if(raw.length>90) return null
        val text=clean(raw)
        if(isDouyin(text)) return "抖音"
        val name=open.matchEntire(text)?.groupValues?.get(1) ?: return null
        if(Regex("然后|并|之后|再帮|再打|会怎样|会怎么样|付款|支付(?!宝)|还是|或者|能否|怎么|为什么|了吗|不想|不要|别打开|取消|导航|搜索|发消息|转账|下单|和.*一起").containsMatchIn(name)) return null
        return name.takeIf { it.isNotBlank() }
    }
    private fun clarify(reason:String)=TaskRouter.halt(Goal.CLARIFY,reason)
    private fun String.has(re:Regex)=re.containsMatchIn(this)
    private fun location(v:String)=v.split(Regex("打车|叫车|多少钱|要多少|哪[个家]|怎么|最便宜|比价|最快|车费|车价|预算|不超过|最好|帮我|大概|的价格|的车|贵不贵|，|,|。")).first().trimEnd('吧','呢')
    private fun dish(text:String):String {
        val known=Regex("牛肉面|黄焖鸡|奶茶|麻辣烫|汉堡|披萨|咖啡|米饭|炸鸡|兰州拉面|饺子").find(text)
        if(known!=null) return known.value
        val name=Regex("(?:想吃|找一份|点一份|点份|点个)([^,，。]{1,18})").find(text)?.groupValues?.get(1).orEmpty()
        return name.substringAfterLast("以内的").substringBefore("最好").substringBefore("外卖")
            .takeUnless { it in listOf("饭","东西","点东西","什么","的") || it.has(price) }.orEmpty()
    }
    private fun updateLimits(text:String,base:TaskSpec):TaskSpec? {
        var result=base
        val costs=price.findAll(text).toList()
        val waits=duration.findAll(text).toList()
        if(costs.size>1 || waits.size>1 || text.has(Regex("[0-9][.][0-9]|至少|不低于|不得低于|超过[0-9]+元以上"))) return null
        if(costs.isNotEmpty()) {
            val value=number(costs.single().groupValues[1]) ?: return null
            if(value !in 1..9999) return null
            val clause=text.substring(0,costs.single().range.first).substringAfterLast('，').substringAfterLast(',')
            result=if(clause.has(soft)) result.copy(preferPrice=value) else result.copy(budget=value,preferPrice=null)
        }
        if(waits.isNotEmpty()) {
            val value=number(waits.single().groupValues[1]) ?: return null
            if(value !in 1..240) return null
            val clause=text.substring(0,waits.single().range.first).substringAfterLast('，').substringAfterLast(',')
            result=if(clause.has(soft)) result.copy(preferMinutes=value)
                else result.copy(maxMinutes=value,preferMinutes=null)
        }
        if(text.has(Regex("最快|快一点|时间最短|优先快|快点"))) result=result.copy(fastest=true)
        else if(text.has(Regex("便宜|低价"))) result=result.copy(fastest=false)
        return result
    }

    fun parse(raw:String,previous:Decision?=null):Decision {
        if(raw.length>240) return clarify("请把指令缩短到 240 字以内。")
        val text=clean(raw).removePrefix("不对，").removePrefix("不对,")
        if(text.isEmpty()) return clarify("请输入一条指令。")
        val last=previous?.spec
        if(cancel.matches(text)) return TaskRouter.halt(Goal.CANCEL,"已清空实验任务和候选项，不会撤销系统里的闹钟或订单。")
        if(text.has(Regex("为什么|怎么打开|怎么才能|如何打开|打不开|会怎么样|会怎样|会发生什么|举例|假如打开|如果打开|是什么意思|怎么取消|解释一下|什么是|原理是什么|应该怎么|怎么设置")))
            return TaskRouter.halt(Goal.CHAT,"识别为提问或假设，不触发操作。")
        // Do not divert unrelated dialogue just because it uses words like “每天” or “不要”.
        val actionable=text.has(alarm) || text.has(ride) || text.has(meal) ||
            text.has(Regex("打开|启动|进入|抖音|天气|气温|预报|带伞|下雨|冷不冷|订单|下单|确认叫车|付款|转账|支付|取消|停止|叫醒"))
        if(last==null && !actionable && !ordinal.matches(text) && !follow.matches(text) &&
            !text.has(Regex("^(改成|换成|改到|改去|就那个|去.{2,18}$)")))
            return TaskRouter.halt(Goal.CHAT,"没有匹配明确的设备指令，保留为普通对话。")
        val guards=text.replace("不下雨","").replace("不能超过","").replace("不要超过","").replace("不用看天气","")
        if(guards.has(Regex("不要|别帮|禁止|别给|别打|别叫|别设|不用|取消|不想|不许|别点|不需要|暂时不|先不|不下单|不付款|不支付|停止")))
            return TaskRouter.halt(Goal.NEGATED,"检测到否定或撤回，不执行任何操作。")
        if(text.has(Regex("然后|并且|顺便|再帮我|同时|以及|并打开|并支付|并付款|或者|还是打开")) ||
            (text.has(ride) && text.has(meal)) || (text.has(alarm) && (text.has(ride) || text.has(meal))) ||
            (text.has(Regex("打开|启动|进入")) && text.has(Regex("搜索|转账|下单|支付(?!宝)|再打|付款|发消息|并|叫我|导航"))))
            return clarify("这句话可能包含多个操作，请一次说明一个目标。")
        appTarget(text)?.let { return TaskRouter.route(TaskSpec(Goal.OPEN_APP,app=it),Turn.NEW) }
        if(text.has(Regex("^(打开|启动|进入|请打开|帮我打开)"))) return clarify("请单独说明要打开哪个应用。")
        if(text.has(Regex("支付|付款|转账|确认叫车|确认下单|直接下单|提交订单"))) return clarify("实验没有真实订单，不能付款或提交。")
        ordinal.matchEntire(text)?.let {
            val index=number(it.groupValues[1]) ?: return clarify("请重新说明序号。")
            val item=previous?.options?.getOrNull(index-1) ?: return clarify("当前没有这个序号的候选，请重新比较。")
            return previous.copy(turn=Turn.SELECT,note="仅选中样例 · "+item.line,chosen=item)
        }
        if(follow.matches(text)) {
            if(last==null || !(last.ride || last.meal)) return clarify("你希望比较打车还是外卖？请先说明目标。")
            return TaskRouter.route(updateLimits(text,last)!!,Turn.EDIT)
        }
        val day=when {
            text.has(Regex("后天|下周|每周|每天|小时后|分钟后")) -> return clarify("该日期或周期暂不支持，请指定单次任务。")
            text.has(Regex("明天|明早|明晚|明日")) -> "明天"
            text.has(Regex("今天|今晚|今早")) -> "今天"
            else -> ""
        }
        val times=clock.findAll(text).toList()
        if(times.any { readClock(it)==null }) return clarify("时间无效，请使用 07:30 这样的格式。")
        val time=times.firstOrNull()?.let(::readClock).orEmpty()
        val town=city.find(text)?.value.orEmpty()
        val editTime=text.has(Regex("^(改成|改为|改到|换成|就)?(明早|早上|下午|晚上|凌晨|上午)?$num(点|时|:|：)"))
        if(last!=null && last.goal==Goal.SET_ALARM && editTime && times.size==1 && !text.has(ride) && !text.has(meal))
            return TaskRouter.route(last.copy(time=time,day=day.ifEmpty { last.day }),Turn.EDIT)
        if(last!=null && "城市" in last.missing && town==text.removeSuffix("市"))
            return TaskRouter.route(last.copy(city=town),Turn.FILL)
        if(last!=null && "餐品" in last.missing && text.matches(Regex("(?:我想吃)?[一-龥]{2,12}")) &&
            !text.has(alarm) && !text.has(ride) && !text.has(Regex("天气|打开|取消|为什么|闹钟|明天|什么时候|怎么|外卖|换成|预算|分钟|付款"))) {
            val food=dish(text).ifBlank { text.removePrefix("我想吃") }
            return TaskRouter.route(last.copy(food=food),Turn.FILL)
        }
        val branchEdit=last?.goal==Goal.RAIN_ALARM && !text.has(alarm) && times.size==1 &&
            (text.has(rain) || (editTime && last.missing.size==1)) && !text.has(ride) && !text.has(meal)
        if(text.has(alarm) || branchEdit) {
            if(text.has(rain) || branchEdit) {
                val base=if(branchEdit) last!! else TaskSpec(Goal.RAIN_ALARM,city=town,day=day.ifEmpty { "明天" })
                if(base.day!="明天") return clarify("条件闹钟仅支持明天的白天预报。")
                var wet=base.wet
                var dry=base.dry
                var offset=0
                if(times.size>2) return clarify("请只指定有雨和无雨两个时间。")
                val seen=mutableSetOf<Boolean>()
                for(m in times) {
                    val segment=text.substring(offset,m.range.first)
                    val flag=rain.findAll(segment).lastOrNull()?.value
                    val isDry=when {
                        flag!=null -> flag in listOf("不下雨","没雨","没有雨","无雨","晴天","否则","不然")
                        branchEdit && base.missing.singleOrNull()=="无雨时间" -> true
                        branchEdit && base.missing.singleOrNull()=="雨天时间" -> false
                        else -> return clarify("请分别说明有雨和无雨时的闹钟时间。")
                    }
                    if(!seen.add(isDry)) return clarify("同一条件出现两个时间，请重新指定。")
                    if(isDry) dry=readClock(m)!! else wet=readClock(m)!!
                    offset=m.range.last+1
                }
                return TaskRouter.route(base.copy(wet=wet,dry=dry),if(branchEdit) Turn.EDIT else Turn.NEW)
            }
            if(times.size>1) return clarify("同时出现多个闹钟时间，请明确一个。")
            return TaskRouter.route(TaskSpec(Goal.SET_ALARM,day=day,time=time),Turn.NEW)
        }
        if(text.has(Regex("天气|预报|气温|冷不冷|带伞|下雨|降雨"))) {
            if(day=="今天") return clarify("天气工具目前只支持明天白天。")
            return TaskRouter.route(TaskSpec(Goal.WEATHER,city=town,day=day.ifEmpty { "明天" }),Turn.NEW)
        }
        if(last!=null && (last.ride || last.meal) && !text.has(ride) && !text.has(meal)) {
            val patch=text.removePrefix("算了，").removePrefix("算了,")
            val replacement=Regex("^(?:改去|换成|目的地改成|目的地改到|改成|改到|去|到)([^，,。]{2,24})$").matchEntire(patch)
            if(last.ride && replacement!=null && !patch.has(duration) && !patch.has(price) && time.isEmpty()) {
                val newTo=location(replacement.groupValues[1])
                if(newTo.isNotEmpty()) return TaskRouter.route(last.copy(to=newTo),if(last.to.isBlank()) Turn.FILL else Turn.EDIT)
            }
            if(last.ride && patch.matches(Regex("从.{2,25}(?:出发)?"))) {
                val origin=patch.removePrefix("从").substringBefore("出发").substringBefore("去").substringBefore("到")
                return TaskRouter.route(last.copy(from=origin,to=dest.find(patch)?.let {location(it.groupValues[1])}?:last.to),Turn.FILL)
            }
            if(last.ride && last.missing.size==1 && patch.matches(Regex("[一-龥]{2,16}(?:站|门|大学|路|机场|大厦|广场|小区)"))) {
                return TaskRouter.route(if(last.from.isBlank()) last.copy(from=patch) else last.copy(to=patch),Turn.FILL)
            }
            if(patch.has(price) || patch.has(duration)) return updateLimits(patch,last)?.let {TaskRouter.route(it,Turn.EDIT)}
                ?: clarify("请提供单个明确的金额上限和时间。")
        }
        if(text.has(ride) || text.has(meal)) {
            val car=text.has(ride)
            val goal=when {
                car && text.has(Regex("比价|比较|哪家|哪个|便宜|最快|划算|以内的车")) -> Goal.COMPARE_RIDE
                car && text.has(Regex("多少钱|价格|查|看看|车费|车价|多贵|贵不贵|大概|多少元")) -> Goal.QUERY_RIDE
                car && text.has(Regex("帮我|给我|我要|我想|^叫|^打个|^打一辆|预约")) -> Goal.BOOK_RIDE
                car -> Goal.QUERY_RIDE
                text.has(Regex("帮我点|给我点|点一份|点份|下单|我要点")) -> Goal.ORDER_FOOD
                else -> Goal.FIND_FOOD
            }
            val from=if(car) Regex("从([^，,。]{1,24}?)(?:打车|去|到|前往|出发|，|,|$)").find(text)?.groupValues?.get(1).orEmpty() else ""
            val to=if(car) dest.find(text)?.let {location(it.groupValues[1])}.orEmpty() else ""
            val spec=TaskSpec(goal,from=from,to=to,food=if(car) "" else dish(text),day=day,time=time)
            return updateLimits(text,spec)?.let {TaskRouter.route(it,Turn.NEW)}
                ?: clarify("目前只支持一个整数预算和一个时间限制，请重新说明。")
        }
        if(editTime || text.has(Regex("^(换成|改成|改去|就那个|去.{2,18}$)"))) return clarify("缺少可修改的任务，请先说出完整需求。")
        return TaskRouter.halt(Goal.CHAT,"没有匹配明确的设备指令，保留为普通对话。")
    }
}
