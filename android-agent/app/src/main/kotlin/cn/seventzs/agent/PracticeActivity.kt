package cn.seventzs.agent

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import cn.seventzs.agent.lab.*
import kotlinx.coroutines.*

/** A private target with real native controls and synthetic amounts. */
class PracticeActivity:ComponentActivity() {
    private lateinit var source:TextView
    private lateinit var status:TextView
    private lateinit var body:LinearLayout
    private lateinit var run:Button
    private var job:Job?=null
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun label(value:String,size:Float,id:Int=View.NO_ID)=TextView(this).apply {
        this.id=id
        text=value
        textSize=size
        setTextColor(Color.rgb(15,74,64))
        setPadding(0,dp(5),0,dp(5))
    }
    private fun button(value:String,id:Int=View.NO_ID,click:()->Unit)=Button(this).apply {
        this.id=id
        text=value
        filterTouchesWhenObscured=true
        setOnClickListener { click() }
    }
    private fun pair(a:View,b:View)=LinearLayout(this).apply {
        for(v in listOf(a,b)) addView(v,LinearLayout.LayoutParams(0,-2,1f))
    }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        val panel=column()
        panel.setBackgroundColor(Color.rgb(242,248,245))
        ViewCompat.setOnApplyWindowInsetsListener(panel) { v,insets ->
            val safe=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(dp(16)+safe.left,safe.top+dp(8),dp(16)+safe.right,safe.bottom+dp(8))
            insets
        }
        panel.addView(label("练习页  /  虚构报价",21f))
        status=label("点开始，用真实控件核对两份报价。也可以手动练习。",15f)
        status.minLines=2
        panel.addView(status)
        run=button("开始自检") { if(job!=null) stop() else startCheck() }
        panel.addView(pair(run,button("退出练习") { stop();finish() }))
        panel.addView(pair(button("平台 A",R.id.ride_a){show(Provider.A)},
            button("平台 B",R.id.ride_b){show(Provider.B)}))
        source=label("",18f,R.id.ride_source)
        panel.addView(source)
        body=column()
        panel.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(panel)
        show(Provider.A)
    }
    private fun show(provider:Provider) {
        source.text=provider.label
        body.removeAllViews()
        body.addView(button("搜索目的地",R.id.ride_search) {
            body.removeAllViews()
            val input=EditText(this).apply {
                id=R.id.ride_input
                setSingleLine()
                hint="请输入北邮西门"
                setTextColor(Color.BLACK)
            }
            body.addView(input)
            input.doAfterTextChanged { value ->
                if(body.childCount>1) body.removeViewAt(1)
                if(value.toString()==Scenario.RIDE.query) showResults(provider)
            }
        })
    }
    private fun showResults(provider:Provider) {
        val list=ScrollView(this).apply { id=R.id.ride_list }
        val content=column()
        val hint=label("已找到路线，向下滚动查看报价 ↓",16f)
        hint.gravity=Gravity.CENTER
        content.addView(hint)
        val a=provider==Provider.A
        content.addView(label(if(a) "¥21.80" else "¥18.60",24f,R.id.ride_price))
        content.addView(label(if(a) "4 分钟" else "8 分钟",18f,R.id.ride_minutes))
        content.setPadding(0,0,0,dp(12))
        list.addView(content)
        body.addView(list,LinearLayout.LayoutParams(-1,0,1f))
        list.doOnLayout { hint.layoutParams=hint.layoutParams.apply { height=list.height } }
    }
    private fun stop() {
        job?.cancel()
        job=null
        status.text="自检已停止"
        run.text="重新自检"
    }
    override fun onPause() { if(job!=null) stop();super.onPause() }
    override fun onWindowFocusChanged(hasFocus:Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if(!hasFocus && job!=null) stop()
    }

    private fun startCheck() {
        val service=PriceAccessService.active
        if(service==null) { status.text="请返回联调页开启单次读价服务，或手动练习。";return }
        run.text="停止"
        val plan=Plan(Scenario.RIDE,Preference.LOW)
        val port=AndroidDevice(this,service)
        val engine=Executor(plan,port)
        val policy=Policy(images=false)
        job=lifecycleScope.launch(start=CoroutineStart.LAZY) {
            try {
                while(engine.state.phase==Phase.RUNNING) {
                    status.text=getString(R.string.practice_progress,engine.state.cursor+1,plan.steps.size,engine.state.summary)
                    delay(350)
                    val step=engine.dispatch(policy) ?: break
                    // Wait for accessibility callbacks, layout and smooth scrolling. Never retry an action.
                    for(attempt in 1..10) {
                        delay(160)
                        if(runCatching { Verifier.verify(step,port.capture(),plan.scenario.query) }.isSuccess) break
                    }
                    engine.settle(step,policy)
                }
                val result=engine.state
                status.text=if(result.phase==Phase.REVIEW) {
                    "自检完成 · "+result.quotes.joinToString(" / "){it.price}+"\n低价为 "+result.best!!.provider.label
                } else result.summary
            } finally {
                engine.stop()
                job=null
                run.text="重新自检"
            }
        }
        job?.start()
    }
}
