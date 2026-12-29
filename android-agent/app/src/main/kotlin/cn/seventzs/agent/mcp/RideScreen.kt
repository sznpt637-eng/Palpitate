package cn.seventzs.agent.mcp

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
private fun RidePanel(content:@Composable ColumnScope.()->Unit) {
    Surface(Modifier.fillMaxWidth(),color=Color.White,shape=RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
    }
}

@Composable
private fun Hint(text:String) {
    Text(text,fontSize=13.sp,lineHeight=20.sp,color=Color(0xff49645e))
}

@Composable
internal fun RideScreen(desk:RideDesk,window:Window) {
    val green=MaterialTheme.colorScheme.primary
    val focus=LocalFocusManager.current
    var key by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(!desk.configured) }
    var erase by remember { mutableStateOf(false) }
    val typing=settings || !desk.configured
    val busy=desk.busy
    val scroll=rememberScrollState()
    val trip=desk.trip
    val result=desk.result
    DisposableEffect(typing) {
        if(typing) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if(typing) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    LaunchedEffect(desk.revision) {
        if(desk.connected) { settings=false;key="";erase=false }
    }
    LaunchedEffect(result,typing) { scroll.scrollTo(0) }
    fun back() {
        focus.clearFocus()
        when {
            busy -> desk.stop()
            erase -> erase=false
            settings && desk.configured -> {key="";settings=false}
            else -> desk.close()
        }
    }
    fun check() {
        focus.clearFocus()
        desk.connect(key)
        key=""
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回") }
            Text("高德打车",Modifier.weight(1f),fontSize=21.sp,fontWeight=FontWeight.Bold)
            if (!typing && !busy) TextButton({settings=true}) { Text("管理询价") }
        }
        HorizontalDivider()
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if (typing) {
                RidePanel {
                    Text("只查预估价",fontSize=21.sp,fontWeight=FontWeight.SemiBold)
                    Text("独立连接高德打车，保留现有地图服务和地铁授权。",lineHeight=23.sp)
                    Text("mcp.amap.com",color=green,fontWeight=FontWeight.SemiBold)
                    Hint("/rest/amap_car/dev/mcp  ·  get_taxi_service")
                    Hint("请使用本人新建的独立高德 Web 服务 Key。密钥通过 HTTPS 的 key 参数发送，仅在本机加密保存。")
                    OutlinedTextField(key,{key=it.take(160)},Modifier.fillMaxWidth(),singleLine=true,
                        enabled=!busy,label={Text(if(desk.configured) "替换打车 Key（选填）" else "高德打车 Key")},
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                        visualTransformation=PasswordVisualTransformation())
                    Hint("检查只获取工具清单，不发送地点。助手不调用下单、取消、支付或订单查询工具。")
                    if(desk.configured) Hint("留空重新核对已保存的 Key。修改密钥后需要重新选择免确认。")
                }
                if(desk.configured) RidePanel {
                    if(erase) {
                        Text("清除本机打车配置和免确认授权？原地图服务不受影响。")
                        Row {
                            TextButton({erase=false}) { Text("保留") }
                            TextButton({ desk.delete(); erase=false; key="" },enabled=!busy) {
                                Text("确认清除",color=MaterialTheme.colorScheme.error)
                            }
                        }
                    } else TextButton({erase=true},enabled=!busy) { Text("清除打车配置") }
                }
            } else {
                if (result!=null) RidePanel {
                    val stamp=Instant.ofEpochMilli(desk.quotedAt).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    Text("高德打车 · $stamp",fontSize=14.sp,color=green)
                    Text(trip.origin+" → "+trip.destination,fontWeight=FontWeight.SemiBold,fontSize=18.sp)
                    when(result) {
                        RideOutcome.Places -> Text("高德返回了多个候选地点。请在下方补充具体的校区、门或入口，再查一次。")
                        is RideOutcome.Prices -> {
                            result.items.forEachIndexed { i,item ->
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(item.name,fontWeight=FontWeight.Medium)
                                        if (i==0 && result.clearWinner)
                                            Text("本次预估最低",color=green,fontSize=12.sp)
                                    }
                                    Text("¥"+item.priceLabel,color=green,fontSize=21.sp,fontWeight=FontWeight.Bold)
                                }
                                if (i!=result.items.lastIndex) HorizontalDivider()
                            }
                            if(!result.clearWinner && result.items.size>1) Hint("有同价或区间重叠，按预估下限排列。")
                            Hint("仅展示本次能核实的高德报价，实际价格可能变化。未下单。")
                        }
                    }
                }
                RidePanel {
                    Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth()) {
                        Text("现在出发",Modifier.weight(1f),fontSize=19.sp,fontWeight=FontWeight.SemiBold)
                        TextButton({desk.edit(rideIntent(RIDE_SAMPLE)!!.trip)},enabled=!busy) { Text("填入北京示例") }
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Field(trip.city,"起点城市",!busy,Modifier.weight(0.4f)) {desk.edit(trip.copy(city=it))}
                        Field(trip.origin,"上车地点",!busy,Modifier.weight(0.6f)) {desk.edit(trip.copy(origin=it))}
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Field(trip.endCity,"终点城市",!busy,Modifier.weight(0.4f)) {desk.edit(trip.copy(endCity=it))}
                        Field(trip.destination,"目的地",!busy,Modifier.weight(0.6f)) {desk.edit(trip.copy(destination=it))}
                    }
                    if (trip.city.isNotBlank() && trip.endCity.isBlank()) {
                        TextButton({desk.edit(trip.copy(endCity=trip.city))},enabled=!busy) { Text("终点同城") }
                    }
                    Hint(trip.issue() ?: "城市、地点和客户端名称将发送给 mcp.amap.com，可能消耗配额。仅查询，不叫车。")
                }
                RidePanel {
                    Text(if(desk.connected) "已连接 · 仅高德询价" else "待刷新 · 高德打车",color=green,fontWeight=FontWeight.SemiBold)
                    if (!desk.connected) Hint("重启后先核对工具清单。刷新不会发送地点。")
                    if (desk.connected || desk.automaticSaved) {
                        Row(Modifier.fillMaxWidth().toggleable(desk.automaticSaved,!busy,Role.Switch) {
                            desk.setAutomatic(it)
                        }.heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                            Text("完整询价免确认",Modifier.weight(1f))
                            Switch(desk.automaticSaved,null,enabled=!busy)
                        }
                        Hint("开启后，在聊天发送城市和地点明确的同城打车价格问题，可直接查询。不会开启任何其他服务权限。")
                    }
                    Hint("不读取定位，不把询价交给聊天模型。仅按当前行程查询。")
                }
            }
        }
        Surface(color=Color.White) {
            Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp)) {
                if(desk.error.isNotBlank()) Text(desk.error,color=MaterialTheme.colorScheme.error,fontSize=14.sp)
                if(busy) OutlinedButton(desk::stop,Modifier.fillMaxWidth()) { Text(desk.stage+" · 停止") }
                else if(typing || !desk.connected) Button(::check,Modifier.fillMaxWidth(),
                    enabled=!erase && (key.isNotBlank() || desk.configured)) {
                    Text(if (typing) "检查工具并保存" else "刷新询价工具")
                } else Button({focus.clearFocus();desk.request()},Modifier.fillMaxWidth(),enabled=trip.issue()==null) {
                    Text(if (result==null) "仅查预估价" else "重新询价")
                }
            }
        }
    }
}

@Composable
private fun Field(value:String,label:String,enabled:Boolean,modifier:Modifier,change:(String)->Unit) {
    OutlinedTextField(value,{change(it.take(96))},modifier,label={Text(label,fontSize=13.sp)},singleLine=true,enabled=enabled)
}
