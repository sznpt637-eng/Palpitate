package cn.seventzs.agent.mcp

import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import cn.seventzs.agent.Agent
import cn.seventzs.agent.MainActivity
import cn.seventzs.agent.Settings
import cn.seventzs.agent.subwayExample
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w375dp-h834dp-520dpi")
class CapabilityReturnTest {
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun controls(activity: MainActivity): List<SemanticsConfiguration> {
        val root = activity.window.decorView.allViews.filterIsInstance<RootForTest>().single()
        root.measureAndLayoutForTest()
        fun visit(n: SemanticsNode): List<SemanticsConfiguration> =
            listOf(n.config) + n.children.flatMap(::visit)
        return visit(root.semanticsOwner.rootSemanticsNode)
    }

    @Test fun fixedActionsSurviveScrollingAndOnlyFillDraftOnRequest() {
        val map = McpPreset.AMAP.blank().copy(secret = "offline-only-fixture")
        val definitions = listOf("maps_direction_transit_integrated", "maps_geo", "lookup_a", "lookup_b")
            .map { name -> buildJsonObject {
                put("name", name)
                put("description", "按名称查询")
                putJsonObject("annotations") { put("readOnlyHint", true) }
                putJsonObject("inputSchema") {
                    put("type", "object")
                    putJsonObject("properties") { putJsonObject("name") { put("type", "string") } }
                }
            } }
        val grants = catalog(map, definitions).map { it.fingerprint }.toSet()
        var pending = true
        var discoveries = 0
        val provider = object : McpClient {
            override suspend fun discover(): List<JsonObject> {
                discoveries++
                if (pending) awaitCancellation()
                return definitions
            }
            override suspend fun call(name: String, arguments: JsonObject): String = error("unexpected business call")
        }
        val directory = ToolDirectory(ServiceState(map, enabled = true, grants = grants), {}, { provider }) {}
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val agent = Agent(scope, { Settings(token = "fixture-token") }, {},
            { _, _, _, _ -> error("unexpected forecast") }, { fail() }, { fail() },
            complete = { _, _ -> error("unexpected model call") }, remote = directory)
        val original = "从天安门东到北京南站，坐地铁要多久？"
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
                val activity = ctrl.get()
                activity.setContent { activity.Home(agent, directory) }
                with(CapabilityScreenTest.UI(activity)) {
                    fun scrollIntoTools() {
                        val list = controls(activity).single { SemanticsActions.ScrollToIndex in it }
                        assertTrue(list[SemanticsActions.ScrollToIndex].action!!.invoke(4))
                        tick()
                        assertTrue(controls(activity).none { config ->
                            config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "刷新工具" }
                        })
                    }
                    tick()
                    agent.send(original)
                    tick()
                    click("前往刷新工具")
                    click("刷新工具")
                    disabled("回到对话")
                    click("停止检查")
                    shows("已停止检查")
                    pending = false
                    click("刷新工具")
                    assertEquals(4, directory.offered().size)
                    scrollIntoTools()
                    click("回到对话")
                    shows("可以重新查询了")
                    assertTrue(agent.draft.isEmpty())
                    click("能力 · 4")
                    scrollIntoTools()
                    click("填回原问题")
                    shows("个人助手")
                    assertEquals(original, agent.draft)

                    agent.draft = ""
                    agent.lines.clear()
                    tick()
                    click("配置地铁查询")
                    scrollIntoTools()
                    click("填入地铁问题")
                    shows("个人助手")
                    assertEquals(subwayExample, agent.draft)
                    click("配置地铁查询")
                    assertTrue(controls(activity).none { config ->
                        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "填入地铁问题" }
                    })
                    activity.onBackPressedDispatcher.onBackPressed()
                    tick()
                    shows("个人助手")
                    assertEquals(subwayExample, agent.draft)
                    assertEquals(2, discoveries)
                    assertTrue(agent.lines.isEmpty())
                    assertFalse(agent.hasTask)
                }
            }
        } finally { scope.cancel() }
    }
}
