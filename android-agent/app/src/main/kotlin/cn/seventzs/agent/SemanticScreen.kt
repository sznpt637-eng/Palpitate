package cn.seventzs.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.seventzs.agent.semantic.*

private val examples=listOf(
    "打车比价" to "从北邮西门去北京南站，哪个平台打车最便宜，最好十分钟以内能到",
    "外卖偏好" to "找一份三十元以内的牛肉面，最好二十分钟送到",
    "条件闹钟" to "明天北京下雨就六点半叫我，不下雨就七点叫我",
    "缺少信息" to "帮我叫辆车",
    "否定指令" to "不要打开微信",
    "应用指令" to "我想刷会抖音"
)

@Composable
internal fun ColumnScope.SemanticScreen(seed:String,settings:Settings,close:()->Unit) {
    BackHandler { close() }
    val focus=LocalFocusManager.current
    var draft by remember { mutableStateOf("") }
    var last by remember { mutableStateOf(seed.ifBlank { examples.first().second }) }
    var d by remember { mutableStateOf<Decision?>(SemanticParser.parse(last)) }
    val scroll=rememberScrollState()
    fun submit(s:String,newTask:Boolean=false) {
        if(s.isBlank()) return
        focus.clearFocus()
        if(settings.containsKey(s)) {
            draft=""
            last=""
            d=TaskRouter.halt(Goal.CLARIFY,"请勿在指令里输入密钥。")
            return
        }
        d=SemanticParser.parse(s,if(newTask) null else d?.takeUnless { it.turn==Turn.CLEAR })
        last=s
        draft=""
    }
    LaunchedEffect(d) { scroll.scrollTo(0) }
    Row(verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick=close) { Text("返回") }
        Text("语义实验",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
        TextButton(onClick={ d=null;draft="";last="";focus.clearFocus() }) { Text("清空上下文") }
    }
    Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("本地规则预览 · 不联网、不操作手机，所有报价均为样例",fontSize=13.sp,color=MaterialTheme.colorScheme.primary)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            examples.forEach { (name,value) -> AssistChip(onClick={submit(value,true)},label={Text(name)}) }
        }
        val current=d
        if(current!=null) {
            val s=current.spec
            Surface(shape=MaterialTheme.shapes.extraLarge,color=Color(0xff103F38)) {
                Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                    Text(current.turn.label+"   /   "+current.route.label,color=Color(0xffacebc9),fontSize=13.sp)
                    Text(current.goal.label,fontWeight=FontWeight.Bold,fontSize=23.sp,color=Color.White)
                    Text(last,color=Color.White)
                    Text(current.note,color=Color(0xffc8f8df))
                }
            }
            val prompts=when {
                current.options.isNotEmpty() -> listOf("换成最快的","换成最便宜的","选第一个","算了")
                "出发地" in s.missing -> listOf("从北邮西门出发","算了")
                "目的地" in s.missing -> listOf("去北京南站","算了")
                "城市" in s.missing -> listOf("北京","算了")
                "雨天时间" in s.missing -> listOf("有雨六点半","算了")
                "无雨时间" in s.missing -> listOf("没雨七点","算了")
                current.goal==Goal.SET_ALARM -> listOf("改成七点半","算了")
                else -> emptyList()
            }
            if(prompts.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                prompts.forEach { prompt -> SuggestionChip(onClick={submit(prompt)},label={Text(prompt)}) }
            }
            if(s.fields.isNotEmpty()) {
                Text("任务参数",fontWeight=FontWeight.Bold)
                s.fields.forEach { (key,value) -> Text("$key　$value") }
            }
            if(s.limits.isNotEmpty()) Text("硬性条件　"+s.limits.joinToString(" · "))
            if(s.preferences.isNotEmpty()) Text("偏好　"+s.preferences.joinToString(" · "))
            if(current.confirmation) Text("若接入执行，需要另行确认。实验页没有提交权限。",fontSize=14.sp)
            if(current.options.isNotEmpty()) {
                Text("候选样例 · 虚构报价",fontWeight=FontWeight.Bold)
                current.options.forEachIndexed { i,item ->
                    Text("${i+1}.  "+item.line+if(item==current.chosen) "  已选" else "")
                }
            }
            if(current.steps.isNotEmpty()) Text(current.steps.joinToString(" → "),fontSize=14.sp)
        } else Text("上下文已清空。输入一句话，或点击上方样例。")
        Spacer(Modifier.height(14.dp))
    }
    Surface(color=Color.White) {
        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft,{draft=it.take(241)},Modifier.weight(1f),maxLines=3,label={Text("输入指令或追问")})
            Button(onClick={submit(draft)},enabled=draft.isNotBlank()) { Text("解析") }
        }
    }
}
