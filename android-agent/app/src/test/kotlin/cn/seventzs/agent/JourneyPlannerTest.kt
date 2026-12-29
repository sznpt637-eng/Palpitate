package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import dev.xiaoman.api.*
import java.io.IOException
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** All locations and times are synthetic. No network, handset, clipboard or live account. */
@OptIn(ExperimentalCoroutinesApi::class)
class JourneyPlannerTest {
    private val origin="北门"
    private val destination="南站"
    private val trip="从北门到南站坐地铁要多久？"
    private val timing="我明天上午九点要到，洗漱需要二十分钟，提前十五分钟到，我应该几点起床？"
    private val combined="从北门到南站坐地铁，明天上午九点的车，提前十五分钟到，准备二十分钟，应该几点起床？"
    private val place="maps_geo"
    private val route="maps_direction_transit_integrated"
    private val first="""{"address":"北门","city":"测试市"}"""
    private val second="""{"address":"南站","city":"测试市"}"""
    private val direction="""{"city":"测试市","cityd":"测试市","origin":"101.5,21.3","destination":"102.2,21.1"}"""
    private val train="""{"duration":"2880","segments":[{"bus":{"buslines":[{"type":"地铁线路"}]}}]}"""
    private val bus="""{"duration":"3600","segments":[{"bus":{"buslines":[{"type":"普通公交"}]}}]}"""
    private var paths="""{"transits":[$train]}"""
    private lateinit var a:Agent
    private lateinit var d:ToolDirectory
    private val alarms=mutableListOf<LocalTime>()
    private val received=mutableListOf<String>()
    private val model=mutableListOf<ChatRequest>()
    private var clock=ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private var failAt=-1
    private var repeatFirst=false
    private var contextChanged=false
    private val modelDelays=mutableMapOf<Int,Long>()
    private var plannedStage=0
    private fun spec(name:String,vararg fields:String)=buildJsonObject {
        put("name",name)
        put("description","查询地点或公交路线")
        putJsonObject("inputSchema") {
            put("type","object")
            putJsonObject("properties") {
                fields.forEach { f->putJsonObject(f){put("type","string")} }
            }
            putJsonArray("required") {fields.forEach{add(it)}}
        }
    }
    private suspend fun TestScope.open(input:String=trip, automatic:Boolean=false, manualRoute:Boolean=false) {
        val service=object:McpClient {
            override suspend fun discover()=listOf(spec(place,"address","city"),spec(route,"origin","destination","city","cityd"))
            override suspend fun call(name:String,arguments:JsonObject):String {
                val address=arguments["address"]?.jsonPrimitive?.content
                received+=address ?: name
                if (received.size==failAt) throw IOException("simulated offline")
                return when(address){
                    origin -> """{"location":"101.5,21.3"}"""
                    destination -> """{"location":"102.2,21.1"}"""
                    else -> paths
                }
            }
        }
        d=ToolDirectory(ServiceState(), {},{service}) { a.onToolsChanged() }
        a=Agent(this,{Settings(token="model-fixture-only")},{},{_,_,_,_->error("unexpected weather")},
            {fail("app")},{alarms+=it},{clock},{_,request->
                model+=request
                val attempt=model.size
                if (attempt==1) plannedStage=0
                modelDelays[attempt]?.let { kotlinx.coroutines.delay(it) }
                val id=++plannedStage
                val (tool,args)=when {
                    repeatFirst -> place to first
                    contextChanged -> place to """{"address":"西站","city":"测试市"}"""
                    id==1 -> place to first
                    id==2 -> place to second
                    id==3 -> route to direction
                    else -> END to """{"answer":"等待补充"}"""
                }
                val name=d.state.entries.firstOrNull { it.name==tool }?.spec?.name ?: tool
                ChatResponse("",listOf(ToolCall("id-$id",name,args)),"tool_calls")
            },d)
        d.add(McpPreset.AMAP.blank().copy(secret="map-fixture-only"))
        d.state.entries.filterNot { manualRoute && it.name==route }.forEach { d.grant(it.fingerprint,true) }
        if (automatic) d.setAutomatic(true,d.revision)
        if (manualRoute) d.grant(d.state.entries.single { it.name==route }.fingerprint,true)
        a.send(input)
        runCurrent()
    }
    private fun TestScope.allow(){
        val review = requireNotNull(a.review) { a.lines.toString() }
        a.allowOnce(review)
        a.allowOnce(review)
        runCurrent()
    }
    private suspend fun TestScope.tripDone(input:String=trip) {
        open(input)
        repeat(3){allow()}
        assertEquals(listOf(origin,destination,route),received)
        assertEquals(3,model.size)
    }
    @Test fun timedTripContinuesAfterChoiceWithoutNetwork()=runTest {
        paths="""{"transits":[$bus,$train]}"""
        tripDone(combined)
        assertEquals(2,a.transitOptions.size)
        assertNull(a.card)
        a.send("第二条")
        runCurrent()
        assertTrue(a.lines.toString(),a.lines.any { "倒推" in it.text && "48 分钟" in it.text })
        assertNull(a.card)
        assertEquals(3,model.size)
        assertEquals(3,received.size)
    }
    @Test fun addingArrivalTimeDoesNotThrowAwayAJustVerifiedJourney()=runTest {
        tripDone()
        a.send(timing)
        runCurrent()
        assertEquals("本地倒推不应重发问题",3,model.size)
        assertEquals(3,received.size)
        assertNull(a.card)
    }
    @Test fun transportRetryShowsOnlyTheFailedRequestForFreshConsent()=runTest {
        failAt=2
        open()
        allow()
        val secondCard=a.review!!
        allow()
        assertTrue(a.canRetry)
        assertNull(a.review)
        a.retryLast()
        runCurrent()
        assertEquals("重试时不应再次调用模型",2,model.size)
        assertEquals(listOf(origin,destination),received)
        assertNotSame(secondCard,a.review)
        assertEquals(secondCard.arguments,a.review?.arguments)
        a.allowOnce(secondCard)
        runCurrent()
        assertEquals(listOf(origin,destination),received)
        allow()
        allow()
        assertEquals(listOf(origin,destination,destination,route),received)
        assertEquals(3,model.size)
        assertTrue(a.following)
    }
    @Test fun retryCannotReissueAnAlreadySuccessfulLookup()=runTest {
        repeatFirst=true
        open()
        allow()
        assertTrue(a.canRetry)
        a.retryLast()
        runCurrent()
        assertNull(a.review)
        assertEquals(listOf(origin),received)
        assertTrue(a.lines.last().text.contains("重复"))
    }
    @Test fun noOldRetryAfterReferenceWindow()=runTest {
        failAt=3
        tripDone()
        clock=clock.plusMinutes(15)
        a.retryLast()
        runCurrent()
        assertEquals(3,model.size)
        assertNull(a.review)
        assertFalse(a.hasTask)
        assertFalse(a.canRetry)
        assertTrue(a.lines.last().text.contains("过期"))
    }

