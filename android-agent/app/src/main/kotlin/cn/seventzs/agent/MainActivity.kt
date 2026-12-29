package cn.seventzs.agent

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import cn.seventzs.agent.mcp.AutomaticAccess
import cn.seventzs.agent.mcp.automaticCount
import cn.seventzs.agent.mcp.CapabilityScreen
import cn.seventzs.agent.mcp.ToolDirectory
import cn.seventzs.agent.mcp.RouteKind
import cn.seventzs.agent.mcp.RoutePage
import cn.seventzs.agent.mcp.statusLabel
import cn.seventzs.agent.mcp.McpPreset
import cn.seventzs.agent.mcp.RideScreen
import cn.seventzs.agent.mcp.rideIntent
import cn.seventzs.agent.mcp.endpointError
import cn.seventzs.agent.semantic.SemanticParser

internal const val subwayExample = "从北邮西门到北京南站，坐地铁要多久？"
private val green = Color(0xff006958)
private val ink = Color(0xff182D2A)
private val muted = Color(0xff566E69)
private val mint = Color(0xffDCF4E9)
private val paper = Color(0xffF5F8F6)
private val shape = RoundedCornerShape(20.dp)

class MainActivity : ComponentActivity() {
    private val owner: AgentViewModel by viewModels()
    private val agent get() = owner.agent
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        androidx.core.view.WindowCompat.getInsetsController(window,window.decorView).apply {
            isAppearanceLightStatusBars=true
            isAppearanceLightNavigationBars=true
        }
        val usbAmap = state == null && intent.component?.className == "$packageName.UsbAmap"
        if (usbAmap) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { Home(agent,owner.directory,usbAmap) }
    }

    @Composable
    internal fun Home(agent:Agent, directory:ToolDirectory, startUsbAmap: Boolean = false) {
        MaterialTheme(colorScheme=lightColorScheme(primary=green, background=paper,
            surface=Color.White, onSurface=ink, onBackground=ink, primaryContainer=mint, onPrimaryContainer=ink,
            secondaryContainer=mint, onSecondaryContainer=green, outline=Color(0xff829690))) {
            var settings by rememberSaveable { mutableStateOf(false) }
            var usbEntry by remember { mutableStateOf(startUsbAmap) }
            var capabilities by rememberSaveable { mutableStateOf(startUsbAmap) }
            var addingMcp by rememberSaveable { mutableStateOf(false) }
            var routePage by rememberSaveable { mutableStateOf<RoutePage?>(null) }
            var routeKind by rememberSaveable { mutableStateOf<RouteKind?>(null) }
            fun openTools(adding: Boolean = false, page: RoutePage? = null, kind: RouteKind? = null) {
                routePage = page
                routeKind = kind
                addingMcp = adding
                capabilities = true
            }
            var lab by rememberSaveable { mutableStateOf(false) }
            var experiment by remember { mutableStateOf<String?>(null) }
            var device by rememberSaveable { mutableStateOf(false) }
            var picker by rememberSaveable { mutableStateOf<String?>(null) }
            DisposableEffect(settings,capabilities) {
                if (settings || capabilities) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            }
            Surface(Modifier.fillMaxSize(),color=paper) {
                Column(Modifier.safeDrawingPadding().imePadding()) {
                    val rides=agent.rides
                    if (rides?.visible==true) CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        RideScreen(rides,window)
                    }
                    else if (capabilities) CapabilityScreen(
                        directory, startAdding = addingMcp, startUsbAmap = usbEntry,
                        onRide=if (rides==null || agent.hasTask) null else ({
                            usbEntry=false
                            capabilities=false
                            rides.open()
                        }),
                        startRoutePage = routePage, routeKind = routeKind,
                        routeInput = agent.lines.lastOrNull()?.routeRequest.orEmpty(),
                        onExample = if (agent.hasTask || agent.draft.isNotBlank()) null else { example ->
                            agent.draft = example
                            usbEntry = false
                            capabilities = false
                        }
                    ) { usbEntry=false; capabilities=false }
                    else if (settings) CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        Setup(agent) { settings=false }
                    }
                    else if(experiment!=null) SemanticScreen(experiment.orEmpty(),agent.config) { experiment=null }
                    else if (lab) DemoScreen { lab=false }
                    else if (picker!=null) AppPicker(this@MainActivity,picker.orEmpty(),agent,device) { picker=null }
                    else if (device) DevicePanel(this@MainActivity,{picker=""}) { device=false }
                    else Conversation(agent,{ settings=true },{ lab=true },{ picker=it },{ device=true },{experiment=it},
                        directory,
                        { openTools() }, { openTools(adding=true) },
                        { page, kind -> openTools(page=page, kind=kind) })
                }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        PriceAccessService.active?.cancel()
        owner.attach(this)
    }
    override fun onPause() { owner.detach(this); super.onPause() }
}

