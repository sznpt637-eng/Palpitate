package cn.seventzs.agent

import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import cn.seventzs.agent.mcp.CapabilityScreenTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Starts with no model account, no map account and no tools. Exercise the real composer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w375dp-h834dp-520dpi")
class RouteClarificationUiTest {
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun tapSend(a:MainActivity) {
        val root=a.window.decorView.allViews.filterIsInstance<RootForTest>().single()
        root.measureAndLayoutForTest()
        fun visit(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::visit)
        val target=visit(root.semanticsOwner.rootSemanticsNode).single {
            SemanticsActions.OnClick in it.config &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("发送")==true
        }
        assertFalse(SemanticsProperties.Disabled in target.config)
        assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
    }

    @Test fun noCredentialsRequiredToAskCollectCancelAndEdit() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val activity=ctrl.get()
            val owner=ViewModelProvider(activity)[AgentViewModel::class.java]
            val a=owner.agent
            assertTrue(a.config.token.isEmpty())
            assertTrue(owner.directory.offered().isEmpty())
            with(CapabilityScreenTest.UI(activity)) {
                fun say(text: String) {
                    fill(0,text)
                    tapSend(activity)
                    tick()
                }
                tick()
                say("查地铁路线")
                shows("从哪里出发")
                shows("本机补充路线")
                say("北邮西门")
                shows("从「北邮西门」出发")
                click("取消")
                assertFalse(a.hasTask)
                say("查地铁路线")
                say("去北京南站")
                shows("去「北京南站」，从哪里出发")
                say("北邮西门")
                shows("还没有联网")
                assertEquals("从北邮西门到北京南站，坐地铁怎么走？", a.draft)
                assertTrue(a.lines.none { it.log || it.error })
                assertFalse(a.hasTask)
                assertNull(a.review)
                assertTrue(owner.directory.state.entries.isEmpty())
                fill(0,"从北邮东门到北京南站，坐地铁怎么走？")
                assertTrue(a.draft.contains("北邮东门"))
            }
        }
    }
}
