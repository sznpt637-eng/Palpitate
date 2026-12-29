package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import java.time.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Separate opt-in tests. No real clock or app intents are sent. */
class LiveCheck {
    /** No model, saved settings, user input, credentials or device required. */
    @Test fun exa() = runBlocking {
        val service = McpPreset.EXA.blank()
        require(service.auth == Auth.NONE && service.secret.isEmpty())
        val directory = ToolDirectory(ServiceState(), {}, { HttpMcpClient(it) }, {})
        try {
            directory.add(service)
            check(directory.offered().isEmpty())
            val search = directory.state.entries.single { it.name == "web_search_exa" }
            check(search.blocked == null) { search.blocked.orEmpty() }
            directory.grant(search.fingerprint, true)
            check(directory.offered().single().name == search.spec.name)
            val fields = search.spec.parameters.getValue("properties").jsonObject
            val request = buildJsonObject {
                put("query", "Official Model Context Protocol documentation on tools")
                if ("objective" in fields) put("objective", "Return an official MCP documentation link describing tools.")
                if ("numResults" in fields) put("numResults", 1)
            }
            val data = directory.invoke(search.spec.name, request, directory.revision)
            val official = Regex("""https://(?:[a-zA-Z0-9-]+\.)*modelcontextprotocol\.io/""").containsMatchIn(data)
            check(official) { "No official MCP source URL in the response." }
            check(data.length <= 24_000) { "Response exceeds the chat result budget." }
            println("Exa MCP anonymous / discovered=" + directory.state.entries.size +
                " / granted=web_search_exa / source=modelcontextprotocol.io / chars=" + data.length)
        } catch (failure: Problem) {
            throw AssertionError(failure.hint)
        }
    }

    @Test fun weather() = runBlocking {
        val date = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1)
        val data = openMeteo("杭州",date)
        println("$date / ${data.provider} / ${data.summary} / ${data.rain}")
        assertNotEquals(Rain.UNKNOWN,data.rain)
    }

    @Test fun agent() = runBlocking {
        val secret = System.getenv("SEVENT_BUPT_TEST_KEY")
        require(!secret.isNullOrBlank()) { "SEVENT_BUPT_TEST_KEY is required" }
        val config = Settings(token=secret,source=Source.OPEN)
        val forecastDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1)
        val testClock = forecastDate.minusDays(1).atTime(21,0).atZone(ZoneId.of("Asia/Shanghai"))
        var result: Forecast? = null
        var count = 0
        val controller = Agent(this,{ config },{}, { _,city,date,_ ->
            assertEquals(forecastDate,date)
            assertEquals("杭州",city.removeSuffix("市"))
            count++
            openMeteo(city,date).also { result=it }
        }, { error("unexpected app launch") }, { error("unexpected alarm") },{ testClock })
        suspend fun send(input: String) {
            controller.send(input)
            withTimeout(100000) { while (controller.progress.isNotBlank()) delay(40) }
            assertFalse("Task failed",controller.lines.any { it.error })
        }
        send("只查杭州明天白天天气")
        assertEquals(1,count)
        assertNull(controller.card)
        assertNotEquals(Rain.UNKNOWN,requireNotNull(result).rain)
        send("明天杭州白天有雨就早上六点半叫我，没雨就七点。")
        assertEquals(2,count)
        val rain = requireNotNull(result).rain
        assertNotEquals(Rain.UNKNOWN,rain)
        val card = requireNotNull(controller.card)
        assertEquals(forecastDate,card.date)
        assertEquals(if (rain == Rain.YES) "06:30" else "07:00",card.time.toString())
        println("Model and weather returned a matching pending card. No device action issued.")
    }
}
