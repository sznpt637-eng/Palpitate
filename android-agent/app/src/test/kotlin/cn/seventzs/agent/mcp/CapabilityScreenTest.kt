package cn.seventzs.agent.mcp

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import cn.seventzs.agent.Problem
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Verifies the real screen against a local test provider. No network or device permissions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h1540dp")
class CapabilityScreenTest {
    internal class Provider : McpClient {
        var pending = false
        var fail = false
        var changed = false
        var checks = 0
        override suspend fun discover(): List<JsonObject> {
            checks++
            if (pending) awaitCancellation()
            if (fail) throw Problem("测试服务拒绝了请求")
            return listOf(Json.parseToJsonElement("""
                {"name":"convert","description":"${if (changed) "按新单位换算" else "只读换算"}",
                 "annotations":{"readOnlyHint":true,"destructiveHint":false},
                 "inputSchema":{"type":"object","properties":{"amount":{"type":"integer"}},
                 "required":["amount"],"additionalProperties":false}}
            """).jsonObject)
        }
        override suspend fun call(name: String, arguments: JsonObject): String = error("管理页不可执行业务")
    }

    internal class UI(private val activity: ComponentActivity) {
        fun tick() {
            repeat(2) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
            }
        }

        @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
        private fun nodes(): List<SemanticsConfiguration> {
            val root = activity.window.decorView.allViews.filterIsInstance<RootForTest>().single()
            root.measureAndLayoutForTest()
            fun visit(node: SemanticsNode): List<SemanticsConfiguration> =
                listOf(node.config) + node.children.flatMap(::visit)
            return visit(root.semanticsOwner.rootSemanticsNode)
        }

        private fun text(config: SemanticsConfiguration) =
            config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }

        fun shows(s: String) = assertTrue("缺少 $s", nodes().any { s in text(it) })
        private fun button(s: String) = nodes().single { s == text(it) && SemanticsActions.OnClick in it }
        fun disabled(s: String) = assertTrue(SemanticsProperties.Disabled in button(s))
        fun click(s: String) {
            val node = button(s)
            assertFalse(SemanticsProperties.Disabled in node)
            assertTrue(node[SemanticsActions.OnClick].action!!.invoke())
            tick()
        }
        fun fillConnectionInSameFrame() {
            val fields=nodes().filter { SemanticsActions.SetText in it }
            // Two events can arrive before Compose recomposes the other text field.
            check(fields[0][SemanticsActions.SetText].action!!.invoke(AnnotatedString("单位换算")))
            check(fields[1][SemanticsActions.SetText].action!!.invoke(AnnotatedString("https://mcp.example.org/check")))
            tick()
        }

        fun fill(index: Int, content: String) {
            val node = nodes().filter { SemanticsActions.SetText in it }[index]
            assertTrue(node[SemanticsActions.SetText].action!!.invoke(AnnotatedString(content)))
            tick()
        }
        fun toggleAutomatic() {
            val toggle = nodes().single { it.getOrNull(SemanticsProperties.Role) == Role.Switch }
            assertTrue("只读工具免确认" in text(toggle))
            assertFalse(SemanticsProperties.Disabled in toggle)
            assertTrue(toggle[SemanticsActions.OnClick].action!!.invoke())
            tick()
        }
        fun acceptReadOnly() {
            val checkbox = nodes().single { it.getOrNull(SemanticsProperties.Role) == Role.Checkbox }
            assertTrue(checkbox[SemanticsActions.OnClick].action!!.invoke())
            tick()
        }
    }

    @Test fun connectReviewRevokeStopAndDelete() {
        val provider = Provider()
        val directory = ToolDirectory(ServiceState(), {}, { provider }, {})
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { ctrl ->
            ctrl.get().setContent { MaterialTheme { CapabilityScreen(directory) {} } }
            with(UI(ctrl.get())) {
                tick()
                shows("高德地图")
                shows("Exa 网页搜索")
                click("自定义 MCP")
                fillConnectionInSameFrame()
                click("Bearer")
                fill(2, "test-only-value")
                shows("mcp.example.org")
                click("检查并获取工具")
                assertEquals(1, provider.checks)
                assertTrue(directory.state.grants.isEmpty())
                shows("convert")
                shows("amount")
                click("核对权限")
                disabled("授权只读查询")
                acceptReadOnly()
                click("取消")
                assertTrue(directory.state.grants.isEmpty())
                click("核对权限")
                disabled("授权只读查询")
                acceptReadOnly()
                click("授权只读查询")
                assertEquals(1, directory.state.grants.size)
                assertTrue(directory.state.autoGrants.isEmpty())
                toggleAutomatic()
                assertEquals(directory.state.grants, directory.state.autoGrants)
                assertEquals(1, provider.checks)
                click("刷新工具")
                assertEquals(1, directory.state.grants.size)
                assertEquals(1, directory.automaticCount)
                provider.changed = true
                click("刷新工具")
                assertTrue(directory.state.autoGrants.isEmpty())
                assertTrue(directory.state.grants.isEmpty())
                click("核对权限")
                disabled("授权只读查询")
                acceptReadOnly()
                click("授权只读查询")
                click("撤销授权")
                assertTrue(directory.state.grants.isEmpty())
                click("停用服务")
                assertFalse(directory.state.enabled)
                click("启用并刷新")
                assertEquals(4, provider.checks)
                assertTrue(directory.state.enabled)
                click("修改服务")
                fill(1, "https://other.example.org/mcp")
                disabled("检查并获取工具")
                click("放弃修改")
                provider.fail = true
                click("刷新工具")
                shows("测试服务拒绝了请求")
                provider.pending = true
                click("刷新工具")
                click("停止检查")
                shows("已停止检查")
                click("删除服务")
                click("确认删除")
                assertNull(directory.state.endpoint)
                shows("自定义 MCP")
            }
        }
    }
}

// Isolate the Compose frame clock across Robolectric activities (forkEvery = 1).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h1540dp")
class CapabilityPresetsTest {
    @Test fun choosePresetsWithoutAutoConnectingOrTransferringSecrets() {
        val provider=CapabilityScreenTest.Provider()
        val seen=mutableListOf<Endpoint>()
        val directory=ToolDirectory(ServiceState(), {}, { seen+=it; provider }, {})
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { ctrl ->
            ctrl.get().setContent { MaterialTheme { CapabilityScreen(directory) {} } }
            with(CapabilityScreenTest.UI(ctrl.get())) {
                tick()
                click("选用高德")
                shows("https://mcp.amap.com/mcp")
                disabled("检查并获取工具")
                fill(0,"qa-private-dummy")
                click("放弃修改")
                assertTrue(seen.isEmpty())
                click("选用 Exa")
                shows("https://mcp.exa.ai/mcp")
                assertTrue(seen.isEmpty())
                click("检查并获取工具")
                assertEquals(Endpoint("Exa 网页搜索","https://mcp.exa.ai/mcp", Auth.NONE,""),seen.single())
                assertTrue(directory.offered().isEmpty())
                click("添加 MCP")
                click("选用高德")
                disabled("检查并获取工具")
                fill(0,"qa-second-dummy")
                click("检查并获取工具")
                assertEquals(Endpoint("高德地图","https://mcp.amap.com/mcp",Auth.QUERY_KEY,"qa-second-dummy"),seen.last())
                assertTrue(directory.offered().isEmpty())
                click("切换服务")
                click("切换并检查")
                assertEquals(seen.first(),seen.last())
                assertEquals(3,provider.checks)
                assertEquals("Exa 网页搜索",directory.state.endpoint?.label)
                assertTrue(directory.offered().isEmpty())
            }
        }
    }
}
