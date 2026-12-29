package cn.seventzs.agent.lab

interface DevicePort {
    fun launch(app: Provider)
    fun tapSearch()
    fun input(text: String)
    fun swipe()
    fun capture(): Screen
}

// All fixtures are fictitious. This port cannot send an Intent, input a real gesture or place an order.
class DemoDevice : DevicePort {
    private var current:Screen? = null
    override fun capture() = checkNotNull(current) { "尚未打开示例应用" }
    override fun launch(app: Provider) {
        current=Screen(app,"",Page.HOME,UiNode("home",app.label))
    }
    override fun tapSearch() {
        val page = capture()
        check(page.page == Page.HOME)
        current=page.copy(page=Page.INPUT,root=UiNode("input","请输入"))
    }
    override fun input(text:String) {
        val page = capture()
        check(page.page == Page.INPUT)
        current=page.copy(page=Page.LIST,query=text,root=UiNode("result",text))
    }
    override fun swipe() {
        val page = capture()
        check(page.page == Page.LIST)
        val (price,minutes) = when(page.provider) {
            Provider.A -> 2180 to 4
            Provider.B -> 1860 to 8
            Provider.C -> 2490 to 22
            Provider.D -> 1990 to 35
            Provider.MAP -> error("地图不提供报价")
        }
        val useImage = page.provider in setOf(Provider.B,Provider.D)
        val nodes = buildList {
            add(UiNode("minutes",minutes.toString()))
            add(UiNode("private","示例联系人",sensitive=true))
            if(!useImage) add(UiNode("price",(price/100).toString()+"."+(price%100).toString().padStart(2,'0')))
        }
        current=page.copy(page=Page.DETAIL,root=UiNode("quote","",children=nodes),
            image=if(useImage) PriceOcr.render(price) else null)
    }
}

object Verifier {
    fun verify(step:Step, screen:Screen, query:String) {
        val expected=when(step.op) {
            Op.LAUNCH -> Page.HOME
            Op.TAP -> Page.INPUT
            Op.TYPE -> Page.LIST
            Op.SWIPE, Op.READ -> Page.DETAIL
        }
        check(step.provider == screen.provider && expected == screen.page) { "页面已变化，请重新运行" }
        if(expected in setOf(Page.LIST,Page.DETAIL))
            check(screen.query == query) { "报价与当前查询不符" }
    }
    fun best(plan:Plan, quotes:List<Quote>):Quote {
        check(quotes.map { it.provider } == plan.sources) { "报价不完整" }
        return quotes.minWith(when(plan.preference) {
            Preference.LOW -> compareBy(Quote::cents,Quote::minutes)
            Preference.FAST -> compareBy(Quote::minutes,Quote::cents)
        })
    }
}

enum class Phase { RUNNING, REVIEW, CONFIRMED, STOPPED, BLOCKED, DONE }
data class State(val plan:Plan, val phase:Phase=Phase.RUNNING, val cursor:Int=0,
                 val quotes:List<Quote> = emptyList(), val log:List<String> = emptyList(),
                 val best:Quote?=null) {
    val next get()=if(phase==Phase.RUNNING) plan.steps.getOrNull(cursor) else null
    val summary get()=when(phase) {
        Phase.RUNNING -> next?.let { it.provider.label+" · "+it.op.label }.orEmpty()
        Phase.REVIEW -> "待确认 · "+best!!.provider.label+" "+best.price
        Phase.CONFIRMED -> "已确认模拟选择，未下单"
        Phase.BLOCKED -> log.last()
        Phase.DONE -> "示例地图已打开"
        Phase.STOPPED -> "已取消"
    }
}

class Executor(plan:Plan, private val device:DevicePort=DemoDevice()) {
    private var pending:Step?=null
    var state=State(plan)
        private set
    fun stop() {
        pending=null
        if(state.phase in setOf(Phase.RUNNING,Phase.REVIEW))
            state=state.copy(phase=Phase.STOPPED,best=null)
    }
    private fun block(e:Exception) {
        pending=null
        state=state.copy(phase=Phase.BLOCKED,best=null,
            log=state.log+("已停止 · "+(e.message ?: "无法验证页面")))
    }
    fun advance(policy:Policy) {
        val step=dispatch(policy) ?: return
        settle(step,policy)
    }
    private fun verifyAccess(policy:Policy) {
        val steps=state.plan.steps
        for(i in 0..state.cursor) policy.requireAllowed(steps[i])
        check(policy.read) { "读取界面已关闭，无法核对结果" }
    }
    // Android controls update on later frames. Dispatch only once, then verify the new page.
    internal fun dispatch(policy:Policy):Step? {
        if(pending!=null) return null
        val step=state.next ?: return null
        val plan=state.plan
        val query=plan.scenario.query
        try {
            // A revoked source must not influence a later recommendation.
            verifyAccess(policy)
            val isRead = step.op==Op.READ
            if(!isRead && step.op!=Op.LAUNCH) {
                Verifier.verify(plan.steps[state.cursor-1], device.capture(),query)
            }
            when(step.op) {
                Op.LAUNCH -> device.launch(step.provider)
                Op.TAP -> device.tapSearch()
                Op.TYPE -> device.input(query)
                Op.SWIPE -> device.swipe()
                Op.READ -> Unit
            }
            pending=step
            return step
        } catch(e:Exception) { block(e);return null }
    }
    internal fun settle(step:Step,policy:Policy) {
        if(pending!==step || state.next!=step) return
        pending=null
        val plan=state.plan
        val query=plan.scenario.query
        try {
            verifyAccess(policy)
            val screen=device.capture()
            Verifier.verify(step,screen,query)
            val quote=if(step.op==Op.READ) ModelRouter.readQuote(screen,policy.images) else null
            val quotes=if(quote==null) state.quotes else state.quotes+quote
            val detail = when {
                quote!=null -> quote.reader.label+" · "+quote.price+" / "+quote.minutes+" 分钟"
                step.op==Op.TYPE -> "输入「"+query+"」"
                else -> step.op.label
            }
            val i=state.cursor+1
            val end=i==plan.steps.size
            val compare=end && plan.scenario!=Scenario.OPEN
            state=state.copy(cursor=i,log=state.log+(step.provider.label+" · "+detail),quotes=quotes,
                best=if(compare) Verifier.best(plan,quotes) else null,
                phase=if(compare) Phase.REVIEW else if(end) Phase.DONE else Phase.RUNNING)
        } catch(e:Exception) { block(e) }
    }
    // Approval is bound to the exact review instance; a replay or stale card does nothing.
    fun approve(card:State,policy:Policy) {
        if(card !== state || card.phase!=Phase.REVIEW) return
        try {
            card.plan.steps.forEach(policy::requireAllowed)
            check(policy.images || card.quotes.none { it.reader==Reader.OCR }) { "数字识别授权已撤回" }
            check(Verifier.best(card.plan,card.quotes)==card.best)
            state=card.copy(phase=Phase.CONFIRMED)
        } catch(e:Exception) { block(e) }
    }
}
