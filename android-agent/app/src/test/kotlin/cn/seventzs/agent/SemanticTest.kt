package cn.seventzs.agent

import cn.seventzs.agent.semantic.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class SemanticTest {
    private fun parse(s:String,prev:Decision?=null)=SemanticParser.parse(s,prev)
    private val ride="从北邮西门去北京南站，哪个平台打车最便宜，最好十分钟以内能到"
    @Test fun queriesNeverMeanBookings() {
        assertEquals(Goal.QUERY_RIDE,parse("打车多少钱").goal)
        assertEquals(Goal.COMPARE_RIDE,parse(ride).goal)
        assertEquals(Goal.BOOK_RIDE,parse("帮我打个车").goal)
        assertEquals(Goal.FIND_FOOD,parse("我想吃牛肉面").goal)
        assertEquals(Goal.ORDER_FOOD,parse("帮我点份牛肉面").goal)
        assertTrue(parse("帮我点份牛肉面").confirmation)
        assertFalse(parse("我想吃牛肉面").confirmation)
    }
    @Test fun noActionForNegationOrExplanation() {
        for(input in listOf("不要打开微信","别帮我打车","明天不用叫我了","为什么打不开微信",
            "如果打开微信会怎么样","取消任务","算了","不要给我点份牛肉面","打开微信并付款","帮我打开微信然后打开抖音")) {
            val d=parse(input)
            assertTrue(input,d.route in setOf(Route.STOP,Route.ASK,Route.TALK))
            assertTrue(d.options.isEmpty())
            assertNull(AppCatalog.target(input))
        }
    }
    @Test fun directOpen() {
        assertEquals("微信",parse("请帮我打开微信！").spec.app)
        assertEquals("抖音",parse("我想刷会抖音").spec.app)
        assertEquals(Route.LOCAL,parse("打开 B 站").route)
        assertEquals("支付宝",parse("打开支付宝").spec.app)
        assertEquals(Route.ASK,parse("打开高德地图导航到北京西站").route)
    }
    @Test fun hardBudgetAndSoftWaitAreDifferent() {
        val d=parse("给我找一家三十块钱以内的牛肉面，最好二十分钟送到")
        assertEquals(30,d.spec.budget)
        assertEquals(20,d.spec.preferMinutes)
        assertEquals(listOf(28,25),d.options.map {it.yuan})
        assertEquals(listOf(28),parse("必须20分钟以内",d).options.map {it.yuan})
        assertTrue(parse("预算改成十元",d).options.isEmpty())
        val soft=parse("找一份牛肉面，最好十元以内")
        assertNull(soft.spec.budget)
        assertEquals(3,soft.options.size)
    }
    @Test fun replanInvalidatesSelection() {
        val a=parse(ride)
        assertEquals("北邮西门",a.spec.from)
        assertEquals("北京南站",a.spec.to)
        assertEquals(28,a.options.first().yuan)
        val b=parse("哪个最快？",a)
        assertEquals(32,b.options.first().yuan)
        val c=parse("就第二个吧",b)
        assertEquals(28,c.chosen?.yuan)
        val d=parse("算了，去北京西站",c)
        assertEquals("北京西站",d.spec.to)
        assertNull(d.chosen)
        assertEquals(Turn.EDIT,d.turn)
        assertEquals(Route.ASK,parse("就第二个吧",parse("算了",d)).route)
        assertNull(parse("第九个",a).chosen)
    }
    @Test fun askForMissingInformation() {
        val a=parse("帮我打辆车")
        assertEquals(listOf("出发地","目的地"),a.spec.missing)
        val b=parse("从北邮西门出发",a)
        assertEquals(listOf("目的地"),b.spec.missing)
        val c=parse("去北京南站",b)
        assertEquals(Route.PLAN,c.route)
        assertTrue(c.confirmation)
        assertTrue(c.previewOnly)
        assertEquals(Route.ASK,parse("换成最快的").route)
    }
    @Test fun resolveTimeAndRainSlots() {
        val d=parse("明天北京下雨就六点半叫我，不下雨就七点叫我")
        assertEquals(Route.FLOW,d.route)
        assertEquals("06:30",d.spec.wet)
        assertEquals("07:00",d.spec.dry)
        assertEquals("07:30",parse("没雨改成七点半",d).spec.dry)
        assertEquals("06:30",parse("没雨改成七点半",d).spec.wet)
        assertEquals("07:30",parse("改成七点半",parse("明早七点叫我")).spec.time)
        assertEquals(Route.ASK,parse("明天25:99叫我").route)
        assertEquals(Route.ASK,parse("明天北京下雨六点叫我").route)
        assertEquals(Route.TOOL,parse("北京",parse("明天天气怎么样")).route)
    }
    @Test fun freshRequestDoesNotReuseOldSlots() {
        val d=parse("打开微信",parse(ride))
        assertTrue(d.spec.to.isBlank())
        assertEquals(Route.ASK,parse("换成最快的",d).route)
        assertEquals(Route.ASK,parse("打开微信同时帮我叫车").route)
        assertEquals(Route.ASK,parse("请".repeat(250)).route)
    }
    @Test fun budgetAndTimeInScheduledRide() {
        val a=parse("帮我看看明天早上八点从北邮西门去北京南站，三十块钱以内的车，最好快一点")
        assertEquals(Goal.COMPARE_RIDE,a.goal)
        assertEquals("明天",a.spec.day)
        assertEquals("08:00",a.spec.time)
        assertEquals(30,a.spec.budget)
        assertEquals(28,a.options.first().yuan)
    }

    @Test fun crossPlatformCorpus() {
        val suite=JSONArray()
        fun scenario(vararg turns:Pair<String,Goal>) {
            var last:Decision?=null
            val row=JSONArray()
            for((input,goal) in turns) {
                val d=parse(input,last)
                assertEquals(input,goal,d.goal)
                last=d.takeUnless { it.turn==Turn.CLEAR }
                row.put(JSONObject().put("input",input).put("code",d.goal.name).put("route",d.route.label)
                    .put("turn",d.turn.label).put("needs",JSONArray(d.spec.missing)).put("limits",JSONArray(d.spec.limits))
                    .put("fields",JSONArray(d.spec.fields.map { JSONArray(listOf(it.first,it.second)) }))
                    .put("pref",JSONArray(d.spec.preferences)).put("confirm",d.confirmation)
                    .put("chosen",d.options.indexOf(d.chosen)).put("steps",JSONArray(d.steps))
                    .put("rows",JSONArray(d.options.map { JSONArray(listOf(it.name,it.yuan.toString(),it.minutes.toString())) })))
            }
            suite.put(row)
        }
        fun single(goal:Goal,vararg phrases:String) { phrases.forEach { scenario(it to goal) } }
        single(Goal.OPEN_APP,"打开微信","请帮我打开微信！","打开支付宝","打开 B 站","我想刷会抖音","启动高德地图")
        single(Goal.CHAT,"为什么打不开微信","如果打开微信会怎么样","请解释一下人工智能","如何打开微信",
            "每天喝多少水合适","帮我写一段话，不要太长","什么是打车比价","怎么设置闹钟")
        single(Goal.NEGATED,"不要打开微信","别帮我叫车","明天不用叫我了","不想点外卖","禁止进入抖音")
        single(Goal.CLARIFY,"帮我打开微信然后打开地图","打开微信并付款","换成最快的","选第二个","明天25:99叫我","打开高德地图导航到北京西站","帮我打车同时点份牛肉面")
        single(Goal.SET_ALARM,"明天早上七点叫我","明早07:30叫醒我","设置闹钟","明晚七点半叫我")
        single(Goal.WEATHER,"北京明天冷不冷","上海明天的气温","查杭州明天的天气")
        single(Goal.QUERY_RIDE,"打车多少钱","帮我查一下车费","从北邮西门打车去北京南站贵不贵")
        single(Goal.COMPARE_RIDE,ride,"看看从北邮西门去北京南站哪家打车便宜","帮我看看明天早上八点从北邮西门去北京南站，三十块钱以内的车，最好快一点")
        single(Goal.FIND_FOOD,"我想吃牛肉面","找一份三十元以内的牛肉面，最好二十分钟送到","找一份牛肉面，最好十元以内")
        single(Goal.ORDER_FOOD,"帮我点一份黄焖鸡","给我点份奶茶")
        scenario("明天下雨六点半叫我，不下雨七点叫我" to Goal.RAIN_ALARM,"北京" to Goal.RAIN_ALARM,"没雨改成七点半" to Goal.RAIN_ALARM)
        scenario("明早七点叫我" to Goal.SET_ALARM,"不对，改成七点半" to Goal.SET_ALARM,"算了" to Goal.CANCEL,"换成最快的" to Goal.CLARIFY)
        scenario("帮我打辆车" to Goal.BOOK_RIDE,"从北邮西门出发" to Goal.BOOK_RIDE,"去北京南站" to Goal.BOOK_RIDE)
        scenario(ride to Goal.COMPARE_RIDE,"哪个最快？" to Goal.COMPARE_RIDE,"就第二个吧" to Goal.COMPARE_RIDE,
            "算了，去北京西站" to Goal.COMPARE_RIDE,"预算改成十元" to Goal.COMPARE_RIDE,"选第二个" to Goal.CLARIFY)
        scenario("帮我点份外卖" to Goal.ORDER_FOOD,"牛肉面" to Goal.ORDER_FOOD,"预算改成三十元" to Goal.ORDER_FOOD)
        scenario("查明天天气" to Goal.WEATHER,"北京市" to Goal.WEATHER)
        System.getProperty("semantic.report")?.let { path ->
            File(path).apply { parentFile?.mkdirs();writeText(suite.toString()) }
        }
    }
}
