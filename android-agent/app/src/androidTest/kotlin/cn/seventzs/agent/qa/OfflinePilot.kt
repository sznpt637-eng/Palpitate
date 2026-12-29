package cn.seventzs.agent.qa

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import cn.seventzs.agent.*
import cn.seventzs.agent.mcp.*
import dev.xiaoman.llm.OpenAiCompatibleClient
import java.io.File
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.*

/** Instrument an empty, disposable emulator only. No credentials, data or code paths for this
 * harness are packaged into the app. Production model/MCP parsers, UI and Keystore run on Android. */
class OfflinePilot : Instrumentation() {
    private lateinit var fixture:PilotService
    private lateinit var ride:RidePilot
    private lateinit var host:MainActivity
    private lateinit var directory:ToolDirectory
    private lateinit var agent:Agent
    private val scope = CoroutineScope(Dispatchers.Main.immediate+SupervisorJob())
    private val alarms = mutableListOf<LocalTime>()
    private var stage="init"
    private var suffix=""
    private fun note(value:String) {
        stage=value
        sendStatus(1,Bundle().apply { putString("step",value) })
    }
    override fun onCreate(arguments:Bundle?) {
        super.onCreate(arguments)
        suffix=arguments?.getString("suffix").orEmpty()
        start()
    }

    override fun onStart() {
        val report=Bundle()
        val started=SystemClock.elapsedRealtime()
        val success=try {
            check(Build.HARDWARE in setOf("ranchu","goldfish")) { "Requires an emulator" }
            check(Regex("[a-z0-9]{4,10}").matches(suffix))
            runPilot()
            report.putString("result","PASS offline pilot · MCP calls="+fixture.calls+" model calls="+fixture.requests)
            true
        } catch (t:Throwable) {
            val message=if(t is Problem) t.hint else t.message?.take(200)
            report.putString("result","FAIL $stage "+t.javaClass.simpleName+" "+message)
            report.putString("where",t.stackTrace.take(5).joinToString())
            false
        } finally {
            scope.cancel()
            if(::host.isInitialized) onUi { host.finish() }
        }
        report.putLong("elapsedMs",SystemClock.elapsedRealtime()-started)
        finish(if(success) Activity.RESULT_OK else Activity.RESULT_CANCELED,report)
    }

