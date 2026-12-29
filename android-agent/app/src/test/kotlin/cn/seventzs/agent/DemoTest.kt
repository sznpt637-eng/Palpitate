package cn.seventzs.agent

import cn.seventzs.agent.lab.*
import dev.xiaoman.api.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.json.*
import java.io.File

class DemoTest {
    private fun run(scenario:Scenario=Scenario.RIDE,pref:Preference=Preference.LOW,
                    policy:Policy=Policy(),device:DevicePort=DemoDevice()):Executor {
        val run=Executor(Plan(scenario,pref),device)
        repeat(12){ run.advance(policy) }
        assertNotEquals(Phase.RUNNING,run.state.phase)
        return run
    }

    @Test fun comparesTwoAppsUsingNodesAndImage() {
        val result=run().state
        assertEquals(Phase.REVIEW,result.phase)
        assertEquals(listOf(Reader.TREE,Reader.OCR),result.quotes.map{it.reader})
        assertEquals(1860,result.best?.cents)
        assertEquals(10,result.log.size)
        assertEquals(Provider.A,run(pref=Preference.FAST).state.best?.provider)
    }
    @Test fun foodAndMapAreIsolated() {
        assertEquals(1990,run(Scenario.MEAL).state.best?.cents)
        assertEquals(22,run(Scenario.MEAL,Preference.FAST).state.best?.minutes)
        assertEquals(Phase.DONE,run(Scenario.OPEN).state.phase)
    }
    @Test fun plannerUsesAndForgetsOnlyKnownContext() {
        val m=SessionMemory()
        fun parse(s:String)=Planner.parse(s,m,Preference.LOW)
        assertNull(parse("换成最快的"))
        m.remember(parse("找牛肉面")!!)
        assertEquals(Plan(Scenario.MEAL,Preference.FAST),parse("换成最快的"))
        assertNull(parse("帮我支付"))
        m.clear()
        assertNull(parse("换成最快的"))
    }
    @Test fun revokedAccessBlocksBeforeAnyAction() {
        val d=DemoDevice()
        for(p in listOf(Policy(read=false),Policy(actions=false),Policy(denied=setOf(Provider.A)))) {
            val s=run(policy=p,device=d).state
            assertEquals(Phase.BLOCKED,s.phase)
            assertEquals(0,s.cursor)
            assertThrows(IllegalStateException::class.java) { d.capture() }
        }
    }
    @Test fun revokingAnEarlierSourceStopsBeforeAnotherAction() {
        val a=Executor(Plan(Scenario.RIDE, Preference.LOW))
        repeat(6) { a.advance(Policy()) }
        assertEquals(Provider.B,a.state.next?.provider)
        a.advance(Policy(denied=setOf(Provider.A)))
        assertEquals(Phase.BLOCKED,a.state.phase)
        assertEquals(6,a.state.cursor)
        assertNull(a.state.best)
    }
    @Test fun refusesPartialOrStaleResults() {
        for(p in listOf(Policy(images=false),Policy(denied=setOf(Provider.B)))) {
            val result=run(policy=p).state
            assertEquals(Phase.BLOCKED,result.phase)
            assertEquals(1,result.quotes.size)
            assertNull(result.best)
        }
        val d=DemoDevice()
        val wrong=object:DevicePort by d {
            override fun capture()=d.capture().copy(provider=Provider.C)
        }
        assertEquals(Phase.BLOCKED,run(device=wrong).state.phase)
    }
    @Test fun approverChecksIdentityAndCurrentPolicy() {
        val a=run()
        val card=a.state
        a.approve(card.copy(),Policy())
        assertSame(card,a.state)
        a.approve(card,Policy(images=false))
        assertEquals(Phase.BLOCKED,a.state.phase)
        a.approve(card,Policy())
        assertEquals(Phase.BLOCKED,a.state.phase)
        val b=run()
        b.approve(b.state,Policy())
        assertEquals(Phase.CONFIRMED,b.state.phase)
    }
    @Test fun stopIsFinal() {
        val a=Executor(Plan(Scenario.RIDE,Preference.LOW))
        a.advance(Policy())
        a.stop()
        a.advance(Policy())
        assertEquals(1,a.state.cursor)
        assertEquals(Phase.STOPPED,a.state.phase)
    }
    @Test fun handlesPriceGlyphsAndRefusesBrokenPixels() {
        listOf(1,999,1860,12345,67890).forEach {assertEquals(it,PriceOcr.read(PriceOcr.render(it)))}
        assertNull(PriceOcr.read(PriceImage(List(5){"00000000000"})))
        assertNull(PriceOcr.read(PriceImage(emptyList())))
    }
    @Test fun sensitiveSubtreesAndUnknownFieldsAreExcluded() {
        val root=UiNode("page","",children=listOf(UiNode("contact","hidden"),
            UiNode("card","",true,listOf(UiNode("price","123.00"))),UiNode("minutes","7")))
        assertEquals(mapOf("minutes" to "7"),PrivacyFilter.visible(root))
    }
    @Test fun commandsRequireExplicitLaunchAndHandleDuplicates() {
        assertEquals("微信",AppCatalog.target("帮我打开微信"))
        assertEquals("抖音",AppCatalog.target("刷抖音"))
        assertNull(AppCatalog.target("不要打开微信"))
        assertNull(AppCatalog.target("为什么打不开微信"))
        val list=listOf(Entry("地图","one","a"),Entry("地图","two","b"),Entry("微信","com.tencent.mm","wx"))
        assertEquals(2,AppCatalog.matches(list,"地图").size)
        assertEquals("com.tencent.mm",AppCatalog.matches(list,"WeChat").single().pkg)
        assertTrue(AppCatalog.matches(list,"地图并付款").isEmpty())
    }
    @Test fun independentVisionSettingsAndNoCrossHostKey() {
        val s=Settings(token="chat-only",visionToken="vision-only")
        assertEquals("chat-only",s.client().config.apiKey)
        assertEquals("vision-only",Vision.client(s).config.apiKey)
        assertEquals(ModelRole.OPERATOR,Vision.client(s).config.role)
        assertTrue(s.containsKey("my vision-only string"))
        assertEquals("",s.withVisionEndpoint(BUPT_URL).visionToken)
        assertNotNull(s.copy(visionUrl="http://invalid").validate())
        assertFalse(s.toString().contains("vision-only"))
    }
    @Test fun imageProbeHasNoToolsAndRejectsBadPrice() {
        val settings=Settings(visionToken="test")
        var response="18.60"
        val client=object:LlmClient {
            override val config=Vision.client(settings).config
            override suspend fun complete(request:ChatRequest):ChatResponse {
                assertTrue(request.tools.isEmpty())
                assertTrue(request.messages.single().parts.last() is ContentPart.ImagePng)
                return ChatResponse(response,finishReason="stop")
            }
        }
        fun probe()=runBlocking { Vision.probe(settings,byteArrayOf(1,2),client) }
        assertTrue(probe().contains("通过"))
        response="19.00"
        assertThrows(Problem::class.java){probe()}
    }

