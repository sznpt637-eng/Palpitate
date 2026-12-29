package cn.seventzs.agent.mcp

import cn.seventzs.agent.Agent
import cn.seventzs.agent.Settings
import cn.seventzs.agent.END
import cn.seventzs.agent.menu
import dev.xiaoman.api.ChatResponse
import dev.xiaoman.api.ToolCall
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RouteAccessTest {
    private val amap = McpPreset.AMAP.blank().copy(secret = "synthetic-credential-for-tests")
    private val exa = McpPreset.EXA.blank()
    private val trip = "从北邮西门到北京南站，坐地铁要多久？"
    private val subway = RouteKind.TRANSIT
    private val transit = "maps_direction_transit_integrated"
    private val car = "maps_direction_driving"
    private val geo = "maps_geo"
    private val server = object : McpClient {
        override suspend fun discover() = definitions
        override suspend fun call(name: String, arguments: JsonObject): String = error("no dispatch")
    }
    private fun tool(name: String, readOnly: Boolean = true) = buildJsonObject {
        put("name", name)
        put("description", "按给定参数查询")
        putJsonObject("annotations") { put("readOnlyHint", readOnly) }
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("input") { put("type", "string") } }
        }
    }
    private var definitions = listOf(tool(geo), tool(car), tool(transit))
    private fun directory(state: ServiceState = ServiceState()) = ToolDirectory(state, {}, { server }) {}
    private fun ToolDirectory.authorize(name: String, grant: Boolean = true) =
        grant(state.entries.single { it.name == name }.fingerprint, grant)

    @Test fun firstUseColdStartDisabledAndNoSessionAreDistinct() = runTest {
        val d = directory()
        assertEquals(RoutePage.SERVICES, d.routeIssue(subway)?.page)
        assertEquals(RoutePage.SERVICES, (null as RemoteTools?).routeIssue(subway)?.page)
        d.add(amap)
        d.authorize(transit)
        assertNull(d.routeIssue(subway))
        val restarted = directory(d.state)
        assertTrue(restarted.offered().isEmpty())
        assertTrue(restarted.routeIssue(subway)!!.message.contains("待刷新"))
        restarted.refresh(amap)
        assertNull(restarted.routeIssue(subway))
        restarted.setEnabled(false)
        assertTrue(restarted.routeIssue(subway)!!.message.contains("停用"))
        assertTrue(restarted.offered().isEmpty())
    }

    @Test fun exaNeverSendsTripToWebSearchEvenWhenGrantedAndMapSaved() = runTest {
        val d = directory()
        d.add(amap)
        d.authorize(transit)
        definitions = listOf(tool("web_search_exa"))
        d.add(exa)
        d.authorize("web_search_exa")
        assertEquals(1, d.offered().size)
        val a = Agent(this, { Settings(token="dummy-model-value") }, {},
            { _,_,_,_ -> error("weather") }, { fail() }, { fail() },
            complete = { _,_ -> error("no model request") }, remote=d)
        a.send(trip)
        assertFalse(a.hasTask)
        assertEquals(trip, a.lines.last().routeRequest)
        assertTrue(a.lines.last().text.contains("Exa"))
        assertEquals(RoutePage.SAVED, a.routeIssue(trip)?.page)
        assertFalse(a.lines.toString().contains(amap.secret))
        assertEquals(exa, d.state.endpoint)
        assertNull(a.review)
        d.forget(amap)
        assertEquals(RoutePage.SERVICES, a.routeIssue(trip)?.page)
    }

    @Test fun transitGrantMustBeLiveAndModeSpecific() = runTest {
        val d = directory()
        d.add(amap)
        d.authorize(car)
        d.authorize(geo)
        assertNull(d.routeIssue(RouteKind.CAR))
        assertTrue(d.routeIssue(subway)!!.message.contains("还没授权公交"))
        d.authorize(transit)
        assertNull(d.routeIssue(subway))
        d.authorize(transit, false)
        assertNotNull(d.routeIssue(subway))
        assertTrue(d.routeIssue(RouteKind.WALK)!!.message.contains("没有识别到"))
    }

    @Test fun namedPlacesNeedLookupForACoordinateOnlyTool() = runTest {
        val params = Json.parseToJsonElement("""
            {"type":"object","required":["origin","destination"],"properties":{
              "origin":{"type":"string","description":"起点经纬度"},
              "destination":{"type":"string","description":"终点坐标"}}}
        """)
        val route = JsonObject(tool(transit) + ("inputSchema" to params))
        val d = directory()
        definitions = listOf(route, tool(geo))
        d.add(amap)
        d.authorize(transit)
        assertEquals("查看地点工具", d.routeIssue(subway, trip)?.action)
        assertNotNull(d.routeIssue(subway, "从116.2,39.8到北京南站坐地铁"))
        assertNull(d.routeIssue(subway, "从116.2,39.8到116.3，39.9坐地铁"))
        d.authorize(geo)
        assertNull(d.routeIssue(subway, trip))
        definitions = listOf(route)
        d.refresh(amap)
        assertTrue(d.routeIssue(subway, trip)!!.message.contains("没有可用的地名查询工具"))
    }

    @Test fun returnedButBlockedDifferentFromAbsent() = runTest {
        val d = directory()
        definitions = listOf(tool(transit, false), tool(car))
        d.add(amap)
        assertTrue(d.routeIssue(subway)!!.message.contains("不可启用"))
        definitions = listOf(tool(geo), tool(car))
        d.refresh(amap)
        assertTrue(d.routeIssue(subway)!!.message.contains("没有识别到"))
    }

    @Test fun arbitraryToolNamesAndLabelsRemainUsableOnCustomServers() = runTest {
        val d = directory()
        definitions = listOf(tool("journey_any_alias"))
        d.add(Endpoint("Exa 网页搜索","https://example.org/custom",Auth.NONE,""))
        assertNotNull(d.routeIssue(subway))
        d.authorize("journey_any_alias")
        assertNull(d.routeIssue(subway))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun mapQueryAfterSwitchWaitsForEveryReadAndUsesOnlyVerifiedTime() = runTest {
        val sent = mutableListOf<String>()
        fun def(name: String, keys: List<String>) = buildJsonObject {
            put("name",name)
            put("description","按指定地点查询")
            putJsonObject("inputSchema") {
                put("type","object")
                putJsonObject("properties") {
                    for (key in keys) putJsonObject(key) {
                        put("type","string")
                        if (key != "address") put("description","经纬度坐标")
                    }
                }
                putJsonArray("required") { keys.forEach { add(it) } }
            }
        }
        val fake = object : McpClient {
            override suspend fun discover() = listOf(def(geo,listOf("address")),def(transit,listOf("origin","destination")))
            override suspend fun call(name: String, arguments: JsonObject): String {
                sent += name
                return when(sent.size) {
                    1 -> """{"location":"116.1,39.1","duration_seconds":60,"mode":"地铁"}"""
                    2 -> """{"location":"116.2,39.2"}"""
                    else -> """{"mode":"地铁","duration_seconds":2461}"""
                }
            }
        }
        val d = ToolDirectory(ServiceState(endpoint=exa, enabled=true, inactive=listOf(amap)), {}, { fake }) {}
        var decisions=0
        fun decision(name: String, args: String) =
            ChatResponse("", listOf(ToolCall("round-" + decisions, name, args)), "tool_calls")
        val a = Agent(this, { Settings(token="synthetic-model-token") }, {},
            { _,_,_,_ -> error("weather") }, { fail() }, { fail() }, remote=d, complete = { _, request ->
                require(request.messages.none { amap.secret in it.text })
                if (decisions < 3) assertTrue(request.tools.none { it.name == "work_back" })
                fun alias(name: String) = d.state.entries.single { it.name == name }.spec.name
                when(++decisions) {
                    1 -> decision(alias(geo), """{"address":"北邮西门"}""")
                    2 -> decision(alias(geo), """{"address":"北京南站"}""")
                    3 -> decision(alias(transit), """{"origin":"116.1,39.1","destination":"116.2,39.2"}""")
                    4 -> decision(END, """{"answer":"地铁42分钟"}""")
                    else -> error("extra round")
                }
            })
        a.send(trip)
        assertEquals(0,decisions)
        d.select(amap)
        assertTrue(d.offered().isEmpty())
        d.authorize(transit)
        a.send(trip)
        assertEquals(0,decisions)
        assertEquals(trip,a.lines.last().routeRequest)
        d.authorize(geo)
        a.send(trip)
        runCurrent()
        for ((i,name) in listOf(geo,geo,transit).withIndex()) {
            val review=requireNotNull(a.review)
            assertEquals("mcp.amap.com",review.provider)
            assertEquals(name,review.tool)
            assertEquals(i,sent.size)
            a.allowOnce(review)
            a.allowOnce(review)
            runCurrent()
        }
        advanceUntilIdle()
        assertEquals(listOf(geo,geo,transit),sent)
        assertTrue(a.following)
        assertTrue("地铁42分钟" in a.lines.last().text)
        assertFalse(amap.secret in a.lines.toString())
        a.stop()
    }

    @Test fun routeMenuDoesNotOfferUnrelatedGrantedToolsOrRevealThemToTheModel() = runTest {
        definitions = listOf(tool("maps_weather"), tool("maps_ip_location"), tool("maps_text_search"),
            tool(geo),tool(car),tool(transit),tool("maps_direction_walking"))
        val d=directory()
        d.add(amap)
        d.state.entries.forEach { d.authorize(it.name) }
        assertEquals(7,d.offered().size)
        val menu=Settings().menu(d,externalTask=true,routeKind=subway)
        val names=d.state.entries.filter { entry -> menu.specs.any { it.name==entry.spec.name } }.map { it.name }
        assertEquals(listOf("maps_text_search",geo,transit),names)
        assertEquals(d.offered(),d.forTask(null))
        d.authorize(transit,false)
        assertNotNull(d.routeIssue(subway))
        assertTrue(d.forTask(subway).none { it.name.endsWith(transit) })
    }

    @Test fun coldStartShowsPendingRecheckNotLostPermissions() {
        val state=ServiceState(endpoint=amap,enabled=true,grants=setOf("old-a","old-b"))
        assertEquals("待刷新 · 2 项待复核",state.statusLabel(0))
        assertEquals("待刷新工具",state.copy(grants=emptySet()).statusLabel(0))
        assertEquals("已停用",state.copy(enabled=false).statusLabel(0))
    }

    @Test fun modeAndPriorityUseExactReadOnlyNames() {
        assertEquals(subway, RouteKind.forInput(trip))
        assertEquals(RouteKind.CAR, RouteKind.forInput("开车从北邮到北京南站要多久"))
        assertEquals(RouteKind.WALK, RouteKind.forInput("步行从北邮到南站"))
        assertEquals(RouteKind.BIKE, RouteKind.forInput("骑车到北京南站"))
        assertEquals(RouteKind.ANY, RouteKind.forInput("地铁还是打车更快"))
        assertEquals(listOf(transit, geo, "maps_text_search", car, "maps_schema_take_taxi"),
            listOf(car, geo, "maps_text_search","maps_schema_take_taxi",transit).sortedBy(subway::priority))
    }
}
