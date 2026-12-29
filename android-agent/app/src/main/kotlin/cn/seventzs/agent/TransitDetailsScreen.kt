package cn.seventzs.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Read-only until the separate selection action. A preview cannot change
 * a time plan or start another model, map or clock request. */
@Composable
internal fun TransitDetailsScreen(agent:Agent, page:TransitPage) = key(page) {
    val list=page.memory.options
    val selected=page.memory.current
    var viewing by remember { mutableStateOf(page.initial) }
    val fastest=list.minOf { it.fact.minutes }
    val tied=list.count { it.fact.minutes==fastest }>1
    val colors=MaterialTheme.colorScheme
    val close={ agent.dismissTransitDetails(page) }
    BackHandler(onBack=close)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=close) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回对话") }
            Text("方案详情",modifier=Modifier.weight(1f),fontWeight=FontWeight.Bold,fontSize=20.sp)
            Text("仅查看本次结果",fontSize=13.sp,color=colors.primary,modifier=Modifier.padding(end=12.dp))
        }
        if (list.size>1) {
            val tabs=rememberLazyListState(initialFirstVisibleItemIndex=list.indexOf(page.initial).coerceAtLeast(0))
            LazyRow(Modifier.fillMaxWidth(),state=tabs,contentPadding=PaddingValues(horizontal=16.dp),
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                items(list,key={ it.number }) { option ->
                    val active=viewing===option
                    Surface(onClick={viewing=option},shape=RoundedCornerShape(14.dp),
                        modifier=Modifier.semantics { contentDescription="预览方案 "+option.number },
                        color=if(active) colors.primary else Color.White,
                        contentColor=if(active)Color.White else colors.onSurface,
                        border=if(active)null else BorderStroke(1.dp,Color(0xffd3e4df))) {
                        Column(Modifier.padding(horizontal=14.dp,vertical=10.dp)) {
                            Text("方案 "+option.number,fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                            Text(option.fact.minutes.toString()+" 分钟",fontSize=13.sp)
                        }
                    }
                }
            }
            Text(when(selected) {
                null -> "轻点方案查看详情，选定后才能倒推时间。"
                else -> "当前选用方案 "+selected.number+"。切换预览不会改选。"
            },fontSize=13.sp,color=colors.onSurfaceVariant,modifier=Modifier.padding(horizontal=18.dp,vertical=8.dp))
        }
        key(viewing) {
            val fact=viewing.fact
            val detail=viewing.breakdown
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal=16.dp,vertical=6.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Surface(shape=RoundedCornerShape(20.dp),modifier=Modifier.fillMaxWidth(),color=colors.primaryContainer) {
                    Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                        Text("方案 "+viewing.number+"  ·  "+fact.modeLabel,
                            color=colors.primary,fontWeight=FontWeight.SemiBold,fontSize=16.sp)
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text(fact.minutes.toString()+" 分钟",fontSize=30.sp,fontWeight=FontWeight.Bold)
                            if (fact.minutes==fastest && list.size>1) {
                                Text(if(tied)"并列最短" else "耗时最短",fontSize=12.sp,
                                    color=colors.primary,modifier=Modifier.background(Color.White,RoundedCornerShape(8.dp))
                                        .padding(horizontal=9.dp,vertical=4.dp))
                            }
                        }
                        val metrics=listOfNotNull(detail.distance?.let { "全程约 "+it+" 米" },
                            detail.walk?.let { "步行约 "+it+" 米" })
                        if (metrics.isNotEmpty()) Text(metrics.joinToString(" · "),fontSize=14.sp)
                        Text(fact.provider+" · "+fact.at.toLocalDate()+" "+fact.at.toLocalTime().format(clockFormat)+" 查询",
                            fontSize=13.sp,lineHeight=19.sp)
                    }
                }
                Surface(shape=RoundedCornerShape(18.dp),color=Color.White,modifier=Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(if(detail.rows.isEmpty()) "路段信息" else "已核对的路段",fontWeight=FontWeight.SemiBold,fontSize=17.sp)
                        detail.rows.forEachIndexed { i,section ->
                            Row(verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                Box(Modifier.size(25.dp).background(colors.primaryContainer,CircleShape),
                                    contentAlignment=Alignment.Center) {
                                    Text((i+1).toString(),color=colors.primary,fontSize=12.sp,fontWeight=FontWeight.Bold)
                                }
                                Text(section,lineHeight=23.sp,fontSize=15.sp,modifier=Modifier.weight(1f))
                            }
                        }
                        detail.limitation?.let { Text(it,fontSize=14.sp,lineHeight=21.sp) }
                        if (fact.confirmedModes.isEmpty()) Text("交通方式待核对，无法确认是否含地铁。",
                            color=Color(0xff865218),fontSize=14.sp,lineHeight=21.sp)
                    }
                }
                Text(REFERENCE_WARNING,color=colors.onSurfaceVariant,fontSize=13.sp,lineHeight=20.sp)
                Spacer(Modifier.height(4.dp))
            }
        }
        Surface(Modifier.fillMaxWidth(),color=Color.White) {
            Column(Modifier.padding(horizontal=16.dp,vertical=12.dp)) {
                if (selected!==viewing && selected!=null && agent.hasSuggestion) {
                    Text("改选将清除旧的时间建议，可按新方案重新计算。",fontSize=13.sp,
                        color=colors.onSurfaceVariant,modifier=Modifier.padding(bottom=8.dp))
                }
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    if (selected!==viewing) TextButton(onClick=close) { Text("返回对话") }
                    Button(onClick={ agent.selectFromPage(page,viewing) },
                        modifier=Modifier.weight(1f).heightIn(min=48.dp)) {
                        Text(when {
                            selected===viewing -> "回到对话"
                            selected==null -> "选用方案 "+viewing.number
                            else -> "改用方案 "+viewing.number
                        })
                    }
                }
            }
        }
    }
}
