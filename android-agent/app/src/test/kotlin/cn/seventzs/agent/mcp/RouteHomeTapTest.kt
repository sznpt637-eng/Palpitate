package cn.seventzs.agent.mcp

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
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

/** Physical down/up events delivered inside a simulated Activity, not to the user's phone.
 * Redmi K70 Ultra is 1220 x 2712 at 520 dpi (roughly 375 x 834 dp). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w375dp-h834dp-520dpi")
class RouteHomeTapTest {
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun tap(a: MainActivity, label: String) {
        val node = a.window.decorView.allViews.filterIsInstance<RootForTest>().single()
        node.measureAndLayoutForTest()
        fun descendants(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::descendants)
        val target=descendants(node.semanticsOwner.rootSemanticsNode).single {
            SemanticsActions.OnClick in it.config &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { part -> part.text == label }
        }
        assertFalse(SemanticsProperties.Disabled in target.config)
        val point=target.boundsInWindow.center
        val start=SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,point.x,point.y,0)
            try {
                event.source=InputDevice.SOURCE_TOUCHSCREEN
                assertTrue("pointer not accepted at " + label + " " + point, a.dispatchTouchEvent(event))
            } finally { event.recycle() }
            SystemClock.sleep(40)
        }
    }

    @Test fun touchColdMapHomeThenRefreshOnlyTheCatalog() {
        val amap = McpPreset.AMAP.blank().copy(secret="offline-map-fixture")
        var discoveries=0
        val local = object: McpClient {
            override suspend fun discover(): List<JsonObject> {
                discoveries++
                return listOf(Json.parseToJsonElement("""
                    {"name":"maps_direction_transit_integrated","description":"查询公交路径",
                    "inputSchema":{"type":"object","properties":{"origin":{"type":"string"}}}}
                """).jsonObject)
            }
            override suspend fun call(name: String, arguments: JsonObject): String = error("unexpected query")
        }
        val dir = ToolDirectory(ServiceState(endpoint=amap,enabled=true,inactive=listOf(McpPreset.EXA.blank())), {},
            { local }) {}
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val agent = Agent(scope, { Settings(token="dummy-model-token") }, {},
            { _,_,_,_ -> error("weather") }, { fail() }, { fail() },
            complete={ _,_ -> error("no model calls") }, remote=dir)
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
                val activity=ctrl.get()
                activity.setContent { activity.Home(agent,dir) }
                with(CapabilityScreenTest.UI(activity)) {
                    tick()
                    shows("高德地图 · 待刷新工具")
                    tap(activity,"高德地图 · 待刷新工具")
                    tick()
                    shows("能力管理")
                    shows("刷新工具")
                    assertEquals(0,discoveries)
                    activity.onBackPressedDispatcher.onBackPressed()
                    tick()
                    shows("配置地铁查询")
                    tap(activity,"配置地铁查询")
                    tick()
                    shows("能力管理")
                    shows("刷新工具")
                    assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    assertEquals(0,discoveries)
                    tap(activity,"刷新工具")
                    tick()
                    assertEquals(1,discoveries)
                    shows("已连接")
                    shows("优先显示公交路径规划")
                    assertTrue(dir.offered().isEmpty())
                    assertFalse(agent.hasTask)
                }
            }
        } finally { scope.cancel() }
    }
}
