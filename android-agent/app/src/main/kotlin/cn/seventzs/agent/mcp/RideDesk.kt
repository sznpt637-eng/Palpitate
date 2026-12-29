package cn.seventzs.agent.mcp

import androidx.compose.runtime.*
import cn.seventzs.agent.Problem
import kotlinx.coroutines.*

/** Dedicated foreground session. No general MCP alias can access it. All methods run on the UI
 * dispatcher. Only the fixed endpoint and reviewed planning fingerprint can be persisted. */
internal class RideDesk(
    private val scope:CoroutineScope,
    load:()->ServiceState,
    private val persist:(ServiceState)->Unit,
    private val client:(Endpoint)->McpClient,
    private val otherSecret:(String)->Boolean
) {
    private var readError=false
    private var saved by mutableStateOf(runCatching {
        load().also { state ->
            check(state.inactive.isEmpty() && state.entries.isEmpty())
            state.endpoint?.let { check(it==rideEndpointFor(it.secret) && endpointError(it)==null) }
        }
    }.getOrElse { readError=true;ServiceState() })
    private var api:McpClient?=null
    private var plan by mutableStateOf<RideContract?>(null)
    private var work:Job?=null

    var revision by mutableLongStateOf(0L)
        private set
    var visible by mutableStateOf(false)
        private set
    var trip by mutableStateOf(RideTrip())
        private set
    var stage by mutableStateOf("")
        private set
    var error by mutableStateOf("")
        private set
    var result by mutableStateOf<RideOutcome?>(null)
        private set
    var quotedAt by mutableLongStateOf(0L)
        private set

    val configured get()=saved.endpoint!=null
    val connected get()=plan!=null && api?.needsRefresh==false
    val busy get()=stage.isNotBlank()
    val automatic get()=connected && plan?.fingerprint?.let { it in saved.autoGrants && it in saved.grants }==true
    val automaticSaved get()=saved.autoGrants.isNotEmpty()
    fun containsSecret(value:String)=saved.containsSecret(value)

    fun open(input:RideTrip=RideTrip(),fromChat:Boolean=false) {
        if (visible || busy) return
        visible=true
        trip=input
        result=null
        error=if (readError) "无法读取打车配置，请重新连接。地图配置未改变。" else ""
        if (fromChat && automatic && input.issue()==null) request()
    }

    fun edit(value:RideTrip) {
        if (!visible || busy) return
        trip=value
        result=null
        error=""
    }
    fun stop() {
        val before=work
        work=null
        before?.cancel()
        stage=""
        result=null
        error="已停止。已经发出的请求无法撤回。"
    }
    fun close() {
        stop()
        error=""
        visible=false
        trip=RideTrip()
    }

    private fun disconnect() {
        api=null
        plan=null
        result=null
    }
    private fun save(state:ServiceState):Boolean {
        return try {
            persist(state)
            saved=state
            readError=false
            true
        } catch (_:Exception) {
            disconnect()
            saved=ServiceState()
            readError=true
            error="未能保存更改，已在本次运行停用打车。请检查设备存储并重试。"
            false
        }
    }
    fun delete() {
        stop()
        disconnect()
        error=""
        save(ServiceState())
    }
    fun setAutomatic(allow:Boolean) {
        if (!visible || busy || !configured) return
        val chosen=if(allow) {
            val current=plan?.takeIf { connected } ?: return
            setOf(current.fingerprint)
        } else emptySet()
        save(saved.copy(grants=chosen,autoGrants=chosen))
    }

    private fun runStep(title:String,block:suspend CoroutineScope.()->Unit) {
        if(!visible || busy) return
        stage=title
        error=""
        result=null
        val next=scope.launch(start=CoroutineStart.LAZY) {
            val current=coroutineContext.job
            try {
                withTimeout(45_000) { block() }
            } catch (_:TimeoutCancellationException) {
                if(work===current) error="请求超时，未自动重试。"
            } catch (e:CancellationException) {
                throw e
            } catch (e:Exception) {
                if(work===current) {
                    val message=(e as? Problem)?.hint
                    error=if (message!=null && !containsSecret(message) && !otherSecret(message))
                        message else "高德打车暂时不可用，请检查网络和服务授权。"
                }
            } finally {
                if(work===current) {
                    if (api?.needsRefresh==true) disconnect()
                    work=null
                    stage=""
                }
            }
        }
        work=next
        next.start()
    }

    /** Explicit tool discovery. Does not send a place, grant future access, or resume a trip. */
    fun connect(newKey:String) {
        if(!visible || busy) return
        val target=if (newKey.isBlank()) saved.endpoint else rideEndpointFor(newKey)
        if (target==null || endpointError(target)!=null ||
            !target.secret.matches(Regex("[A-Za-z0-9_-]{12,128}")) ||
            target.secret.startsWith("sk-",true) || otherSecret(target.secret)) {
            result=null
            error="请填写独立的高德打车 Web 服务 Key，请勿使用模型密钥或已保存的地图密钥。"
            return
        }
        disconnect()
        runStep("核对询价工具") {
            val next=client(target)
            val tools=next.discover()
            ensureActive()
            if(next.needsRefresh || tools.any { obj ->
                val data=obj.toString()
                target.secret in data || otherSecret(data) })
                throw Problem("清单已失效或含有敏感信息，已阻止使用。")
            val checked=RideContract.discover(tools)
            val keep=if (saved.enabled && saved.endpoint==target &&
                checked.fingerprint in saved.grants && checked.fingerprint in saved.autoGrants)
                setOf(checked.fingerprint) else emptySet()
            if(save(ServiceState(target,enabled=true,grants=keep,autoGrants=keep,refreshed=System.currentTimeMillis()))) {
                api=next
                plan=checked
                revision++
            }
        }
    }

    /** A single tap submits only the current editable quote, or an opted-in explicit query
     * from chat. No large model, location provider, browser or other travel service is involved. */
    fun request() {
        if(!visible || busy) return
        val current=plan
        val connection=api
        if(current==null || connection==null || !connected) {
            error="请先核对打车工具，尚未查询。"
            return
        }
        val snapshot=trip
        runStep("正在查询预估价") {
            val params=current.arguments(snapshot)
            val json=params.toString()
            if(containsSecret(json) || otherSecret(json)) throw Problem("地点含有服务凭据，已拦截。")
            val raw=connection.call(RIDE_TOOL,params)
            ensureActive()
            if (api!==connection || current!==plan || connection.needsRefresh || snapshot!=trip)
                throw Problem("打车服务或行程已变化，请重新核对。")
            if(containsSecret(raw) || otherSecret(raw))
                throw Problem("结果含有敏感信息，已阻止显示。")
            result=rideOutcome(raw)
            quotedAt=System.currentTimeMillis()
        }
    }
}
