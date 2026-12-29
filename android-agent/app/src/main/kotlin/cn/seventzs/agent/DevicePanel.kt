package cn.seventzs.agent

import android.app.Activity
import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ColumnScope.DevicePanel(host:Activity,pick:()->Unit,close:()->Unit) {
    BackHandler { close() }
    val service=PriceAccessService.active
    var error by remember { mutableStateOf("") }
    fun open(intent:Intent) {
        error=""
        try { host.startActivity(intent) }
        catch(_:Exception) { error="无法打开，请从系统设置查找无障碍服务。" }
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick=close) { Text("返回") }
        Text("设备联调",style=MaterialTheme.typography.titleLarge)
    }
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp)) {
        Surface(color=Color(0xff103F38),shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(if(service==null) "无障碍服务未连接" else "无障碍服务已连接",fontSize=20.sp,
                    fontWeight=FontWeight.Bold,color=Color.White)
                Text("仅在你发起任务后读取页面。练习页可操作指定控件，外部应用只读一次金额。无需 API Key。",color=Color(0xffd6ede7))
                Button(onClick={open(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))}) {
                    Text("打开无障碍设置")
                }
            }
        }
        Text("如需体验，请在系统中查看「个人助手 · 单次读价」的授权说明并自行决定是否开启。可随时在同一处关闭。",fontSize=14.sp)
        if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        HorizontalDivider()
        Text("1   练习页自检",fontWeight=FontWeight.Bold,fontSize=18.sp)
        Text("在助手内部点击、填入北邮西门、滚动并核对两条虚构报价。进入后点开始，可随时停止。")
        OutlinedButton(onClick={open(Intent(host,PracticeActivity::class.java))},
            modifier=Modifier.fillMaxWidth()) { Text("进入练习页") }
        Text("2   单次读取应用报价",fontWeight=FontWeight.Bold,fontSize=18.sp)
        Text("选定应用并确认，找到报价后点顶部「读取金额」，再返回此页。只识别带 ¥ 或元的独立数字标签。")
        Button(enabled=service!=null,onClick=pick,modifier=Modifier.fillMaxWidth()) { Text("选择应用读价") }
        if(service!=null && service.status.isNotBlank()) Text(service.status,color=MaterialTheme.colorScheme.primary)
        if(service!=null && service.readings.isNotEmpty()) {
            Text("最近两次 · 仅保存在当前服务内存中",fontWeight=FontWeight.Bold)
            service.readings.forEach { r ->
                Surface(shape=MaterialTheme.shapes.large,color=Color.White) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(r.pkg+"  ·  "+r.time,fontSize=13.sp)
                        Text(r.amounts.joinToString("    ") { VisiblePrices.label(it) },fontSize=20.sp,
                            color=MaterialTheme.colorScheme.primary,fontWeight=FontWeight.Bold)
                    }
                }
            }
            Text("金额可能包含原价和优惠券，请对照实际页面。",fontSize=13.sp)
            TextButton(onClick={service.clearResults()}) { Text("清除读价记录") }
        }
    }
}
