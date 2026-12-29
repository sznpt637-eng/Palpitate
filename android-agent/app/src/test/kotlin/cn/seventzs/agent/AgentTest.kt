package cn.seventzs.agent

import dev.xiaoman.api.*
import java.time.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val conditional = "明天杭州白天有雨就早上六点半叫我，没雨就七点。"
private const val single = "明天杭州有雨就六点半叫我"
private const val day = "2026-12-26"
private fun action(name: String, vararg args: Pair<String,String>) =
    ChatResponse("", listOf(ToolCall("id", name,buildJsonObject { args.forEach { put(it.first,it.second) } }.toString())), "tool_calls")
private fun query(rain: String="06:30", dry: String="07:00") =
    action(WEATHER,"city" to "杭州","date" to day,"rain_alarm" to rain,"no_rain_alarm" to dry)
private fun alarm(time: String, date: String=day) = action(ALARM,"date" to date,"time" to time)
private fun ask(q: String) = action(ASK,"question" to q)
private val open = action(OPEN,"app" to "抖音")

@OptIn(ExperimentalCoroutinesApi::class)
class AgentTest {
    private val clock = ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private var time = clock
    private var forecasts = 0
    private var requests = mutableListOf<ChatRequest>()
    private val alarms = mutableListOf<LocalTime>()
    private var launches = 0
    private var source = Rain.YES
    private var delayModel = 0L
    private var delayWeather = 0L
    private var failWeather = false
    private var installed = true
    private var hasClock = true
    private val replies = ArrayDeque<ChatResponse>()
    private val settings = Settings(token="mock-secret")
    private fun TestScope.agent(vararg steps: ChatResponse, config: Settings = settings): Agent {
        replies.addAll(steps)
        return Agent(this, { config }, {}, { _,_,date,_ ->
            forecasts++
            check(date.toString() == day)
            if (failWeather) throw IOException()
            if (delayWeather>0) withContext(NonCancellable) { delay(delayWeather) }
            Forecast("模拟",when(source) { Rain.YES->"小雨"; Rain.NO->"晴"; Rain.UNKNOWN->"未知" },source)
        }, {
            if (!installed) throw Problem("未找到抖音")
            launches++
        }, {
            if (!hasClock) throw IllegalStateException()
            alarms += it
        }, { time }, { _,r ->
            requests += r
            delay(delayModel)
            replies.removeFirst()
        })
    }

    @Test fun optionalSessionMemoryStaysOutOfDeviceTasks() = runTest {
        val a=agent(ChatResponse("你好小林",finishReason="stop"),ChatResponse("小林",finishReason="stop"),
            open,ChatResponse("不清楚",finishReason="stop"),config=settings.copy(chatMemory=true))
        a.send("我叫小林"); advanceUntilIdle()
        a.send("我叫什么"); advanceUntilIdle()
        assertTrue(requests.last().messages.any { it.text=="我叫小林" })
        a.send("刷抖音"); advanceUntilIdle()
        assertFalse(requests.last().messages.any { "小林" in it.text })
        a.forgetChat()
        a.send("我叫什么"); advanceUntilIdle()
        assertFalse(requests.last().messages.any { "小林" in it.text })
    }
    @Test fun historyIsOffByDefault() = runTest {
        val a=agent(ChatResponse("收到",finishReason="stop"),ChatResponse("好",finishReason="stop"))
        a.send("我叫小林"); advanceUntilIdle()
        a.send("你好"); advanceUntilIdle()
        assertFalse(requests.last().messages.any { "小林" in it.text })
    }
    @Test fun buptCanRespondWithoutInvokingTools() = runTest {
        val a = agent(ChatResponse("42",finishReason="stop"))
        a.send("17+25=?")
        advanceUntilIdle()
        assertEquals("42",a.lines.last().text)
        assertFalse(a.lines.last().error)
        assertTrue(alarms.isEmpty() && launches==0 && forecasts==0)
    }

    @Test fun buptTextCannotReplaceATool() = runTest {
        for (input in listOf(conditional, "明早七点叫我", "刷抖音", "只查杭州明天白天天气")) {
            val a = agent(ChatResponse("好的",finishReason="stop"))
            a.send(input)
            advanceUntilIdle()
            assertTrue(a.lines.last().error)
            assertNull(a.card)
        }
        assertTrue(alarms.isEmpty() && launches==0 && forecasts==0)
    }

