package cn.seventzs.agent.mcp

import androidx.activity.compose.setContent
import cn.seventzs.agent.Agent
import cn.seventzs.agent.MainActivity
import cn.seventzs.agent.Settings
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Replay the observed chat screen through actual Compose navigation and permissions.
 * The fixture has no network, model, account, clipboard, or access to the device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h1540dp")
class RouteHelpScreenTest {
    @Test fun missingRouteOpensSavedMapAndRequiresExplicitSwitchGrantAndResend() {
        val amap = McpPreset.AMAP.blank().copy(secret="synthetic-ui-test-only")
        val exa = McpPreset.EXA.blank()
        val trip = "从北邮西门到北京南站，坐地铁要多久？"
        val seen = mutableListOf<Endpoint>()
        val local = object: McpClient {
            override suspend fun discover() = listOf(Json.parseToJsonElement("""
                {"name":"maps_direction_transit_integrated","description":"查询公交路径",
                "inputSchema":{"type":"object","properties":{"origin":{"type":"string"}}}}
            """).jsonObject)
            override suspend fun call(name: String, arguments: JsonObject): String = error("unexpected call")
        }
        val dir = ToolDirectory(ServiceState(endpoint=exa, enabled=true, inactive=listOf(amap)), {},
            { seen+=it; local }) {}
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val agent = Agent(scope, { Settings(token="ui-model-test") }, {},
            { _,_,_,_ -> error("weather") }, { fail() }, { fail() },
            complete={ _,_ -> error("unexpected model call") }, remote=dir)
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
                val activity=ctrl.get()
                activity.setContent { activity.Home(agent,dir) }
                with(CapabilityScreenTest.UI(activity)) {
                    tick()
                    shows("配置地铁查询")
                    agent.send(trip)
                    tick()
                    shows("本次未发起路线查询")
                    shows("当前是 Exa")
                    click("查看已保存的高德")
                    shows("已保存的服务")
                    assertTrue(seen.isEmpty())
                    assertEquals(exa,dir.state.endpoint)
                    click("切换并检查")
                    assertEquals(listOf(amap), seen)
                    assertTrue(dir.offered().isEmpty())
                    shows("公交路径规划")
                    click("核对权限")
                    disabled("授权只读查询")
                    acceptReadOnly()
                    click("授权只读查询")
                    assertEquals(1, dir.offered().size)
                    click("返回对话，核对原问题")
                    shows("可以重新查询了")
                    assertEquals("", agent.draft)
                    click("填回原问题")
                    assertEquals(trip, agent.draft)
                    assertFalse(agent.hasTask)
                    assertEquals(2, agent.lines.size)
                    assertEquals(listOf(amap), seen)
                }
            }
        } finally { scope.cancel() }
    }
}