    private fun confirm(review:TimingReview,advance:String="15")=
        a.confirmTiming(review,"2026-12-26","09:00",advance,"20")
    @Test fun localCalculationAndAlarmEditsAreBoundToTheirOriginalCard()=runTest {
        tripDone(combined)
        val firstEditor=requireNotNull(a.timingReview)
        assertEquals(JourneyTimes(clock.toLocalDate().plusDays(1),LocalTime.of(9,0),15,20),firstEditor.proposed)
        assertNull(confirm(firstEditor))
        assertTrue(a.hasSuggestion)
        assertTrue("07:37" in a.lines.last().text && "07:57" in a.lines.last().text)
        assertTrue(a.canPlanTimes)
        assertNull(a.card)
        a.send("帮我设上")
        val old=requireNotNull(a.card)
        assertEquals(LocalTime.of(7,37),old.time)
        a.send("改成提前半小时到")
        val edit=requireNotNull(a.timingReview)
        assertEquals(30,edit.proposed.advance)
        assertEquals(20,edit.proposed.preparation)
        a.accept(old)
        assertTrue(alarms.isEmpty())
        assertNotNull(confirm(firstEditor))
        assertSame(edit,a.timingReview)
        assertNull(confirm(edit,"30"))
        assertNull(a.card)
        a.send("帮我设上")
        val updated=requireNotNull(a.card)
        assertEquals(LocalTime.of(7,22),updated.time)
        a.accept(old)
        assertTrue(alarms.isEmpty())
        a.accept(updated);a.accept(updated)
        assertEquals(listOf(LocalTime.of(7,22)),alarms)
        assertEquals(3,model.size)
        assertEquals(3,received.size)
        assertNull(a.journeyStatus)
    }
    @Test fun blankInputsNeverBecomeZeroAndUserEditsStayOnDevice()=runTest {
        tripDone()
        a.beginTiming()
        val review=requireNotNull(a.timingReview)
        assertEquals(JourneyTimes(),review.proposed)
        for(bad in listOf("","-1","1.5","721","1 2","+5","1e2","一","1000")) {
            assertNotNull(bad,confirm(review,bad))
            assertSame(review,a.timingReview)
        }
        for(bad in listOf("","25:61","-130","12:60","7:1","1","1:ab","00312")) {
            assertNotNull(bad,a.confirmTiming(review,"2026-12-26",bad,"0","0"))
        }
        assertNotNull(a.confirmTiming(review,"2026-02-30","09:00","15","20"))
        assertNotNull(a.confirmTiming(review,"2026-12-25","21:05","0","0"))
        assertNull(a.confirmTiming(review,"2026-12-26","0930","0","0"))
        assertEquals(3,model.size)
        assertTrue(a.hasSuggestion)
        assertTrue(a.lines.last().text.contains("08:42"))
        assertTrue(alarms.isEmpty())
        contextChanged=true
        a.send("改去西站，地铁要多久")
        runCurrent()
        assertNotNull(a.review)
        assertFalse(a.hasSuggestion)
        assertTrue(model.last().messages.none { "09:30" in it.text || "08:42" in it.text })
        a.stop();advanceUntilIdle()
    }
    @Test fun editorStopsOnExpiryAndToolWithdrawal()=runTest {
        tripDone()
        a.beginTiming()
        val review=requireNotNull(a.timingReview)
        clock=clock.plusMinutes(15)
        assertNotNull(confirm(review))
        assertNull(a.card)
        assertFalse(a.hasTask)
        assertNull(a.timingReview)
        assertTrue(alarms.isEmpty())
        assertEquals(3,received.size)
    }
    @Test fun settingsChangeStopsEditorAndCancelsConfirmation()=runTest {
        tripDone()
        a.beginTiming()
        val review=requireNotNull(a.timingReview)
        d.setEnabled(false)
        assertNull(a.timingReview)
        assertNotNull(confirm(review))
        assertFalse(a.hasTask)
        assertTrue(a.lines.none { it.detail.isNotEmpty() })
        assertTrue(alarms.isEmpty())
    }
    @Test fun editorCanBeDismissedAndOldEditorCannotConfirmNewOne()=runTest {
        tripDone()
        a.beginTiming()
        val old=requireNotNull(a.timingReview)
        a.dismissTiming(old)
        assertTrue(a.following)
        assertFalse(a.hasSuggestion)
        a.beginTiming()
        val current=requireNotNull(a.timingReview)
        a.dismissTiming(old)
        assertNotNull(confirm(old))
        assertSame(current,a.timingReview)
        a.stop()
        assertNotNull(confirm(current))
        assertNull(a.timingReview)
        assertTrue(alarms.isEmpty())
    }
    @Test fun declinedOrExpiredRetryNeverSends()=runTest {
        failAt=2
        open();allow();allow()
        assertTrue(a.retryingQuery)
        a.retryLast()
        runCurrent()
        val renewed=requireNotNull(a.review)
        assertTrue(renewed.isRetry)
        clock=clock.plusMinutes(15)
        a.allowOnce(renewed);advanceUntilIdle()
        assertEquals(2,received.size)
        assertFalse(a.hasTask || a.canRetry)
        assertEquals(2,model.size)
        assertTrue("过期" in a.lines.last().text)
    }
    @Test fun revokeDuringSecondConsentCancelsEvenTheExactSavedRequest()=runTest {
        failAt=2
        open();allow();allow()
        a.retryLast();runCurrent()
        val renewed=requireNotNull(a.review)
        d.grant(d.state.entries.first().fingerprint,false)
        a.allowOnce(renewed);a.retryLast();advanceUntilIdle()
        assertEquals(2,received.size)
        assertFalse(a.hasTask || a.canRetry)
        assertEquals(2,model.size)
        assertTrue(a.lines.none{it.detail.isNotBlank()})
    }
    @Test fun discardAfterFailureRemovesRetryEntry()=runTest {
        failAt=1
        open();allow()
        assertTrue(a.retryingQuery)
        a.discardRetry()
        a.retryLast();advanceUntilIdle()
        assertFalse(a.hasTask || a.canRetry)
        assertNull(a.journeyStatus)
        assertEquals(1,model.size)
        assertEquals(1,received.size)
    }
    @Test fun progressRepresentsActualRequestsWithoutRecordingAnAddress()=runTest {
        open()
        val initial=requireNotNull(a.journeyStatus)
        assertEquals(0,initial.serviceRequests)
        assertEquals(1,initial.modelRequests)
        assertEquals(0,initial.coordinates)
        assertFalse(initial.verified)
        allow()
        val point=requireNotNull(a.journeyStatus)
        assertEquals(1,point.serviceRequests)
        assertEquals(1,point.returned)
        assertEquals(1,point.coordinates)
        assertEquals(2,point.modelRequests)
        assertFalse(origin in point.toString() || "101.5" in point.toString())
        allow();allow()
        val end=requireNotNull(a.journeyStatus)
        assertEquals(3,end.serviceRequests)
        assertEquals(3,end.returned)
        assertEquals(3,end.modelRequests)
        assertEquals(2,end.coordinates)
        assertTrue(end.verified)
        a.stop()
        assertNull(a.journeyStatus)
    }
    @Test fun newDestinationIsNotATimeOnlyEdit()=runTest {
        tripDone()
        contextChanged=true
        a.send("改去西站，明天九点要到，提前15分钟，准备20分钟，几点起")
        runCurrent()
        assertNull(a.timingReview)
        assertNotNull(a.review)
        assertTrue(a.review!!.arguments.contains("西站"))
        assertFalse(a.journeyStatus!!.verified)
        assertEquals(0,a.journeyStatus!!.coordinates)
        assertTrue(model.last().messages.none{"48 分钟" in it.text})
        a.stop()
    }
    @Test fun individualTimeConfirmationsAreBoundToOriginalTimeZone()=runTest {
        tripDone()
        a.beginTiming()
        val review=requireNotNull(a.timingReview)
        clock=clock.withZoneSameInstant(java.time.ZoneId.of("Europe/Paris"))
        assertNotNull(confirm(review))
        assertFalse(a.hasTask || a.hasSuggestion)
        assertTrue(alarms.isEmpty())
        assertEquals(3,received.size)
    }
    @Test fun quotaErrorDoesNotInviteNetworkRetryOfTheSameCall()=runTest {
        paths="""{"status":"0","infocode":"10003","info":"EXAMPLE_PRIVATE"}"""
        tripDone()
        assertFalse(a.retryingQuery)
        assertFalse(a.canPlanTimes)
        assertTrue(a.lines.last().error && "受限" in a.lines.last().text)
        assertTrue(a.lines.none{"EXAMPLE_PRIVATE" in it.text || "EXAMPLE_PRIVATE" in it.detail})
    }
    @Test fun replayDoesNotTrustTheUnselectedOptionOrAnOldAlarm()=runTest {
        paths="""{"transits":[$train,$bus]}"""
        tripDone(combined)
        assertNull(a.timingReview)
        a.send("选第二条")
        val review=requireNotNull(a.timingReview)
        assertEquals(60,review.fact.minutes)
        assertEquals("公交",review.fact.modeLabel)
        assertNull(confirm(review))
        assertTrue("07:25" in a.lines.last().text)
        assertTrue("48 分钟" !in a.lines.last().text)
        assertTrue(alarms.isEmpty())
    }


