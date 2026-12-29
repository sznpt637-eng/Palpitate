package cn.seventzs.agent.mcp

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import dev.xiaoman.api.*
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
class AmapColdHomeTest {
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun tap(a: MainActivity, label: String) {
        val node = a.window.decorView.allViews.filterIsInstance<RootForTest>().single()
        node.measureAndLayoutForTest()
        fun descendants(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::descendants)
        val target=descendants(node.semanticsOwner.rootSemanticsNode).single {
            SemanticsActions.OnClick in it.config &&
                (it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { part -> part.text == label } ||
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label)==true)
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

    @Test fun refreshElevenToolsFromHomeWithoutPermissionChangesOrAutomaticRequests() {
        val amap=McpPreset.AMAP.blank().copy(secret="offline-only-map")
        val names=listOf("maps_direction_transit_integrated","maps_geo")+(1..9).map { "lookup_$it" }
        val definitions=names.map { name -> buildJsonObject {
            put("name",name)
            put("description","按给定地点查询")
            putJsonObject("inputSchema") {
                put("type","object")
                putJsonObject("properties") { putJsonObject("address") { put("type","string") } }
            }
        } }
        val fingerprints=catalog(amap,definitions).map { it.fingerprint }.toSet()
        var discoveries=0
        var calls=0
        var models=0
        var failing=true
        val server=object: McpClient {
            override suspend fun discover(): List<JsonObject> {
                discoveries++
                if(failing) throw cn.seventzs.agent.Problem("测试未连接")
                return definitions
            }
            override suspend fun call(name: String, arguments: JsonObject):String {
                calls++
                error("no approval")
            }
        }
        lateinit var agent: Agent
        val dir=ToolDirectory(ServiceState(endpoint=amap,enabled=true,grants=fingerprints),{}, { server }) {
            agent.onToolsChanged()
        }
        val scope=CoroutineScope(Dispatchers.Main + SupervisorJob())
        agent=Agent(scope,{Settings(token="fixture-model-only")},{},{_,_,_,_-> error("weather")},{fail()},{fail()},
            complete={ _,_ ->
                models++
                val alias=dir.state.entries.single { it.name=="maps_geo" }.spec.name
                ChatResponse("",listOf(ToolCall("step1",alias,"""{"address":"北邮西门"}""")),"tool_calls")
            },remote=dir)
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
                val activity=ctrl.get()
                activity.setContent { activity.Home(agent,dir) }
                with(CapabilityScreenTest.UI(activity)) {
                    tick()
                    shows("高德地图 · 待刷新 · 11 项待复核")
                    assertEquals(0,discoveries)
                    tap(activity,"查询路程")
                    tick()
                    val draft=agent.draft
                    assertTrue("北邮西门" in draft)
                    tap(activity,"刷新高德工具")
                    tick()
                    shows("测试未连接")
                    assertTrue(dir.offered().isEmpty())
                    assertEquals(draft,agent.draft)
                    failing=false
                    tap(activity,"刷新高德工具")
                    tick()
                    val deadline=System.nanoTime()+5_000_000_000L
                    while(dir.offered().size!=11 && System.nanoTime()<deadline) { Thread.sleep(8); tick() }
                    tick()
                    shows("高德地图 · 已启用 11 个工具")
                    assertEquals(2,discoveries)
                    assertEquals(fingerprints,dir.state.grants)
                    assertEquals(draft,agent.draft)
                    assertEquals(0,models)
                    assertEquals(0,calls)
                    assertTrue(dir.state.autoGrants.isEmpty())
                    tap(activity,"只读工具免确认")
                    tick()
                    assertEquals(11,dir.automaticCount)
                    assertEquals(fingerprints,dir.state.autoGrants)
                    assertEquals(draft,agent.draft)
                    shows("11 / 11")
                    shows("mcp.amap.com")
                    tap(activity,"只读工具免确认")
                    tick()
                    assertEquals(0,dir.automaticCount)
                    assertEquals(fingerprints,dir.state.grants)
                    assertEquals(2,discoveries)
                    assertEquals(0,models)
                    assertEquals(0,calls)
                    tap(activity,"发送")
                    tick()
                    assertEquals(1,models)
                    assertEquals("maps_geo",agent.review?.tool)
                    assertEquals(0,calls)
                    shows("允许本次查询")
                    agent.stop()
                }
            }
        } finally { scope.cancel() }
    }
}
