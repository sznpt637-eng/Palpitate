package cn.seventzs.agent

import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class DurationEvidenceTest {
    private val at = ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private fun fact(raw: String) = DurationFact("测试源", raw, requireNotNull(durationMinutes(raw)), at)

    @Test fun outerLabelCannotBePairedWithInnerTime() {
        val bus = fact("""{"mode":"地铁","route":{"transits":[{"mode":"公交","duration_minutes":48}]}}""")
        assertEquals("公交", bus.modeLabel)
        assertFalse(bus.canReuse("就坐地铁，洗漱20分钟"))
        assertThrows(Problem::class.java) { rejectUnverifiedTime("地铁48分钟", bus) }
        rejectUnverifiedTime("公交48分钟", bus)

        val unknown = fact("""{"mode":"地铁","data":{"duration_seconds":2461}}""")
        assertEquals(42, unknown.minutes)
        assertTrue(unknown.confirmedModes.isEmpty())
        assertThrows(Problem::class.java) { rejectUnverifiedTime("地铁42分钟", unknown) }
    }

    @Test fun competingTotalsOrBranchesAreNotEvidence() {
        for (raw in listOf(
            """{"duration_minutes":48,"data":{"duration_minutes":30}}""",
            """{"duration_minutes":48,"routes":[{"duration_minutes":48}]}""",
            """{"route":{"duration_minutes":48},"result":{"duration_minutes":30}}""",
            """{"mode":"地铁","transport_mode":"bus","duration_minutes":48}""",
            """{"route":{"mode":"地铁","duration_minutes":48,"duration_minutes":20}}""",
            """{"duration_minutes":48},"extra":{"duration_minutes":30}""",
            """{"data":[{"duration_minutes":48},{"duration_minutes":30}]}"""
        )) {
            assertNull(raw, durationMinutes(raw))
            assertTrue(raw, verifiedModes(raw).isEmpty())
        }
    }

    @Test fun incidentalStepDurationsDoNotOverrideOrDiscardAnExplicitTotal() {
        val trip = fact("""{"route":{"steps":[{"mode":"地铁","duration_minutes":3}]},"mode":"公交","duration_minutes":48}""")
        assertEquals(48, trip.minutes)
        assertEquals("公交", trip.modeLabel)
        assertNull(durationMinutes("""{"duration_minutes":48,"route":{"options":[{},{}]}}"""))
        assertNull(durationMinutes("""{"duration_minutes":48,"result":{"route":{"duration":"30分钟"}}}"""))
    }

    @Test fun affirmativeModesSurviveWithoutPromotingPoiNamesOrNegations() {
        for (raw in listOf(
            "到地铁站，公交48分钟", "地铁2号线西直门站，公交48分钟",
            "地铁不可达，公交48分钟", "地铁不通，公交48分钟", "并不是地铁，公交48分钟",
            "地铁暂无服务，公交48分钟", "公交48分钟，不走地铁", "未乘坐地铁，公交48分钟",
            "地铁停运，改乘公交48分钟", "公交48分钟，附近有地铁", "公交48分钟，Metro station", "公交48分钟，Metropolis",
            """{"mode":"bus","destination":"地铁站","duration_minutes":48}"""
        )) {
            val trip = fact(raw)
            assertEquals(raw, "公交", trip.modeLabel)
            assertThrows(raw, Problem::class.java) { rejectUnverifiedTime("地铁48分钟", trip) }
        }
    }

    @Test fun normalizedAndPlainMixedModeResultsWork() {
        for (raw in listOf(
            """{"mode":"地铁、步行","duration_minutes":42}""",
            """{"data":{"result":[{"mode":"metro + walking","duration_seconds":"2461"}]}}""",
            "地铁含步行共42分钟", "乘坐地铁，含步行，合计42分钟"
        )) {
            val trip = fact(raw)
            assertEquals(raw, 42, trip.minutes)
            assertEquals(raw, "地铁、步行", trip.modeLabel)
            assertTrue(raw, trip.canReuse("就坐地铁，洗漱20分钟"))
            rejectUnverifiedTime("地铁含步行42分钟", trip)
        }
    }

    @Test fun partialOrNegativeDurationCannotBeUsedForScheduling() {
        for (raw in listOf("地铁1h30分钟", "地铁 1 hour 30 minutes", "地铁 - 5 分钟",
            "地铁只需10分钟？", "地铁站附近5分钟", "地铁停运48分钟", "公交站距离约5分钟")) {
            assertNull(raw, durationMinutes(raw))
        }
    }
}