    /** Ten different user requests, each exercised with one option, multiple
     * options and a failed second lookup. The LLM and service are fixtures. */
    @Test fun tenPhrasesAcrossThreeJourneys()=runTest {
        val inputs=listOf(
            "从北门坐地铁到南站，明天上午九点的车，我要提前十五分钟到，洗漱二十分钟，几点起床？",
            "我明早9点得赶到南站，从北门坐地铁，提前15分钟，准备20分钟，几点出门？",
            "明天09:00从南站发车，我从北门坐地铁去南站，预留15分钟，收拾20分钟，什么时候出发？",
            "坐地铁从北门到南站，请倒推起床时间。明天上午9点，准备二十分钟，提前十五分钟到。",
            "从北门到南站坐地铁，明天9点钟要到，提前15分钟，整理20分钟。什么时候起？",
            "明天九点到，北门到南站坐地铁，起床后需要20分钟，提前十五分钟。几点走？",
            "从北门到南站，明天上午九点坐车，洗漱需要二十分钟，提前15分钟到，坐地铁几点才能出门？",
            "明日09：00的车，地铁从北门去南站要多久？留出15分钟，准备20分钟，请倒推出发时间。",
            "从北门到南站坐地铁，洗漱20分钟，提前15分钟，明天9点要到，帮我算几点该起床。",
            "北门出发到南站，坐地铁。明早九点，准备二十分钟，提前十五分钟，我的起床时间呢？"
        )
        for ((i,question) in inputs.withIndex()) for(scenario in 0..2) {
            val started=System.nanoTime()
            model.clear()
            received.clear()
            paths=if(scenario==1) """{"transits":[$bus,$train]}""" else """{"transits":[$train]}"""
            failAt=if(scenario==2)2 else -1
            open(question)
            allow();allow()
            if(scenario==2) { assertTrue(a.retryingQuery);a.retryLast();runCurrent();allow() }
            allow()
            if(scenario==1)a.send("选第二条")
            val detail="case "+i+" version "+scenario+" input "+question
            val edit=requireNotNull(a.timingReview){detail}
            assertEquals(detail,JourneyTimes(clock.toLocalDate().plusDays(1),LocalTime.of(9,0),15,20),edit.proposed)
            assertNull(detail,confirm(edit))
            assertTrue(detail,a.hasSuggestion && "07:37" in a.lines.last().text)
            assertEquals(detail,3,model.size)
            val sequence=if(scenario==2) listOf(origin,destination,destination,route) else listOf(origin,destination,route)
            assertEquals(detail,sequence,received)
            assertNull(a.card)
            val current=requireNotNull(a.journeyStatus)
            assertEquals(detail,3,current.returned)
            assertEquals(detail,received.size,current.serviceRequests)
            assertEquals(detail,model.size,current.modelRequests)
            assertTrue(detail,"07:57" in a.lines.last().text)
            // Test-only input and fixture telemetry. Never log user data in production.
            println("JOURNEY_FIXTURE "+buildJsonObject {
                put("case",i+1)
                put("scenario",scenario)
                put("input",question)
                put("model",current.modelRequests)
                put("totalMinutes",edit.fact.minutes)
                put("returned",current.returned)
                putJsonArray("calls") { received.forEach { add(it) } }
                put("summary",a.lines.last().text)
                put("alarmCalls",alarms.size)
                put("elapsedUs",(System.nanoTime()-started)/1000)
            })
            a.stop()
        }
    }

