package cn.seventzs.agent

import dev.xiaoman.api.*
import dev.xiaoman.llm.OpenAiCompatibleClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class InterfacesTest {
    private val settings = Settings(token="test-only")
    @Test fun gatewayPresetClearsOtherKeyButKeepsPermissions() {
        val prev = Settings(url=OFFICIAL,model="gpt-4.1-mini",token="test-only",alarm=false)
        val switched = prev.useBupt()
        assertEquals(Settings(alarm=false),switched)
        assertEquals("https://myai.bupt.edu.cn/llm-gw/v1",switched.url)
        assertEquals("deepseek-v4-flash",switched.model)
        assertEquals("",settings.withEndpoint(OFFICIAL).token)
        assertEquals(settings.token, settings.withEndpoint("$BUPT_URL/").token)
        assertEquals("https://", settings.withEndpoint("https://").url)
    }
    @Test fun gatewayRequestUsesCompatibleTools() {
        val request = ChatRequest(listOf(ChatMessage.user("检查连接")), listOf(probeSpec))
        val body = JSONObject(settings.client().buildBody(request,false).toString())
        assertEquals("disabled",body.getJSONObject("thinking").getString("type"))
        assertFalse(body.has("tool_choice") || body.has("parallel_tool_calls") || body.has("store"))
        val fn = body.getJSONArray("tools").getJSONObject(0).getJSONObject("function")
        assertFalse(fn.has("strict"))
        assertEquals("connection_check",fn.getString("name"))
        assertFalse(fn.getJSONObject("parameters").getBoolean("additionalProperties"))
    }
    @Test fun customHostsRetainStrictMode() {
        val request = ChatRequest(listOf(ChatMessage.user("检查连接")), listOf(probeSpec))
        for (url in listOf(OFFICIAL,"$BUPT_URL/other")) {
            val body = JSONObject(settings.withEndpoint(url).client().buildBody(request,false).toString())
            assertFalse(body.has("thinking"))
            assertEquals("required",body.getString("tool_choice"))
            assertFalse(body.getBoolean("store"))
            assertTrue(body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getBoolean("strict"))
        }
    }
    private val date = LocalDate.parse("2026-12-26")
    private fun probe(result: String="ok", extra: String="", reason: String="tool_calls", type: String="function") {
        val message = """{"choices":[{"finish_reason":"$reason","message":{"tool_calls":[{"type":"$type","id":"id","function":{"name":"connection_check","arguments":"{\"result\":\"$result\"}"}}$extra]}}]}"""
        val client = network.newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(message.toResponseBody()).build()
        }.build()
        runBlocking { settings.probe(OpenAiCompatibleClient(settings.client().config,client)) }
    }
    @Test fun correctProbe() = probe()
    @Test fun failedProbe() { assertThrows(Exception::class.java) { probe(result="failed") } }
    @Test fun malformedExtraCall() { assertThrows(Exception::class.java) { probe(extra=",{}") } }
    @Test fun wrongFunctionType() { assertThrows(Exception::class.java) { probe(type="other") } }
    @Test fun wrongFinishReason() { assertThrows(Exception::class.java) { probe(reason="stop") } }
    @Test fun explicitNoRain() { assertEquals(Rain.NO,classify("模拟","没有雨").rain) }
    @Test fun noRainShort() { assertEquals(Rain.NO,classify("模拟","无雨").rain) }
    @Test fun amapUsesCityCode() = runBlocking {
        val forecast = amap("杭州",date,"placeholder") { url,args ->
            if (url.endsWith("district")) JSONObject("""{"status":"1","districts":[{"name":"杭州市","adcode":"330100"}]}""")
            else {
                assertEquals("330100",args["city"])
                JSONObject("""{"status":"1","forecasts":[{"city":"杭州市","adcode":"330100","casts":[{"date":"$date","dayweather":"小雨"}]}]}""")
            }
        }
        assertEquals(Rain.YES,forecast.rain)
    }

    @Test fun amapRejectsMismatchedDay() = runBlocking {
        val data = amap("杭州",date,"mock") { url,_ ->
            if (url.endsWith("district")) JSONObject("""{"status":"1","districts":[{"name":"杭州市","adcode":"330100"}]}""")
            else JSONObject("""{"status":"1","forecasts":[{"city":"杭州","adcode":"330100","casts":[{"date":"2026-12-25","dayweather":"小雨"}]}]}""")
        }
        assertEquals(Rain.UNKNOWN,data.rain)
    }
    @Test fun refusesAmbiguousCity() {
        assertThrows(Problem::class.java) {
            runBlocking { openMeteo("朝阳",date) { _,_ ->
                JSONObject("""{"results":[{"name":"朝阳","latitude":1,"longitude":2},{"name":"朝阳","latitude":3,"longitude":4}]}""")
            } }
        }
    }
    @Test fun amapHandlesHomonyms() {
        assertThrows(Problem::class.java) {
            runBlocking { amap("朝阳",date,"mock") { _,_ ->
                JSONObject("""{"status":"1","districts":[{"name":"朝阳","adcode":"110105"},{"name":"朝阳","adcode":"211300"}]}""")
            } }
        }
    }
    @Test fun rainText() {
        assertEquals(Rain.YES,classify("模拟","多云转阵雨").rain)
        assertEquals(Rain.NO,classify("模拟","晴间多云").rain)
        assertEquals(Rain.UNKNOWN,classify("模拟","可能下雨").rain)
        assertEquals(Rain.UNKNOWN,classify("模拟","").rain)
    }
    @Test fun wrongKeyDoesNotEchoCredential() {
        val client = network.newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body("""{"error":{"message":"invalid key test-only"}}""".toResponseBody()).build()
        }.build()
        val error = assertThrows(LlmException::class.java) {
            runBlocking { settings.probe(OpenAiCompatibleClient(settings.client().config,client)) }
        }
        assertEquals(401,error.statusCode)
        assertTrue("密钥无效" in failure(error))
        assertFalse(settings.token in failure(error))
        assertFalse(settings.token in error.message.orEmpty())
    }
    @Test fun plainTextNeverTriggersOperations() {
        assertThrows(Problem::class.java) { ChatResponse("打开抖音").action(settings.tools()) }
    }
    @Test fun probeBlankRefused() { assertThrows(Problem::class.java) { probe(result="") } }
    @Test fun alarmClockTimeSemantics() {
        val before = date.atTime(6,59)
        val after = date.atTime(7,1)
        val seven = java.time.LocalTime.of(7,0)
        assertEquals(date,nextDate(seven,before))
        assertEquals(date.plusDays(1),nextDate(seven,after))
    }

    @Test fun nightRainNotCounted() = runBlocking {
        val hours = JSONObject().put("time", (0..23).map { date.toString()+"T%02d:00".format(it) })
            .put("is_day",(0..23).map { if(it in 7..17) 1 else 0 })
            .put("weather_code",(0..23).map { if(it in 7..17) 0 else 61 })
        val response = JSONObject().put("hourly",hours)
        assertEquals(Rain.NO,openMeteo("杭州",date){_,_->response}.rain)
        hours.getJSONArray("weather_code").put(11,61)
        assertEquals(Rain.YES,openMeteo("杭州",date){_,_->response}.rain)
        hours.getJSONArray("is_day").put(11,JSONObject.NULL)
        assertEquals(Rain.UNKNOWN,openMeteo("杭州",date){_,_->response}.rain)
    }

    @Test fun checkChatAndToolsAreSeparateAndNoCredentialsInResponse() {
        val reply=object:LlmClient {
            override val config=settings.client().config
            override suspend fun complete(request:ChatRequest)=ChatResponse("您好 test-only",finishReason="stop")
        }
        assertFalse(runBlocking { settings.probeChat(reply) }.contains("test-only"))
        val failure=assertThrows(Problem::class.java) { runBlocking { settings.probe(reply) } }
        assertTrue("仅回复文字" in failure.hint)
        assertFalse(failure.hint.contains("test-only"))
    }


    @Test fun onlyRouteJudgmentsGetTheLongerHttpBudget() {
        for (candidate in listOf(settings, settings.withEndpoint(OFFICIAL))) {
            val ordinary = candidate.client().config
            val route = candidate.client(route = true).config
            assertEquals(15L, ordinary.timeoutSeconds)
            assertEquals(45L, route.timeoutSeconds)
            assertEquals(ordinary.copy(timeoutSeconds=45L), route)
        }
        assertEquals(15_000,network.callTimeoutMillis)
        assertEquals(15_000,network.readTimeoutMillis)
        assertFalse(network.retryOnConnectionFailure)
    }
}
