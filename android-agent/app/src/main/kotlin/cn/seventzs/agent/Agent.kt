package cn.seventzs.agent

import cn.seventzs.agent.mcp.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import android.app.Activity
import android.app.Application
import androidx.core.net.toUri

import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.xiaoman.api.*
import dev.xiaoman.hands.AppLinks
import kotlinx.coroutines.*
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.time.*

data class Line(val text: String, val user: Boolean = false, val log: Boolean = false, val error: Boolean = false, val detail: String = "",
    val routeRequest: String? = null, val optionPrompt:Boolean=false, val localRouteDetail:Boolean=false)
data class Card(val date: LocalDate, val time: LocalTime, val reason: String, val zone: ZoneId)
private data class Report(val date: LocalDate,val rain: Rain,val summary: String)
private class Task(val plan: AlarmPlan) {
    val inputs = mutableListOf<String>()
    val history = mutableListOf<ChatMessage>()
    var rounds = 0
    var routeModelTimedOut = false
    var report: Report? = null
    var requireCurrentCity = false
    var route = false
    var routeKind = RouteKind.ANY
    var external = false
    var revision: Long? = null
    var queries = 0
    var fact: DurationFact? = null
    var suggestion: TimePlan? = null
    var alarmRequested = false
    var accepted: DurationFact? = null
    var pendingPlan: TimePlan? = null
    var staleResults = false
    val amapPoints = AmapPoints()
    val journey = JourneyPlanner()
    val automaticReads = mutableSetOf<Pair<String, JsonObject>>()
    var itineraries:TransitMemory?=null
}

class AgentViewModel(app: Application) : AndroidViewModel(app) {
    private val vault = Vault(app)
    private var host = WeakReference<Activity>(null)
    fun attach(activity: Activity) { host = WeakReference(activity) }
    fun detach(activity: Activity) { if (host.get() === activity) host.clear() }

    private val services = CapabilityVault(app)
    private var serviceReadFailed = false
    val directory = ToolDirectory(runCatching { services.read() }.getOrElse {
        serviceReadFailed=true
        ServiceState()
    }, services::save, ::createMcpClient, ::onToolsChanged)
    private fun createMcpClient(endpoint: Endpoint): HttpMcpClient {
        checkMcpCredentials(endpoint, agent.config)
        if (listOf(endpoint.secret,endpoint.url,endpoint.label).any { agent.rides?.containsSecret(it)==true })
            throw Problem("打车凭据仅限高德打车询价。")
        return HttpMcpClient(endpoint)
    }
    private fun onToolsChanged() = agent.onToolsChanged()

    val agent: Agent = Agent(viewModelScope, vault::read, vault::save,
        weather = { s, city, date, status -> forecast(app,s,city,date,status) },
        openDouyin = ::requestDouyin,
        sendAlarm = ::requestClock, remote = directory)
    init {
        val rideVault=CapabilityVault.forRides(app)
        agent.rides=RideDesk(viewModelScope,rideVault::read,rideVault::save,
            { endpoint -> HttpMcpClient(endpoint) },
            { text -> directory.state.containsSecret(text) || agent.config.containsKey(text) })
        if (serviceReadFailed) agent.lines += Line("无法解密原服务，已停用。请前往「能力」重新配置。",error=true)
    }

    internal fun requestDouyin() {
        val activity = host.get() ?: throw Problem("请回到前台重试。")
        if (!agent.config.douyin || DOUYIN_PACKAGE in activity.blockedApps())
            throw Problem("打开抖音已关闭。")
        val launch = activity.packageManager.getLaunchIntentForPackage("com.ss.android.ugc.aweme")
            ?: throw Problem("未找到抖音，请确认已安装抖音标准版。")
        try { activity.startActivity(launch) } catch (_: Exception) { throw Problem("启动抖音失败。") }
    }

    internal fun requestClock(time: LocalTime) {
        val uri = "xiaoman://alarm/set?hour=${time.hour}&minute=${time.minute}".toUri()
        requireNotNull(host.get()).startActivity(requireNotNull(AppLinks.intentFor(uri)))
    }
}

