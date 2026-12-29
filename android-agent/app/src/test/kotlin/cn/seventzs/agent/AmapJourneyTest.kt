package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import dev.xiaoman.api.*
import java.time.ZonedDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Only the model and HTTP boundary are fakes. Includes the four required fields
 * from the live catalog. Coordinates, ground truth and durations are synthetic. */
@OptIn(ExperimentalCoroutinesApi::class)
class AmapJourneyTest {
    private val service = McpPreset.AMAP.blank().copy(secret="fixture-example-credential")
    private val geo = "maps_geo"
    private val transit = "maps_direction_transit_integrated"
    private val trip = "从北邮西门到北京南站，坐地铁要多久？"
    private val start = """{"address":"北邮西门","city":"北京"}"""
    private val end = """{"address":"北京南站","city":"北京"}"""
    private val coordinates = """{"origin":"116.1,39.1","destination":"116.2,39.2","city":"北京","cityd":"北京"}"""
    private val metro = """{"duration":"2461","segments":[{"walking":{"distance":"200","duration":"150"}},
        {"bus":{"buslines":[{"type":"地铁线路","name":"测试线","duration":"2005"}]}}]}"""
    private val bus = """{"duration":"2700","segments":[{"bus":{"buslines":[{"type":"普通公交","name":"12路(甲--地铁北站)"}]}}]}"""
    private val choices = """{"route":{"transits":[$metro,$bus]}}"""
    private lateinit var agent: Agent
    private lateinit var directory: ToolDirectory
    private val prompts = mutableListOf<ChatRequest>()
    private val sent = mutableListOf<String>()
    private var current = ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private var expired = false
    private var extra = ""
    private var again = false
    private var requested = coordinates
    private var first = "116.1,39.1"
    private var answer = "地铁42分钟"

    private fun schema(name: String, vararg keys: String) = buildJsonObject {
        put("name",name)
        put("description","地点与公交路线查询")
        putJsonObject("inputSchema") {
            put("type","object")
            putJsonObject("properties") {
                keys.forEach { key -> putJsonObject(key) {
                    put("type","string")
                    if (key=="origin" || key=="destination") put("description","经纬度坐标")
                } }
            }
            putJsonArray("required") { keys.forEach { add(it) } }
        }
    }

    private suspend fun TestScope.runJourney(result: String, automatic:Boolean=false) {
        val fake = object: McpClient {
            override val needsRefresh get() = expired
            override suspend fun discover() = listOf(
                schema(geo,"address","city"),schema(transit,"origin","destination","city","cityd"))
            override suspend fun call(name:String, arguments:JsonObject):String {
                sent += name
                return when(sent.size) {
                    1 -> """{"location":"$first","extra":"$extra"}"""
                    2 -> """{"location":"116.2,39.2","extra":"$extra"}"""
                    else -> {
                        if (result=="expire") {
                            expired=true
                            throw Problem("高德连接已失效，请刷新。")
                        }
                        result
                    }
                }
            }
        }
        directory=ToolDirectory(ServiceState(), {}, { fake }) { agent.onToolsChanged() }
        agent=Agent(this,{ Settings(token="dummy-model-token") },{},
            { _,_,_,_ -> error("weather") },{fail()},{fail()},{current},
            { _,request ->
                prompts+=request
                fun call(name:String, args:String):ChatResponse {
                    val fn=directory.state.entries.firstOrNull { it.name==name }?.spec?.name ?: name
                    return ChatResponse("",listOf(ToolCall("call-"+prompts.size,fn,args)),"tool_calls")
                }
                when(prompts.size) {
                    1 -> call(geo,start)
                    2 -> if (again) call(geo,"""{"city":"北京","address":"北邮西门"}""") else call(geo,end)
                    3 -> call(transit,requested)
                    else -> call(END,"""{"answer":"$answer"}""")
                }
            },directory)
        directory.add(service)
        directory.state.entries.forEach { directory.grant(it.fingerprint,true) }
        if (automatic) directory.setAutomatic(true,directory.revision)
        agent.send(trip)
        runCurrent()
        if (automatic) {
            advanceUntilIdle()
            assertNull(agent.review)
            return
        }
        for (name in listOf(geo,geo,transit)) {
            val item=agent.review ?: break
            assertEquals(name,item.tool)
            assertEquals("mcp.amap.com",item.provider)
            if(name==transit) {
                assertEquals("北邮西门 → 北京南站",item.localRoute)
                assertFalse(item.arguments.contains("北邮西门") || item.arguments.contains("北京南站"))
            }
            val before=sent.size
            assertEquals(prompts.size-1,before)
            agent.allowOnce(item)
            agent.allowOnce(item)
            runCurrent()
            assertEquals(before+1,sent.size)
        }
        advanceUntilIdle()
    }