@Composable
private fun ColumnScope.Conversation(a: Agent, settings: () -> Unit, demo:()->Unit, apps:(String)->Unit,
    device:()->Unit,experiment:(String)->Unit,directory:ToolDirectory,capabilities:()->Unit,addMcp:()->Unit,
    routeTools:(RoutePage,RouteKind)->Unit) {
    val detailPage=a.detailsPage
    if (detailPage!=null) {
        TransitDetailsScreen(a,detailPage)
        return
    }
    val editor = a.timingReview
    if (editor!=null) {
        TimingScreen(a,editor)
        return
    }
    val focus = LocalFocusManager.current
    val ready = a.config.token.isNotBlank()
    val service = directory.state
    val toolCount = directory.offered().size
    val serviceLabel = service.endpoint?.label
    val serviceStatus = service.statusLabel(toolCount)
    val automatic = directory.automaticCount
    var automaticError by remember(service.endpoint) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf<Job?>(null) }
    var refreshError by remember(service.endpoint) { mutableStateOf("") }
    val refreshing = refresh != null
    val running = a.progress.isNotEmpty()
    // Refresh only a saved, enabled preset at the user's request. No grant, location,
    // draft or model input is part of MCP discovery. Never resume or send a question here.
    val coldMap = service.endpoint?.takeIf {
        McpPreset.match(it) == McpPreset.AMAP && service.enabled && service.entries.isEmpty() &&
            service.grants.isNotEmpty() && endpointError(it) == null && !a.hasTask
    }
    fun refreshMap() {
        val map = coldMap ?: return
        if (refresh != null || a.hasTask || directory.state !== service) return
        refreshError = ""
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                directory.refresh(map)
            } catch (e: TimeoutCancellationException) {
                refreshError = "刷新超时，请重试。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshError = (e as? Problem)?.hint ?: "未能刷新高德，请检查网络或进入能力管理。"
            } finally {
                if (refresh === coroutineContext.job) refresh = null
            }
        }
        refresh = work
        work.start()
    }
    BackHandler(enabled = refreshing) { refresh?.cancel() }
    val reviewing = a.review
    val waiting = reviewing != null
    val scroll = rememberLazyListState()
    fun submit() {
        focus.clearFocus()
        if(running || waiting || refresh != null || a.draft.isBlank()) return
        if(a.hasSecret(a.draft)) { a.draft=""; a.lines+=Line("请勿将密钥放入对话。",error=true); return }
        // A live multi-turn task owns its replies. The preview never acquires execution permissions.
        val target=SemanticParser.appTarget(a.draft.trim())
        if(target!=null) {
            if(a.hasTask) { a.lines+=Line("请先结束当前任务，再打开其他应用。"); return }
            a.draft=""
            apps(target)
        } else if(SemanticParser.isCancel(a.draft)) {
            a.draft=""
            if(a.hasTask) a.stop("当前任务已取消。") else a.lines+=Line("目前没有待处理任务。")
        } else if(!a.hasTask && Regex("^(请|先|暂时)?(别|不要|不用|不必|禁止)(打开|启动|设|给|帮|叫|打|刷|查|搜|定)").containsMatchIn(a.draft.trim())) {
            a.draft=""
            a.lines+=Line("没有执行操作。")
        } else if (ready || (a.rides!=null && rideIntent(a.draft)!=null) || a.canClarifyRoute(a.draft) || a.routeIssue(a.draft)!=null || blocksTransaction(a.draft)) a.send() else settings()
    }
    Row(Modifier.fillMaxWidth().padding(start=20.dp, end=8.dp,top=8.dp,bottom=6.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Image(painterResource(R.drawable.mark),null,Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)))
        Column(Modifier.padding(start=12.dp).weight(1f)) {
            Text("个人助手",fontSize=18.sp,fontWeight=FontWeight.Bold)
            Text(if (ready) a.config.model else "等待配置",color=muted,fontSize=12.sp,maxLines=1)
        }
        TextButton(onClick=capabilities,enabled=!refreshing,contentPadding=PaddingValues(6.dp)) {
            Text(if(toolCount==0) "能力" else "能力 · $toolCount")
        }
        IconButton(onClick=settings,enabled=!running && !waiting && !refreshing) { Icon(Icons.Default.Settings,"设置") }
        TextButton(enabled=!running && !refreshing && !a.hasTask,onClick={experiment("")}) { Text("语义实验") }
    }
    HorizontalDivider(color=Color(0xffE3EBE7))
    val journey=a.journeyStatus
    if (journey!=null) JourneyBar(journey) { a.journeyStatus }
    else Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(enabled=!a.hasTask && !refreshing,onClick=demo,modifier=Modifier.weight(1f)) { Text("离线演示") }
        OutlinedButton(enabled=!a.hasTask && !refreshing,onClick={apps("")},
            modifier=Modifier.weight(1f)) { Text("本机应用") }
        OutlinedButton(enabled=!running && !refreshing && !a.hasTask,onClick=device, contentPadding=PaddingValues(4.dp),
            modifier=Modifier.weight(1f)) { Text("设备联调") }
    }
    if (a.lines.isNotEmpty() && serviceLabel != null) {
        TextButton(onClick=capabilities, enabled=!refreshing, modifier=Modifier.fillMaxWidth().padding(horizontal=12.dp),
            contentPadding=PaddingValues(horizontal=8.dp, vertical=2.dp)) {
            Text(serviceLabel, Modifier.weight(1f), maxLines=1, overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            val access = if (automatic > 0) "免确认 $automatic / $toolCount" else serviceStatus
            Text(access + "  ·  管理", fontSize=13.sp)
        }
    }
    if (a.lines.isNotEmpty() && (coldMap != null || refreshing)) {
        MapRefresh(refreshing, refreshError, ::refreshMap, { refresh?.cancel() })
    }
    val pending = a.card
    val options = a.transitOptions
    LaunchedEffect(a.lines.size,a.progress,pending,a.canRetry,a.asking,reviewing,a.following,a.referencePending,options) {
        if (a.lines.isNotEmpty()) {
            val footer = listOf(running,pending!=null,a.canRetry,waiting,a.following,a.referencePending).count { it }
            // Top-align a new review so that the recipient or alarm time is
            // visible before any action, even when the card is taller than the list.
            val bottom=a.lines.size+footer
            val first=when {
                waiting || pending!=null -> bottom-1
                options.isNotEmpty() || a.referencePending || a.following -> a.lines.lastIndex
                else -> bottom
            }
            scroll.scrollToItem(first)
        }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=scroll,
        contentPadding=PaddingValues(horizontal=18.dp,vertical=14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (a.lines.isEmpty()) item {
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Spacer(Modifier.height(18.dp))
                Text(LocalDate.now().format(DateTimeFormatter.ofPattern("M月d日  EEEE", Locale.CHINA)),color=green,fontSize=14.sp)
                Text("今天想做点什么？",fontSize=28.sp,fontWeight=FontWeight.Bold)
                if (!ready) Surface(shape=shape,color=mint) {
                    Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text(if (a.config.isBupt) "连接北邮网关" else "连接你的模型",fontSize=18.sp,fontWeight=FontWeight.Bold)
                        Text("在设置中填写对应服务的 API Key。默认天气来源无需额外密钥。",lineHeight=22.sp)
                        Button(onClick=settings) { Text("去设置") }
                    }
                }
                Surface(shape=shape,color=if(toolCount>0) mint else Color.White) {
                    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        // The card's management link and shortcut buttons have disjoint hit targets.
                        Column(Modifier.fillMaxWidth().clickable(enabled=!refreshing,onClick=capabilities)
                            .padding(start=16.dp,end=16.dp,top=16.dp,bottom=6.dp),
                            verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(if (serviceLabel!=null) "$serviceLabel · $serviceStatus" else "给助手添加查询工具",
                                color=green,fontWeight=FontWeight.SemiBold,maxLines=2)
                            Text(when {
                                coldMap != null -> "仅向 mcp.amap.com 获取工具清单，不发送地点。"
                                automatic>0 -> "点这里查看工具权限或撤销授权。"
                                toolCount>0 -> "默认逐次确认。点这里管理工具权限。"
                                serviceLabel!=null -> "点这里进入能力管理，刷新清单或核对授权。"
                                else -> "选用高德地图、Exa 网页搜索，或接入自己的服务。"
                            },color=muted,fontSize=14.sp)
                        }
                        if (coldMap != null || refreshing) {
                            MapRefresh(refreshing, refreshError, ::refreshMap, { refresh?.cancel() })
                        }
                        AutomaticAccess(directory, refreshing, Modifier.padding(start=16.dp, end=16.dp, bottom=8.dp)) { value, revision ->
                            automaticError = try {
                                directory.setAutomatic(value, revision)
                                ""
                            } catch (e: Problem) { e.hint }
                        }
                        if (automaticError.isNotEmpty()) Text(automaticError, Modifier.padding(horizontal=16.dp),
                            color=MaterialTheme.colorScheme.error, fontSize=13.sp)
                        Row(Modifier.padding(start=16.dp,end=16.dp,bottom=16.dp),
                            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick=addMcp,enabled=!refreshing) { Text("添加 MCP") }
                            val page = a.routeIssue(subwayExample)?.page ?: RoutePage.CURRENT
                            OutlinedButton(onClick={ routeTools(page, RouteKind.TRANSIT) },enabled=!refreshing) { Text("配置地铁查询") }
                        }
                    }
                }
                a.rides?.let { desk ->
                    OutlinedButton(onClick={ desk.open() },enabled=!a.hasTask && !refreshing,
                        modifier=Modifier.fillMaxWidth()) {
                        Text("打车询价")
                        Text("  ·  高德",fontWeight=FontWeight.Normal)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("点选一句，修改后发送",fontSize=13.sp,color=muted)
                for ((title,sample) in listOf(
                    "查询路程" to subwayExample,
                    "按天气起床" to "明天杭州白天有雨就早上六点半叫我，没雨就七点。",
                    "查天气" to "只查杭州明天白天天气",
                    "定闹钟" to "明早七点叫我",
                    "打开应用" to "打开微信"
                )) {
                    Surface(onClick={ a.draft=sample },shape=shape,color=Color.White) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                Text(title,color=green,fontWeight=FontWeight.SemiBold,fontSize=13.sp)
                                Text(sample,fontSize=15.sp,lineHeight=22.sp)
                            }
                            Icon(Icons.Default.Add,null,tint=green)
                        }
                    }
                }
            }
        }
        items(a.lines) { line ->
            if (line.log) {
                var expanded by remember(line) { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth().padding(horizontal=6.dp)) {
                    Text(line.text,color=muted,fontSize=12.sp,lineHeight=17.sp)
                    if(line.detail.isNotBlank()) {
                        TextButton(onClick={ expanded=!expanded }) { Text(if(expanded) "收起详情" else "查看发送参数与结果") }
                        if(expanded) Text(line.detail,fontSize=13.sp,lineHeight=19.sp)
                    }
                }
            } else if (line.routeRequest != null && line === a.lines.lastOrNull() && !a.hasTask) {
                val request = line.routeRequest
                val issue = a.routeIssue(request)
                Surface(shape=shape, color=if (issue == null) mint else Color.White) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(if (issue == null) "可以重新查询了" else "本次未发起路线查询",
                            color=green, fontWeight=FontWeight.SemiBold)
                        Text(issue?.message ?: "已有可用工具。请核对原问题后再发送。", lineHeight=23.sp)
                        if (issue != null) {
                            Button(onClick={ routeTools(issue.page, RouteKind.forInput(request)) },enabled=!refreshing) { Text(issue.action) }
                        } else if (a.draft.isBlank()) {
                            Button(onClick={ if (a.draft.isBlank()) a.draft=request }) { Text("填回原问题") }
                        }
                    }
                }
            } else if (options.isNotEmpty() && line === a.lines.lastOrNull()) {
                Group("选择一条出行方案") {
                    Text(if (line.optionPrompt) line.text.substringBefore('\n') else line.text)
                    Text("来自 mcp.amap.com · 本次查询的参考耗时", color=muted, fontSize=13.sp)
                    OutlinedButton(onClick={ a.openTransitDetails(options.first()) },modifier=Modifier.fillMaxWidth()) {
                        Text("查看方案详情")
                    }
                    options.forEach { choice ->
                        OutlinedButton(onClick={ a.chooseTransit(choice) },modifier=Modifier.fillMaxWidth()) {
                            Text(choice.label)
                        }
                    }
                }
            } else Row(Modifier.fillMaxWidth(),horizontalArrangement=if (line.user) Arrangement.End else Arrangement.Start) {
                Surface(shape=shape,color=when { line.user -> green; line.error -> Color(0xffFFE9E1); else -> Color.White }) {
                    Text(line.text,Modifier.widthIn(max=310.dp).padding(15.dp),lineHeight=23.sp,
                        color=if (line.user) Color.White else ink)
                }
            }
        }
        if (running) item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                var elapsed by remember(a.progress) { mutableLongStateOf(0L) }
                LaunchedEffect(a.progress) {
                    while(isActive) { elapsed=a.elapsedMillis()/1000;delay(500) }
                }
                val timing = if (a.routeModelRunning && elapsed >= 15L)
                    "等待模型 · $elapsed / " + modelTimeoutSeconds(true) + " 秒，可随时停止"
                else a.progress+" · "+elapsed+" 秒"
                Text(timing,Modifier.padding(start=10.dp),color=green,fontSize=14.sp)
            }
        }
        if (reviewing!=null) item {
            Group("核对本次只读查询") {
                Text(reviewing.provider,color=green,fontWeight=FontWeight.Bold)
                if (reviewing.isRetry) Text("上次连接中断，服务可能已收到请求。本次重新发送可能消耗配额。",color=muted,fontSize=14.sp)
                reviewing.localRoute?.let {
                    Text(it, color=ink, fontWeight=FontWeight.SemiBold)
                    Text("按上一步地点结果标注，仅供本机核对方向。",color=muted,fontSize=13.sp)
                }
                Text("工具 · "+reviewing.tool)
                val display = reviewing.displayArguments
                var raw by remember(reviewing) { mutableStateOf(false) }
                Text(if (raw || display == null) reviewing.arguments else display,
                    fontSize=14.sp, lineHeight=23.sp)
                if (display != null) {
                    TextButton({ raw = !raw }, contentPadding=PaddingValues(horizontal=4.dp)) {
                        Text(if (raw) "按字段查看" else "查看原始参数")
                    }
                }
                Text("仅提交所列参数。查询结果可能发给你配置的模型。",color=muted,fontSize=13.sp)
                Row {
                    Button(onClick={ a.allowOnce(reviewing) }) { Text("允许本次查询") }
                    TextButton(onClick={ if(a.review===reviewing) a.stop("已取消。") }) { Text("取消") }
                }
            }
        }
        if(a.referencePending) item {
            Row {
                Button(onClick=a::acceptReference) { Text("按参考耗时计算") }
                TextButton(onClick={ a.stop("已取消。") }) { Text("取消") }
            }
        }
        if(a.following) item {
            Column {
                if(a.hasSuggestion) Button(onClick={ a.send("帮我设上") }) { Text("准备这个闹钟") }
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    if (a.hasTransitDetails) OutlinedButton(onClick={ a.openTransitDetails() },
                        contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) { Text("方案详情") }
                    if (a.canPlanTimes)
                        OutlinedButton(onClick=a::beginTiming,contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) {
                            Text(if(a.hasSuggestion) "修改时间" else "倒推时间")
                        }
                    else if (!a.hasSuggestion) Text("可继续追问",color=muted,fontSize=14.sp)
                    TextButton(onClick={ a.stop("已结束本次查询。") },contentPadding=PaddingValues(horizontal=6.dp)) { Text("结束查询") }
                }
            }
        }
        if (pending != null) item {
            Surface(shape=shape,color=mint) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("待确认闹钟  ·  ${pending.date}  ·  ${pending.zone}",color=green,fontWeight=FontWeight.SemiBold)
                    Text(pending.time.format(clockFormat),fontSize=46.sp,fontWeight=FontWeight.Bold)
                    Text(pending.reason,fontSize=15.sp)
                    Text("时钟可能立即设置闹钟。修改条件可在下方继续输入。",color=muted,fontSize=13.sp)
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Button({ a.accept(pending) }) { Text("确认并发送到时钟") }
                        TextButton({ if (a.card === pending) a.stop("已取消闹钟。") }) { Text("取消") }
                    }
                }
            }
        }
        if (a.canRetry) item {
            Row {
                OutlinedButton({ a.retryLast() }) {
                    Text(when {
                        a.retryingAutomatic -> "重试这一步"
                        a.retryingQuery -> "重新核对这一步"
                        a.retryingModel -> "重试模型"
                        else -> "重试"
                    })
                }
                if (journey!=null) TextButton(onClick=a::discardRetry) { Text("放弃重试") }
            }
        }
        item { Spacer(Modifier.height(1.dp)) }
    }
    if (a.routePlaceholder != null) {
        Text("本机补充路线 · 不读取定位，补齐后先生成草稿", color=green, fontSize=13.sp,
            modifier=Modifier.fillMaxWidth().background(mint).padding(horizontal=16.dp,vertical=8.dp))
    }
    Surface(color=Color.White) {
        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
            if (waiting) Text("请核对接收方和参数。上滑可查看卡片下方的操作。",Modifier.weight(1f).padding(horizontal=6.dp),
                color=muted,fontSize=13.sp,lineHeight=19.sp)
            else OutlinedTextField(a.draft,{ a.draft=it.take(1500) },Modifier.weight(1f),
                enabled=!running,maxLines=4,shape=shape,
                placeholder={ Text(when { pending!=null -> "改成几点？"; a.asking -> a.routePlaceholder ?: "补充信息…"; a.following -> "继续追问或修改条件…"; else -> "说说你的需求…" }) },
                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send),keyboardActions=KeyboardActions(onSend={ submit() }))
            Spacer(Modifier.width(8.dp))
            if (running || waiting) OutlinedButton({ a.stop() }) { Text("停止") }
            else {
                if (a.asking) TextButton({ a.stop("已取消。") }) { Text("取消") }
                FilledIconButton({ submit() },enabled=!refreshing && a.draft.isNotBlank(),modifier=Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Filled.Send,"发送")
                }
            }
        }
    }
}

