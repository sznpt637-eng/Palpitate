package cn.seventzs.agent

import android.content.ComponentName
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import cn.seventzs.agent.lab.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],qualifiers="zh-rCN-w390dp-h844dp")
class DeviceTest {
    @Test fun grantIsBoundToTimePackageAndSingleAttempt() {
        val success=OneRead("ride",10)
        assertTrue(success.consume(90009,true,"ride"))
        assertFalse(success.consume(90009,true,"ride"))
        for(denied in listOf(OneRead("ride",10).apply { close() }, OneRead("ride",10).apply {
            assertFalse(consume(11,true,"different"))
        }, OneRead("ride",10).apply { assertFalse(consume(12,false,"ride")) })) {
            assertFalse(denied.consume(200,true,"ride"))
        }
        assertFalse(OneRead("ride",10).consume(90010,true,"ride"))
        assertFalse(OneRead("ride",10).consume(9,true,"ride"))
    }
    @Test fun amountMustBeAnIndependentLabel() {
        for(label in listOf("¥18.60","￥18.6","18.60元","预估价：18.6 元","合计 ¥ 18.60"))
            assertEquals(1860,VisiblePrices.parse(label))
        for(label in listOf("验证码 1234","价格未知","18.6","余额 18.60元","电话 13800000000",
            "¥18.60 立减5元","¥-1.00","¥0","1.235元","¥10000","¥18.60-24.00"))
            assertNull(label,VisiblePrices.parse(label))
        assertEquals("¥0.09",VisiblePrices.label(9))
    }
    @Suppress("DEPRECATION")
    @Test fun hiddenAndSensitiveBranchesNeverSupplyAmounts() {
        fun node(value:String,pkg:String="ride")=AccessibilityNodeInfo.obtain().apply {
            packageName=pkg
            isVisibleToUser=true
            text=value
        }
        val page=node("优惠")
        val secret=node("11元").apply { isPassword=true }
        shadowOf(secret).addChild(node("12元"))
        listOf(secret,node("13元").apply { isEditable=true },node("14元","other"),
            node("15元").apply { isVisibleToUser=false },node("16元").apply { isAccessibilityDataSensitive=true },
            node("¥18.60"),node("18.60元"),node("21.80元")).forEach { shadowOf(page).addChild(it) }
        assertEquals(listOf(1860,2180),VisiblePrices.collect(page,"ride"))
        assertTrue(VisiblePrices.collect(page,"other").isEmpty())
    }
    @Test fun noRepeatedActionAndLateFrameIsIgnored() {
        val plan=Plan(Scenario.RIDE,Preference.LOW)
        val task=Executor(plan)
        val policy=Policy()
        val first=task.dispatch(policy)!!
        assertNull(task.dispatch(policy))
        task.settle(first.copy(),policy)
        assertEquals(0,task.state.cursor)
        task.settle(first,policy)
        assertEquals(1,task.state.cursor)
        val next=task.dispatch(policy)!!
        task.stop()
        task.settle(next,policy)
        assertEquals(Phase.STOPPED,task.state.phase)
        assertEquals(1,task.state.cursor)
    }
    @Test fun revocationWhileWaitingForLayoutBlocksVerification() {
        val task=Executor(Plan(Scenario.RIDE,Preference.LOW))
        val first=task.dispatch(Policy())!!
        task.settle(first,Policy(read=false))
        assertEquals(Phase.BLOCKED,task.state.phase)
        assertEquals(0,task.state.cursor)
    }
    @Suppress("DEPRECATION")
    @Test fun practiceIsPrivateAndServiceRequiresSystemBinding() {
        val app=RuntimeEnvironment.getApplication()
        val pm=app.packageManager
        assertFalse(pm.getActivityInfo(ComponentName(app,PracticeActivity::class.java),0).exported)
        val service=pm.getServiceInfo(ComponentName(app,PriceAccessService::class.java),0)
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE",service.permission)
        assertNull(PriceAccessService.active)
    }
    @Test fun practiceViewsAcceptAccessibilityClickSetTextAndScroll() {
        Robolectric.buildActivity(PracticeActivity::class.java).setup().use { ctrl ->
            val host=ctrl.get()
            fun waitFrame() { shadowOf(Looper.getMainLooper()).idleFor(300,TimeUnit.MILLISECONDS) }
            fun click(id:Int) {
                assertTrue(host.findViewById<Button>(id).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,null))
                waitFrame()
            }
            for((id,price) in listOf(R.id.ride_a to "¥21.80",R.id.ride_b to "¥18.60")) {
                click(id)
                click(R.id.ride_search)
                val input=host.findViewById<EditText>(R.id.ride_input)
                val args=Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"北邮西门") }
                assertTrue(input.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT,args))
                waitFrame()
                assertEquals("北邮西门",input.text.toString())
                val scroll=host.findViewById<ScrollView>(R.id.ride_list)
                assertTrue(scroll.canScrollVertically(1))
                assertTrue(scroll.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,null))
                waitFrame()
                assertEquals(price,host.findViewById<TextView>(R.id.ride_price).text.toString())
            }
            assertNull(shadowOf(host).nextStartedActivity)
        }
    }
}