    @Test fun chooseAPlanLocallyWithoutSendingAnExtraRequest()=runTest {
        runJourney(choices)
        assertEquals(listOf(geo,geo,transit),sent)
        assertTrue(agent.lines.toString(),agent.asking)
        val prompt=agent.lines.last().text
        assertTrue(prompt, "方案 1" in prompt && "方案 2" in prompt)
        assertTrue(prompt, "42 分钟" in prompt && "45 分钟" in prompt)
        assertEquals(3,prompts.size)
        agent.send("第二条")
        advanceUntilIdle()
        assertTrue(agent.following)
        val display=agent.lines.last().text
        assertTrue(display,"公交" in display && "45 分钟" in display)
        assertFalse("地铁" in display || "42 分钟" in display)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
        assertNull(agent.card)
    }

    @Test fun longButBoundedResultWithSegmentsDoesNotFloodModelOrRequireOneMoreRound()=runTest {
        extra="x".repeat(22100)
        val polyline="y".repeat(29000)
        runJourney("""{"transits":[$metro],"polyline":"$polyline"}""")
        val display=agent.lines.last().text
        assertTrue(display, agent.following && "地铁" in display && "42 分钟" in display)
        assertTrue(display,"步行" in display && "mcp.amap.com" in display)
        assertEquals(3,prompts.size)
        assertTrue(prompts.all { p -> p.messages.sumOf { it.text.length } < 12000 })
        assertFalse(agent.lines.any { polyline in it.text || extra in it.detail })
    }

    @Test fun onlyExplicitModesFromTheChosenTransitCount()=runTest {
        runJourney("""{"transits":[$bus]}""")
        val display=agent.lines.last().text
        assertTrue(display, agent.following && "公交" in display && "45 分钟" in display)
        assertFalse("地铁" in display)
        assertEquals(3,prompts.size)
    }

    @Test fun invalidAndExpiredSelectionStayLocal()=runTest {
        runJourney(choices)
        agent.send("99")
        advanceUntilIdle()
        assertEquals(3,prompts.size)
        assertTrue(agent.asking)
        current=current.plusMinutes(15)
        agent.send("选第一条")
        advanceUntilIdle()
        assertTrue("过期" in agent.lines.last().text)
        assertFalse(agent.hasTask)
        assertNull(agent.card)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }

    @Test fun previousChoiceCannotApplyAfterCancelOrASecondClick()=runTest {
        runJourney(choices)
        val old=agent.transitOptions.first()
        val other=agent.transitOptions.last()
        agent.chooseTransit(old)
        val lines=agent.lines.toList()
        agent.chooseTransit(other)
        agent.chooseTransit(old)
        assertEquals(lines,agent.lines.toList())
        assertTrue("42 分钟" in agent.lines.last().text)
        agent.stop()
        agent.chooseTransit(old)
        assertFalse(agent.hasTask)
        assertEquals(3,sent.size)
        assertEquals(3,prompts.size)
    }