    @Test fun buptRejectsTruncatedOrUnverifiedReplies() = runTest {
        for (response in listOf(ChatResponse("42",finishReason="length"),
            ChatResponse("已打开",finishReason="stop"), ChatResponse(" ",finishReason="stop"))) {
            val a = agent(response)
            a.send("你好")
            advanceUntilIdle()
            assertTrue(a.lines.last().error)
        }
    }

    @Test fun singleQueryFinishesWithoutAnotherModelCall() = runTest {
        val a = agent(query("",""))
        a.send("只查杭州明天白天天气")
        advanceUntilIdle()
        assertEquals(1,requests.size)
        assertTrue(a.lines.any { "小雨" in it.text && day in it.text })
        assertFalse(a.lines.any { it.error })
        assertNull(a.card)
    }
    @Test fun adviceShowsAnswerAfterForecast() = runTest {
        val a = agent(query("",""),action(END,"answer" to "建议带伞"))
        a.send("明天杭州天气怎么样，要带伞吗")
        advanceUntilIdle()
        assertEquals("建议带伞",a.lines.last().text)
    }
    @Test fun missingDryTimeDoesNotOverrideRain() = runTest {
        val a = agent(ask("没雨呢？"),query(),alarm("06:30"))
        a.send(single)
        advanceUntilIdle()
        assertTrue(a.asking)
        a.send("七点")
        advanceUntilIdle()
        assertEquals(1,forecasts)
        assertEquals("06:30",a.card?.time.toString())
    }
    @Test fun missingDryTimeCannotSkipWeather() = runTest {
        val a = agent(ask("没雨呢？"),alarm("07:00"))
        a.send(single)
        advanceUntilIdle()
        a.send("七点")
        advanceUntilIdle()
        assertNull(a.card)
    }
    @Test fun midnightKeepsOriginalTarget() = runTest {
        source = Rain.UNKNOWN
        time = clock.withHour(23).withMinute(59)
        val a = agent(query(),alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        time = clock.plusDays(1).withHour(0).withMinute(1)
        a.send("那就七点")
        advanceUntilIdle()
        assertEquals(day,a.card?.date.toString())
    }

    @Test fun editOneBranchWithExistingWeather() = runTest {
        val a = agent(query(),alarm("06:30"),alarm("08:00"))
        a.send(conditional)
        advanceUntilIdle()
        val first = requireNotNull(a.card)
        a.send("有雨改成八点，没雨不变")
        advanceUntilIdle()
        a.accept(first)
        assertTrue(alarms.isEmpty())
        assertEquals("08:00",a.card?.time.toString())
        assertEquals(1,forecasts)
    }
    @Test fun rejectsTodayWhenAlreadyPast() = runTest {
        val a = agent(alarm("07:00"))
        a.send("今天早上七点叫我")
        advanceUntilIdle()
        assertNull(a.card)
    }
    @Test fun fullWeatherResultReachesModel() = runTest {
        val a = agent(query(),alarm("06:30"))
        a.send(conditional)
        advanceUntilIdle()
        assertEquals("06:30",a.card?.time.toString())
        assertTrue("小雨" in requests.last().messages.last().text)
        assertTrue(alarms.isEmpty())
    }

    @Test fun reversedSunnyOrderWorks() = runTest {
        source = Rain.NO
        val a = agent(query("08:00","07:30"),alarm("07:30"))
        a.send("晴天七点半，有雨八点，明早按杭州白天预报叫我")
        advanceUntilIdle()
        assertEquals("07:30",a.card?.time.toString())
    }
    @Test fun reversedRainOrderWorks() = runTest {
        val a = agent(query("08:00","07:30"),alarm("08:00"))
        a.send("晴天七点半，有雨八点，明早按杭州白天预报叫我")
        advanceUntilIdle()
        assertEquals("08:00",a.card?.time.toString())
    }
    @Test fun dryChoosesSeven() = runTest {
        source = Rain.NO
        val a = agent(query(),alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        assertEquals("07:00",a.card?.time.toString())
    }
    @Test fun rejectsWrongTimeAfterWeather() = runTest {
        val a = agent(query(),alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        assertNull(a.card)
        assertTrue(a.lines.last().error)
    }
    @Test fun swappedConditionsBlockedBeforeQuery() = runTest {
        val a = agent(query("07:00","06:30"))
        a.send(conditional)
        advanceUntilIdle()
        assertEquals(0,forecasts)
        assertNull(a.card)
    }
    @Test fun missingWetTimeDoesNotBecomeDirectTime() = runTest {
        source = Rain.NO
        val a = agent(ask("有雨呢？"),query(),alarm("07:00"))
        a.send("明天杭州没雨就七点叫我")
        advanceUntilIdle()
        a.send("六点半")
        advanceUntilIdle()
        assertEquals("07:00",a.card?.time.toString())
    }
    @Test fun singleBranchChangeKeepsOtherBranch() = runTest {
        source = Rain.NO
        val a = agent(query(),alarm("07:00"),alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        a.send("有雨改成八点，没雨不变")
        advanceUntilIdle()
        assertEquals("07:00",a.card?.time.toString())
        assertEquals(1,forecasts)
    }
    @Test fun directEditReplacesAndConsumesOnlyOnce() = runTest {
        val a = agent(alarm("07:00"),alarm("07:30"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        val old = requireNotNull(a.card)
        a.send("七点半")
        a.accept(old)
        advanceUntilIdle()
        val new = requireNotNull(a.card)
        a.accept(old)
        a.accept(new)
        a.accept(new)
        assertEquals(listOf(LocalTime.of(7,30)),alarms)
        assertEquals(0,forecasts)
    }
    @Test fun canceledCardNeverLaunches() = runTest {
        val a = agent(alarm("07:00"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        val c = requireNotNull(a.card)
        a.stop()
        a.accept(c)
        assertTrue(alarms.isEmpty())
    }
    @Test fun expiredCardNeverLaunches() = runTest {
        val a = agent(alarm("07:00"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        time = clock.plusDays(1)
        a.accept(requireNotNull(a.card))
        assertTrue(alarms.isEmpty())
    }
    @Test fun permissionChangeInvalidatesCard() = runTest {
        val a = agent(alarm("07:00"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        val c = requireNotNull(a.card)
        a.save(settings.copy(alarm=false))
        a.accept(c)
        assertTrue(alarms.isEmpty())
    }
    @Test fun clockUnavailableNoSuccess() = runTest {
        hasClock = false
        val a = agent(alarm("07:00"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        a.accept(requireNotNull(a.card))
        assertTrue(a.lines.last().text.contains("无法打开"))
    }
    @Test fun delayedWeatherCannotAffectNewTask() = runTest {
        delayWeather = 1000
        val a = agent(query(),alarm("08:00"))
        a.send(conditional)
        runCurrent()
        assertEquals(1,forecasts)
        a.stop()
        a.send("明早八点叫我")
        advanceUntilIdle()
        assertFalse(a.lines.any { "小雨" in it.text })
        assertEquals("08:00",a.card?.time.toString())
    }
    @Test fun transientFailureRetainsDialogueAndDate() = runTest {
        val a = agent(ask("没雨呢？"),query(),query(),alarm("06:30"))
        a.send(single)
        advanceUntilIdle()
        failWeather = true
        a.send("七点")
        advanceUntilIdle()
        assertTrue(a.canRetry)
        failWeather = false
        a.retryLast()
        advanceUntilIdle()
        assertEquals("06:30",a.card?.time.toString())
        val retryMessages = requests[2].messages
        assertEquals(listOf(single,"七点"),retryMessages.filter { it.role == ChatRole.USER }.map { it.text })
        assertEquals(ChatRole.USER,retryMessages.last().role)
    }

    @Test fun failureAfterWeatherRetryDoesNotFetchTwice() = runTest {
        val a = agent(query(),alarm("07:00"),alarm("06:30"))
        a.send(conditional)
        advanceUntilIdle()
        assertTrue(a.canRetry)
        a.retryLast()
        advanceUntilIdle()
        assertEquals("06:30",a.card?.time.toString())
        assertEquals(1,forecasts)
    }
    @Test fun onlyOneForegroundLaunch() = runTest {
        val a = agent(open)
        a.send("刷抖音")
        a.send("刷抖音")
        advanceUntilIdle()
        assertEquals(1,launches)
    }
    @Test fun noDouyinInstalled() = runTest {
        installed = false
        val a = agent(open)
        a.send("刷抖音")
        advanceUntilIdle()
        assertTrue("未找到抖音" in a.lines.last().text)
        assertEquals(0,launches)
    }
    @Test fun disabledDouyinNoRequest() = runTest {
        val a = agent(config=settings.copy(douyin=false))
        a.send("刷抖音")
        advanceUntilIdle()
        assertEquals(0,launches)
        assertTrue(requests.isEmpty())
    }
    @Test fun unrequestedLaunchAndUnknownToolBlocked() = runTest {
        val a = agent(open,action("other"))
        a.send("你好")
        advanceUntilIdle()
        assertTrue(a.lines.last().error)
        a.send("刷抖音")
        advanceUntilIdle()
        assertTrue(a.lines.last().error)
        assertEquals(0,launches)
    }
    @Test fun maxSixRounds() = runTest {
        val a = agent(*Array(7){ask("请补充信息")})
        repeat(7) { a.send("信息"); advanceUntilIdle() }
        assertEquals(6,requests.size)
        assertTrue("6 轮" in a.lines.last().text)
    }
    @Test fun deadlineStopsAtFifteenSeconds() = runTest {
        val a = agent(open)
        delayModel = 16000
        a.send("刷抖音")
        advanceUntilIdle()
        assertEquals(15000L,testScheduler.currentTime)
        assertTrue("超时" in a.lines.last().text)
        assertEquals(0,launches)
    }
    @Test fun wrongDateIsBlocked() = runTest {
        val a = agent(alarm("07:00"))
        a.send("2026年12月27日早上七点叫我")
        advanceUntilIdle()
        assertNull(a.card)
    }
    @Test fun numericDateWithSpace() = runTest {
        val a = agent(alarm("07:00"))
        a.send("2026-12-26 07:00 叫我")
        advanceUntilIdle()
        assertEquals("07:00",a.card?.time.toString())
    }
    @Test fun directOverrideWhenMissingCondition() = runTest {
        val a = agent(ask("无雨呢？"),alarm("08:00"))
        a.send(single)
        advanceUntilIdle()
        a.send("不管天气，直接定八点")
        advanceUntilIdle()
        assertEquals("08:00",a.card?.time.toString())
        assertEquals(0,forecasts)
    }
    @Test fun secretsNeverSentInPrompt() = runTest {
        val a = agent(action(END,"answer" to "你好"))
        a.send("你好")
        advanceUntilIdle()
        a.send("这是 mock-secret")
        advanceUntilIdle()
        assertEquals(1,requests.size)
        assertTrue(requests.single().messages.none { settings.token in it.text })
        assertTrue(a.lines.none { settings.token in it.text })
    }

    @Test fun staleWeatherNotReusedAfterCityChange() = runTest {
        val a = agent(query(),alarm("06:30"),alarm("06:30"))
        a.send(conditional)
        advanceUntilIdle()
        a.send("改查上海，时间不变")
        advanceUntilIdle()
        assertNull(a.card)
    }
    @Test fun timezoneChangeExpiresCard() = runTest {
        val a = agent(alarm("07:00"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        time = clock.withZoneSameInstant(ZoneId.of("Europe/Paris"))
        a.accept(requireNotNull(a.card))
        assertTrue(alarms.isEmpty())
    }
    @Test fun unknownThenDirectUsesNewTimeWithoutRefetch() = runTest {
        source = Rain.UNKNOWN
        val a = agent(query(),alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        assertTrue(a.asking)
        assertNull(a.card)
        a.send("那就七点")
        advanceUntilIdle()
        assertEquals("07:00",a.card?.time.toString())
        assertEquals(1,forecasts)
    }
    @Test fun explicitDatesSurviveNewYear() = runTest {
        time=clock.withDayOfMonth(31)
        val a = agent(alarm("07:00","2027-01-01"))
        a.send("明早七点叫我")
        advanceUntilIdle()
        assertEquals("2027-01-01",a.card?.date.toString())
    }
    @Test fun closedWeatherNeverSends() = runTest {
        val a=agent(config=settings.copy(weather=false))
        a.send(conditional)
        advanceUntilIdle()
        assertEquals(0,forecasts)
        assertTrue(requests.isEmpty())
    }

    @Test fun cityChangeRequestsNewForecast() = runTest {
        val shanghai = action(WEATHER,"city" to "上海","date" to day,"rain_alarm" to "06:30","no_rain_alarm" to "07:00")
        val a = agent(query(),alarm("06:30"),shanghai,alarm("07:00"))
        a.send(conditional)
        advanceUntilIdle()
        source=Rain.NO
        a.send("改查上海，时间不变")
        advanceUntilIdle()
        assertEquals(2,forecasts)
        assertEquals("07:00",a.card?.time.toString())
        assertTrue("上海" in requireNotNull(a.card).reason)
    }
}
