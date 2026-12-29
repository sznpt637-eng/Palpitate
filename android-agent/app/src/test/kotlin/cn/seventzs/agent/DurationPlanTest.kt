package cn.seventzs.agent

import org.junit.Assert.*
import org.junit.Test
import java.time.*

class DurationPlanTest {
    private val start = ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private val fact = DurationFact("测试源", "地铁含步行共48分钟",48,start)
    private val inputs = listOf("明天上午九点的车，提前十五分钟到","那坐地铁呢","就坐地铁，洗漱要二十分钟，几点起")
    private fun calculate(
        lines: List<String> = inputs, advance: Int = 15, prep: Int = 20, time: String = "09:00",
        day: String = "2026-12-26"
    ) = planTime(lines, start, fact, day, time, advance, prep)

    @Test fun exactOnlyExplicitUnits() {
        assertEquals(48, durationMinutes("""{"duration_minutes":48,"items":[{"text":"步行8分钟"}]}"""))
        assertEquals(49, durationMinutes("""{"duration_seconds":"2881"}"""))
        assertEquals(48, durationMinutes("""{"duration":2880,"unit":"s"}"""))
        assertEquals(48, durationMinutes("地铁含步行共48分钟"))
        assertEquals(36, durationMinutes("""{"duration":"36 min"}"""))
        for (raw in listOf("需要48","28元","好几分钟","-8分钟","0分钟","48.5分钟","10分钟或50分钟",
            """{"duration":2880}""","""{"duration_seconds":"wrong"}""","1小时25分钟","2880m")) {
            assertNull(raw, durationMinutes(raw))
        }
    }

    @Test fun workBackChecksEveryOperandAndRecomputes() {
        val result = calculate()
        assertEquals("08:45",result.arrive.toLocalTime().toString())
        assertEquals("07:57",result.depart.toLocalTime().toString())
        assertEquals("07:37",result.wake.toLocalTime().toString())
        val changed=inputs+"改成提前半小时到"
        assertEquals("07:22",calculate(changed,30).wake.toLocalTime().toString())
        assertThrows(Problem::class.java) { calculate(changed) }
        assertThrows(Problem::class.java) { calculate(advance=20, prep=15) }
        assertThrows(Problem::class.java) { calculate(time="08:00") }
        assertThrows(Problem::class.java) { calculate(day="2026-12-27") }
        assertThrows(Problem::class.java) { calculate(inputs.dropLast(1)) }
    }

    @Test fun crossingMidnightUsesPreviousDate() {
        val plan = calculate(listOf("明天00:30出发，提前15分钟，准备20分钟"),time="00:30")
        assertEquals("2026-12-25T23:07",plan.wake.toString())
    }
    @Test fun aDifferentJourneyCannotBorrowTheLastDuration() {
        assertTrue(fact.canReuse("改成提前半小时到"))
        assertTrue(fact.canReuse("就坐地铁，洗漱要二十分钟，几点起"))
        for (text in listOf("改去另一站，提前半小时到","改成后天","那开车呢","改成去火车站，洗漱二十分钟"))
            assertFalse(text,fact.canReuse(text))
    }

    @Test fun untrustedMessagesAndSegmentsCannotBecomeDurations() {
        for (value in listOf("""{"error":"请在 5 分钟后重试"}""","""{"description":"附近步行8分钟"}""",
            """{"status":"error","duration_minutes":90}""", """{"legs":[{"duration_seconds":60}]}""",
            """{"duration_minutes":3,"duration_minutes":100}""", "操作失败，5分钟后重试","预计30至45分钟",
            "坐车1小时15分钟","半小时后等10分钟","两段车程30分钟加15分钟")) {
            assertNull(value,durationMinutes(value))
        }
    }
    @Test fun aPartialTimeIsNotAnOperand() {
        for((text,badLead) in listOf("一个半小时" to 30,"1小时20分钟" to 60,"1.5小时" to 300,"半小时到1小时" to 60)) {
            val input="明天上午九点，提前"+text+"，准备20分钟"
            assertThrows(input,Problem::class.java) { calculate(listOf(input),badLead) }
        }
        assertThrows(Problem::class.java) { calculate(inputs+"改成后天同一时间") }
        assertThrows(Problem::class.java) { calculate(inputs+"改到周三") }
        assertThrows(Problem::class.java) { calculate(inputs+"改成提前五到十分钟",10) }
    }
    @Test fun rejectWrongModeOrTimesEvenInQuestions() {
        val bus = fact.copy(evidence="""{"mode":"公交","duration_minutes":48}""")
        for (bad in listOf("地铁48分钟","坐公交2.48分钟","五分钟左右","5 min","大概四十八分钟","约1h","半小时"))
            assertThrows(bad,Problem::class.java) { rejectUnverifiedTime(bad,bus) }
        rejectUnverifiedTime("公交参考耗时48分钟",bus)
        assertThrows(Problem::class.java) { rejectUnverifiedTime("要坐48分钟，要帮你设闹钟吗？",null) }
    }
    @Test fun unrelatedTimeQuestionDoesNotNeedMap() {
        for (input in listOf("到明天早上八点还有多久","手机充电到100%要多久","到明年还有多久","天气预报说要到几点"))
            assertFalse(input,needsRoute(input))
        for (input in listOf("从北邮西门到北京南站多久","去机场多长时间","查一下开车到学校怎么走","从家到公司要多久"))
            assertTrue(input,needsRoute(input))
    }