    @Test fun selectedDurationReachesWorkBackWithoutUnselectedBranches()=runTest {
        runJourney(choices)
        agent.send("选第一条")
        answer="地铁42分钟"
        agent.send("就坐地铁，洗漱要二十分钟，几点起")
        advanceUntilIdle()
        val last=prompts.last()
        assertTrue(last.tools.any { it.name=="work_back" })
        assertTrue(last.messages.any { "42 分钟" in it.text })
        assertTrue(last.messages.none { "45 分钟" in it.text || "2700" in it.text || "buslines" in it.text })
        assertEquals(3,sent.size)
        assertTrue(agent.following)
    }

    @Test fun revokeBeforeSelectionClearsTripAndEvidence()=runTest {
        runJourney(choices)
        directory.setEnabled(false)
        assertFalse(agent.hasTask)
        assertNull(agent.card)
        assertTrue(agent.lines.none { it.detail.isNotEmpty() })
        assertEquals(3,prompts.size)
    }

    @Test fun providerFailureCannotBecomeAnItineraryOrLeakTheMessage()=runTest {
        runJourney("""{"status":"0","infocode":"10001","info":"UNSAFE_ECHO","transits":[$metro]}""")
        assertTrue(agent.lines.last().error)
        assertTrue("高德" in agent.lines.last().text)
        assertFalse(agent.lines.any { "UNSAFE_ECHO" in it.detail || "UNSAFE_ECHO" in it.text })
        assertEquals(3,prompts.size)
        assertNull(agent.card)
    }

    @Test fun sessionExpiryOffersTheOriginalQuestionButNeverResendsIt()=runTest {
        runJourney("expire")
        assertFalse(agent.canRetry)
        assertEquals(trip,agent.lines.last().routeRequest)
        assertTrue("刷新" in agent.lines.last().text)
        assertTrue(agent.lines.none { it.detail.isNotEmpty() })
        assertEquals(3,prompts.size)
        assertEquals("",agent.draft)
    }

    @Test fun duplicateAddressRequestInOneTurnDoesNotAskTwice()=runTest {
        again=true
        runJourney(choices)
        assertEquals(listOf(geo),sent)
        assertNull(agent.review)
        assertTrue("重复" in agent.lines.last().text)
    }

    @Test fun neverUseTimeFromAnUnrequestedCoordinate()=runTest {
        runJourney("""{"origin":"116.4,39.4","destination":"116.2,39.2","transits":[$metro]}""")
        assertFalse(agent.following)
        assertTrue("起终点" in agent.lines.last().text || "坐标" in agent.lines.last().text)
        assertNull(agent.card)
        assertEquals(3,prompts.size)
    }

    @Test fun unverifiedModelCoordinatesAreStoppedBeforeReview()=runTest {
        requested=coordinates.replace("116.1,39.1","115.1,38.7")
        runJourney(choices)
        assertEquals(listOf(geo,geo),sent)
        assertTrue("坐标" in agent.lines.last().text)
        assertNull(agent.review)
        assertFalse(agent.following)
    }

    @Test fun askingWhatPlanOneIsStaysLocalAfterSelection()=runTest {
        runJourney(choices)
        agent.send("选方案 1")
        agent.send("方案一具体是什么呢")
        advanceUntilIdle()
        assertEquals("追问编号不应再请求模型",3,prompts.size)
        assertEquals(3,sent.size)
        assertNull(agent.review)
        assertTrue(agent.following)
        val shown=agent.lines.last().text
        assertTrue(shown,"方案 1" in shown && "42 分钟" in shown && "地铁" in shown)
        assertFalse("45 分钟" in shown)
    }

    @Test fun compareAndInspectAlternateWithoutChangingSelectedDuration()=runTest {
        runJourney(choices)
        agent.send("第二条")
        agent.send("哪个方案最快？")
        advanceUntilIdle()
        assertTrue(agent.lines.last().text, "42 分钟" in agent.lines.last().text)
        agent.send("方案1怎么走")
        advanceUntilIdle()
        assertTrue("42 分钟" in agent.lines.last().text)
        agent.beginTiming()
        assertEquals(45,agent.timingReview?.fact?.minutes)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }

    @Test fun selectingAnotherPlanDoesNotStartAnotherGeocode()=runTest {
        runJourney(choices)
        agent.send("第二条")
        agent.send("改选方案一")
        advanceUntilIdle()
        assertEquals(3,prompts.size)
        assertTrue("42 分钟" in agent.lines.last().text)
        agent.beginTiming()
        assertEquals(42,agent.timingReview?.fact?.minutes)
        assertEquals(3,sent.size)
    }

    @Test fun showPlanDetailsBeforeChoosingWithoutImplicitSelection()=runTest {
        runJourney(choices)
        agent.send("方案二具体是什么呢")
        advanceUntilIdle()
        assertTrue(agent.lines.last().text, "45 分钟" in agent.lines.last().text)
        assertEquals(2,agent.transitOptions.size)
        assertFalse(agent.canPlanTimes)
        agent.send("方案一")
        assertTrue("42 分钟" in agent.lines.last().text)
        assertEquals(3,prompts.size)
    }

    @Test fun unknownModesDoNotTurnIntoMetroInstructions()=runTest {
        val plans=listOf(65,72,62,70,74).joinToString(",") { """{"duration_minutes":$it}""" }
        runJourney("""{"transits":[$plans]}""")
        agent.send("第一条")
        agent.send("方案一具体是什么呢")
        advanceUntilIdle()
        assertEquals(3,prompts.size)
        val result=agent.lines.last().text
        assertTrue(result, "65 分钟" in result && "线路" in result && "方式待核对" in result)
        agent.send("哪个最快")
        advanceUntilIdle()
        assertTrue("方案 3" in agent.lines.last().text && "62 分钟" in agent.lines.last().text)
        assertEquals(3,sent.size)
        assertNull(agent.review)
    }

    @Test fun expiredPlanDetailDoesNotRestartTheQuery()=runTest {
        runJourney(choices)
        agent.send("第二条")
        current=current.plusMinutes(15)
        agent.send("方案一具体是什么呢")
        advanceUntilIdle()
        assertTrue("过期" in agent.lines.last().text)
        assertEquals(3,prompts.size)
        assertNull(agent.review)
        assertFalse(agent.hasTask)
    }