    @Test fun timeOnlyRequestDoesNotReuseWrongRouteOrDate() {
        val fact=DurationFact("test","地铁共48分钟",48,clock)
        for (s in listOf("改去东站，明天九点到，几点起","明天九点要到，改坐公交，几点走","开车的话明天九点到，几点起床",
            "明天上午九点到，不要倒推起床时间","改成后天上午九点要到，几点起床？")) {
            assertFalse(s,JourneyPlanner.timingFollowUp(s,fact,clock,listOf(combined)))
        }
        assertTrue(JourneyPlanner.timingFollowUp(timing,fact,clock,listOf(trip)))
    }
    @Test fun editsDoNotLeakThroughAnOldSchedule()=runTest{
        tripDone(combined)
        val first=requireNotNull(a.timingReview)
        assertNull(confirm(first))
        a.send("帮我设上")
        val old=requireNotNull(a.card)
        a.send("准备改成40分钟")
        val edited=requireNotNull(a.timingReview)
        assertEquals(40,edited.proposed.preparation)
        assertNull(a.confirmTiming(edited,"2026-12-26","09:00","15","40"))
        a.accept(old)
        assertTrue(alarms.isEmpty())
        assertNull(a.card)
        assertTrue(a.lines.last().text.contains("07:17"))
        assertEquals(3,model.size)
    }
    @Test fun expiredEvidenceCannotBeOpenedOrUsed()=runTest {
        tripDone()
        clock=clock.plusMinutes(16)
        a.beginTiming()
        assertNull(a.timingReview)
        assertNull(a.card)
        assertFalse(a.hasTask)
        assertTrue("过期" in a.lines.last().text)
        assertEquals(3,received.size)
    }
    @Test fun repeatedConsentUsesOriginalTimeAndZone()=runTest{
        failAt=2
        open();allow();allow()
        a.retryLast();runCurrent()
        val renewal=requireNotNull(a.review)
        clock=clock.withZoneSameInstant(java.time.ZoneId.of("America/New_York"))
        a.allowOnce(renewal);advanceUntilIdle()
        assertEquals(2,received.size)
        assertEquals(2,model.size)
        assertNull(a.review)
    }