    @Test fun chineseAndMixedUnits() {
        assertEquals(90,calculate(listOf("明天09:00，提前一个半小时，准备20分钟"),90).advance)
        assertEquals(80,calculate(listOf("明天上午九点，预留1小时20分钟，洗漱20分钟"),80).advance)
        assertEquals(30,calculate(listOf("明天上午九点，提前半个小时，洗漱20分钟"),30).advance)
    }
    @Test fun anArrivalQuestionStillNeedsRealEvidence() {
        for (input in listOf("还有多久到车站","到机场还有多久","从家到图书馆还有多久","帮我查查去车站还有多长时间"))
            assertTrue(input,needsRoute(input))
        for (input in listOf("还有多久到明天早上","还有多久到下周","手机充电到100%还有多久","还有多久到年底"))
            assertFalse(input,needsRoute(input))
        for (input in listOf("还有多久到车站","帮我查下去机场要多长时间","从这里去车站多久","到机场还有多久"))
            assertTrue(input,lacksOrigin(input))
        assertFalse(lacksOrigin("从学校出发还有多久到车站"))
    }

    @Test fun aNegativeMentionOrEchoIsNotATransportMode() {
        for (raw in listOf(
            """{"mode":"公交","note":"附近没有地铁","duration_minutes":48}""",
            """{"request":"地铁","mode":"bus","duration_minutes":48}""",
            """{"data":{"mode":"公交","duration_minutes":48},"via":"地铁站"}""",
            "目前无地铁，公交48分钟","公交48分钟，不含地铁","仅公交，地铁停运，48分钟")) {
            val bus=fact.copy(evidence=raw)
            assertThrows(raw,Problem::class.java) { rejectUnverifiedTime("地铁48分钟",bus) }
            assertFalse(raw,bus.canReuse("就坐地铁，洗漱二十分钟"))
            rejectUnverifiedTime("公交48分钟",bus)
        }
        val valid=fact.copy(evidence="""{"data":{"duration_minutes":48,"mode":"metro"}}""")
        rejectUnverifiedTime("地铁48分钟",valid)
        assertTrue(valid.canReuse("就坐地铁，洗漱二十分钟"))
        assertThrows(Problem::class.java) { rejectUnverifiedTime("地铁35分左右",valid) }
    }

    @Test fun rejectConflictingUnitsAndAmbiguousTotals() {
        for (raw in listOf("""{"duration_minutes":48,"duration_unit":"seconds"}""",
            """{"duration":48,"unit":"分钟","duration_unit":"s"}""",
            """{"duration_seconds":2880,"unit":"minutes"}""",
            """{"duration_minutes":48,"routes":[{},{}]}""",
            """{"duration_minutes":48,"duration_seconds":3600}""",
            "地铁等车5分钟","步行一段约10分钟","公交预计30～50分钟","地铁约30或40分钟"))
            assertNull(raw,durationMinutes(raw))
        assertEquals(48,durationMinutes("""{"duration_minutes":48,"unit":"min"}"""))
        assertEquals(48,durationMinutes("""{"duration":2880,"duration_unit":"seconds","unit":"s"}"""))
    }

    @Test fun nestedCandidatesNeedTheSameClarification() {
        val options="""{"data":{"result":{"pois":[{"name":"北校区"},{"name":"南校区"}]}}}"""
        val prompt=choicePrompt(options).orEmpty()
        assertTrue("北校区" in prompt && "南校区" in prompt)
        assertNull(choicePrompt("""{"data":{"pois":[{"name":"北校区"}]}}"""))
        assertNull(choicePrompt("""{"route":{"steps":[1,2]}}"""))
    }
}