    @Test fun previewAndDismissDoNotSwitchOrForwardAnotherPlan()=runTest {
        runJourney(choices)
        val opts=agent.transitOptions
        agent.openTransitDetails(opts[1])
        val preview=requireNotNull(agent.detailsPage)
        assertNull(preview.memory.current)
        agent.dismissTransitDetails(preview)
        assertEquals(2,agent.transitOptions.size)
        agent.chooseTransit(opts[0])
        agent.openTransitDetails()
        val reading=requireNotNull(agent.detailsPage)
        assertSame(opts[0],reading.memory.current)
        agent.selectFromPage(preview,opts[1])
        assertSame(reading,agent.detailsPage)
        agent.dismissTransitDetails(reading)
        agent.send("方案2怎么走？")
        assertTrue(agent.lines.last().text.contains("45 分钟"))
        assertEquals(3,prompts.size)
        agent.send("就坐地铁，洗漱要二十分钟，几点起")
        runCurrent()
        val recent=prompts.last().messages
        assertTrue(recent.any { "42 分钟" in it.text })
        assertFalse(recent.any { "45 分钟" in it.text || "12路" in it.text || "方案2怎么走" in it.text })
        assertEquals(3,sent.size)
    }
    @Test fun oldPageCannotBeUsedAfterRevocationOrPlanExpiry()=runTest {
        runJourney(choices)
        val options=agent.transitOptions
        agent.openTransitDetails(options[0])
        val old=requireNotNull(agent.detailsPage)
        current=current.plusMinutes(15)
        agent.selectFromPage(old,options[1])
        assertNull(agent.detailsPage)
        assertFalse(agent.hasTask)
        assertTrue("过期" in agent.lines.last().text)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }
    @Test fun disableCancelsOptionsAndRemovesLocallyRenderedStationNames()=runTest {
        val detail="""{"duration":"2461","segments":[{"bus":{"buslines":[{"name":"地铁16号线",
          "departure_stop":{"name":"演示起点"},"arrival_stop":{"name":"演示终点"}}]}}]}"""
        runJourney("""{"transits":[$detail,$bus]}""")
        agent.send("选第一条")
        agent.send("方案一具体是什么呢")
        assertTrue("演示起点" in agent.lines.last().text)
        agent.openTransitDetails()
        val page=requireNotNull(agent.detailsPage)
        directory.setEnabled(false)
        assertNull(agent.detailsPage)
        agent.selectFromPage(page,page.memory.options.last())
        assertFalse(agent.hasTask)
        assertFalse(agent.lines.any { "演示起点" in it.text || "演示起点" in it.detail })
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }
    @Test fun replacingSelectedPlanInvalidatesAPreparedAlarm()=runTest {
        runJourney(choices)
        agent.send("第一条")
        agent.beginTiming()
        assertNull(agent.confirmTiming(requireNotNull(agent.timingReview),"2026-12-26","09:00","15","20"))
        agent.send("帮我设上")
        val old=requireNotNull(agent.card)
        agent.send("改用方案二")
        agent.accept(old)
        assertNull(agent.card)
        assertFalse(agent.hasSuggestion)
        agent.beginTiming()
        assertEquals(45,agent.timingReview?.fact?.minutes)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }
    @Test fun contextAndModelContainOnlyTheNewSelectionAfterReplacingIt()=runTest {
        runJourney(choices)
        agent.send("第二条")
        agent.send("改选方案一")
        agent.send("就坐地铁，洗漱要二十分钟，几点起")
        advanceUntilIdle()
        val messages=prompts.last().messages
        assertTrue(messages.any { "42 分钟" in it.text })
        assertTrue(messages.none { "45 分钟" in it.text || "选方案 2" in it.text })
        assertEquals(3,sent.size)
    }
    @Test fun routeChoiceCannotBeChangedByATransactionOrAmbiguousText()=runTest {
        runJourney(choices)
        agent.send("第一条")
        for(text in listOf("方案二是怎么走的啊？","第二条具体换乘","方案一和方案二比哪个更快",
            "方案9具体是什么呢","方案二有地铁吗","选第二条吗","不是第二条")) {
            agent.send(text)
            advanceUntilIdle()
            assertEquals(text,3,prompts.size)
            agent.beginTiming()
            val review=requireNotNull(agent.timingReview){text}
            assertEquals(text,42,review.fact.minutes)
            agent.dismissTiming(review)
        }
        agent.send("方案一帮我付款")
        assertTrue("付款" in agent.lines.last().text)
        assertFalse(agent.hasTask)
        assertEquals(3,prompts.size)
    }
    @Test fun directTimeAndDestinationChangesDoNotPretendToBeDetails() {
        for(text in listOf("改去东站","改坐公交","我想从北邮西门到西站，要多久","明天九点的车要提前半小时，几点起床？",
            "就坐地铁，洗漱要二十分钟，几点起","帮我设上","提前半小时到","换个方向","重新查方案一")) {
            assertNull(text,TransitQuestions.parse(text))
        }
        assertEquals(TransitKind.SHOW,TransitQuestions.parse("方案一具体是什么呢")?.kind)
        assertEquals(TransitKind.FAST,TransitQuestions.parse("哪个耗时最短？")?.kind)
        assertEquals(TransitKind.PICK,TransitQuestions.parse("改选第二条")?.kind)
    }