    @Test fun aShortWhenQuestionNeedsOnlyTheLocalForm()=runTest {
        tripDone()
        for (text in listOf("我应该几点起床？","那我几点走？","什么时候出门？","帮我倒推一下")) {
            a.send(text);runCurrent()
            val editor=requireNotNull(a.timingReview) { text }
            assertEquals(JourneyTimes(),editor.proposed)
            a.dismissTiming(editor)
        }
        assertEquals(3,model.size)
        assertEquals(3,received.size)
    }
    @Test fun doNotSubstituteOldClockWhenANewTimeIsInvalid()=runTest {
        tripDone(combined)
        assertNull(confirm(requireNotNull(a.timingReview)))
        a.send("明天25:74要到，几点起床？")
        runCurrent()
        val edit=requireNotNull(a.timingReview)
        assertNull(edit.proposed.clock)
        assertNull(a.card)
        assertEquals(3,model.size)
    }
    @Test fun twoTargetsOrConflictingNumbersMustNotPrefillAPlausibleValue() {
        for (text in listOf("明天或后天9点到，提前15分钟，准备20分钟",
            "明天9点到，提前10分钟或提前20分钟，准备10分钟",
            "明天9点到，提前15分钟，准备30分钟或洗漱20分钟",
            "明天9点到，提前15分钟或20分钟，准备10分钟",
            "明天9点到，提前15分钟，准备-10分钟")) {
            assertEquals(text,JourneyTimes(),JourneyPlanner.prefill(listOf(text),clock))
        }
    }
    @Test fun invalidEditMustNotReviveOldNumbersOrAlarm()=runTest {
        tripDone(combined)
        assertNull(confirm(requireNotNull(a.timingReview)))
        a.send("帮我设上")
        val old=requireNotNull(a.card)
        a.send("明天九点或十点到，几点起床？");runCurrent()
        assertNull(requireNotNull(a.timingReview).proposed.clock)
        a.accept(old)
        assertNull(a.card)
        assertTrue(alarms.isEmpty())
        assertEquals(3,model.size)
    }
    @Test fun manualPlanDateIsAlsoPartOfTheRouteContext()=runTest {
        tripDone()
        a.beginTiming()
        assertNull(confirm(requireNotNull(a.timingReview)))
        a.send("改成后天九点要到，几点起床？")
        runCurrent()
        assertNull(a.timingReview)
        assertFalse(a.hasSuggestion)
        assertEquals(4,model.size)
        assertFalse(a.journeyStatus?.verified==true)
        a.stop()
    }
    @Test fun confirmationMustUseAFourDigitYear()=runTest {
        tripDone()
        a.beginTiming()
        val editor=requireNotNull(a.timingReview)
        assertNotNull(a.confirmTiming(editor,"+10000-12-25","08:30","5","20"))
        assertSame(editor,a.timingReview)
        assertNull(a.card)
    }
    @Test fun expiredFirstReviewDoesNotSendTheQuery()=runTest {
        open()
        val review=requireNotNull(a.review)
        clock=clock.plusMinutes(15)
        a.allowOnce(review);runCurrent()
        assertTrue(received.isEmpty())
        assertFalse(a.hasTask)
        assertTrue("过期" in a.lines.last().text)
    }
    @Test fun staleTotalsAreClearlyMarkedWhenProgressIsReadAgain()=runTest {
        tripDone()
        clock=clock.plusMinutes(15)
        val status=requireNotNull(a.journeyStatus)
        assertFalse(status.verified)
        assertTrue("过期" in status.current)
    }