class Agent(
    private val scope: CoroutineScope,
    read: () -> Settings,
    private val persist: (Settings) -> Unit,
    private val weather: suspend (Settings,String,LocalDate,(String)->Unit) -> Forecast,
    private val openDouyin: () -> Unit,
    private val sendAlarm: (LocalTime) -> Unit,
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
    private val complete: (suspend (Settings,ChatRequest) -> ChatResponse)? = null,
    private val remote:RemoteTools? = null
) {
    private fun elapsedRealtime() = System.nanoTime()/1_000_000
    val lines = mutableStateListOf<Line>()
    var config by mutableStateOf(runCatching { read() }.getOrElse {
        lines.add(Line("无法解密原有配置，请重新填写设置。", error=true))
        Settings()
    })
        private set
    var progress by mutableStateOf("")
        private set
    var card by mutableStateOf<Card?>(null)
        private set
    var asking by mutableStateOf(false)
        private set
    var draft by mutableStateOf("")
    var review by mutableStateOf<QueryReview?>(null)
        private set
    private var consent:CompletableDeferred<Unit>?=null
    var following by mutableStateOf(false)
        private set
    internal var transitOptions by mutableStateOf<List<TransitOption>>(emptyList())
        private set
    var referencePending by mutableStateOf(false)
        private set
    val hasSuggestion get()=following && session?.suggestion!=null
    fun elapsedMillis() = (elapsedRealtime()-began).coerceAtLeast(0)
    internal var rides:RideDesk?=null
    fun hasSecret(input:String)=config.containsKey(input) || rides?.containsSecret(input)==true ||
        remote?.state?.containsSecret(input) == true
    fun onToolsChanged() {
        stop("能力发生变化，原任务已停止。请检查授权并按需刷新工具。")
        failed=null
        clearDetails()
        forgetChat()
    }

    private fun clearDetails() {
        for (i in lines.indices) {
            if (lines[i].localRouteDetail) lines[i]=Line("路线详情已清除。",log=true)
            else if (lines[i].detail.isNotEmpty()) lines[i]=lines[i].copy(detail="")
        }
    }

    fun allowOnce(expected:QueryReview) {
        if (review !== expected) return
        review=null
        progress="正在核对授权"
        consent?.complete(Unit)
    }
    private suspend fun awaitUser(item:QueryReview) {
        val gate=CompletableDeferred<Unit>()
        consent=gate
        progress=""
        review=item
        try { gate.await() }
        finally { if(consent===gate) { consent=null; review=null } }
    }
    private var failed by mutableStateOf<Task?>(null)
    val canRetry get() = failed != null
    private var session by mutableStateOf<Task?>(null)
    private var job: Job? = null
    private var stage = ""
    private var began = 0L
    private val chats = ArrayDeque<Pair<String,String>>()
    private var routeClarification by mutableStateOf<RouteClarification?>(null)
    val routePlaceholder: String? get() = routeClarification?.placeholder
    val hasTask get() = session != null || routeClarification != null
    internal var timingReview by mutableStateOf<TimingReview?>(null)
        private set
    val canPlanTimes get() = following && session?.let { it.route && it.fact!=null } == true
    val retryingQuery get() = failed?.journey?.resumeCall!=null
    val retryingModel get() = failed?.routeModelTimedOut == true
    val retryingAutomatic get(): Boolean {
        val task = failed ?: return false
        val call = task.journey.resumeCall ?: return false
        return remote?.canAutoInvoke(call.name,task.revision ?: return false) == true
    }
    val routeModelRunning get() = session?.route == true && progress.startsWith("模型判断")

    internal val journeyStatus:JourneyStatus? get() {
        val t=(session ?: failed)?.takeIf { it.route } ?: return null
        val p=t.journey
        val count=t.amapPoints.knownCount
        val expired=t.fact?.fresh(now())==false ||
            (review!=null || failed!=null) && p.expired(now())
        val confirmed=t.fact!=null && !expired
        val timing=p.wantsTimes || referencePending || t.suggestion!=null || timingReview!=null
        val reviewItem=review
        val (current,next) = when {
            expired -> "查询已过期" to "请重新发起路线查询。旧确认卡和旧耗时都不能继续使用。"
            retryingModel -> "模型响应超时" to "点「重试模型」可接着判断。已完成的查询会保留，重试会使用模型配额。"
            retryingAutomatic -> "连接中断" to "不会自动重发。点「重试这一步」将直接重发失败的请求，可能消耗配额。"
            failed!=null && retryingQuery -> "连接中断" to "可重新核对失败的请求。已成功的步骤不重复执行。"
            failed!=null -> "任务已暂停" to "查看错误说明。重试时会保留当前任务中有效的结果。"
            card!=null -> "待确认闹钟" to "请核对日期和时间。只有你确认后才会请求系统时钟。"
            timingReview!=null || referencePending -> "核对时间" to "请核对目标时间、提前量和准备时间，再决定是否按本次耗时计算。"
            transitOptions.isNotEmpty() -> "选择出行方案" to "已收到多个方案。选择后在本机继续，无需重新查询。"
            reviewItem!=null -> (if (reviewItem.isRetry) "重新核对查询" else "等待本次授权") to "只在接收方和参数都正确时允许。取消将停止本次任务。"
            asking -> "等待补充" to "请在对话里补充信息，不会自动读取当前位置。"
            following && t.suggestion!=null -> "时间已算好" to "可以修改时间或准备闹钟。尚未请求系统时钟。"
            following && confirmed -> "已核对耗时" to "可继续追问，或用这次查询结果在手机上倒推时间。"
            progress.startsWith("查询") -> "正在查询" to "等待本次服务响应，再核对地点、方案和总耗时。"
            confirmed -> "核对结果" to "只使用有依据的总耗时和出行方式。"
            count>=2 -> "规划路线" to "已取得地点坐标，还需核对方向、路线和用时。"
            count>0 -> "核对地点" to "已经有地点结果，正在核对其余条件。"
            else -> "分析行程" to "按需要核对起终点、查询路线并检查总耗时。"
        }
        return JourneyStatus(current,next,p.modelRequests,p.serviceRequests,t.queries,count,confirmed,timing)
    }

    private fun validRoute(t:Task,fact:DurationFact):Boolean =
        session===t && t.route && t.fact===fact && !t.staleResults && fact.fresh(now()) &&
        t.revision==remote?.revision && !remote?.offered().isNullOrEmpty()

    internal fun beginTiming() {
        val t=session ?: return
        if (!canPlanTimes || timingReview!=null || detailsPage!=null || review!=null || progress.isNotBlank()) return
        presentTiming(t)
    }

    private fun presentTiming(t:Task, edit:String?=null) {
        val fact=t.fact ?: return
        if (!validRoute(t,fact)) return done("参考耗时已过期或授权已变化，请重新查询。")
        val previous=t.suggestion
        val inputs = if (previous==null) JourneyPlanner.prefill(t.inputs,t.plan.start)
            else JourneyTimes(previous.target.toLocalDate(),previous.target.toLocalTime(),previous.advance,previous.preparation)
        val fields=if (edit==null) inputs else JourneyPlanner.revise(inputs,edit,now())
        t.pendingPlan=null
        t.alarmRequested=false
        card=null
        referencePending=false
        following=true
        asking=false
        timingReview=TimingReview(fact,fields,now().toLocalDate())
    }

    internal fun dismissTiming(item:TimingReview) {
        if (timingReview!==item) return
        timingReview=null
        session?.journey?.dismissSchedule()
    }

    internal fun confirmTiming(item:TimingReview, day:String,time:String,advance:String,preparation:String):String? {
        val t=session ?: return "本次任务已结束。"
        if (timingReview!==item) return "时间确认已失效。"
        if (!validRoute(t,item.fact)) {
            done("参考耗时已过期或授权已变化，请重新查询。")
            return "请重新查询。"
        }
        val result=try { item.plan(day,time,advance,preparation) }
            catch (e: Problem) { return e.hint }
        if (result.wake<=now().toLocalDateTime()) return "倒推的起床时间已过，请核对日期和目标时刻。"
        timingReview=null
        t.journey.useLocalSchedule()
        t.accepted=item.fact
        t.alarmRequested=false
        lines+=Line("按本次参考耗时在手机上计算。",user=true)
        showSuggestion(t,result)
        return null
    }

    /** Local edits stay on the handset. A different place, mode or date never
     * silently inherits the previous trip. */
    private fun localTimingFollowUp(input:String, display:String=input):Boolean {
        val t=session ?: return false
        val fact=t.fact ?: return false
        if (!t.route || (!following && card==null) || requestsSuggestedAlarm(input)) return false
        val editing=t.journey.localSchedule && t.suggestion!=null && fact.canReuse(input) &&
            Regex("提前|准备|洗漱|预留|收拾|整理").containsMatchIn(input)
        if (!editing && !JourneyPlanner.timingFollowUp(input,fact,t.plan.start,t.inputs,
                t.suggestion?.target?.toLocalDate(),now())) return false
        draft=""
        lines+=Line(display,user=true)
        presentTiming(t,input)
        return true
    }

    private fun offerRequestedTiming(t:Task) {
        val fact=t.fact ?: return
        if (!t.route || !t.journey.wantsTimes || timingReview!=null || !following) return
        lines+=Line("已取得 "+fact.minutes+" 分钟的参考耗时。请核对条件后在本机倒推时间。")
        presentTiming(t)
    }

    fun discardRetry() {
        if (failed==null || hasTask) return
        failed=null
        lines+=Line("已放弃重试。")
    }

    fun forgetChat() { chats.clear() }
    private fun finishChat(task:Task,reply:String) {
        if(config.chatMemory && task.inputs.size==1 && task.history.size==1) {
            if(chats.size==4) chats.removeFirst()
            chats.addLast(task.inputs.single().take(500) to reply.take(500))
        }
        done(reply)
    }

    // Use the same guard for probes and saves. An inactive service still owns its credential.
    fun validateConfig(s: Settings): String? {
        s.validate()?.let { return it }
        val modelFields = listOf(s.token, s.visionToken, s.url, s.visionUrl, s.model, s.visionModel)
        if ((modelFields + s.amapKey).any { rides?.containsSecret(it)==true })
            return "打车凭据仅限高德打车询价。"
        val saved = remote?.state ?: return null
        if (modelFields.any(saved::containsSecret)) return "请勿将已保存的 MCP 凭据填入模型配置。"
        if (saved.profiles.any { it.secret.isNotBlank() && it.secret in s.amapKey &&
                (it.url != McpPreset.AMAP.url || it.auth != Auth.QUERY_KEY || it.secret != s.amapKey) })
            return "请勿将其他 MCP 服务的凭据用于高德天气。"
        return null
    }

    fun save(s: Settings): String? {
        validateConfig(s)?.let { return it }
        try { persist(s) } catch (_: Exception) { return "保存失败，请检查设备密钥存储。" }
        if (hasTask && config != s) stop("配置已更改，原任务已取消。")
        if (config != s) { failed = null; forgetChat(); clearDetails() }
        config = s
        return null
    }

    private fun step(title: String) {
        stage = title
        began = elapsedRealtime()
        progress = title
    }
    private fun record(status: String) {
        lines += Line("$stage · $status · ${elapsedRealtime() - began} ms",log=true)
    }
    private fun clear() {
        routeClarification = null
        timingReview = null
        detailsPage = null
        transitOptions = emptyList()
        session = null
        following=false
        referencePending=false
        consent=null
        review=null
        card = null
        asking = false
        progress = ""
        job = null
    }
    fun stop(message: String = "已停止。") {
        if (!hasTask) return
        job?.cancel()
        if (progress.isNotBlank()) record("已停止")
        clear()
        lines += Line(message)
    }
    private fun done(message: String) {
        clear()
        if (message.isNotBlank()) lines += Line(message)
    }
    private fun ask(message: String, optionPrompt:Boolean=false) {
        progress = ""
        asking = true
        lines += Line(message,optionPrompt=optionPrompt)
    }
    private fun Task.guard() {
        if (session !== this || job?.isActive != true) throw CancellationException()
        if (revision!=null && revision!=remote?.revision) throw Problem("能力已更改，请重新查询。")
    }

    private fun showSuggestion(task: Task, plan: TimePlan) {
        val current=now()
        val whenToWake=plan.wake.toLocalTime()
        if (task.fact !== plan.fact || !plan.fact.fresh(current) || task.revision!=remote?.revision) {
            return done("查询已过期或授权已变化，请重新查询。")
        }
        if (plan.wake<=current.toLocalDateTime()) return done("倒推的起床时间已过，请调整目标或准备时长。")
        task.suggestion=plan
        progress=""
        asking=false
        val summary=plan.summary()
        if(!task.alarmRequested) {
            lines+=Line(summary)
            following=true
            return
        }
        if(!config.alarm) return done(summary+"\n准备闹钟已关闭，请在设置中开启。")
        if(nextDate(whenToWake,current.toLocalDateTime())!=plan.wake.toLocalDate())
            return done(summary+"\n系统时钟只支持下一次到达的时刻，请在临近目标日时再设置。")
        card=Card(plan.wake.toLocalDate(),whenToWake,summary,current.zone)
    }

    fun acceptReference() {
        val t=session ?: return
        if(!referencePending) return
        val plan=t.pendingPlan ?: return
        referencePending=false
        t.pendingPlan=null
        t.accepted=plan.fact
        lines+=Line("同意按本次参考耗时计算。",user=true)
        showSuggestion(t,plan)
    }

    internal fun routeIssue(input: String): RouteIssue? =
        if (needsRoute(input)) remote.routeIssue(RouteKind.forInput(input), input) else null

    internal fun canClarifyRoute(input: String): Boolean = routeClarification != null ||
        (session?.route != true && RouteClarification.begin(input) != null)

    private fun clarifyRoute(input: String): Boolean {
        val pending = routeClarification
        if (pending != null && RouteClarification.cancel(input)) {
            draft = ""
            stop("已取消路线查询。")
            return true
        }
        if (session?.route == true) return false
        val next = pending?.reply(input) ?: RouteClarification.begin(input) ?: return false
        // Local answers never enter model history. Even the completed pair is an
        // editable draft until the user sends it as a new, independent request.
        clear()
        failed = null
        draft = ""
        if (lines.size > 150) lines.removeRange(0, lines.size - 100)
        lines += Line(input, user=true)
        val complete = next.draft
        if (complete == null) {
            routeClarification = next
            ask(next.prompt)
        } else if (hasSecret(complete)) {
            lines += Line("路线中可能含有密钥，已阻止填入。", error=true)
        } else {
            draft = complete
            lines += Line("路线已填入输入框，还没有联网。请核对起终点，点「发送」后再查询。")
        }
        return true
    }

    /** Previewing or comparing a route never changes which duration is used
     * for an alarm. Replacing a selection discards any old clock confirmation. */
    internal val hasTransitDetails get() = following && session?.itineraries?.current!=null
    internal var detailsPage by mutableStateOf<TransitPage?>(null)
        private set

    private fun useRoutes(t:Task,memory:TransitMemory):Boolean {
        if (session!==t || memory!==t.itineraries || review!=null || timingReview!=null || progress.isNotBlank()) return false
        if (t.revision!=remote?.revision || remote?.offered().isNullOrEmpty() ||
            t.staleResults || memory.options.any { !it.fact.fresh(now()) }) {
            done("方案已过期或授权已变化，请重新查询。")
            return false
        }
        return true
    }
    internal fun openTransitDetails(option:TransitOption?=null) {
        val t=session ?: return
        val memory=t.itineraries ?: return
        val target=option ?: memory.current ?: return
        if ((!following && transitOptions.isEmpty()) || memory.options.none { it===target } ||
            detailsPage!=null || !useRoutes(t,memory)) return
        detailsPage=TransitPage(memory,target)
    }
    internal fun dismissTransitDetails(page:TransitPage) {
        if (page===detailsPage) detailsPage=null
    }
    internal fun selectFromPage(page:TransitPage,option:TransitOption) {
        val t=session ?: return
        if (page!==detailsPage || page.memory.options.none { it===option } || !useRoutes(t,page.memory)) return
        detailsPage=null
        if(page.memory.current!==option) selectTransit(t,page.memory,option)
    }

    private fun localTransitFollowUp(input:String):Boolean {
        val t=session ?: return false
        val memory=t.itineraries ?: return false
        val question=TransitQuestions.parse(input) ?: return false
        if (!useRoutes(t,memory)) { draft="";return true }
        draft=""
        val target=memory.find(question.number)
        if (question.kind==TransitKind.TIME && target!=null && target===memory.current &&
            localTimingFollowUp(question.edit,input)) return true
        if (question.kind==TransitKind.PICK && target!=null && memory.current!==target) {
            selectTransit(t,memory,target)
            return true
        }
        // Local questions, the unselected alternatives and station labels stay
        // out of subsequent prompts and never become untrusted model instructions.
        val text=if(question.kind==TransitKind.PICK && target!=null)
            target.label+"，已经选中。未重新查询。"
        else memory.explain(question)
        if (lines.size>150) lines.removeRange(0,lines.size-100)
        lines+=Line(input,user=true)
        lines+=Line(text,localRouteDetail=true)
        return true
    }

    internal fun chooseTransit(option: TransitOption) {
        val t=session ?: return
        val memory=t.itineraries ?: return
        if (transitOptions.none { it===option } || detailsPage!=null || !useRoutes(t,memory)) return
        selectTransit(t,memory,option)
    }

    private fun selectTransit(t:Task,memory:TransitMemory,option:TransitOption) {
        if (memory.current!=null) {
            // Drop the old answer and its derived actions before changing branches.
            while(t.history.size>memory.historySize) t.history.removeAt(t.history.lastIndex)
            while(t.inputs.size>memory.inputSize) t.inputs.removeAt(t.inputs.lastIndex)
            t.pendingPlan=null
            t.suggestion=null
            t.accepted=null
            t.alarmRequested=false
            referencePending=false
            card=null
            t.journey.dismissSchedule()
        }
        val text="选方案 "+option.number
        t.history+=ChatMessage.user(text)
        if(lines.size>150) lines.removeRange(0,lines.size-100)
        lines+=Line(text,user=true)
        displayTransit(t,option)
    }

    private fun displayTransit(task: Task, option: TransitOption) {
        transitOptions = emptyList()
        val fact = option.fact
        task.fact = fact
        task.itineraries?.current=option
        task.staleResults = false
        val result = option.label + "\n" + fact.provider + " · " + fact.at.toLocalDate() +
            " " + fact.at.toLocalTime().format(clockFormat) + " 查询\n" + REFERENCE_WARNING
        task.history += ChatMessage.assistant(result)
        lines += Line(result)
        progress = ""
        asking = false
        following = true
        offerRequestedTiming(task)
    }

    fun send(raw: String = draft) {
        val input = raw.trim()
        if (input.isBlank() || progress.isNotEmpty() || review!=null) return
        if (cn.seventzs.agent.semantic.SemanticParser.isCancel(input)) {
            draft=""
            failed=null
            stop("已取消。")
            return
        }
        if (timingReview!=null || detailsPage!=null) return
        if (hasSecret(input)) {
            draft = ""
            lines += Line("请勿把密钥放在对话中，已阻止发送。",error=true)
            return
        }
        if(input.length>1500) { lines+=Line("请将单次输入缩短到 1500 字以内。",error=true); return }
        val transaction=blocksTransaction(input)
        val desk=rides
        if (!transaction && desk!=null) {
            val fare=rideIntent(input)
            if (fare!=null) {
                if (hasTask) {
                    lines+=Line("请先结束当前任务，再查打车价格。")
                    return
                }
                failed=null
                draft=""
                desk.open(fare.trip,fromChat=fare.direct)
                return
            }
        }
        if (!transaction && localTransitFollowUp(input)) return
        if (transitOptions.isNotEmpty()) {
            draft = ""
            if (RouteClarification.cancel(input)) return stop("已取消路线选择。")
            val number = selectedNumber(input)
            val option = transitOptions.singleOrNull { it.number == number }
            if (option == null) return ask("请点选本次方案或输入编号。要换地点，请先点「取消」。")
            return chooseTransit(option)
        }
        if (!transaction && (localTimingFollowUp(input) || clarifyRoute(input))) return
        val route=needsRoute(input)
        val issue=if (route && !transaction) remote.routeIssue(RouteKind.forInput(input), input) else null
        if (transaction || issue != null) {
            draft=""
            failed=null
            clear()
            lines+=Line(input,user=true)
            lines+=if (issue != null) Line(issue.message, routeRequest=input)
                else Line("目前仅支持查询，不代下单、叫车或付款。")
            return
        }
        if (config.token.isBlank()) {
            lines += Line("请先在设置中填写模型服务的 API Key。",error=true)
            return
        }
        draft = ""
        // A new trip replaces an unrelated pending local action and its private history.
        val task = session?.takeUnless { route && !it.external } ?: Task(AlarmPlan(now()))
        card=null
        following=false
        referencePending=false
        task.pendingPlan=null
        if (task.inputs.size>=20 || task.history.sumOf { it.text.length }>64000)
            return done("本次任务的上下文已达到上限，请重新发起查询。")
        val changed=task.external && task.fact?.let { !it.fresh(now()) || !it.canReuse(input) }==true
        if (changed) {
            task.fact=null
            task.itineraries=null
            task.amapPoints.clear()
            task.suggestion=null
            task.accepted=null
            task.staleResults=true
            task.alarmRequested=false
            // No stale evidence or model instructions survive an option change.
            task.history.removeAll { it.role!=ChatRole.USER }
        }
        if (route || task.external) {
            task.route = task.route || route
            if (task.route) {
                task.journey.beginTurn(now(),input,changed)
                val selection = RouteKind.forInput(input)
                if (route || selection != RouteKind.ANY) task.routeKind = selection
            }
            task.external=true
            task.revision=remote?.revision
            task.rounds=0
        }
        if (lines.size > 150) lines.removeRange(0,lines.size-100)
        lines += Line(input,user=true)
        task.amapPoints.acceptPlace(input)
        task.automaticReads.clear()
        task.inputs += input
        task.history += ChatMessage.user(input)
        if(task.external && requestsSuggestedAlarm(input) && task.suggestion!=null) {
            task.alarmRequested=true
            return showSuggestion(task,task.suggestion!!)
        }
        if (task.route && lacksOrigin(input) && task.inputs.size==1) {
            session=task
            failed=null
            task.history+=ChatMessage.assistant("请告诉我从哪里出发？")
            return ask("请告诉我从哪里出发？本次不会自动定位。")
        }
        start(task,false)
    }

    fun retryLast() {
        val task = failed ?: return
        if (hasTask || config.token.isBlank()) return
        if (task.route && (task.journey.expired(now()) || task.fact?.fresh(now())==false ||
                task.revision!=remote?.revision || remote?.offered().isNullOrEmpty())) {
            failed=null
            lines+=Line("本次查询已过期或授权已变化，请重新发起路线查询。",error=true)
            return
        }
        task.rounds = 0
        start(task,true)
    }

    private fun start(task: Task, resuming: Boolean) {
        task.routeModelTimedOut = false
        failed = null
        session = task
        card = null
        asking = false
        progress = "正在准备"
        job = scope.launch(start=CoroutineStart.LAZY) {
            try {
                runTask(task,resuming)
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (session !== task) return@launch
                record("失败")
                task.routeModelTimedOut = task.route && stage.startsWith("模型判断") && e.isRequestTimeout()
                val invalidated = task.revision!=null && task.revision!=remote?.revision
                if (invalidated) clearDetails()
                else if (stage != "核对指令" && task.history.sumOf { message ->
                        message.text.length + message.toolCalls.sumOf { it.argumentsJson.length }
                    } <= 64000) failed = task
                val note = when {
                    retryingModel && task.queries > 0 -> "模型响应超时，已保留完成的查询。重试模型会使用配额。\n"
                    retryingModel -> "模型响应超时。重试模型会使用配额。\n"
                    task.report!=null -> "预报已保留。"
                    retryingAutomatic -> "上次请求可能已到达服务。点重试会直接重发这一步，可能消耗配额。\n"
                    retryingQuery -> "上次请求可能已到达服务。重试前需再次确认，可能消耗配额。\n"
                    else -> ""
                }
                val restore = task.inputs.singleOrNull()?.takeIf {
                    invalidated && task.route && !hasSecret(it) && routeIssue(it) != null
                }
                val explanation = if (retryingModel) note.trimEnd() else note + failure(e)
                lines += Line("停在「$stage」\n$explanation",error=true,routeRequest=restore)
                clear()
            }
        }
        job?.start()
    }

    private fun askForTime(t: Task, suggested: String = "") {
        val state = t.plan.missing()
        val message = when (state) {
            Waiting.DRY_TIME -> "如果没雨，几点叫你？"
            Waiting.RAIN_TIME -> "如果有雨，几点叫你？"
            Waiting.BOTH -> "请分别说明有雨和没雨时的起床时间。"
            else -> suggested.ifBlank { "请告诉我具体的时间，例如明早七点半。" }
        }
        t.plan.waiting = state
        ask(message)
    }

    private fun checkZone(t: Task) {
        if (t.plan.start.zone != now().zone) throw Problem("时区已变化，请按当前时区重新发出指令。")
    }

    private suspend fun runTask(t: Task, resuming: Boolean) {
        val rules = RequestRules(t.inputs)
        val plan = t.plan
        step("核对指令")
        if (rules.canceled) return done("已取消。")
        checkZone(t)
        if (!t.external) {
            if (rules.app && !config.douyin) return done("打开抖音已关闭，请在设置中开启。")
            if (rules.alarm && !config.alarm) return done("准备闹钟已关闭，请在设置中开启。")
            if (rules.unsupportedDate && (rules.alarm || rules.wantsWeather)) return done("目前只支持明天白天的天气和下一次到达的闹钟时刻。")
            if (!resuming) plan.applyInput(rules.latest,now(),rules.alarm,rules.wantsWeather)
            if (rules.wantsWeather && plan.fixed == null && !config.weather) return done("查天气已关闭，请在设置中开启。")
            if (!resuming && t.report != null && plan.conditional && !rules.onlyTimeEdit) {
                t.report = null
                t.requireCurrentCity = true
            }
            if (t.report?.date != plan.target || plan.fixed != null) t.report = null
        } else {
            if(Regex("别设|不要设|不设|先不|不用设|不需要|不必设").containsMatchIn(rules.latest)) t.alarmRequested=false
            else if (Regex("叫我|叫醒|(?:设|定|订)(?:置)?(?:一个|个)?闹钟").containsMatchIn(rules.latest)) t.alarmRequested=true
        }
        var recovery=if (resuming && t.route) t.journey.consumeRetry() else null
        while (true) {
            t.guard()
            checkZone(t)
            if (t.rounds >= 6) throw Problem("达到 6 轮判断上限，尚未核对最终结果。请缩小查询范围。")
            if (t.history.sumOf { it.text.length + it.toolCalls.sumOf { call -> call.argumentsJson.length } }>64000)
                throw Problem("本次任务的上下文已达到上限，请缩小查询范围。")
            val interrupted = recovery
            recovery = null
            if (interrupted==null) {
                t.rounds++
                val number = if (t.route) t.journey.modelRequests + 1 else t.rounds
                step("模型判断 · 第 $number 轮")
            } else step("重新核对未完成的请求")
            val canQuery=t.external || (!rules.wantsWeather && !rules.alarm && !rules.app && t.report==null)
            val directory=remote.takeIf { canQuery && !it?.offered().isNullOrEmpty() }
            if(t.external && directory==null) return done("查询服务不可用，请前往「能力」刷新或授权。")
            val routeKind = t.routeKind.takeIf { t.route }
            val menu=config.menu(directory, plan.fixed==null && t.report==null, t.external, t.fact!=null, routeKind)
            val available = menu.specs
            val context = buildString {
                if (!t.external) append(plan.describe()) else {
                    append("外部查询。只读，不能操作手机。")
                    if (t.route && directory?.state?.endpoint.isAmap())
                        append("每轮只请求一个工具。先核对起点坐标，等返回后再查终点，不能同时请求两次地点查询。没有坐标请查具体地点，不能猜。不要重复同一查询。公交路线需按工具定义填写出发和到达城市。")
                    if (t.route) append(t.journey.nextHint(t.amapPoints.knownCount,t.fact!=null))
                    if (t.staleResults) append("原结果失效，需按最新要求重新查询。")
                    t.fact?.let { append("已核实最新参考耗时为 " + it.minutes + " 分钟。如需倒推时间请用 work_back。") }
                }
                if (t.requireCurrentCity) append("原预报失效，按最新消息中的城市重新查询，未指定城市则追问。")
                t.report?.let { append("已有 ${it.summary}，降雨 ${it.rain}。复用此结果，根据最新时间决定下一步。") }
            }
            val general = !rules.app && !rules.alarm && !rules.wantsWeather &&
                !plan.conditional && plan.fixed==null && t.history.size==1
            val previous = if (general && config.chatMemory && directory==null && !t.external)
                chats.flatMap { listOf(ChatMessage.user(it.first),ChatMessage.assistant(it.second)) }
                else emptyList()
            val response = if (interrupted!=null) {
                // Revalidate the exact saved call under the current menu. There is
                // no saved consent, no extra model round and no implicit resend.
                ChatResponse("",listOf(interrupted),"tool_calls")
            } else withTimeout(modelTimeoutSeconds(t.route) * 1000L) {
                if (t.route) t.journey.requestModel()
                val request = ChatRequest(listOf(prompt(now(),context)) + previous + t.history, available)
                complete?.invoke(config,request) ?: config.client(t.route).complete(request)
            }
            t.guard()
            checkZone(t)
            // A normal DeepSeek chat may finish without a tool. Text cannot invoke actions.
            if (config.usesBuptDeepSeek && response.toolCalls.isEmpty() && response.finishReason == "stop" &&
                !rules.app && !rules.alarm && !rules.wantsWeather && !plan.conditional && plan.fixed == null) {
                if(t.external) return finishQuery(t,response.text)
                val reply = checkedReply(response.text)
                record("完成")
                return finishChat(t,reply)
            }
            val (operation,call,args) = menu.resolve(response)
            record("完成")
            step("核对工具")
            if (hasSecret(call.argumentsJson) || args.values.any { hasSecret(it.jsonPrimitive.content) })
                throw Problem("工具参数可能包含凭据，已阻止。")
            // Commit only completed tool exchanges. A failed tool never leaves an orphan tool call.
            fun answer(text: String) {
                t.history += ChatMessage.assistant("").copy(toolCalls=listOf(call))
                t.history += ChatMessage.tool(call.id,text)
            }
            fun field(name: String) = args.getValue(name).jsonPrimitive.content.trim()
            if (!t.external && plan.conditional && plan.missing() != Waiting.OTHER && call.name != ASK) {
                answer("缺少条件时间，等待补充。")
                return askForTime(t)
            }
            when (operation) {
                is Operation.Query -> {
                    val tools=directory ?: throw Problem("能力已停用。")
                    val reviewItem=tools.review(call.name,args)
                    val amap = tools.state.endpoint.isAmap()
                    val mapRoute = t.route && amap
                    if (t.route) t.journey.checkUnique(call.name,args)
                    val confirmation = if (mapRoute) {
                        val names=t.amapPoints.verify(reviewItem.tool,args,t.inputs)
                        if (names==null || hasSecret(names)) reviewItem else QueryReview(
                            reviewItem.provider,reviewItem.tool,reviewItem.arguments,reviewItem.displayArguments,names)
                    } else reviewItem
                    t.revision=operation.revision
                    t.external=true
                    // Only consent is optional. The same argument, route, revision and server
                    // checks run in both paths, including an explicit retry after a lost response.
                    val automatic = tools.canAutoInvoke(call.name,operation.revision)
                    val mode = if (automatic) " · 免确认" else ""
                    if (!automatic) {
                        awaitUser(if (interrupted==null) confirmation else QueryReview(
                            confirmation.provider,confirmation.tool,confirmation.arguments,
                            confirmation.displayArguments,confirmation.localRoute,isRetry=true))
                    } else if (!t.route && (call.name to args) in t.automaticReads) {
                        throw Problem("模型重复请求了同一查询，已停止，未再次发送。")
                    }
                    t.guard()
                    checkZone(t)
                    if (t.route && (t.journey.expired(now()) || t.fact?.fresh(now())==false))
                        return done("本次确认已过期，请重新发起路线查询。")
                    step("查询 · "+reviewItem.tool+mode)
                    if (t.route) t.journey.dispatch()
                    val raw=try {
                        withTimeout(15000) { tools.invoke(call.name,args,operation.revision) }
                    } catch (e:Exception) {
                        if (t.route && (e is TimeoutCancellationException || e is Problem && e.interruptedRead)) {
                            t.guard()
                            t.journey.rememberInterruption(call)
                        }
                        throw e
                    }
                    t.guard()
                    checkZone(t)
                    if (raw.isBlank() || hasSecret(raw)) throw Problem("查询内容为空或包含凭据，已停止。")
                    val at=now()
                    val plans = if (mapRoute) amapTransits(reviewItem.tool,raw,args,reviewItem.provider,at) else null
                    val result = when {
                        plans != null -> plans.joinToString("\n") { it.label }
                        mapRoute -> t.amapPoints.remember(reviewItem.tool,raw,args)
                        else -> raw
                    }
                    if (result.length>24_000) throw Problem("返回内容过长，请缩小查询范围。")
                    if (hasSecret(result)) throw Problem("查询内容包含凭据，已停止。")
                    if (t.route) t.journey.recordSuccess(call.name,args)
                    else if (automatic) t.automaticReads += call.name to args
                    t.queries++
                    t.itineraries=null
                    t.staleResults=false
                    t.suggestion=null
                    t.accepted=null
                    // A POI response must never become a travel duration.
                    val routeEvidence = !amap || RouteKind.ANY.matches(reviewItem.tool)
                    t.fact=if (routeEvidence && plans==null) durationMinutes(result)?.let {
                        DurationFact(reviewItem.provider,result,it,at)
                    } else null
                    val detail="本次发送 "+reviewItem.arguments+"\n服务返回（节选）\n"+raw.take(500)
                    lines+=Line(reviewItem.provider+" · "+reviewItem.tool+" · "+at.toLocalDate()+" "+at.toLocalTime().format(clockFormat)+
                        " 查询 · "+elapsedMillis()+" ms"+mode,log=true,detail=detail)
                    if (plans != null) {
                        // Keep unselected times and geometry out of future model context.
                        answer("高德已返回 " + plans.size + " 条方案，助手在本机核对总耗时和方式。")
                        val title = "高德返回多条方案。请点选或回复编号，选择时不会联网。"
                        if (plans.size>1) t.history+=ChatMessage.assistant(title)
                        t.itineraries=TransitMemory(plans,t.history.size,t.inputs.size)
                        if (plans.size==1) return displayTransit(t,plans.single())
                        transitOptions=plans
                        return ask(title + "\n" + result,optionPrompt=true)
                    }
                    answer(result)
                    if (t.route) choicePrompt(result)?.let { question ->
                        t.fact=null
                        t.staleResults=true
                        t.history+=ChatMessage.assistant(question)
                        return ask(question)
                    }
                }
                Operation.Local.Plan -> {
                    val fact=t.fact ?: throw Problem("需要有明确单位的参考耗时。")
                    val advance=field("advance").toIntOrNull()
                    val preparation=field("preparation").toIntOrNull()
                    if (advance==null || preparation==null) throw Problem("提前量和准备时间请使用整数分钟。")
                    val result=planTime(t.inputs,t.plan.start,fact,field("date"),field("time"),advance,preparation)
                    answer("手机已核算时间，尚未创建闹钟。")
                    if (t.accepted!==fact) {
                        t.pendingPlan=result
                        progress=""
                        referencePending=true
                        lines+=Line(fact.modeLabel+" · "+REFERENCE_WARNING+"是否按 "+fact.minutes+" 分钟计算？")
                        return
                    }
                    return showSuggestion(t,result)
                }
                Operation.Local.Forecast -> {
                    step("核对天气请求")
                    val city = field("city")
                    val date = plan.target
                    if (!rules.wantsWeather || date == null || date != now().toLocalDate().plusDays(1) ||
                        !city.matches(Regex("[一-龥a-zA-Z ]{2,24}")) || !rules.mentions(city) ||
                        (t.requireCurrentCity && city.removeSuffix("市") !in rules.latest) ||
                        field("date") != date.toString() || t.report != null)
                        throw Problem("只能查询你指定城市明天白天的预报，请核对日期和城市。")
                    val rain = field("rain_alarm")
                    val dry = field("no_rain_alarm")
                    if (plan.conditional) {
                        if (parseTime(rain) != plan.rain || parseTime(dry) != plan.dryTime)
                            throw Problem("模型返回的条件时间和原话不一致，已停止。")
                    } else if (rain.isNotEmpty() || dry.isNotEmpty()) throw Problem("单查天气不能附带闹钟。")
                    step("get_weather · $city $date" + if (plan.conditional) " · 有雨 $rain / 无雨 $dry" else "")
                    val forecast = weather(config,city,date) {
                        t.guard()
                        progress = "$city $date · $it"
                        if (it.startsWith("小米天气 ·")) lines += Line(it,log=true)
                    }
                    t.guard()
                    checkZone(t)
                    if (!config.weather || date < now().toLocalDate()) throw Problem("查询日期或授权已变更。")
                    val at = now().toLocalTime().format(clockFormat)
                    val summary = "$city $date 白天 · ${forecast.summary}"
                    record(if (forecast.rain == Rain.UNKNOWN) "降雨未知" else "完成")
                    lines += Line("$summary\n${forecast.provider} · $at 查询")
                    t.report = Report(date,forecast.rain,summary)
                    t.requireCurrentCity = false
                    answer(JSONObject().put("city",city).put("date",date.toString()).put("day_weather",forecast.summary)
                        .put("rain",forecast.rain.name).put("source",forecast.provider).put("checked_at",at).toString())
                    if (plan.conditional && forecast.rain == Rain.UNKNOWN) {
                        plan.waiting = Waiting.FIXED_TIME
                        return ask("暂时无法确定是否下雨。$date 直接定在几点？")
                    }
                    if (!plan.conditional && (!rules.advice || forecast.rain == Rain.UNKNOWN)) return done("")
                }
                Operation.Local.Alarm -> {
                    step("prepare_alarm · 校验日期和时间")
                    if (!rules.alarm) throw Problem("没有明确的闹钟请求。")
                    val instant = now()
                    val time = parseTime(field("time"))
                    val expected = plan.expected(t.report?.rain)
                    if (expected == null) {
                        if (plan.conditional && t.report == null) throw Problem("尚未核实天气，无法按条件准备闹钟。")
                        answer("尚未获得可核对的时间。")
                        return askForTime(t)
                    }
                    if (expected != time) throw Problem("时间与原话或预报条件不符，已拦截。")
                    val date = nextDate(time,instant.toLocalDateTime())
                    if (plan.target != date || field("date") != date.toString() ||
                        (plan.conditional && date != t.report?.date))
                        throw Problem("系统时钟只能设置下一次到达的 $time，与你要求的日期不符。")
                    val reason = if (plan.conditional) t.report!!.summary else "按你指定的时间"
                    answer("已准备待确认卡，用户尚未确认。")
                    record("$date $time 待确认")
                    plan.waiting = Waiting.CONFIRMATION
                    progress = ""
                    card = Card(date,time,reason,instant.zone)
                    return
                }
                Operation.Local.Launch -> {
                    step("open_app · 抖音")
                    if (!rules.app || field("app") != "抖音") throw Problem("仅支持明确要求打开抖音。")
                    t.guard()
                    openDouyin()
                    record("已请求")
                    return done("已请求打开抖音。")
                }
                Operation.Local.Ask -> {
                    val question = field("question")
                    if (question.isBlank()) throw Problem("没有收到明确的追问。")
                    if(t.external || directory!=null && general) {
                        t.revision=directory?.revision
                        t.external=true
                        if (t.route) rejectUnverifiedTime(question,t.fact)
                        val safe=checkedReply(question).take(300)
                        answer("已追问，等待用户补充。")
                        return ask(safe)
                    }
                    answer("等待用户补充。")
                    return askForTime(t,question.take(300))
                }
                Operation.Local.Finish -> {
                    if (t.external) {
                        finishQuery(t,field("answer"))
                        return
                    }
                    if (rules.app || rules.alarm || rules.wantsWeather && t.report == null) throw Problem("模型没有完成必要的工具调用，没有发起手机操作。")
                    val reply = checkedReply(field("answer"))
                    return if (general) finishChat(t,reply) else done(reply)
                }
            }
        }
    }

    private fun finishQuery(task:Task, raw:String) {
        if (task.route && task.queries == 0)
            return done("本次模型没有调用查询工具，无法核实路线耗时。请核对起终点、路线权限和模型的工具调用能力。")
        if (task.route && task.staleResults)
            return done("路线条件已变化，尚未取得新的结果。请重新查询。")
        if (task.queries == 0 || task.staleResults)
            return done("未获得可用的查询结果，请检查工具或补充要求。")
        val reply=checkedReply(raw)
        val fact=task.fact
        if (task.route && fact==null)
            return ask("还没有能核对的唯一耗时和单位，请查看详情，补充查询条件或调整工具。")
        if(task.route) rejectUnverifiedTime(reply,fact)
        lines+=Line(reply+(fact?.let {
            val hasMinutes=reply.replace(" ","").contains(it.minutes.toString()+"分钟")
            (if (hasMinutes) "" else "\n参考耗时 "+it.minutes+" 分钟")+"\n"+it.modeLabel+" · "+it.provider+" · "+it.at.toLocalTime().format(clockFormat)+" 查询\n"+REFERENCE_WARNING
        } ?: ""))
        task.history+=ChatMessage.assistant(reply)
        progress=""
        following=true
        offerRequestedTiming(task)
    }

    private fun checkedReply(text: String): String {
        if (text.isBlank() || hasSecret(text) || Regex("已.{0,12}(设置|完成|打开|启动|提交|发送|创建|定好|成功|下单|付款|叫车|打到车|设好|订好)|(?:已|成功)(?:叫到|预订|预约)|(?:下单|叫车|付款|支付|预订|闹钟设置)成功").containsMatchIn(text))
            throw Problem("未收到可核实的结果。")
        return text.trim().take(1600)
    }

    fun accept(pending: Card) {
        if (card !== pending || session == null || progress.isNotEmpty()) return
        card = null
        step("系统时钟 · ${pending.date} ${pending.time}")
        val t=session ?: return
        if (t.external && (t.revision!=remote?.revision || t.suggestion?.fact?.fresh(now())!=true)) {
            record("已失效")
            return done("参考耗时或工具权限已变化，请重新查询。")
        }
        if (!config.alarm || pending.zone != now().zone || pending.date != nextDate(pending.time,now().toLocalDateTime())) {
            record("已失效")
            return done("时间或授权已变更，请重新发出指令。")
        }
        try {
            sendAlarm(pending.time)
            record("已请求")
            done("已向时钟发送 ${pending.date} ${pending.time}。请核对是否启用，如仍待保存请手动保存。")
        } catch (_: Exception) {
            record("失败")
            done("无法打开系统时钟，请检查时钟应用或手动设置。")
        }
    }
}