    @Test fun previewsAndQuestionsAreNotRequestsToSwitch()=runTest {
        runJourney(choices)
        agent.send("第一条")
        for(text in listOf("看方案二","看 2","方案二？","方案二怎么样","选第二条吗","方案二是地铁吗","换成方案2？","第二条呢")) {
            agent.send(text)
            advanceUntilIdle()
            assertTrue(text+" "+agent.lines.last().text,"45 分钟" in agent.lines.last().text)
            assertEquals(text,3,prompts.size)
            agent.beginTiming()
            val review=requireNotNull(agent.timingReview){text}
            assertEquals(text,42,review.fact.minutes)
            agent.dismissTiming(review)
        }
        assertEquals(3,sent.size)
    }
    @Test fun aNewDestinationOrUnrelatedTopicDoesNotCompareOldTripOptions() {
        for(text in listOf("去机场最快的路线","到西站最快要多久","去天安门坐哪条地铁","换成打车哪个快",
            "改成地铁有什么方案","坐公交从天安门到北京南站最快多久","北京哪个地铁站最大","哪个手机最快",
            "有什么好看的地铁电影","比较一下两台电脑","哪个算法最省时间","去深圳有什么方案","把终点换成西站看方案一")) {
            assertNull(text,TransitQuestions.parse(text))
        }
    }
    @Test fun compareTwoNamedPlansNotTheFastestOfEveryOption()=runTest {
        val plans=listOf(65,72,62,70,74).joinToString(",") { """{"duration_minutes":$it}""" }
        runJourney("""{"transits":[$plans]}""")
        agent.send("选第一条")
        for(text in listOf("方案1和2哪个快","对比一下方案一和方案二","第一个跟第二个差多少分钟","比较方案1、2")) {
            agent.send(text)
            advanceUntilIdle()
            val result=agent.lines.last().text
            assertTrue(text+" / "+result,"65 分钟" in result && "72 分钟" in result && "7 分钟" in result)
            assertFalse(text,"62 分钟" in result)
        }
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }
    @Test fun numberedTimingQuestionMustNotResetTheTripOrChangeChoice()=runTest {
        runJourney(choices)
        agent.send("选第一条")
        agent.send("按方案二我几点出门？")
        advanceUntilIdle()
        assertNull(agent.timingReview)
        assertTrue(agent.lines.last().text,"改选" in agent.lines.last().text)
        assertEquals(3,prompts.size)
        agent.send("如果按方案一，明天九点到，我应该几点起床？")
        advanceUntilIdle()
        val time=requireNotNull(agent.timingReview)
        assertEquals(42,time.fact.minutes)
        assertEquals("09:00",time.proposed.clock.toString())
        assertEquals("2026-12-26",time.proposed.date.toString())
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }
    @Test fun localDetailsAndModeQuestionsWorkWithoutANumber()=runTest {
        runJourney(choices)
        agent.send("选第一条")
        for(text in listOf("详细说说","这条路线具体怎么走？","具体是怎样的","怎么换乘","地铁坐几号线",
            "坐哪条地铁","地铁在哪一站下车","能详细说说吗","上车站是哪里","怎么坐车","具体路线呢","怎么去呀")) {
            agent.send(text)
            advanceUntilIdle()
            assertEquals(text,3,prompts.size)
            assertTrue(text+" / "+agent.lines.last().text,"42 分钟" in agent.lines.last().text && "未重新查询" in agent.lines.last().text)
        }
        assertEquals(3,sent.size)
    }


