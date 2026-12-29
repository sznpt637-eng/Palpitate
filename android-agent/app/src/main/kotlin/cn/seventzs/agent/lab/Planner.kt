package cn.seventzs.agent.lab

enum class Scenario(val title:String, val query:String, val sample:String) {
    RIDE("打车比价","北邮西门","帮我比较打车去北邮西门的价格"),
    MEAL("外卖搜索","牛肉面","帮我找一份牛肉面"),
    OPEN("打开应用","地图","打开地图")
}
enum class Preference(val label:String) { LOW("价格最低"), FAST("时间最短") }
enum class Provider(val label:String) {
    A("青禾出行"), B("云帆出行"), C("麦穗外卖"), D("小碗外卖"), MAP("示例地图")
}

data class Plan(val scenario: Scenario, val preference: Preference) {
    val sources get() = when(scenario) {
        Scenario.RIDE -> listOf(Provider.A,Provider.B)
        Scenario.MEAL -> listOf(Provider.C,Provider.D)
        Scenario.OPEN -> listOf(Provider.MAP)
    }
    val steps get() = sources.flatMap { app ->
        if (scenario == Scenario.OPEN) listOf(Step(app,Op.LAUNCH))
        else Op.entries.map { Step(app,it) }
    }
}

// Only retain a bounded history of recognized intents. Free text and screen data are not saved.
class SessionMemory {
    private val recent = ArrayDeque<Plan>()
    val last get() = recent.lastOrNull()
    fun remember(plan: Plan) {
        if (recent.size == 4) recent.removeFirst()
        recent.addLast(plan)
    }
    fun clear() = recent.clear()
}

object Planner {
    fun parse(text:String, memory:SessionMemory, default:Preference): Plan? {
        val request = text.trim().removeSuffix("。")
        val followUp = when (request) {
            "换成最快的","哪个最快","最快的" -> Preference.FAST
            "换成最便宜的","哪个最便宜","最便宜的" -> Preference.LOW
            else -> null
        }
        if (followUp != null) return memory.last?.takeUnless { it.scenario == Scenario.OPEN }
            ?.copy(preference=followUp)
        val scenario = when(request) {
            Scenario.RIDE.sample, "打车去北邮西门","打车比价" -> Scenario.RIDE
            Scenario.MEAL.sample, "外卖搜索","我想吃牛肉面","找牛肉面" -> Scenario.MEAL
            Scenario.OPEN.sample, "打开示例地图" -> Scenario.OPEN
            else -> return null
        }
        return Plan(scenario,default)
    }
}

enum class Op(val label:String) {
    LAUNCH("打开"), TAP("点选搜索框"), TYPE("填写关键词"), SWIPE("滑动到详情"), READ("提取报价")
}
data class Step(val provider:Provider, val op:Op)
data class Policy(val denied:Set<Provider> = emptySet(), val actions:Boolean=true,
                  val read:Boolean=true, val images:Boolean=true) {
    fun requireAllowed(step:Step) {
        check(step.provider !in denied) { step.provider.label+" 已被禁用" }
        if(step.op == Op.READ) check(read) { "读取界面已关闭" }
        else check(actions) { "执行操作已关闭" }
    }
}