    private fun locations(a:String="北门", b:String="南站"):AmapPoints {
        return AmapPoints().apply {
            remember(place,"""{"location":"101.5,21.3"}""",buildJsonObject { put("address",a) })
            remember(place,"""{"location":"102.2,21.1"}""",buildJsonObject { put("address",b) })
        }
    }
    @Test fun recheckUnambiguousDirectionBeforeSendingARequest() {
        val points=locations()
        val args=Json.parseToJsonElement(direction).jsonObject
        val swapped=JsonObject(args+mapOf("origin" to args.getValue("destination"),"destination" to args.getValue("origin")))
        for (question in listOf(trip, combined, "地铁从北门去南站要多久","我从北门乘坐地铁到南站，什么时间出门",
                "从北门出发，到南站多久？","北门 → 南站","北门到南站，坐地铁多久？","起点是北门，终点是南站")) {
            assertEquals("北门 → 南站",points.verify(route,args,listOf(question)))
            val problem=assertThrows(question,Problem::class.java) { points.verify(route,swapped,listOf(question)) }
            assertTrue("方向" in problem.hint)
        }
        assertEquals("南站 → 北门",points.verify(route,swapped,listOf(trip,"返程，从南站到北门")))
        assertEquals("北门 → 南站",points.verify(route,args,listOf("我明天得赶到南站，从北门出发")))
        assertEquals("南站 → 北门",points.verify(route,swapped,listOf(trip,"换个方向")))
    }
    @Test fun directionsEscapeSpecialCharactersAndCompareTheLatestInstruction() {
        val args=Json.parseToJsonElement(direction).jsonObject
        val points=locations("北门(A)","南站.东")
        assertEquals("北门(A) → 南站.东",points.verify(route,args,listOf("从南站.东到北门(A)","从北门(A)去南站.东")))
        assertThrows(Problem::class.java) { points.verify(route,args,listOf("从南站.东到北门(A)")) }
    }
    @Test fun anExplicitReversedTripNeverReachesTheThirdApproval()=runTest {
        open("从南站到北门坐地铁要多久？")
        allow();allow()
        assertNull(a.review)
        assertEquals(listOf(origin,destination),received)
        assertTrue("方向" in a.lines.last().text)
        assertTrue(alarms.isEmpty())
        a.discardRetry()
    }


