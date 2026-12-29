package cn.seventzs.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Reuses the space occupied by the idle shortcuts; does not push the
 * destination, consent and stop actions off the bottom of the screen. */
@Composable
internal fun JourneyBar(summary:JourneyStatus, recheck:()->JourneyStatus?) {
    var show by remember { mutableStateOf(false) }
    val status=if (show) recheck() ?: summary else summary
    val colors=MaterialTheme.colorScheme
    Surface(onClick={show=true},color=colors.primaryContainer,shape=RoundedCornerShape(16.dp),
        modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=3.dp)) {
        Row(Modifier.heightIn(min=46.dp).padding(horizontal=14.dp,vertical=6.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("出行计划",fontSize=14.sp,fontWeight=FontWeight.SemiBold,color=colors.primary)
            Text(status.current,Modifier.weight(1f),fontSize=14.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            Text("查看进度",fontSize=13.sp,color=colors.primary)
        }
    }
    if (show) AlertDialog(onDismissRequest={show=false},
        title={ Text(status.current) },
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text(status.next,lineHeight=22.sp)
                HorizontalDivider()
                Text("本次执行记录",fontWeight=FontWeight.SemiBold,color=colors.primary)
                Text("模型请求 "+status.modelRequests+" 次\n工具请求 "+status.serviceRequests+" 次，已取得 "+status.returned+" 份可处理的结果",lineHeight=23.sp)
                if(status.coordinates>0) Text("已核对 "+status.coordinates+" 个不同的地点坐标。")
                Text(if(status.verified) "本次路线已有可核对的参考耗时。" else "选定具体路线并核对总耗时后，才能倒推时间。")
                if(status.scheduling) Text("手机会按确认的耗时计算时间。闹钟仍需单独确认。")
                Text("记录仅反映本次任务的请求次数，服务商的计费以实际账单为准。",fontSize=12.sp,lineHeight=19.sp)
            }
        },
        confirmButton={ TextButton(onClick={show=false}) { Text("回到对话") } })
}

@Composable
internal fun TimingScreen(agent:Agent, item:TimingReview) = key(item) {
    val proposed=item.proposed
    val colors=MaterialTheme.colorScheme
    var day by remember { mutableStateOf(proposed.date?.toString().orEmpty()) }
    var clock by remember { mutableStateOf(proposed.clock?.toString().orEmpty()) }
    var early by remember { mutableStateOf(proposed.advance?.toString().orEmpty()) }
    var prep by remember { mutableStateOf(proposed.preparation?.toString().orEmpty()) }
    var error by remember { mutableStateOf("") }
    val close={agent.dismissTiming(item)}
    BackHandler(onBack=close)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=close) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回对话") }
            Text("倒推时间",fontWeight=FontWeight.Bold,fontSize=20.sp,modifier=Modifier.weight(1f))
            Text("仅在本机计算",color=colors.primary,fontSize=13.sp,modifier=Modifier.padding(end=12.dp))
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal=20.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Surface(modifier=Modifier.fillMaxWidth(),color=colors.primaryContainer,shape=RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(item.fact.modeLabel+" · "+item.fact.minutes+" 分钟",fontSize=21.sp,
                        fontWeight=FontWeight.SemiBold,color=colors.primary)
                    Text(item.fact.provider+" · "+item.fact.at.toLocalDate()+" "+
                        item.fact.at.toLocalTime().format(clockFormat)+" 查询",fontSize=13.sp)
                    Text(REFERENCE_WARNING,fontSize=14.sp,lineHeight=21.sp)
                }
            }
            Text("什么时候需要到达？",fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(top=6.dp))
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("今天","明天","后天").forEachIndexed { i,label ->
                    val value=item.today.plusDays(i.toLong()).toString()
                    FilterChip(selected=day==value,onClick={day=value;error=""},label={Text(label)})
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(day,{day=it.take(14);error=""},modifier=Modifier.weight(1.35f),
                    label={Text("目标日期")},placeholder={Text("年-月-日")},singleLine=true,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Ascii))
                OutlinedTextField(clock,{clock=it.take(8);error=""},modifier=Modifier.weight(1f),
                    label={Text("目标时刻")},placeholder={Text("09:00")},singleLine=true,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
            }
            Text("按 24 小时制填写，例如 0930 表示 09:30。",fontSize=13.sp,color=colors.onSurfaceVariant)
            Text("还需要预留多久？",fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(top=6.dp))
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(early,{early=it.take(6);error=""},modifier=Modifier.weight(1f),
                    label={Text("提前到达")},suffix={Text("分钟")},singleLine=true,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                OutlinedTextField(prep,{prep=it.take(6);error=""},modifier=Modifier.weight(1f),
                    label={Text("起床后准备")},suffix={Text("分钟")},singleLine=true,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
            }
            Text("不需要时填 0。请核对自动填入的内容。计算只生成起床和出门建议，设置闹钟还需确认。",
                color=colors.onSurfaceVariant,fontSize=13.sp,lineHeight=20.sp)
        }
        Surface(color=Color.White) {
            Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp)) {
                if(error.isNotBlank()) Text(error,color=colors.error,fontSize=14.sp,
                    modifier=Modifier.padding(bottom=6.dp))
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick=close) { Text("取消") }
                    Button(onClick={
                        error=agent.confirmTiming(item,day,clock,early,prep).orEmpty()
                    },modifier=Modifier.weight(1f).heightIn(min=48.dp)) { Text("按参考耗时计算") }
                }
            }
        }
    }
}
