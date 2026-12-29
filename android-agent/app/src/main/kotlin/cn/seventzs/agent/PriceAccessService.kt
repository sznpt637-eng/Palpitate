package cn.seventzs.agent

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.*
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal object VisiblePrices {
    // Only accept an entire short label with an explicit currency unit. Never keep the raw text.
    private val amount=Regex("""(?:(?:预估价|预估费用|合计|实付|应付|总价|价格)\s*[:：]?\s*)?(?:[¥￥]\s*([0-9]{1,4}(?:\.[0-9]{1,2})?)\s*元?|([0-9]{1,4}(?:\.[0-9]{1,2})?)\s*元)""")
    fun parse(text:CharSequence?):Int? {
        if(text==null || text.length !in 2..32) return null
        val m=amount.matchEntire(text.toString().trim()) ?: return null
        val value=m.groupValues[1].ifEmpty { m.groupValues[2] }
        return (value.substringBefore('.').toInt()*100+
            value.substringAfter('.',"").padEnd(2,'0').toInt()).takeIf { it>0 }
    }
    fun label(cents:Int)="¥"+(cents/100)+"."+(cents%100).toString().padStart(2,'0')

    fun collect(root:AccessibilityNodeInfo,pkg:String):List<Int> {
        val results=linkedSetOf<Int>()
        var remaining=180
        val deadline=SystemClock.elapsedRealtime()+1200L
        fun visit(node:AccessibilityNodeInfo,depth:Int) {
            remaining--
            if(node.packageName?.toString()!=pkg || node.isPassword || node.isEditable ||
                !node.isVisibleToUser || (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive)) return
            (parse(node.text) ?: parse(node.contentDescription))?.let(results::add)
            if(depth>=12) return
            for(i in 0 until node.childCount.coerceAtMost(60)) {
                if(remaining<=0 || results.size>=8 || SystemClock.elapsedRealtime()>=deadline) break
                val child=node.getChild(i) ?: continue
                try { visit(child,depth+1) } finally { child.releaseNode() }
            }
        }
        visit(root,0)
        return results.toList()
    }
}

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.releaseNode() {
    if(Build.VERSION.SDK_INT<33) recycle()
}

internal class OneRead(val pkg:String,private val start:Long) {
    private var spent=false
    fun close() { spent=true }
    fun valid(now:Long)=!spent && now-start in 0L until 90000L
    fun consume(now:Long,allowed:Boolean,activePackage:String?):Boolean {
        val open=valid(now)
        spent=true
        return open && allowed && activePackage==pkg
    }
}

internal data class Reading(val pkg:String,val time:String,val amounts:List<Int>)

class PriceAccessService:AccessibilityService() {
    companion object {
        internal var active by mutableStateOf<PriceAccessService?>(null)
            private set
    }
    private val main=Handler(Looper.getMainLooper())
    private var bar:LinearLayout?=null
    private var grant:OneRead?=null
    private val expiry=Runnable { cancel("本次读价已超时") }
    private val screenOff=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            if(intent.action==Intent.ACTION_SCREEN_OFF) cancel("屏幕已关闭，本次授权失效")
        }
    }
    internal var readings by mutableStateOf(emptyList<Reading>())
        private set
    internal var status by mutableStateOf("")
        private set
    internal val unlocked get()=getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this,screenOff,IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onServiceConnected() { active=this }
    override fun onAccessibilityEvent(event:AccessibilityEvent?) = Unit
    override fun onInterrupt() { cancel("系统中断了本次读价") }
    override fun onUnbind(intent:Intent?):Boolean { disconnect();return super.onUnbind(intent) }
    override fun onDestroy() { disconnect();unregisterReceiver(screenOff);super.onDestroy() }
    private fun disconnect() {
        if(active===this) active=null
        cancel()
        clearResults()
    }
    internal fun clearResults() { readings=emptyList();status="" }
    internal fun cancel(message:String="已取消本次读价") {
        if(grant!=null) status=message
        grant?.close()
        grant=null
        main.removeCallbacks(expiry)
        bar?.let { runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(it) } }
        bar=null
    }
    internal fun begin(entry:Entry,allow:()->Boolean) {
        check(active===this && entry.pkg!=packageName && unlocked && allow())
        cancel()
        val ticket=OneRead(entry.pkg,SystemClock.elapsedRealtime())
        grant=ticket
        status="等待你在目标应用点读取"
        try {
            val pane=LinearLayout(this).apply {
                setBackgroundColor(0xff103F38.toInt())
                gravity=Gravity.CENTER
                addView(TextView(context).apply {
                    text=entry.name.take(7)
                    maxLines=1
                    setPadding(10,0,10,0)
                    setTextColor(0xffffffff.toInt())
                })
                addView(Button(context).apply {
                    text="读取金额"
                    filterTouchesWhenObscured=true
                    setOnClickListener { if(grant===ticket) takeReading(ticket,allow) }
                })
                addView(Button(context).apply {
                    text="取消"
                    setOnClickListener { if(grant===ticket) cancel() }
                })
            }
            bar=pane
            val params=WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL }
            getSystemService(WindowManager::class.java).addView(pane,params)
            main.postDelayed(expiry,90000L)
        } catch(e:Exception) { cancel("无法显示单次读价面板");throw e }
    }
    private fun takeReading(ticket:OneRead,allow:()->Boolean) {
        val outcome=try {
            check(active===this && unlocked && allow() && ticket.pkg !in blockedApps() &&
                ticket.valid(SystemClock.elapsedRealtime()))
            val root=checkNotNull(rootInActiveWindow)
            try {
                check(ticket.consume(SystemClock.elapsedRealtime(),allow(),root.packageName?.toString()))
                check(root.refresh() && root.packageName?.toString()==ticket.pkg)
                val found=VisiblePrices.collect(root,ticket.pkg)
                check(unlocked && allow() && grant===ticket)
                if(found.isEmpty()) "未找到独立的金额标签，请手动核对"
                else {
                    val time=LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    readings=(listOf(Reading(ticket.pkg,time,found))+readings).take(2)
                    "已读取 ${found.size} 个候选金额，请返回个人助手核对"
                }
            } finally { root.releaseNode() }
        } catch(_:Exception) { "页面、授权或时间不符，已停止" }
        cancel(outcome)
        Toast.makeText(this,outcome,Toast.LENGTH_SHORT).show()
    }
}
