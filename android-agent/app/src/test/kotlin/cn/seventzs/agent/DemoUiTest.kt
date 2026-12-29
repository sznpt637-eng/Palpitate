package cn.seventzs.agent

import android.os.Looper
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Exercise the actual Compose callbacks and recomposition without a connected device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h844dp")
class DemoUiTest {
    private class Ui(val activity: MainActivity) {
        fun tick(ms: Long = 150) {
            // Robolectric resets its main looper between tests. Flush Compose's snapshots too.
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
        @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
        private fun nodes(): List<SemanticsNode> {
            val root=activity.window.decorView.allViews.filterIsInstance<RootForTest>().single()
            // LazyColumn creates visible rows during layout, after composition.
            root.measureAndLayoutForTest()
            fun visit(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::visit)
            return visit(root.semanticsOwner.rootSemanticsNode)
        }
        private fun text(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }
        private fun has(s:String)=nodes().any { text(it).contains(s) }
        fun awaitLabel(s:String) {
            // Coroutine delays and PackageManager queries can use real background threads.
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(16)
            while (System.nanoTime()<deadline) {
                tick(100)
                if (has(s)) return
                Thread.sleep(45)
            }
            shows(s)
        }
        fun toggleAfter(s:String) {
            val after=nodes().dropWhile { text(it)!=s }
            val toggle=after.first { SemanticsProperties.ToggleableState in it.config }
            assertTrue(toggle.config[SemanticsActions.OnClick].action!!.invoke())
            tick()
        }
        fun disabled(s:String) {
            val control=nodes().single { s==text(it) && SemanticsActions.OnClick in it.config }
            assertTrue(SemanticsProperties.Disabled in control.config)
        }
        fun shows(s: String) {
            val labels=nodes().map { text(it)+" "+it.boundsInRoot }
            assertTrue("Missing $s among $labels",labels.any { it.contains(s) })
        }
        fun click(s: String) {
            val choices=nodes().filter { s==text(it) && SemanticsActions.OnClick in it.config }
            assertEquals("Button $s among "+nodes().map(::text),1,choices.size)
            val config=choices.single().config
            assertFalse("Disabled $s",SemanticsProperties.Disabled in config)
            assertTrue(config[SemanticsActions.OnClick].action!!.invoke())
            tick()
        }
    }
    @Test fun offlineFlowAndPersistentLaunchPermissionsWithoutKey() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            with(Ui(ctrl.get())) {
                tick()
                click("语义实验")
                shows("模拟首选 · 云帆出行")
                click("换成最快的")
                shows("模拟首选 · 青禾出行")
                click("缺少信息")
                shows("请补充出发地、目的地")
                click("从北邮西门出发")
                click("去北京南站")
                shows("准备叫车")
                click("清空上下文")
                shows("上下文已清空")
                click("返回")
                assertNull(shadowOf(activity).nextStartedActivity)
                click("设备联调")
                shows("无障碍服务未连接")
                disabled("选择应用读价")
                click("返回")
                stepCompareAndConfirm()
                mealFailsClosedWhenImageReadingIsDisabled()
                denySurvivesLeavingAndReopeningPicker()
            }
        }
    }

    private fun Ui.stepCompareAndConfirm() {
        click("离线演示")
        shows("从一条指令开始")
        repeat(10) { click("单步") }
        shows("待确认 · 云帆出行 ¥18.60")
        click("确认模拟选择")
        shows("已确认模拟选择，未下单")
        click("换成最快的 · 继续比较")
        awaitLabel("待确认 · 青禾出行 ¥21.80")
        click("取消")
        shows("已取消")
        click("返回")
        shows("本机应用")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun Ui.mealFailsClosedWhenImageReadingIsDisabled() {
        click("离线演示")
        click("外卖搜索")
        click("演示权限与偏好记忆")
        toggleAfter("数字图片识别")
        repeat(10) { click("单步") }
        shows("已停止 · 本地数字识别已关闭")
        shows("¥24.90")
        click("重置任务")
        shows("从一条指令开始")
        click("打开应用")
        click("单步")
        shows("示例地图已打开")
        assertNull(shadowOf(activity).nextStartedActivity)
        click("返回")
    }

    private fun Ui.denySurvivesLeavingAndReopeningPicker() {
        val pm=shadowOf(activity.packageManager)
        val component=ComponentName("org.example.places","org.example.places.Maps")
        pm.addActivityIfNotPresent(component).apply {
            enabled=true
            exported=true
            applicationInfo.enabled=true
            nonLocalizedLabel="城市地图"
        }
        pm.addIntentFilterForActivity(component,IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
        tick()
        click("本机应用")
        awaitLabel(component.packageName)
        toggleAfter(component.packageName)
        assertTrue(component.packageName in activity.blockedApps())
        disabled("打开")
        click("返回")
        click("本机应用")
        awaitLabel(component.packageName)
        disabled("打开")
        click("刷新")
        awaitLabel(component.packageName)
        disabled("打开")
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
