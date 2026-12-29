package cn.seventzs.agent

import android.app.Activity
import android.content.Context
import androidx.core.content.edit
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Context.launchPrefs()=getSharedPreferences("launch-policy",Context.MODE_PRIVATE)
internal fun Context.blockedApps()=launchPrefs().getStringSet("deny",emptySet()).orEmpty().toSet()

@Composable
internal fun ColumnScope.AppPicker(host:Activity,query:String, agent:Agent, readPrice:Boolean=false, close:()->Unit) {
    BackHandler { close() }
    var search by remember { mutableStateOf(query) }
    var revision by remember { mutableIntStateOf(0) }
    var blocked by remember { mutableStateOf(host.blockedApps()) }
    var list by remember { mutableStateOf<List<Entry>?>(null) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(revision) {
        list=null
        list=withContext(Dispatchers.IO) { runCatching {
            AppCatalog.scan(host.packageManager,host.packageName)
        }.getOrNull() } ?: emptyList()
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick=close) { Text("返回") }
        Text(if(readPrice) "选择读价应用" else "本机应用",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
        TextButton(onClick={ revision++ }) { Text("刷新") }
    }
    Column(Modifier.padding(horizontal=16.dp)) {
        Text("列表只在本机读取。关闭开关可禁止助手启动该应用。",fontSize=14.sp)
        OutlinedTextField(search,{search=it.take(64)},Modifier.fillMaxWidth(),singleLine=true,
            label={ Text("应用名称或别名") },
            trailingIcon={ if(search.isNotEmpty()) TextButton(onClick={search=""}) { Text("清空") } })
        if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        val entries=list
        if(entries==null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val hits=AppCatalog.matches(entries,search)
            val visible=hits.ifEmpty { entries.filter { it.name.contains(search.trim(),true) } }
            Text(when {
                visible.isEmpty() -> "没有可见的匹配项。请检查是否安装，或清空查看全部。"
                hits.isEmpty() -> "未精确匹配，请核对以下候选应用。"
                else -> "找到 ${visible.size} 项 · 点选后确认打开"
            },Modifier.padding(vertical=12.dp),fontSize=13.sp)
            LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                items(visible,key={it.pkg+"/"+it.activity}) { entry ->
                    val fixed=entry.pkg==DOUYIN_PACKAGE && !agent.config.douyin
                    val allowed=entry.pkg !in blocked && !fixed
                    Surface(shape=MaterialTheme.shapes.large,color=Color.White) {
                        Row(Modifier.padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.name,style=MaterialTheme.typography.titleMedium)
                                Text(if(fixed) "抖音已在设置中关闭" else entry.pkg,fontSize=11.sp,lineHeight=15.sp)
                            }
                            Switch(allowed,enabled=!fixed,onCheckedChange={ on ->
                                blocked=if(on) blocked-entry.pkg else blocked+entry.pkg
                                host.launchPrefs().edit { putStringSet("deny",blocked) }
                            })
                            TextButton(enabled=allowed,onClick={ selected=entry }) { Text(if(readPrice) "读价" else "打开") }
                        }
                    }
                }
            }
        }
    }
    selected?.let { entry ->
        AlertDialog(onDismissRequest={selected=null},title={Text(if(readPrice) "允许一次读价？" else "打开「${entry.name}」？")},
            text={Text(if(readPrice) "将打开 ${entry.name}\n${entry.pkg}\n请在 90 秒内进入报价页面，点顶部「读取金额」。只读取一次界面节点，保留候选金额，不会截图、上传或下单。"
                else "即将切换到本机应用\n${entry.pkg}\n${entry.activity}")},
            dismissButton={TextButton(onClick={selected=null}) {Text("取消")}},
            confirmButton={Button(onClick={
                if(selected!=entry) return@Button
                selected=null
                try {
                    if(readPrice) checkNotNull(PriceAccessService.active).begin(entry) {
                        !host.isDestroyed && !host.isFinishing && entry.pkg !in host.blockedApps() &&
                            (entry.pkg!=DOUYIN_PACKAGE || agent.config.douyin)
                    }
                    AppCatalog.launch(host,entry,host.blockedApps(),agent.config.douyin)
                    close()
                } catch(e:Exception) {
                    if(readPrice) PriceAccessService.active?.cancel()
                    error="启动失败，请核对权限或刷新应用列表。"
                }
            }) {Text(if(readPrice) "允许本次并打开" else "确认打开")}})
    }
}
