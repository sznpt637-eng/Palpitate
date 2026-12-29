package cn.seventzs.agent

import dev.xiaoman.api.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

/** First red cases, also runnable against v0.4.0. No service, no network. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class JourneyBaselineTest {
    private val clock = ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]")
    private val requests = mutableListOf<ChatRequest>()
    private fun TestScope.assistant() = Agent(this, { Settings(token="in-memory-test") }, {},
        { _,_,_,_ -> error("unexpected weather") }, { fail() }, { fail() }, { clock }, { _, request ->
            requests += request
            if (requests.size == 1 && request.messages.last().text=="明早七点叫我")
                ChatResponse("",listOf(ToolCall("x", ALARM, """{"date":"2026-12-26","time":"07:00"}""")), "tool_calls")
            else ChatResponse("大概只需要42分钟。",finishReason="stop")
        })
    @Test fun noMapsNoInventedResult() = runTest {
        val agent=assistant()
        agent.send("从北邮西门打车到北京南站要多久"); advanceUntilIdle()
        assertTrue(agent.lines.last().text.contains("能力"))
        assertFalse(agent.lines.any { "42分钟" in it.text })
        assertTrue(requests.isEmpty())
    }
    @Test fun noOriginNoAutomaticLocationOrEstimate() = runTest {
        val agent=assistant()
        agent.send("到北京南站要多久"); advanceUntilIdle()
        assertFalse(agent.lines.any { "42分钟" in it.text })
        assertTrue(agent.lines.last().text.contains("能力") || agent.asking)
        assertNull(agent.card)
    }
    @Test fun changingToJourneyInvalidatesOldAlarmEvenWhenNoService() = runTest {
        val agent=assistant()
        agent.send("明早七点叫我"); advanceUntilIdle()
        val old=requireNotNull(agent.card)
        agent.send("改成先查到新车站要多久"); advanceUntilIdle()
        agent.accept(old)
        assertNull(agent.card)
        assertTrue(agent.lines.last().text.contains("能力"))
        assertFalse(agent.canRetry)
    }
}