    @Test fun routeModelCanTakeLongerThanFifteenSecondsBetweenGeocodes()=runTest {
        modelDelays[2]=21_000L
        open()
        allow()
        advanceTimeBy(15_100L)
        runCurrent()
        assertTrue("15 s should not end a valid route model call",a.hasTask)
        assertFalse(a.canRetry)
        assertEquals(1,received.size)
        assertEquals(2,model.size)
        advanceUntilIdle()
        assertEquals(second,a.review?.arguments)
        assertEquals(listOf(origin),received)
        allow()
        allow()
        assertTrue(a.following)
        assertEquals(3,model.size)
        assertEquals(listOf(origin,destination,route),received)
    }
    @Test fun slowRouteModelTimesOutOnceAndManualRetryReusesTheOrigin()=runTest {
        modelDelays[2]=65_000L
        open()
        allow()
        advanceUntilIdle()
        assertEquals(45_000L,testScheduler.currentTime)
        assertTrue(a.canRetry && !a.retryingQuery)
        assertEquals(listOf(origin),received)
        assertTrue(a.lines.last().text,"已保留" in a.lines.last().text && "模型" in a.lines.last().text)
        assertEquals(2,model.size)
        a.retryLast()
        a.retryLast()
        runCurrent()
        assertEquals(second,a.review?.arguments)
        assertEquals(3,model.size)
        assertEquals(model[1].messages,model[2].messages)
        assertEquals(listOf(origin),received)
        assertEquals(3,a.journeyStatus?.modelRequests)
        assertTrue(a.lines.any { "模型判断 · 第 3 轮" in it.text })
        a.stop()
    }
    @Test fun userCanCancelASlowRouteModelWithoutTriggeringARequest()=runTest {
        modelDelays[1]=35_000L
        open()
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue(a.hasTask)
        a.stop()
        advanceUntilIdle()
        assertFalse(a.hasTask)
        assertFalse(a.canRetry)
        assertNull(a.review)
        assertTrue(received.isEmpty())
        assertEquals(1,model.size)
    }
    @Test fun expiredTaskCannotResumeModelTimeout()=runTest {
        modelDelays[2]=51_000L
        open()
        allow()
        advanceUntilIdle()
        clock=clock.plusMinutes(15)
        a.retryLast()
        advanceUntilIdle()
        assertFalse(a.hasTask || a.canRetry)
        assertEquals(2,model.size)
        assertTrue("过期" in a.lines.last().text)
        assertEquals(listOf(origin),received)
    }