    @Test fun fiveDisplayedTotalsReplayAsOneLocalConversation()=runTest {
        // Only the displayed totals were observed, not the original map response.
        val durations=listOf(65,72,62,70,74)
        val plans=durations.joinToString(",") { """{"duration_minutes":$it}""" }
        runJourney("""{"transits":[$plans]}""")
        val options=agent.transitOptions
        suspend fun follow(input:String, selected:Int, vararg expected:String) {
            val promptCount=prompts.size
            val callCount=sent.size
            agent.send(input)
            advanceUntilIdle()
            val text=agent.lines.last().text
            assertEquals(input,3,prompts.size)
            assertEquals(input,3,sent.size)
            assertNull(agent.review)
            for(part in expected) assertTrue(input+" / "+text,part in text)
            if (selected==0) {
                assertEquals(options,agent.transitOptions)
                assertFalse(agent.canPlanTimes)
            } else {
                agent.openTransitDetails()
                val page=requireNotNull(agent.detailsPage){input}
                assertSame(input,options[selected-1],page.memory.current)
                assertEquals(durations[selected-1],page.initial.fact.minutes)
                agent.dismissTransitDetails(page)
            }
            println("TRANSIT_LOCAL "+buildJsonObject {
                put("input",input); put("answer",text); put("selection",selected)
                put("addedModel",prompts.size-promptCount); put("addedTools",sent.size-callCount)
            })
        }
        follow("方案一怎么走？",0,"65 分钟","尚未选择")
        follow("选方案一",1,"65 分钟")
        follow("方案一具体是什么呢",1,"65 分钟","方式待核对","无法确认是否含地铁")
        follow("看方案二",1,"72 分钟","仍按方案 1")
        follow("哪个方案最快？",1,"方案 3","62 分钟")
        follow("方案1和2哪个快",1,"相差 7 分钟")
        follow("比较方案1，3",1,"相差 3 分钟")
        follow("这几个方案有地铁吗？",1,"无法","地铁")
        follow("哪条地铁最快？",1,"无法","地铁")
        follow("第五条呢",1,"74 分钟")
        follow("方案六",1,"没有方案 6")
        follow("改选第三条",3,"62 分钟")
        follow("详细说说",3,"62 分钟")
        follow("方案一？",3,"65 分钟","仍按方案 3")
        follow("倒推方案一的起床时间",3,"请先改选方案 1")
        follow("改用方案一",1,"65 分钟")
    }
    @Test fun routeModeFilteringExcludesUnknownAndTiesAreExplicit()=runTest {
        runJourney("""{"transits":[$metro,$bus,{"duration_minutes":42},{"duration_minutes":32}]}""")
        agent.send("选第三条")
        for((text,expected) in listOf("哪些是地铁" to 42, "地铁哪个最快" to 42,
            "公交哪个最快" to 45, "有地铁吗" to 42, "有公交吗" to 45)) {
            agent.send(text)
            advanceUntilIdle()
            val answer=agent.lines.last().text
            assertTrue(text+" / "+answer,expected.toString()+" 分钟" in answer)
            assertFalse(answer,"32 分钟" in answer)
            assertTrue(answer,"仍按方案 3" in answer)
        }
        agent.send("比较方案一和三")
        assertTrue("并列最短" in agent.lines.last().text)
        assertEquals(3,prompts.size)
        assertEquals(3,sent.size)
    }


    @Test fun automaticModeBlocksReversedGeocodesBeforeSendingTheRoute()=runTest {
        requested="""{"origin":"116.2,39.2","destination":"116.1,39.1","city":"北京","cityd":"北京"}"""
        runJourney(choices,automatic=true)
        assertEquals(listOf(geo,geo),sent)
        assertTrue("方向" in agent.lines.last().text)
        assertTrue(agent.transitOptions.isEmpty())
        assertNull(agent.review)
    }

    @Test fun automaticModeRejectsCoordinatesTheServiceNeverReturned()=runTest {
        requested=coordinates.replace("116.1,39.1","115.1,38.7")
        runJourney(choices,automatic=true)
        assertEquals(listOf(geo,geo),sent)
        assertTrue("坐标" in agent.lines.last().text)
        assertTrue(agent.transitOptions.isEmpty())
        assertNull(agent.review)
    }

    @Test fun automaticModeDoesNotAcceptAPlanForOtherCoordinates()=runTest {
        runJourney("""{"origin":"116.4,39.4","destination":"116.2,39.2","transits":[$metro]}""",automatic=true)
        assertEquals(listOf(geo,geo,transit),sent)
        assertTrue("起终点" in agent.lines.last().text || "坐标" in agent.lines.last().text)
        assertTrue(agent.transitOptions.isEmpty())
        assertFalse(agent.following)
        assertNull(agent.card)
    }
}
