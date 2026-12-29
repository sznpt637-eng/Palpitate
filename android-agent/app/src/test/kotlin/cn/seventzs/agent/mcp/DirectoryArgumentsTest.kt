package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import cn.seventzs.agent.askSpec
import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DirectoryArgumentsTest {
    private val mixed = ToolSpec("lookup", "Example", Json.parseToJsonElement("""
        {"type":"object","properties":{
          "q":{"type":"string","minLength":1,"maxLength":3},
          "ok":{"type":"boolean"},
          "mode":{"type":"string","enum":["A","B"]},
          "size":{"type":"integer","minimum":1,"maximum":10},
          "count":{"type":"number","enum":[0.1,1.0]},
          "precise":{"type":"number","minimum":0.01,"exclusiveMaximum":2.1,"multipleOf":0.01}
        },"required":["q"],"additionalProperties":false}
    """.trimIndent()).jsonObject)

    private fun refuse(raw: String) {
        assertThrows(raw.take(80), Problem::class.java) { validatedArguments(mixed, raw) }
    }

    @Test fun keepsJsonTypesAndExactStringContents() {
        val raw = """{"ok":false,"q":" 你 ","mode":"A","count":1e-1,"size":1,"precise":2.09}"""
        assertEquals(Json.parseToJsonElement(raw), validatedArguments(mixed, raw))
        assertEquals(JsonPrimitive("好"), validatedArguments(mixed, """{"q":"好"}""")["q"])
        assertEquals("😀好好", validatedArguments(mixed, """{"q":"😀好好"}""")["q"]?.jsonPrimitive?.content)
        assertEquals("x:},", validatedArguments(askSpec, """{"question":"x:},"}""")["question"]?.jsonPrimitive?.content)
    }

    @Test fun rejectsDuplicateAndExtraneousKeysAndNonFlatInputs() {
        listOf(
            """{"q":"A","q":"B"}""", """{"q":"A","\u0071":"B"}""",
            """{"q":"X","unknown":false}""", """{"mode":"A"}""", "{}", "null", "[]", """["A"]""",
            """{"q":null}""", """{"q":{}}""", """{"q":[1]}""",
            "[".repeat(6500) + "]".repeat(6500), " ".repeat(17000) + """{"q":"A"}"""
        ).forEach(::refuse)
    }

    @Test fun rejectsMalformedJsonEvenWhereDefaultJsonParserAcceptsIt() {
        listOf(
            """{q:"A"}""", """{'q':'A'}""", """{"q":A}""", """{"q":"A",}""", """{"q":"X"}x""",
            """{"q":"\uD800"}""", """{"q":"\uDC00"}""", """{"q":"\x20"}""",
            """{"q":"A" /*ignored*/ }""", "{\"q\":\"\n\"}", "{\"q\":\"\t\"}", "{\"q\":\"\u0000\"}",
            """{"q":"A","ok":TRUE}""", """{"q":"A","ok":False}"""
        ).forEach(::refuse)
        for (bad in listOf("+1", "01", "1.", ".5", "1e", "NaN", "-Infinity", "Infinity", "1e9999999", "1e-9999999"))
            refuse("""{"q":"A","size":$bad}""")
    }

    @Test fun numericEnumAndRangeAreNotRoundedThroughDouble() {
        val valid = """{"q":"好","count":1.00,"size":1e1,"precise":0.10}"""
        assertEquals(Json.parseToJsonElement(valid), validatedArguments(mixed, valid))
        for (bad in listOf(
            """"ok":"true"""", """"ok":1""", """"mode":"a"""", """"size":"3"""",
            """"size":1.5""", """"size":0""", """"size":11""", """"size":1.00000000000000000001""",
            """"count":0.10000000000000001""", """"precise":0.001""", """"precise":1.111""", """"precise":2.10"""
        )) refuse("""{"q":"好",$bad}""")
        refuse("""{"q":"abcd"}""")
        refuse("""{"q":""}""")
    }
}