    @Test fun oneOptInCoversBothGeocodesAndTransitButLeavesTheChoiceToMe()=runTest {
        paths="""{"transits":[$train,$bus]}"""
        open(automatic=true)
        assertNull(a.review)
        assertEquals(listOf(origin,destination,route),received)
        assertEquals(3,model.size)
        assertEquals(2,a.transitOptions.size)
        assertEquals(3,a.lines.count { it.log && "免确认" in it.text && "本次发送" in it.detail })
        assertTrue(a.lines.any { "mcp.amap.com" in it.text && origin in it.detail })
        assertTrue(alarms.isEmpty())
        a.send("第一条")
        runCurrent()
        a.send("方案一具体是什么呢")
        runCurrent()
        assertEquals(3,model.size)
        assertEquals(3,received.size)
        assertNull(a.review)
        assertNull(a.card)
    }
    @Test fun automaticQueryNeverRetriesInTheBackgroundAndUserRetryOnlyResendsTheFailedStep()=runTest {
        failAt=2
        open(automatic=true)
        advanceUntilIdle()
        assertTrue(a.canRetry && a.retryingQuery)
        assertNull(a.review)
        assertEquals(listOf(origin,destination),received)
        assertEquals(2,model.size)
        a.retryLast()
        a.retryLast()
        runCurrent()
        assertNull(a.review)
        assertTrue(a.following)
        assertEquals(listOf(origin,destination,destination,route),received)
        assertEquals(3,model.size)
        assertEquals(4,a.journeyStatus?.serviceRequests)
    }
    @Test fun automaticToolDecisionStillRejectsRepeatedGeocodes()=runTest {
        repeatFirst=true
        open(automatic=true)
        assertEquals(listOf(origin),received)
        assertEquals(2,model.size)
        assertNull(a.review)
        assertTrue(a.lines.last().error)
    }
    @Test fun partialAutomaticAccessOnlySkipsTheGrantsSelectedEarlier()=runTest {
        open(automatic=true,manualRoute=true)
        assertEquals(listOf(origin,destination),received)
        assertEquals(route,a.review?.tool)
        assertEquals(direction,a.review?.arguments)
        allow()
        assertEquals(3,received.size)
        assertTrue(a.following)
        assertEquals(2,a.lines.count { it.detail.isNotEmpty() && "免确认" in it.text })
    }
    @Test fun turningOnAutomaticAccessCannotAcceptAnAlreadyPendingCard()=runTest {
        open()
        val stale=checkNotNull(a.review)
        d.setAutomatic(true,d.revision)
        a.allowOnce(stale)
        advanceUntilIdle()
        assertFalse(a.hasTask || a.canRetry)
        assertNull(a.review)
        assertTrue(received.isEmpty())
    }
    @Test fun changingAutomaticAccessDuringSlowJudgmentDropsTheLateDecision()=runTest {
        modelDelays[2]=22_000
        open(automatic=true)
        d.setAutomatic(false,d.revision)
        advanceUntilIdle()
        assertFalse(a.hasTask || a.canRetry)
        assertNull(a.review)
        assertEquals(listOf(origin),received)
        assertEquals(2,model.size)
    }
    @Test fun automaticModeStillAsksForMissingOriginAndDoesNotReadLocation()=runTest {
        open("去南站坐地铁要多久？",automatic=true)
        assertTrue(a.asking)
        assertNull(a.review)
        assertTrue(received.isEmpty() && model.isEmpty())
    }
}
