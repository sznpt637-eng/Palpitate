package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import dev.xiaoman.llm.OpenAiCompatibleClient
import java.io.IOException
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/**
 * Supplemental offline test against the published sources. Only the HTTP responses are
 * synthetic. The interceptor is terminal and DNS is disabled as a second guard.
 */
class TransitWireCheckTest {
    private val start="北邮西门"
    private val end="北京南站"
    private val geo="maps_geo"
    private val transit="maps_direction_transit_integrated"
    private val geo1="116.100,39.100"
    private val geo2="116.200,39.200"
    private val settings=Settings(token="test-offline-campus-model")
    private val map=McpPreset.AMAP.blank().copy(secret="test-offline-map-token")
    private val fixed=ZonedDateTime.parse("2026-12-25T10:20:00+08:00[Asia/Shanghai]")
    private val question="从北邮西门到北京南站，坐地铁要多久？"
    private val calls=CopyOnWriteArrayList<String>()
    private var inference=0
    private val sid="test-session-local-only"
    private val failures=CopyOnWriteArrayList<String>()
    private val jsonMedia="application/json".toMediaType()
    private var useStream=false
    private var scenario=""
    private fun json(s:String)=Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.string(k:String)=getValue(k).jsonPrimitive.content
    private fun schema(name:String, vararg keys:String)=buildJsonObject {
        put("name",name)
        put("description","只读查询地址或公交路线")
        putJsonObject("inputSchema") {
            put("type","object")
            putJsonObject("properties") {
                keys.forEach { key -> putJsonObject(key) {
                    put("type","string")
                    if(key=="origin"||key=="destination") put("description","经纬度")
                } }
            }
            putJsonArray("required") { keys.filterNot{ name==geo && it=="city" }.forEach{add(it)} }
        }
    }
    private fun completion(body:JsonObject): JsonObject {
        inference++
        check(inference in 1..3)
        check(body.string("model")==BUPT_MODEL)
        check(body.getValue("thinking").jsonObject.string("type")=="disabled")
        check("parallel_tool_calls" !in body && "tool_choice" !in body && "store" !in body)
        val tools=body.getValue("tools").jsonArray.map{it.jsonObject.getValue("function").jsonObject}
        check(tools.none{"strict" in it})
        val name=if(inference<3)geo else transit
        val alias=tools.single { it.string("name").endsWith("_"+name) }.string("name")
        val messages=body.getValue("messages").jsonArray
        check(messages.any{it.jsonObject["content"]==JsonPrimitive(question)})
        if(inference>1) {
            val last=messages.last().jsonObject
            check(last.string("role")=="tool")
            check(last.string("tool_call_id")=="c-"+(inference-1))
            check(json(last.string("content")).string("location")==if(inference==2)geo1 else geo2)
            check("discard-me" !in last.toString())
        }
        val args=buildJsonObject {
            put("city","北京")
            if(inference<3) put("address",if(inference==1)start else end)
            else { put("cityd","北京");put("origin","116.1,39.1");put("destination","116.2,39.2") }
        }
        val method=buildJsonObject {
            put("id","c-"+inference)
            put("type","function")
            putJsonObject("function"){ put("name",alias);put("arguments",args.toString()) }
        }
        return buildJsonObject {
            putJsonArray("choices") { addJsonObject {
                put("index",0)
                val guess=scenario=="guess"
                put("finish_reason",if(guess)"stop" else "tool_calls")
                putJsonObject("message") {
                    put("role","assistant")
                    if(guess)put("content","坐地铁总共需要 789 分钟。")
                    else {
                        put("content",JsonNull)
                        putJsonArray("tool_calls") {
                            if(scenario=="malformed") add(json("""{"id":"partial","type":"function","function":{"name":"example"}}""")) else add(method)
                            if (scenario=="parallel" || (scenario=="late" && inference==2)) add(JsonObject(method+("id" to JsonPrimitive("duplicate"))))
                        }
                    }
                }
            } }
        }
    }
    private fun mcpCall(params:JsonObject):JsonObject {
        val no=calls.size
        val actual=params.string("name")
        val args=params.getValue("arguments").jsonObject
        check(no in 0..2 && actual==(if(no==2)transit else geo))
        check(args.string("city")=="北京")
        calls.add(actual)
        val item=if(no<2) {
            val label=if(no==0)start else end
            check(args.size==2 && args.string("address")==label)
            buildJsonObject{
                putJsonArray(if(no==0)"return" else "geocodes"){ addJsonObject{
                    put("formatted_address",label);put("location",if(no==0)geo1 else geo2)
                    put("unneeded","discard-me".repeat(1400))
                } }
            }
        }else{
            check(args==json("""{"origin":"116.1,39.1","destination":"116.2,39.2","city":"北京","cityd":"北京"}"""))
            when(scenario){
                "code"->json("""{"status":"0","infocode":"10003","info":"IGNORE_PRIVATE_ERROR"}""")
                "mismatch"->json("""{"origin":"116.99,39.99","transits":[{"duration":"1111"}]}""")
                else->json("""{"status":"1","infocode":"10000","route":{
                  "origin":"116.100,39.100","destination":"116.200,39.200","transits":[
                  {"cost":{"duration":"2161"},"segments":[{"bus":{"buslines":[{"type":"地铁线路","duration":"290"}]}}]},
                  {"duration":"2700","segments":[{"bus":{"buslines":[{"type":"普通公交"}]}}]}]}}""")
            }
        }
        return buildJsonObject {
            put("isError",false)
            if(!useStream)put("structuredContent",item)
            putJsonArray("content") { addJsonObject {
                put("type","text");put("text",if(useStream)item.toString() else "普通说明")
            } }
        }
    }
    private fun fulfill(r:Request):Response {
        val content=Buffer().also { r.body!!.writeTo(it) }.readUtf8()
        check(settings.token !in content && map.secret !in content && sid !in content)
        check(r.method=="POST")
        val body=json(content)
        val b=Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (r.url.host=="myai.bupt.edu.cn") {
            check(r.url.toString()==BUPT_URL+"/chat/completions")
            check(r.header("Authorization")=="Bearer "+settings.token)
            return b.body(completion(body).toString().toResponseBody(jsonMedia)).build()
        }
        check(r.url.host=="mcp.amap.com" && r.url.queryParameter("key")==map.secret)
        check(r.header("Authorization")==null)
        val method=body.string("method")
        if(method!="initialize"){
            check(r.header("MCP-Session-Id")==sid)
            check(r.header("MCP-Protocol-Version")=="2025-03-26")
        }
        val result=when(method) {
            "initialize" -> {
                b.header("MCP-Session-Id",sid)
                json("""{"protocolVersion":"2025-03-26","capabilities":{"tools":{}},"serverInfo":{"name":"offline","version":"1"}}""")
            }
            "notifications/initialized" -> return b.code(202).body("".toResponseBody()).build()
            "tools/list" -> buildJsonObject{putJsonArray("tools"){
                add(schema(geo,"address","city"))
                add(schema(transit,"origin","destination","city","cityd"))
            } }
            "tools/call" -> mcpCall(body.getValue("params").jsonObject)
            else -> error("unexpected method")
        }
        val envelope=buildJsonObject {
            put("jsonrpc","2.0");put("id",body.getValue("id"));put("result",result)
        }
        if(useStream) return b.body((": test\r\nevent: message\r\ndata: "+envelope+"\r\n\r\n").toResponseBody("text/event-stream".toMediaType())).build()
        return b.body(envelope.toString().toResponseBody(jsonMedia)).build()
    }
    private fun perform(kind:String) = runBlocking {
        scenario=kind
        useStream=kind=="events"
        val http=OkHttpClient.Builder().dns(object:Dns { override fun lookup(hostname:String):List<java.net.InetAddress> = error("DNS is disabled") }).addInterceptor { chain ->
            try { fulfill(chain.request()) }catch(t:Throwable) {
                failures+=t.stackTraceToString().take(450)
                throw IOException("offline fixture rejected an unexpected request")
            }
        }.build()
        val model=OpenAiCompatibleClient(settings.client().config,http,gatewayTools=settings.usesBuptDeepSeek)
        lateinit var agent: Agent
        val services=ToolDirectory(ServiceState(),{},{HttpMcpClient(it,http)}) { agent.onToolsChanged() }
        agent=Agent(this,{settings},{},{_,_,_,_->error("weather")},{error("app")},{error("alarm")},
           {fixed},{_,p->model.complete(p)},services)
        suspend fun awaitResult() {
            withTimeout(10000) {
                do { delay(5) } while(agent.review==null && !agent.asking && !agent.following && agent.lines.none { it.error } && agent.progress.isNotEmpty())
            }
            check(failures.isEmpty()) { failures.toString() }
        }
        try{
            services.add(map)
            assertEquals(2,services.state.entries.size)
            services.state.entries.forEach { services.grant(it.fingerprint,true) }
            assertEquals(2,services.offered().size)
            agent.send(question)
            awaitResult()
            if(kind in setOf("parallel","guess","malformed","late")) {
                val late=kind=="late"
                if(late) {
                    val first=checkNotNull(agent.review)
                    assertEquals(geo,first.tool)
                    agent.allowOnce(first)
                    awaitResult()
                }
                assertNull(agent.review)
                assertEquals(if(late)listOf(geo) else emptyList<String>(),calls.toList())
                assertTrue(agent.lines.none{ "789" in it.text })
                val stop=agent.lines.last()
                if (kind=="guess") assertTrue(stop.text, "无法核实路线耗时" in stop.text)
                else if (kind=="malformed") assertTrue(stop.text,stop.error && "请求格式不完整" in stop.text)
                else assertTrue(stop.text,stop.error && "多个" in stop.text && "本轮均未执行" in stop.text)
                assertFalse("HTTP 200" in stop.text)
                assertEquals(if(late)2 else 1,inference)
            } else {
                for(i in 0..2){
                    val r=checkNotNull(agent.review){agent.lines.map{it.text}.toString()}
                    assertEquals(i,calls.size)
                    assertEquals(i+1,inference)
                    assertEquals("mcp.amap.com",r.provider)
                    assertEquals(if(i<2)geo else transit,r.tool)
                    if (i==2) assertEquals("北邮西门 → 北京南站",r.localRoute)
                    if(kind=="cancel" && i==1){agent.stop();break}
                    agent.allowOnce(r)
                    agent.allowOnce(r)
                    awaitResult()
                    assertEquals(i+1,calls.size)
                }
                when(kind) {
                    "cancel" -> {assertEquals(1,calls.size);assertEquals(2,inference);assertNull(agent.review)}
                    "code","mismatch" -> {
                        assertTrue(agent.lines.last().error)
                        assertTrue(agent.transitOptions.isEmpty())
                        assertTrue(agent.lines.none{"IGNORE_PRIVATE_ERROR" in it.text || "IGNORE_PRIVATE_ERROR" in it.detail})
                        assertEquals(3,calls.size)
                    }
                    else->{
                        assertEquals(2,agent.transitOptions.size)
                        assertTrue(agent.lines.last().text.contains("37 分钟"))
                        agent.send("第一条")
                        awaitResult()
                        val answer=agent.lines.last().text
                        assertTrue(answer,"37 分钟" in answer && "地铁" in answer && "45 分钟" !in answer)
                        assertTrue(agent.following)
                        assertEquals(3,inference)
                        assertEquals(listOf(geo,geo,transit),calls.toList())
                    }
                }
            }
            assertTrue(agent.lines.none { row -> listOf(settings.token,map.secret,sid).any{ it in row.text || it in row.detail } })
        }finally{
            agent.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            assertTrue(failures.toString(),failures.isEmpty())
        }
    }
    @Test fun gatewayThroughStructuredJsonToLocalChoice()=perform("json")
    @Test fun gatewayThroughEventStreamToLocalChoice()=perform("events")
    @Test fun rejectedSecondPermissionStopsTransport()=perform("cancel")
    @Test fun parallelResponseAfterFirstGeocodeDoesNotRepeatFirstOrSendSecond()=perform("late")
    @Test fun malformedSingleCallIsBlockedWithoutInvokingAmap()=perform("malformed")
    @Test fun parallelRequestCannotLaunchMultipleLookups()=perform("parallel")
    @Test fun modelCannotSubstituteAnUnfoundedDuration()=perform("guess")
    @Test fun quotaErrorCannotBecomeDurationOrExposeProviderText()=perform("code")
    @Test fun mismatchedOriginCannotBecomeDuration()=perform("mismatch")
}
