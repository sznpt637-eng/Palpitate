package cn.seventzs.agent.semantic

// Platform independent: the Android preview and the standalone browser lab run this same code.
internal enum class Goal(val label:String) {
    OPEN_APP("打开应用"), WEATHER("查询天气"), SET_ALARM("设置闹钟"), RAIN_ALARM("条件闹钟"),
    QUERY_RIDE("查询车费"), COMPARE_RIDE("打车比价"), BOOK_RIDE("准备叫车"),
    FIND_FOOD("搜索外卖"), ORDER_FOOD("准备点餐"), CHAT("普通问答"),
    NEGATED("禁止操作"), CANCEL("取消当前任务"), CLARIFY("需要澄清")
}
internal enum class Route(val label:String) {
    LOCAL("本地指令"), TOOL("工具调用"), FLOW("条件工作流"), PLAN("分步规划"),
    ASK("追问补充"), STOP("停止操作"), TALK("对话模型")
}
internal enum class Turn(val label:String) {
    NEW("新任务"), EDIT("沿用并修改"), FILL("补充参数"), SELECT("选择结果"), CLEAR("清空上下文")
}
internal data class Option(val name:String,val yuan:Int,val minutes:Int) {
    val line get()="$name · $yuan 元 · $minutes 分钟"
}
internal data class TaskSpec(
    val goal:Goal,
    val app:String="", val city:String="", val day:String="", val time:String="",
    val wet:String="", val dry:String="",
    val from:String="", val to:String="", val food:String="",
    val budget:Int?=null, val maxMinutes:Int?=null, val preferMinutes:Int?=null,val preferPrice:Int?=null,
    val fastest:Boolean=false
) {
    val ride get()=goal in listOf(Goal.QUERY_RIDE,Goal.COMPARE_RIDE,Goal.BOOK_RIDE)
    val meal get()=goal==Goal.FIND_FOOD || goal==Goal.ORDER_FOOD
    val fields get()=listOf("应用" to app,"城市" to city,"日期" to day,"时间" to time,
        "有雨" to wet,"无雨" to dry,"出发地" to from,"目的地" to to,"餐品" to food)
        .filter { it.second.isNotBlank() }
    val limits get()=listOfNotNull(budget?.let{"总价 ≤ $it 元"},maxMinutes?.let{"时间 ≤ $it 分钟"})
    val preferences get()=if(ride || meal) listOfNotNull(
        preferPrice?.let{"尽量在 $it 元内"},preferMinutes?.let{"尽量在 $it 分钟内"},if(fastest) "时间优先" else "低价优先") else emptyList()
    val missing get()=buildList {
        if(ride && from.isEmpty()) add("出发地")
        if(ride && to.isEmpty()) add("目的地")
        if(meal && food.isEmpty()) add("餐品")
        if((goal==Goal.WEATHER || goal==Goal.RAIN_ALARM) && city.isEmpty()) add("城市")
        if(goal==Goal.SET_ALARM && time.isEmpty()) add("闹钟时间")
        if(goal==Goal.RAIN_ALARM) {
            if(wet.isEmpty()) add("雨天时间")
            if(dry.isEmpty()) add("无雨时间")
        }
    }
}

internal data class Decision(val spec:TaskSpec,val route:Route,val turn:Turn,val note:String,
    val steps:List<String> = emptyList(),val options:List<Option> = emptyList(),val chosen:Option?=null) {
    val goal get()=spec.goal
    val confirmation get()=goal in listOf(Goal.OPEN_APP,Goal.SET_ALARM,Goal.RAIN_ALARM,Goal.BOOK_RIDE,Goal.ORDER_FOOD)
    val previewOnly get()=spec.ride || spec.meal || goal==Goal.CLARIFY
}

internal object TaskRouter {
    private val cars=listOf(Option("青禾出行",32,5),Option("云帆出行",28,8),Option("远山出行",25,15))
    private val meals=listOf(Option("麦穗外卖",28,18),Option("小碗外卖",25,25),Option("南巷外卖",35,15))
    fun halt(goal:Goal,note:String)=Decision(TaskSpec(goal),when(goal) {
        Goal.CHAT -> Route.TALK
        Goal.CLARIFY -> Route.ASK
        else -> Route.STOP
    },Turn.CLEAR,note)
    fun route(s:TaskSpec,turn:Turn):Decision {
        val missing=s.missing
        if(missing.isNotEmpty()) return Decision(s,Route.ASK,turn,"请补充"+missing.joinToString("、")+"。")
        if(s.ride || s.meal) {
            val candidates=(if(s.ride) cars else meals)
                .filter { it.yuan<=(s.budget?:Int.MAX_VALUE) && it.minutes<=(s.maxMinutes?:Int.MAX_VALUE) }
                .sortedWith(compareBy<Option> { if(it.yuan>(s.preferPrice?:Int.MAX_VALUE)) 1 else 0 }
                    .thenBy { if(it.minutes>(s.preferMinutes?:Int.MAX_VALUE)) 1 else 0 }
                    .thenBy { if(s.fastest) it.minutes else it.yuan }
                    .thenBy { if(s.fastest) it.yuan else it.minutes })
            val note=when {
                candidates.isEmpty() -> "没有满足硬性条件的样例，未自动放宽限制。"
                candidates.first().minutes>(s.preferMinutes?:Int.MAX_VALUE) || candidates.first().yuan>(s.preferPrice?:Int.MAX_VALUE) ->
                    "首选样例未满足所有偏好，硬性条件仍然保留。"
                else -> "模拟首选 · "+candidates.first().line
            }
            val steps=listOf(if(s.ride) "核对路线" else "核对餐品","读取三份样例","过滤硬性条件","按偏好排序")+
                if(s.goal==Goal.BOOK_RIDE || s.goal==Goal.ORDER_FOOD) "等待确认" else "展示结果"
            return Decision(s,Route.PLAN,turn,note,steps,candidates)
        }
        val (route,steps)=when(s.goal) {
            Goal.OPEN_APP -> Route.LOCAL to listOf("匹配本机应用","检查权限","确认启动")
            Goal.RAIN_ALARM -> Route.FLOW to listOf("查询天气","选择有雨或无雨时间","复核时间","等待确认")
            Goal.SET_ALARM -> Route.TOOL to listOf("核对时刻","准备闹钟卡","等待确认")
            Goal.WEATHER -> Route.TOOL to listOf("核对城市和日期","查询天气","验证预报日期")
            else -> return halt(Goal.CHAT,"交给普通对话，不触发设备操作。")
        }
        return Decision(s,route,turn,"已识别「"+s.goal.label+"」，这里只预览执行计划。",steps)
    }
}