    private fun <T> onUi(block:()->T):T {
        var result:Result<T>?=null
        runOnMainSync { result=runCatching(block) }
        return result!!.getOrThrow()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun nodes():List<SemanticsConfiguration> {
        val views=if (Build.VERSION.SDK_INT>=29)
            android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(host.window.decorView)
        fun collect(n:SemanticsNode):List<SemanticsConfiguration> = listOf(n.config)+n.children.flatMap(::collect)
        return views.filter { it.isAttachedToWindow && it.isShown }
            .flatMap { it.allViews.filterIsInstance<RootForTest>().toList() }
            .flatMap { root ->
                root.measureAndLayoutForTest()
                collect(root.semanticsOwner.rootSemanticsNode)
            }
    }
    // A composed action can be off screen. Require the whole label to be
    // visible, then scroll the actual list if necessary before touching it.
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun displayed(value:String):Boolean {
        val root=host.window.decorView.allViews.filterIsInstance<RootForTest>().singleOrNull() ?: return false
        root.measureAndLayoutForTest()
        fun visit(n:SemanticsNode):Boolean {
            if (text(n.config)==value && n.size.height>0 && n.boundsInWindow.height>=n.size.height-2 &&
                n.boundsInWindow.width>0f) return true
            return n.children.any(::visit)
        }
        return visit(root.semanticsOwner.rootSemanticsNode)
    }
    private fun revealAction(value:String) {
        if (onUi { !displayed(value) }) {
            onUi {
                val list=nodes().single { SemanticsActions.ScrollToIndex in it }
                val move=checkNotNull(list.getOrNull(SemanticsActions.ScrollBy)?.action)
                check(move(0f,host.window.decorView.height.toFloat()))
            }
        }
        awaitUi("visible action "+value) { displayed(value) }
    }
    private fun text(n:SemanticsConfiguration)=n.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }
    private fun find(name:String)=nodes().firstOrNull {
        (text(it)==name || name in it.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
            (name=="查看进度" || name=="只读工具免确认" || name=="查询路程") && it.getOrNull(SemanticsProperties.Text).orEmpty().any { label -> label.text==name }) &&
            SemanticsActions.OnClick in it && SemanticsProperties.Disabled !in it
    }
    private fun awaitUi(name:String,checkUi:()->Boolean) {
        val end=SystemClock.elapsedRealtime()+15_000
        do {
            if(onUi(checkUi)) return
            SystemClock.sleep(75)
        } while(SystemClock.elapsedRealtime()<end)
        val last=onUi { if(::agent.isInitialized) agent.lines.lastOrNull()?.text else "initial" }
        val lengths=onUi { nodes().filter { SemanticsActions.SetText in it }
            .map { it.getOrNull(SemanticsProperties.EditableText)?.length } }
        error("timeout $name, field lengths=$lengths, last=$last")
    }
    private fun click(name:String) {
        awaitUi(name) { find(name)!=null }
        onUi { check(find(name)!![SemanticsActions.OnClick].action!!.invoke()) }
        waitForIdleSync()
    }
    private fun fill(index:Int, value:String, minFields:Int=2) {
        // Do not edit the chat draft while the service page is still entering.
        awaitUi("input "+index) {
            val ui=nodes()
            ui.any { text(it)=="能力管理" } &&
                ui.count { SemanticsActions.SetText in it }>=maxOf(minFields,index+1)
        }
        onUi {
            val field=nodes().filter { SemanticsActions.SetText in it }[index]
            check(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
        }
        awaitUi("input applied "+index) {
            nodes().filter { SemanticsActions.SetText in it }.getOrNull(index)
                ?.getOrNull(SemanticsProperties.EditableText)?.length==value.length
        }
        waitForIdleSync()
    }

    private fun grantThroughUi(index:Int) {
        onUi {
            val list=nodes().first { SemanticsActions.ScrollToIndex in it }
            check(list[SemanticsActions.ScrollToIndex].action!!.invoke(index+2))
        }
        waitForIdleSync()
        click("核对权限")
        awaitUi("explicit consent is required") {
            nodes().any { text(it)=="授权只读查询" && SemanticsProperties.Disabled in it }
        }
        onUi {
            val check=nodes().single { it.getOrNull(SemanticsProperties.Role)==Role.Checkbox }
            check(check[SemanticsActions.OnClick].action!!.invoke())
        }
        click("授权只读查询")
        awaitUi("grant "+index) { directory.offered().size==index+1 }
    }

    private fun typeAndSend(input:String) {
        awaitUi("conversation input") {
            nodes().any { text(it)=="离线模型替身" } &&
                nodes().count { SemanticsActions.SetText in it }==1
        }
        onUi {
            val field=nodes().single { SemanticsActions.SetText in it }
            check(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString(input)))
        }
        awaitUi("conversation ready") {
            agent.draft==input && nodes().any { it.getOrNull(SemanticsProperties.EditableText)?.text==input }
        }
        click("发送")
    }
    private fun screenshot(name:String) {
        waitForIdleSync()
        SystemClock.sleep(450)
        val image=checkNotNull(uiAutomation.takeScreenshot())
        val dir=File(targetContext.getExternalFilesDir(null),"pilot-$suffix")
        dir.mkdirs()
        File(dir,"$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
        image.recycle()
    }


    private fun scrollTo(index: Int) {
        onUi {
            check(nodes().first { SemanticsActions.ScrollToIndex in it }[SemanticsActions.ScrollToIndex]
                .action!!.invoke(index))
        }
        waitForIdleSync()
    }

    private fun onlyUsableTool(name:String):Boolean {
        val entries=directory.state.entries
        return entries.size==2 && entries.singleOrNull { it.blocked==null }?.name==name &&
            entries.singleOrNull { it.blocked!=null }?.name==if(name==fixture.mapTool) "request_taxi" else "web_fetch_exa"
    }

    private fun checkExample(map: Boolean) {
        val f=fixture
        val before=f.calls
        val seen=f.requests
        val name=if(map) f.mapTool else f.webTool
        val recipient=if(map) "mcp.amap.com" else "mcp.exa.ai"
        grantThroughUi(0)
        scrollTo(1)
        click("把示例填入对话")
        awaitUi("example is a draft") {
            val keyword=if(map) "北京南站" else "参观指南"
            keyword in agent.draft && find("发送")!=null &&
                host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0
        }
        check(f.calls==before && f.requests==seen)
        if(map) f.next(name,"keywords","北京南站") else f.search()
        f.next("finish","answer",if(map) "模拟地点查询结果。" else "模拟网页查询结果。")
        click("发送")
        awaitUi("public preset query review") {
            agent.review?.provider==recipient && agent.review?.tool==name && find("允许本次查询")!=null
        }
        val label = if(map) "关键词（keywords）" else "查询目的（objective）"
        awaitUi("readable parameters") { nodes().any { label in text(it) } }
        click("查看原始参数")
        awaitUi("exact parameters") {
            val raw = agent.review?.arguments
            raw != null && nodes().any { raw == text(it) }
        }
        click("按字段查看")
        awaitUi("restored parameters") { nodes().any { label in text(it) } }
        check(f.calls==before)
        screenshot(if(map) "07-map-review" else "08-web-review")
        click("允许本次查询")
        awaitUi("example answer") { agent.following && "模拟" in agent.lines.last().text }
        check(f.requests==seen+2 && f.calls==before+1 && f.names.last()==name)
        click("结束查询")
        awaitUi("end example") { !agent.hasTask && find("能力 · 1")!=null }
    }

    private fun checkPresets(vault:CapabilityVault) {
        val f=fixture
        note("06 Amap preset, no implicit discovery or credential reuse, draft before send")
        click("选用高德")
        awaitUi("pinned map settings") {
            nodes().any { text(it)=="https://mcp.amap.com/mcp" } &&
                nodes().count { SemanticsActions.SetText in it }==1 && find("检查并获取工具")==null
        }
        check(f.lists==3)
        fill(0,f.mapSecret,1)
        click("检查并获取工具")
        awaitUi("discover map") { onlyUsableTool(f.mapTool) && find("刷新工具")!=null }
        check(f.lists==4 && f.calls==5)
        val map=Endpoint("高德地图","https://mcp.amap.com/mcp", Auth.QUERY_KEY,f.mapSecret)
        val web=Endpoint("Exa 网页搜索","https://mcp.exa.ai/mcp",Auth.NONE,"")
        check(vault.read().endpoint==map)
        checkExample(true)

        note("07 Exa preset with no key, saved map inactive, query approval")
        click("能力 · 1")
        click("添加 MCP")
        click("选用 Exa")
        awaitUi("uncredentialed search") {
            nodes().any { text(it)=="https://mcp.exa.ai/mcp" } && nodes().none { SemanticsActions.SetText in it }
        }
        check(f.lists==4)
        click("检查并获取工具")
        awaitUi("discover web") {
            onlyUsableTool(f.webTool) && directory.offered().isEmpty() && find("刷新工具")!=null
        }
        val restored=vault.read()
        check(restored.endpoint==web && restored.inactive==listOf(map) && restored.grants.isEmpty())
        check(f.calls==6 && f.lists==5)
        checkExample(false)

        note("08 Recheck saved map, grants reset, forget inactive profile and remove active one")
        click("能力 · 1")
        click("切换服务")
        click("切换并检查")
        awaitUi("check map again") {
            onlyUsableTool(f.mapTool) && directory.offered().isEmpty() &&
                find("刷新工具")!=null
        }
        check(vault.read().inactive==listOf(web) && vault.read().endpoint==map && vault.read().grants.isEmpty())
        check(f.calls==7 && f.lists==6 && f.requests==15)
        click("切换服务")
        click("删除配置")
        click("确认删除")
        awaitUi("other connection deleted") { directory.state.inactive.isEmpty() && find("删除服务")!=null }
        check(vault.read().endpoint==map && vault.read().inactive.isEmpty())
        click("删除服务")
        click("确认删除")
        awaitUi("preset cleanup") { directory.state==ServiceState() && find("选用高德")!=null }
        check(vault.read()==ServiceState())
        check(onUi { agent.lines.none { it.error || f.mapSecret in it.text || it.detail.isNotEmpty() } })
    }

    /** Re-create a cold directory in memory only. The real app never ships this
     * fixture and the device's actual permissions and credentials are never used. */
    private fun checkTransitFromColdHome() {
        val f=fixture
        f.conversionMode=false
        f.transitMode=true
        val map=Endpoint("高德地图","https://mcp.amap.com/mcp",Auth.QUERY_KEY,f.mapSecret)
        val saved=runBlocking(Dispatchers.Main) {
            val seed=ToolDirectory(ServiceState(),{},{ HttpMcpClient(it,f.client) },{})
            seed.add(map)
            seed.state.entries.forEach { seed.grant(it.fingerprint,true) }
            seed.state
        }
        check(saved.grants.size==11 && f.lists==7)
        onUi {
            directory=ToolDirectory(saved,{}, { HttpMcpClient(it,f.client) },{ agent.onToolsChanged() })
            val settings=Settings(url="https://model.invalid/v1",token=f.modelToken,model="离线模型替身")
            val model=OpenAiCompatibleClient(settings.client().config,f.client)
            agent=Agent(scope,{settings},{},{_,_,_,_-> error("weather not requested")},{error("no launch")},
                { error("no alarm") },{ ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]") },
                { _,req -> model.complete(req) },directory)
            val rideVault=CapabilityVault.forRides(targetContext)
            agent.rides=RideDesk(scope,rideVault::read,rideVault::save,ride::make,
                {directory.state.containsSecret(it) || settings.containsKey(it)})
            host.setContent {
                androidx.compose.runtime.key("cold-route") {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) { with(host) { Home(agent,directory) } }
                        Text("离线演练 · 地点坐标与时间均为模拟值",Modifier.navigationBarsPadding().padding(6.dp))
                    }
                }
            }
        }
        note("10 Cold start, manual discovery from chat and fixed navigation from the middle of the list")
        awaitUi("no automatic refresh") { find("刷新高德工具")!=null && directory.offered().isEmpty() }
        check(f.lists==7 && f.requests==15 && f.calls==7)
        screenshot("10-cold-map")
        click("刷新高德工具")
        awaitUi("grants restored") { find("能力 · 11")!=null && directory.offered().size==11 }
        check(f.lists==8 && f.requests==15 && f.calls==7)
        click("能力 · 11")
        awaitUi("usable map") { find("回到对话")!=null && find("填入地铁问题")!=null }
        scrollTo(6)
        awaitUi("fixed return") { find("刷新工具")==null && find("回到对话")!=null }
        click("回到对话")
        awaitUi("unchanged draft") { agent.draft.isEmpty() && find("能力 · 11")!=null }
        click("能力 · 11")
        awaitUi("no implicit send") { find("填入地铁问题")!=null }
        scrollTo(6)
        click("填入地铁问题")
        awaitUi("editable trip") { agent.draft=="从北邮西门到北京南站，坐地铁要多久？" && find("发送")!=null }
        check(f.requests==15 && f.calls==7 && f.lists==8)
        note("11 Two locations, reviewed transit coordinates, local route choice, no extra model call")
        screenshot("11-route-draft")
        f.transit()
        click("发送")
        for ((i,name) in listOf(f.geoTool,f.geoTool,f.transitTool).withIndex()) {
            awaitUi("approval for "+name) {
                agent.review?.provider=="mcp.amap.com" && agent.review?.tool==name &&
                    find("允许本次查询")!=null
            }
            check(f.calls==7+i && f.requests==16+i)
            if (i==1) {
                val old=onUi { requireNotNull(agent.review) }
                revealAction("允许本次查询")
                click("允许本次查询")
                awaitUi("one failed read") { agent.canRetry && agent.review==null && find("重新核对这一步")!=null }
                check(f.calls==8 && f.requests==17 && f.interruptedReads==1)
                screenshot("11a-recovery")
                click("重新核对这一步")
                awaitUi("new approval for the exact failed step") {
                    val next=agent.review
                    next!=null && next!==old && next.arguments==old.arguments && next.tool==old.tool
                }
                onUi { agent.allowOnce(old);check(agent.review!=null) }
                check(f.calls==8 && f.requests==17 && f.interruptedReads==1)
                awaitUi("recovery recipient visible before scrolling") { displayed("mcp.amap.com") }
                screenshot("11b-fresh-consent")
            }
            if (i==2) {
                awaitUi("both cities") { nodes().any { "终点城市（cityd）" in text(it) } }
                awaitUi("matched names on review") { nodes().any { "北邮西门 → 北京南站" in text(it) } }
                awaitUi("route and recipient visible before scrolling") {
                    displayed("mcp.amap.com") && displayed("北邮西门 → 北京南站")
                }
                screenshot("12-transit-review")
            }
            revealAction("允许本次查询")
            if (i==2) screenshot("12b-transit-action")
            click("允许本次查询")
        }
        awaitUi("three transit plans") {
            agent.asking && find("方案 1 · 地铁、步行 · 42 分钟")!=null && find("方案 2 · 公交 · 45 分钟")!=null &&
                find("方案 3 · 方式待核对 · 65 分钟")!=null
        }
        screenshot("13-transit-options")
        click("查看方案详情")
        awaitUi("preview without choosing") {
            find("选用方案 1")!=null && !agent.canPlanTimes && nodes().any { "演示北站" in text(it) }
        }
        click("返回对话")
        awaitUi("preview not committed") { agent.asking && !agent.canPlanTimes && find("查看方案详情")!=null }
        click("方案 1 · 地铁、步行 · 42 分钟")
        awaitUi("time confirmed locally") {
            agent.following && "42 分钟" in agent.lines.last().text && "45 分钟" !in agent.lines.last().text
        }
        check(f.requests==18 && f.calls==10 && f.lists==8)
        check(onUi {
            agent.lines.single { it.error }.text.contains("连接中断") &&
                agent.lines.none { f.mapSecret in it.text || f.modelToken in it.text }
        })
        screenshot("14-transit-choice")
        click("查看进度")
        awaitUi("visible model and tool request counts") {
            nodes().any { text(it).contains("模型请求 3 次") && text(it).contains("工具请求 4 次") &&
                text(it).contains("已取得 3 份") } &&
            nodes().any { text(it).contains("已核对 2 个不同的地点坐标") }
        }
        screenshot("14a-progress")
        click("回到对话")
        awaitUi("close progress dialog") { find("回到对话")==null }
        check(f.requests==18 && f.calls==10 && f.interruptedReads==1)
        note("12 Local details, preview, comparison and explicit changes without network")
        typeAndSend("方案一具体是什么呢")
        awaitUi("local reply with both stations") {
            val answer=agent.lines.last().text
            "演示北站" in answer && "演示南站" in answer && "未重新查询" in answer && agent.review==null
        }
        check(f.requests==18 && f.calls==10 && f.lists==8)
        screenshot("14b-plan-followup")
        click("方案详情")
        awaitUi("chosen transit detail") { nodes().any { "演示北站" in text(it) } && find("回到对话")!=null }
        screenshot("14c-details")
        click("预览方案 2")
        awaitUi("preview only") {
            nodes().any { "演示乙站" in text(it) } && nodes().any { "当前选用方案 1" in text(it) } &&
                find("改用方案 2")!=null
        }
        screenshot("14d-preview")
        click("预览方案 3")
        awaitUi("incomplete data cannot confirm a subway") {
            nodes().any { "无法确认是否含地铁" in text(it) } && find("改用方案 3")!=null &&
                nodes().none { "演示北站" in text(it) || "演示乙站" in text(it) }
        }
        screenshot("14e-unknown")
        click("预览方案 2")
        click("改用方案 2")
        awaitUi("explicit new choice") { agent.following && "45 分钟" in agent.lines.last().text }
        typeAndSend("哪个方案最快？")
        awaitUi("comparison keeps second choice") {
            "42 分钟" in agent.lines.last().text && "仍按方案 2" in agent.lines.last().text
        }
        screenshot("14f-fastest")
        typeAndSend("改选方案一")
        awaitUi("return to first choice") { agent.following && "42 分钟" in agent.lines.last().text }
        check(f.requests==18 && f.calls==10 && f.lists==8 && f.interruptedReads==1)
        note("12b Local planning from the selected total, user review and edits without network")
        click("倒推时间")
        awaitUi("blank fields") {
            nodes().count { SemanticsActions.SetText in it }==4 && find("按参考耗时计算")!=null
        }
        click("按参考耗时计算")
        awaitUi("no implicit missing date") { nodes().any { "请选择到达日期" in text(it) } }
        click("取消")
        awaitUi("cancel local editor") { agent.following && find("倒推时间")!=null }
        typeAndSend("我明天上午九点要到，洗漱需要二十分钟，提前十五分钟到，我应该几点起床？")
        awaitUi("locally populated time fields") {
            nodes().filter { SemanticsActions.SetText in it }.map { it.getOrNull(SemanticsProperties.EditableText)?.text }==
                listOf("2026-12-26","09:00","15","20")
        }
        screenshot("15-local-timing")
        click("按参考耗时计算")
        awaitUi("calculate locally") {
            agent.card==null && agent.hasSuggestion && agent.lines.last().text.contains("07:43") &&
                agent.lines.last().text.contains("08:03") && find("修改时间")!=null
        }
        screenshot("16-schedule")
        click("修改时间")
        awaitUi("editing lead") { nodes().count { SemanticsActions.SetText in it }==4 }
        onUi {
            val field=nodes().filter { SemanticsActions.SetText in it }[2]
            check(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString("30")))
        }
        awaitUi("new lead") {
            nodes().filter { SemanticsActions.SetText in it }[2].getOrNull(SemanticsProperties.EditableText)?.text=="30"
        }
        click("按参考耗时计算")
        awaitUi("recalculated") { agent.lines.last().text.contains("07:28") && agent.card==null }
        click("准备这个闹钟")
        awaitUi("manual handoff card only") { agent.card?.time==LocalTime.of(7,28) }
        awaitUi("alarm time visible before scrolling") { displayed("07:28") }
        screenshot("17-handoff-card")
        revealAction("确认并发送到时钟")
        screenshot("17b-handoff-action")
        click("取消")
        check(f.requests==18 && f.calls==10 && f.lists==8 && f.interruptedReads==1)
        check(onUi { !agent.hasTask && agent.card==null })
        checkAutomaticTrip()
        verifyRideQueries()
        onUi { directory.delete() }
        check(onUi { !agent.hasTask && agent.card==null && agent.lines.none { it.detail.isNotBlank() } })
    }


    /** Run a second, independent journey through the normal home control. No approval
     * helper or per-call consent is used between sending and obtaining five options. */
    private fun checkAutomaticTrip() {
        val f=fixture
        val original=onUi { directory.state.grants }
        check(original.size==11 && onUi { directory.state.autoGrants.isEmpty() })
        note("13 Enable the 11 currently authorized reads with one tap, no new grants or traffic")
        onUi { agent.lines.clear() }
        waitForIdleSync()
        scrollTo(0)
        screenshot("18-default-off")
        awaitUi("home switch") { find("只读工具免确认")!=null }
        awaitUi("route example on home") { find("查询路程")!=null }
        click("只读工具免确认")
        awaitUi("automatic home") {
            directory.automaticCount==11 && directory.state.grants==original &&
                directory.state.autoGrants==original && nodes().any { "11 / 11" in text(it) }
        }
        screenshot("18a-enabled")
        click("查询路程")
        awaitUi("ready for a new route") { agent.draft==subwayExample && find("发送")!=null }
        check(f.requests==18 && f.calls==10 && f.lists==8)
        f.transit()
        click("发送")
        awaitUi("five plans after exactly one send") {
            check(agent.review==null) { "Unexpected per-call dialog" }
            agent.transitOptions.size==5 && agent.asking && find("方案 1 · 地铁、步行 · 66 分钟")!=null
        }
        check(onUi {
            agent.lines.count { it.log && "免确认" in it.text && "mcp.amap.com" in it.text &&
                "本次发送" in it.detail }==3 &&
            agent.lines.none { it.error || f.mapSecret in it.text || f.modelToken in it.text }
        })
        check(f.requests==21 && f.calls==13 && f.lists==8 && f.interruptedReads==1)
        screenshot("19-auto-plans")
        click("方案 1 · 地铁、步行 · 66 分钟")
        awaitUi("selected on this device") { agent.following && agent.review==null }
        typeAndSend("方案一具体是什么呢")
        awaitUi("local answer while automatic") {
            val answer=agent.lines.last().text
            "演示北站" in answer && "演示南站" in answer && "未重新查询" in answer && agent.review==null
        }
        screenshot("20-local-followup")
        click("查看进度")
        awaitUi("no more network requests") {
            nodes().any { "模型请求 3 次" in text(it) && "工具请求 3 次" in text(it) && "已取得 3 份" in text(it) }
        }
        screenshot("20a-counts")
        click("回到对话")
        awaitUi("close counters") { find("回到对话")==null }
        click("能力 · 11")
        awaitUi("same setting on management screen") {
            find("只读工具免确认")!=null && nodes().any { "11 / 11" in text(it) }
        }
        click("只读工具免确认")
        awaitUi("manual mode restored without revoking grants") {
            directory.state.autoGrants.isEmpty() && directory.state.grants==original &&
                directory.offered().size==11 && !agent.hasTask && find("回到对话")!=null
        }
        click("回到对话")
        awaitUi("back from management") { find("能力 · 11")!=null && find("回到对话")==null }
        check(f.requests==21 && f.calls==13 && f.lists==8 && f.interruptedReads==1)
        note("14 Three automatic calls, local follow-up, manual mode restored with all 11 grants")
    }

    private fun verifyRideQueries() {
        note("15 Separate Amap ride profile, explicit estimate and sorted ranges")
        val previous=onUi { directory.state }
        check(previous.grants.size==11 && onUi { directory.offered().size==11 })
        val count=fixture.calls
        val requests=fixture.requests
        val desk=onUi { checkNotNull(agent.rides) }
        val trip="从北京市北邮西门到北京市北京南站，打车多少钱？"
        typeAndSend(trip)
        awaitUi("protected ride key input") {
            desk.visible && !desk.busy && nodes().count { SemanticsActions.SetText in it }==1 &&
                host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        onUi {
            val field=nodes().single { SemanticsActions.SetText in it }
            check(field[SemanticsActions.SetText].action!!.invoke(AnnotatedString(ride.key)))
        }
        click("检查工具并保存")
        awaitUi("review trip on phone before dispatch") {
            desk.connected && !desk.automatic && find("仅查预估价")!=null &&
                nodes().filter { SemanticsActions.SetText in it }.map { it[SemanticsProperties.EditableText].text }==
                    listOf("北京市","北邮西门","北京市","北京南站") &&
                host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0
        }
        check(ride.calls==0 && ride.lists==1 && fixture.requests==requests)
        screenshot("21-ride-review")
        click("仅查预估价")
        awaitUi("price ranges sorted in integer fen") {
            val p=desk.result as? RideOutcome.Prices
            p?.items?.firstOrNull()?.fromFen==3820 && p.items.size==3 && ride.calls==1 &&
                nodes().any { text(it)=="¥58–69" } && nodes().any { text(it)=="本次预估最低" } &&
                nodes().none { ride.key in text(it) || "private-context" in text(it) }
        }
        screenshot("22-ride-prices")
        click("完整询价免确认")
        awaitUi("only this planning tool opted in") { desk.automatic && directory.state==previous }
        click("返回")
        awaitUi("back to normal chat") {
            !desk.visible && find("能力 · 11")!=null && directory.state==previous && directory.offered().size==11
        }
        typeAndSend(trip)
        awaitUi("exact one-shot fare with zero new chat tokens") {
            desk.result is RideOutcome.Prices && ride.calls==2 && !desk.busy
        }
        check(ride.lists==1 && fixture.calls==count && fixture.requests==requests)
        click("管理询价")
        click("清除打车配置")
        click("确认清除")
        awaitUi("cleared independent profile") { !desk.configured && !desk.connected && desk.result==null }
        click("返回")
        awaitUi("all original map grants intact") {
            !desk.visible && find("能力 · 11")!=null && directory.state==previous && directory.offered().size==11
        }
        check(CapabilityVault.forRides(targetContext).read()==ServiceState())
        note("16 Two planner calls only, no ordering, all original map grants preserved")
    }

    private fun runPilot() {
        ride=RidePilot(suffix)
        val rideVault=CapabilityVault.forRides(targetContext)
        val rideStored=rideVault.read()
        if (rideStored!=ServiceState()) {
            val prior=rideStored.endpoint
            check(prior!=null && prior==rideEndpointFor(prior.secret) &&
                prior.secret.matches(Regex("qa-ride-[a-z0-9]{4,10}")) &&
                File(targetContext.filesDir,"offline-pilot-marker").exists()) { "Use an empty emulator for ride tests" }
            rideVault.save(ServiceState())
        }
        val storage=CapabilityVault(targetContext)
        val previous=storage.read()
        val profiles=listOfNotNull(previous.endpoint)+previous.inactive
        check(Vault(targetContext).read().token.isEmpty())
        if(profiles.isNotEmpty()) {
            val marker=File(targetContext.filesDir,"offline-pilot-marker")
            check(marker.exists() && profiles.all { prior ->
                prior.url=="https://test.invalid/mcp" && prior.secret.matches(Regex("qa-credential-[a-z0-9]{4,10}")) && prior.label=="离线演示" ||
                prior==Endpoint("离线换算","https://units.invalid/mcp",Auth.NONE,"") ||
                prior==Endpoint("Exa 网页搜索","https://mcp.exa.ai/mcp",Auth.NONE,"") ||
                prior.url=="https://mcp.amap.com/mcp" && prior.secret.matches(Regex("fixture-map-[a-z0-9]{4,10}")) && prior.label=="高德地图"
            }) { "Nonempty app data, use a fresh emulator" }
            storage.save(ServiceState())
        }
        File(targetContext.filesDir,"offline-pilot-marker").writeText(suffix)
        fixture=PilotService(suffix)
        val f=fixture
        host=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        note("01 Home, service editor and capture protection")
        awaitUi("home") { find("能力")!=null }
        screenshot("01-home")
        click("设置")
        awaitUi("separate probes and secure settings") {
            nodes().any { text(it)=="检查对话" } && nodes().any { text(it)=="检查工具调用" } &&
                host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        click("返回，放弃修改")
        click("添加 MCP")
        awaitUi("secure editor") {
            nodes().any { text(it)=="能力管理" } &&
                host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        click("返回")
        awaitUi("normal capture") { host.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0 }

        // Render only the public template list with no service data or inputs. The actual
        // settings and credential entry screens always keep their secure window flag.
        onUi {
            host.setContent {
                androidx.compose.material3.MaterialTheme(
                    colorScheme=androidx.compose.material3.lightColorScheme(
                        primary=androidx.compose.ui.graphics.Color(0xff006958),
                        surface=androidx.compose.ui.graphics.Color.White)) {
                    androidx.compose.material3.Surface(color=androidx.compose.ui.graphics.Color(0xffF5F8F6)) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                            Text("个人助手 · 预设列表预览",Modifier.padding(bottom=20.dp))
                            PresetChoices(null,emptyList(),{}, {})
                        }
                    }
                }
            }
        }
        awaitUi("public catalog preview") { find("选用高德")!=null && find("自定义 MCP")!=null }
        screenshot("06-templates")
        val vault=CapabilityVault(targetContext)
        onUi {
            directory=ToolDirectory(ServiceState(),vault::save,{ HttpMcpClient(it,f.client) },{ agent.onToolsChanged() })
            val settings=Settings(url="https://model.invalid/v1",token=f.modelToken,model="离线模型替身")
            val model=OpenAiCompatibleClient(settings.client().config,f.client)
            agent=Agent(scope,{settings},{},{_,_,_,_-> error("weather not requested")},{ error("unexpected launch") },
                { alarms+=it },{ ZonedDateTime.parse("2026-12-25T21:00:00+08:00[Asia/Shanghai]") },
                { _,req -> model.complete(req) },directory)
            host.setContent {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { with(host) { Home(agent,directory) } }
                    Text("模拟数据 · 不连接真实服务或时钟",Modifier.navigationBarsPadding().padding(6.dp))
                }
            }
        }
        note("02 Missing provider, discovery, pagination, encrypted storage")
        typeAndSend("从北邮西门到北京南站要多久")
        awaitUi("no fabricated answer") { agent.lines.lastOrNull()?.text?.contains("能力")==true }
        check(f.requests==0 && f.calls==0)
        click("能力")
        click("自定义 MCP")
        fill(0,f.endpoint.label)
        fill(1,f.endpoint.url)
        click("Bearer")
        fill(2,f.endpoint.secret)
        click("检查并获取工具")
        awaitUi("pagination") { directory.state.entries.size==2 && find("刷新工具")!=null }
        onUi { check(directory.offered().isEmpty() && f.lists==2 && f.calls==0) }
        grantThroughUi(0)
        grantThroughUi(1)
        click("返回")
        runBlocking(Dispatchers.Main) {
            val restored=vault.read()
            check(restored.endpoint==f.endpoint && restored.entries.isEmpty() && restored.grants.size==2)
            val copied=ToolDirectory(restored,{}, { error("no reconnection") },{})
            check(copied.offered().isEmpty())
        }

        note("03 Two endpoint lookups, approved calls and travel duration")
        f.next(f.locate,"label","北邮西门")
        f.next(f.locate,"label","北京南站")
        f.next(f.travel,"route","北邮西门 → 北京南站 · 驾车")
        f.next("finish","answer","驾车参考36分钟")
        typeAndSend("明天九点的车，提前十五分钟到。从北邮西门开车到北京南站要多久？")
        awaitUi("first consent") { agent.review!=null }
        screenshot("02-query")
        check(f.calls==0)
        repeat(3) { index ->
            awaitUi("review #"+index) {
                val pending=agent.review
                f.calls==index && pending!=null && nodes().any { pending.arguments in text(it) }
            }
            click("允许本次查询")
            awaitUi("approved query #"+index) { f.calls==index+1 }
        }
        awaitUi("drive") { agent.following && agent.lines.last().text.contains("36分钟") }
        check(f.names==listOf(f.locate,f.locate,f.travel))
        note("03b Follow-up uses the same endpoints and changes the transport mode")
        f.next(f.travel,"route","北邮西门 → 北京南站 · 地铁")
        f.next("finish","answer","地铁含步行48分钟")
        typeAndSend("那坐地铁呢")
        click("允许本次查询")
        awaitUi("rail") { agent.following && agent.lines.last().text.contains("48分钟") }
        check(f.calls==4)
        screenshot("03-duration")

        note("04 Local calculation, explicit estimate, stale card and duplicate confirmation")
        f.plan("15")
        typeAndSend("就坐地铁，洗漱要二十分钟，几点起")
        click("按参考耗时计算")
        awaitUi("calculation") { agent.hasSuggestion && agent.card==null }
        click("准备这个闹钟")
        awaitUi("first card") { agent.card!=null }
        val old=onUi { agent.card!! }
        check(old.time.toString()=="07:37")
        screenshot("03b-first-alarm")
        f.plan("30")
        typeAndSend("改成提前半小时到")
        awaitUi("changed alarm") { agent.card?.time?.toString()=="07:22" }
        val changed=onUi { agent.card!! }
        check("08:30" in changed.reason && "07:42" in changed.reason)
        check("08:45" in old.reason && "07:57" in old.reason)
        onUi { agent.accept(old); check(alarms.isEmpty()) }
        screenshot("04-alarm")
        click("确认并发送到时钟")
        onUi { agent.accept(changed); check(alarms==listOf(LocalTime.of(7,22))) }
        check(f.calls==4)

        note("05 Toggle grants, discard pending call, add post-build typed tool")
        f.next(f.travel,"route","地铁")
        typeAndSend("从北邮西门到北京南站地铁要多久")
        awaitUi("pending review") { agent.review!=null }
        val waiting=onUi { agent.review!! }
        click("能力 · 2")
        click("停用服务")
        awaitUi("disabled") {
            !directory.state.enabled && !agent.hasTask && find("启用并刷新")!=null
        }
        onUi { agent.allowOnce(waiting) }
        check(f.calls==4)
        click("删除服务")
        click("确认删除")
        awaitUi("first service deleted") { directory.state.endpoint==null }
        check(vault.read()==ServiceState())
        f.conversionMode=true
        click("自定义 MCP")
        fill(0,f.second.label)
        fill(1,f.second.url)
        click("检查并获取工具")
        awaitUi("newly discovered tool") { directory.state.entries.size==1 && find("刷新工具")!=null }
        onUi { check(directory.offered().isEmpty() && f.calls==4) }
        grantThroughUi(0)
        click("返回")
        f.next(f.conversion,f.valueField,150)
        f.next("finish","answer","150 厘米等于 1.5 米。")
        typeAndSend("用刚接入的查询服务把150厘米换算成米")
        click("允许本次查询")
        awaitUi("conversion") { agent.following && "1.5" in agent.lines.last().text }
        check(f.names.last()==f.conversion && f.calls==5)
        check(onUi { agent.lines.none { it.error || f.endpoint.secret in it.text || f.modelToken in it.text } })
        check(f.calls==5 && f.lists==3 && f.requests==11)
        screenshot("05-conversion")
        click("能力 · 1")
        click("删除服务")
        click("确认删除")
        awaitUi("delete clears connection and cached values") {
            directory.state.endpoint==null && agent.lines.none { it.detail.isNotBlank() } && !agent.hasTask
        }
        check(vault.read()==ServiceState())
        checkPresets(vault)
        note("09 Deleted connections, no active grants")
        checkTransitFromColdHome()
        val dir=File(targetContext.getExternalFilesDir(null),"pilot-$suffix")
        File(dir,"trace.json").writeText(org.json.JSONObject(f.evidence())
            .put("ridePlannerCalls",ride.calls).put("rideToolLists",ride.lists).toString(2))
        File(targetContext.filesDir,"offline-pilot-marker").delete()
        note("17 Offline route and ride flows complete, no active grants")
    }
}