    @Test fun exportDesktopExamples() {
        val root=JSONObject()
        for(s in Scenario.entries) for(p in Preference.entries) for(mode in listOf("normal","deny","noImage")) {
            val plan=Plan(s,p)
            val policy=Policy(denied=if(mode=="deny") setOf(plan.sources.last()) else emptySet(),images=mode!="noImage")
            val a=Executor(plan)
            val frames=JSONArray()
            fun record() {
                val f=a.state
                frames.put(JSONObject().put("phase",f.phase.name).put("title",f.summary)
                    .put("step",f.cursor).put("log",JSONArray(f.log))
                    .put("winner",f.best?.provider?.label.orEmpty())
                    .put("quotes",JSONArray(f.quotes.map { q -> JSONObject().put("name",q.provider.label)
                        .put("price",q.price).put("time",q.minutes).put("reader",q.reader.label) })))
            }
            record()
            repeat(plan.steps.size) {
                if(a.state.phase==Phase.RUNNING) {a.advance(policy);record()}
            }
            assertNotEquals(Phase.RUNNING,a.state.phase)
            if(a.state.phase==Phase.REVIEW){a.approve(a.state,policy);record()}
            root.put(s.name+"-"+p.name+"-"+mode,JSONObject().put("frames",frames)
                .put("sample",s.sample).put("total",plan.steps.size).put("query",s.query))
        }
        val path=System.getProperty("demo.report") ?: return
        File(path).apply { parentFile?.mkdirs();writeText(root.toString()) }
    }
}