@Composable
private fun MapRefresh(busy: Boolean, error: String, refresh: () -> Unit, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp)) {
        if (error.isNotBlank()) Text(error, color=MaterialTheme.colorScheme.error, fontSize=13.sp)
        if (busy) OutlinedButton(onClick=cancel,modifier=Modifier.fillMaxWidth()) {
            Text("正在刷新高德工具 · 停止")
        } else Button(onClick=refresh,modifier=Modifier.fillMaxWidth()) {
            Text("刷新高德工具")
        }
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape=shape, color=Color.White) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(title,fontWeight=FontWeight.Bold,fontSize=17.sp)
            content()
        }
    }
}

@Composable
private fun Field(label: String, value: String, secret: Boolean=false, update: (String) -> Unit) {
    OutlinedTextField(value,update,Modifier.fillMaxWidth(),label={ Text(label) },singleLine=true,
        shape=RoundedCornerShape(14.dp),
        visualTransformation=if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions=KeyboardOptions(keyboardType=if (secret) KeyboardType.Password else KeyboardType.Ascii))
}

@Composable
private fun Toggle(label: String,on: Boolean,update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f))
        Switch(on,update)
    }
}

@Composable
private fun ColumnScope.Setup(a: Agent, close: () -> Unit) {
    var s by remember { mutableStateOf(a.config) }
    var feedback by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun edit(updated: Settings) { feedback=""; s=updated }
    fun checkModel(tools:Boolean) {
        if(checking) return
        focus.clearFocus()
        val current=s
        checking=true
        feedback=if(tools) "检查工具调用…" else "检查对话…"
        scope.launch {
            try {
                val result=a.validateConfig(current) ?: withTimeout(15000) {
                    if(tools) current.probe() else current.probeChat()
                }
                if(s==current) feedback=result
            } catch (e:Exception) {
                if(s==current) feedback=failure(e)
            } finally { checking=false }
        }
    }
    BackHandler { close() }
    Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
        IconButton(onClick=close) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回，放弃修改") }
        Text("设置",fontSize=20.sp,fontWeight=FontWeight.Bold)
    }

    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal=16.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp)) {
        Group("对话模型") {
            if (!s.isBupt || s.model != BUPT_MODEL) {
                OutlinedButton(enabled=!checking,onClick={ focus.clearFocus(); edit(s.useBupt()) }) {
                    Text("切换到北邮网关")
                }
            }
            Field("服务地址",s.url) {
                edit(s.withEndpoint(it))
            }
            if (s.isBupt)
                Text("对话和工具结果将发送到北邮网关。请使用北邮密钥。",color=muted,fontSize=13.sp)
            else if (s.url.trimEnd('/') != OFFICIAL)
                Text("密钥和本次任务将发送到上方地址。更改地址后需重新填入密钥。",color=MaterialTheme.colorScheme.error)
            Field("模型名",s.model) { edit(s.copy(model=it.trim())) }
            Field(if (s.isBupt) "北邮 API Key" else "模型 API Key",s.token,true) { edit(s.copy(token=it.trim())) }
            Text("密钥在本机加密保存。每项检查各调用一次模型，按 API 用量计费。",color=muted,fontSize=13.sp)
            Toggle("连续聊天（仅当前进程）",s.chatMemory) { edit(s.copy(chatMemory=it)) }
            Text("开启后，最近 4 轮普通问答会随新聊天发送。启用远端查询工具时不附带旧聊天。修改配置或退出进程会清除上下文。",color=muted,fontSize=13.sp)
            TextButton(onClick={ a.forgetChat(); feedback="已清除聊天上下文，界面记录保留。" }) { Text("忘记聊天上下文") }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                val canCheck=!checking && s.token.isNotBlank()
                OutlinedButton(enabled=canCheck,onClick={ checkModel(false) },modifier=Modifier.weight(1f)) {
                    Text("检查对话")
                }
                OutlinedButton(enabled=canCheck,onClick={ checkModel(true) },modifier=Modifier.weight(1f)) {
                    Text("检查工具调用")
                }
            }
        }
        Group("视觉模型 · 可选") {
            Text("仅手动校验时发送应用生成的 18.60 元示例图，按 API 用量计费。不会上传手机屏幕或聊天记录。",color=muted,fontSize=13.sp)
            Field("视觉服务地址",s.visionUrl) { edit(s.withVisionEndpoint(it)) }
            Field("视觉模型名",s.visionModel) { edit(s.copy(visionModel=it.trim())) }
            Field("独立视觉 API Key",s.visionToken,true) { edit(s.copy(visionToken=it.trim())) }
            OutlinedButton(enabled=!checking && s.visionToken.isNotBlank(),onClick={
                focus.clearFocus()
                val current=s
                checking=true
                feedback="正在检查示例图…"
                scope.launch {
                    try {
                        val result=a.validateConfig(current) ?: withTimeout(25000) { Vision.probe(current) }
                        if(s==current) feedback=result
                    } catch(e:Exception) {
                        if(s==current) feedback=if(e is java.io.IOException) "无法连接视觉服务。" else failure(e)
                    } finally { checking=false }
                }
            }) { Text("发送示例图并校验") }
        }
        Group("工具权限") {
            Toggle("查天气",s.weather) { edit(s.copy(weather=it)) }
            Toggle("准备闹钟",s.alarm) { edit(s.copy(alarm=it)) }
            Toggle("打开抖音",s.douyin) { edit(s.copy(douyin=it)) }
        }
        Group("天气来源") {
            for (option in Source.entries) {
                Row(Modifier.fillMaxWidth().clickable { edit(s.copy(source=option)) }.padding(vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(selected=s.source==option,onClick=null)
                    Text(option.title,Modifier.padding(start=10.dp),fontSize=15.sp)
                }
            }
            Text("小米天气取决于系统是否允许读取。网络天气会查询指定城市，预报结果会交给模型判断。",color=muted,fontSize=13.sp)
            Field("高德 Web 服务 Key（可选）",s.amapKey,true) { edit(s.copy(amapKey=it.trim())) }
        }
        Text("个人助手  0.6.0    ·    基于小满（MIT）\n天气数据  Open-Meteo.com  ·  GeoNames",color=muted,fontSize=12.sp)
        Spacer(Modifier.height(8.dp))
    }
    Surface(color=Color.White) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            if (feedback.isNotBlank()) Text(feedback,Modifier.padding(bottom=8.dp),color=green)
            if (a.card != null || a.asking) Text("保存改动将取消当前任务。",fontSize=13.sp)
            Button(onClick={
                focus.clearFocus()
                val error = a.save(s)
                if (error == null) close() else feedback=error
            },enabled=!checking,modifier=Modifier.fillMaxWidth().height(50.dp)) { Text("保存并返回") }
        }
    }
}
