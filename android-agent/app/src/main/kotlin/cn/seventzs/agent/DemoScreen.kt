package cn.seventzs.agent

import androidx.core.content.edit

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.seventzs.agent.lab.*
import cn.seventzs.agent.lab.State
import kotlinx.coroutines.delay

@Composable
internal fun ColumnScope.DemoScreen(close:()->Unit) {
    BackHandler { close() }
    val focus=LocalFocusManager.current
    val prefs=LocalContext.current.getSharedPreferences("demo-only",Context.MODE_PRIVATE)
    val memory=remember { SessionMemory() }
    var pref by remember { mutableStateOf(if(prefs.getBoolean("fast",false)) Preference.FAST else Preference.LOW) }
    var policy by remember { mutableStateOf(Policy()) }
    var engine by remember { mutableStateOf<Executor?>(null) }
    var state by remember { mutableStateOf<State?>(null) }
    var auto by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf(Scenario.RIDE.sample) }
    var message by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    val scroll=rememberScrollState()
    val green=MaterialTheme.colorScheme.primary
    fun start(automatic:Boolean) {
        focus.clearFocus()
        val plan=Planner.parse(input,memory,pref)
        if(plan==null) { message="请先选上方示例，比较后可输入「换成最快的」。"; return }
        engine?.stop()
        memory.remember(plan)
        engine=Executor(plan)
        state=engine!!.state
        message=""
        auto=automatic
    }
    fun advance() {
        engine?.advance(policy)
        state=engine?.state
        if(state?.phase!=Phase.RUNNING) auto=false
    }
    fun stop() {
        auto=false
        engine?.stop()
        state=engine?.state
    }
    LaunchedEffect(engine,auto) {
        val current=engine
        while(auto && current===engine && state?.phase==Phase.RUNNING) {
            delay(620)
            if(auto && current===engine) advance()
        }
    }
    val snapshot=state
    val running=snapshot?.phase==Phase.RUNNING
    val review=snapshot?.phase==Phase.REVIEW
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick=close) { Text("返回") }
        Text("离线演示",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
        TextButton(onClick={stop(); memory.clear(); state=null; engine=null; message=""; input=Scenario.RIDE.sample}) {
            Text("重置任务")
        }
    }
    Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal=16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("虚拟界面和报价 · 不联网、不操作手机、不下单",color=green,fontSize=13.sp)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Scenario.entries.forEach { scenario ->
                FilterChip(input==scenario.sample,onClick={input=scenario.sample; message=""},enabled=!running && !review,
                    label={Text(scenario.title)})
            }
        }
        OutlinedTextField(input,{input=it.take(80);message=""},Modifier.fillMaxWidth(),
            enabled=!running && !review, label={Text("本地指令")},maxLines=2)
        if(message.isNotEmpty()) Text(message,color=MaterialTheme.colorScheme.error)
        Surface(shape=MaterialTheme.shapes.extraLarge,color=Color(0xff103F38),modifier=Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                val total=snapshot?.plan?.steps?.size ?: 0
                Text(if(snapshot==null) "准备就绪  /  可单步调试" else
                    "${snapshot.plan.scenario.query}   ·   ${snapshot.cursor} / $total",
                    color=Color(0xff9CDFC4),fontSize=13.sp)
                Text(snapshot?.summary ?: "从一条指令开始",fontSize=21.sp,fontWeight=FontWeight.Bold,color=Color.White)
                if(snapshot!=null) {
                    LinearProgressIndicator(progress={snapshot.cursor.toFloat()/total},modifier=Modifier.fillMaxWidth(),
                        color=Color(0xff96E5BA),trackColor=Color(0xff36665E))
                    snapshot.quotes.forEach { q ->
                        val chosen=q==snapshot.best
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(q.provider.label,color=Color.White)
                                Text(q.reader.label+" · "+q.minutes+" 分钟",fontSize=12.sp,color=Color(0xffB7DCD3))
                            }
                            Text(q.price,fontSize=20.sp,color=if(chosen) Color(0xffA5F4C3) else Color.White)
                        }
                    }
                    if(snapshot.best!=null) Text("选择依据 · "+snapshot.plan.preference.label,color=Color.White)
                } else Text("先读页面，再比较价格和时间。点「单步」可逐步核对每次操作。",color=Color(0xffD1E8E1))
            }
        }
        if(snapshot!=null && snapshot.phase in setOf(Phase.REVIEW,Phase.CONFIRMED)) {
            val next=if(snapshot.plan.preference==Preference.LOW) "换成最快的" else "换成最便宜的"
            OutlinedButton(onClick={input=next;start(true)}) { Text(next+" · 继续比较") }
        }
        if(snapshot!=null && snapshot.log.isNotEmpty()) {
            Text("执行记录",fontWeight=FontWeight.Bold)
            snapshot.log.asReversed().forEachIndexed { index,line ->
                Text("${snapshot.log.size-index}.   $line",fontSize=14.sp,color=if(index==0) green else Color(0xff506762))
            }
        }
        HorizontalDivider()
        TextButton(onClick={ advanced=!advanced }) {Text(if(advanced) "收起演示设置" else "演示权限与偏好记忆")}
        if(advanced) {
            Text("默认优先低价，开启后优先比较时间。此偏好保存在本机。",fontSize=13.sp)
            DemoSwitch("记住优先最快",pref==Preference.FAST) {
                pref=if(it) Preference.FAST else Preference.LOW
                prefs.edit { putBoolean("fast",it) }
            }
            Text("以下权限只影响本次离线演示",color=green,fontSize=13.sp)
            DemoSwitch("模拟操作",policy.actions) { policy=policy.copy(actions=it) }
            DemoSwitch("读取示例页面",policy.read) { policy=policy.copy(read=it) }
            DemoSwitch("数字图片识别",policy.images) { policy=policy.copy(images=it) }
            Provider.entries.forEach { p ->
                DemoSwitch(p.label,p !in policy.denied) {
                    policy=policy.copy(denied=if(it) policy.denied-p else policy.denied+p)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    Surface(color=Color.White) {
        Row(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(review) {
                OutlinedButton(onClick={stop()}) {Text("取消")}
                Button(onClick={engine?.approve(snapshot,policy);state=engine?.state},modifier=Modifier.weight(1f)) {
                    Text("确认模拟选择")
                }
            } else {
                if(running) TextButton(onClick={stop()}) {Text("停止")}
                OutlinedButton(onClick={if(!running) start(false); if(state?.phase==Phase.RUNNING) advance()},
                    enabled=!auto) {Text("单步")}
                Button(onClick={ if(running) auto=!auto else start(true) },modifier=Modifier.weight(1f)) {
                    Text(if(auto) "暂停" else if(running) "继续" else "运行示例")
                }
            }
        }
    }
}

@Composable
private fun DemoSwitch(label:String,value:Boolean,change:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f))
        Switch(value,change)
    }
}
