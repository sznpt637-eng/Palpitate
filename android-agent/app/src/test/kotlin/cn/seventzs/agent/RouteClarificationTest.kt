package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import dev.xiaoman.api.ChatResponse
import dev.xiaoman.api.ToolCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** No sockets, Android intents or live accounts. No model even when the fake is configured. */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteClarificationTest {
    private var modelCalls=0
    private var serviceCalls=0
    private var discoveries=0
    private val endpoint=McpPreset.AMAP.blank().copy(secret="fake-map-password")
    private lateinit var directory:ToolDirectory
    private val fake=object:McpClient {
        override suspend fun discover():List<JsonObject> {
            discoveries++
            return listOf("maps_geo","maps_direction_transit_integrated","maps_weather").map { name ->
                buildJsonObject {
                    put("name",name)
                    put("description","只读查询")
                    put("inputSchema", Json.parseToJsonElement("""{"type":"object",
                        "properties":{"address":{"type":"string"}},"required":["address"]}"""))
                }
            }
        }
        override suspend fun call(name:String,arguments:JsonObject):String {
            serviceCalls++
            error("a map call must require approval")
        }
    }
    private fun TestScope.newAgent(model:Boolean=true):Agent {
        lateinit var a: Agent
        directory=ToolDirectory(ServiceState(),{}, { fake },{ a.onToolsChanged() })
        a=Agent(this, { Settings(token=if(model) "fake-model-password" else "") }, {},
            { _,_,_,_ -> error("no weather") }, { fail() }, { fail() },
            complete={ _, req ->
                modelCalls++
                assertFalse(req.tools.any { it.name.endsWith("maps_weather") })
                assertFalse(req.messages.any { "fake-map-password" in it.text || "fake-model-password" in it.text })
                val alias=req.tools.single {it.name.endsWith("maps_geo")}.name
                ChatResponse("",listOf(ToolCall("offline",alias,"""{"address":"北邮西门"}""")), "tool_calls")
            }, remote=directory)
        return a
    }
    private suspend fun allowTools() {
        directory.add(endpoint)
        directory.state.entries.forEach { directory.grant(it.fingerprint, true) }
    }
    private fun assertOffline(a:Agent) {
        assertEquals(0,modelCalls)
        assertEquals(0,serviceCalls)
        assertNull(a.review)
        assertTrue(a.progress.isEmpty())
        assertNull(a.card)
    }

    @Test fun vagueRequestNeedsBothPointsWithoutAModelOrService()=runTest {
        val a=newAgent(model=false)
        for (phrase in listOf("查地铁路线","帮我查地铁路线","帮我查一下地铁路线","帮我查询地铁路线",
            "查询一下地铁路线","帮我看地铁路线","帮我查看地铁路线","看下地铁路线","规划地铁路线","地铁路线","地铁怎么坐？","坐地铁要多久",
            "查公交路线","查一下路线","帮我规划一下步行路线","骑车多久","开车路线")) {
            a.send(phrase)
            assertTrue(phrase,a.asking && a.hasTask)
            assertTrue(phrase,a.lines.last().text.contains("从哪里") && a.lines.last().text.contains("去哪里"))
            assertNull(a.lines.last().routeRequest)
            a.send("取消")
            assertFalse(a.hasTask)
        }
        assertEquals(0,discoveries)
        assertOffline(a)
    }

    @Test fun twoBarePointsPrepareADraftAndNeverStartRequestsUntilSent()=runTest {
        val a=newAgent()
        allowTools()
        a.send("帮我查地铁路线")
        a.send("北邮西门")
        assertTrue(a.lines.last().text.contains("北邮西门") && a.lines.last().text.contains("去哪里"))
        a.send("北京南站")
        advanceUntilIdle()
        assertFalse(a.hasTask || a.asking)
        assertEquals("从北邮西门到北京南站，坐地铁怎么走？",a.draft)
        assertOffline(a)
        assertEquals(1,discoveries)
        a.send()
        runCurrent()
        assertEquals(1,modelCalls)
        assertEquals("maps_geo",a.review?.tool)
        assertEquals(0,serviceCalls)
        a.stop()
    }

    @Test fun supportsEitherOrderCorrectionsAndPairs()=runTest {
        val a=newAgent()
        a.send("坐地铁要多久")
        a.send("去北京南站")
        assertTrue(a.lines.last().text.contains("北京南站") && a.lines.last().text.contains("从哪里"))
        a.send("终点改成北京西站")
        a.send("从北邮西门出发")
        assertEquals("从北邮西门到北京西站，坐地铁要多久？",a.draft)
        for(pair in listOf("从北邮西门到北京南站", "北邮西门，北京南站", "北邮西门→北京南站",
            "起点是北邮西门，终点是北京南站","我从北邮西门出发，去北京南站",
            "目的地是北京南站，出发地是北邮西门","从北邮西门到北京南站，坐地铁怎么走？",
            "北邮西门坐地铁到北京南站")) {
            a.send("查地铁路线")
            a.send(pair)
            assertEquals(pair,"从北邮西门到北京南站，坐地铁怎么走？",a.draft)
        }
        assertOffline(a)
    }

    @Test fun handlesExplicitSinglePointOnInitialRequest()=runTest {
        val a=newAgent(false)
        a.send("帮我查去北京南站的地铁路线")
        assertTrue(a.asking && a.lines.last().text.contains("北京南站"))
        a.send("北邮西门")
        assertEquals("从北邮西门到北京南站，坐地铁怎么走？",a.draft)
        a.send("从北邮西门出发，查地铁路线")
        assertTrue(a.asking && a.lines.last().text.contains("北邮西门"))
        a.send("目的地北京南站")
        assertEquals("从北邮西门到北京南站，坐地铁怎么走？",a.draft)
        assertOffline(a)
    }

    @Test fun invalidAnswersAndCancellationNeverGuessLocationOrSendSecrets()=runTest {
        val a=newAgent()
        allowTools()
        a.send("帮我查询地铁路线")
        for (v in listOf("好的","当前位置","从这里出发","查地铁路线","我不知道","明天早上八点","fake-map-password","fake-model-password")) {
            a.send(v)
            assertTrue(v, a.asking)
            assertTrue(a.draft.isEmpty())
        }
        assertTrue(a.lines.none { "fake-" in it.text })
        a.send("北邮西门")
        a.send("北邮西门")
        assertTrue(a.asking)
        a.send("不查了")
        assertFalse(a.asking || a.hasTask)
        a.send("地铁路线")
        a.send("去北京南站")
        assertTrue(a.asking)
        assertFalse(a.lines.last().text.contains("北邮西门"))
        a.onToolsChanged()
        assertFalse(a.hasTask)
        assertOffline(a)
    }

    @Test fun changingOriginOrTravelModeNeverSilentlySendsPreviousAnswer()=runTest {
        val a=newAgent()
        allowTools()
        a.send("查地铁路线")
        a.send("起点北邮东门")
        a.send("起点改成北邮西门")
        a.send("改成坐公交")
        a.send("想去北京南站")
        assertEquals("从北邮西门到北京南站，坐公交怎么走？",a.draft)
        assertOffline(a)
    }

    @Test fun currentPositionNeverReplacesARealOriginAndKeepsExplicitDestination()=runTest {
        val a=newAgent()
        allowTools()
        a.send("从这里到北京南站坐地铁要多久")
        assertTrue(a.asking)
        assertTrue(a.lines.last().text.contains("北京南站"))
        assertTrue(a.lines.last().text.contains("不会自动读取定位"))
        a.send("我想从北邮西门出发")
        assertEquals("从北邮西门到北京南站，坐地铁要多久？",a.draft)
        a.send("查地铁路线")
        a.send("从当前位置去北京南站")
        assertTrue(a.asking && a.lines.last().text.contains("北京南站"))
        a.send("别查了")
        assertFalse(a.hasTask)
        assertOffline(a)
    }

    @Test fun unrelatedQuestionsAndExplicitRequestsAreNotIncompleteJourneys() {
        for(q in listOf("介绍北京地铁线路图","什么是地铁路线","不要查地铁路线","地铁的原理",
            "天气怎么样","明天八点叫我","打开地图","请用高德查询北京南站地址",
            "从北邮西门到北京南站，坐地铁要多久？","北京地铁线路图","从学校西门乘地铁到车站要多久？")) {
            assertNull(q,RouteClarification.begin(q))
        }
    }

    @Test fun completeRequestIsNeverRewrittenOrSentWithoutTools()=runTest {
        val a=newAgent(false)
        val question="从北京邮电大学西土城路校区西门到北京南站，坐地铁要多久？"
        a.send(question)
        assertEquals(question,a.lines.last().routeRequest)
        assertFalse(a.asking)
        a.send("查地铁路线")
        a.send("北邮西门")
        a.send("北京南站")
        val complete=a.draft
        assertTrue(complete.contains("北邮西门"))
        a.send()
        assertEquals(complete,a.lines.last().routeRequest)
        assertOffline(a)
    }
}
