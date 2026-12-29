package cn.seventzs.agent

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import java.util.Locale

internal const val DOUYIN_PACKAGE="com.ss.android.ugc.aweme"
internal data class Entry(val name:String, val pkg:String, val activity:String)

internal object AppCatalog {
    fun target(text:String)=cn.seventzs.agent.semantic.SemanticParser.appTarget(text)
    private fun normalized(text:String)=text.lowercase(Locale.ROOT).filterNot { it.isWhitespace() }
    private val aliases=mapOf("微信" to "com.tencent.mm","vx" to "com.tencent.mm",
        "wechat" to "com.tencent.mm","b站" to "tv.danmaku.bili","哔哩哔哩" to "tv.danmaku.bili",
        "高德" to "com.autonavi.minimap","抖音" to DOUYIN_PACKAGE)
    fun matches(entries:List<Entry>,query:String):List<Entry> {
        val key=normalized(query)
        if(key.isEmpty()) return entries
        return entries.filter { normalized(it.name)==key || aliases[key]==it.pkg }
    }
    private fun launcher()=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    fun scan(pm:PackageManager,self:String):List<Entry> =
        pm.queryIntentActivities(launcher(),0).mapNotNull { result ->
            val info=result.activityInfo ?: return@mapNotNull null
            if(!info.exported || !info.enabled || !info.applicationInfo.enabled || info.packageName==self)
                return@mapNotNull null
            Entry(result.loadLabel(pm).toString(),info.packageName,info.name)
        }.distinctBy { it.pkg to it.activity }.sortedBy { it.name }

    fun launch(host:Activity,selected:Entry,blocked:Set<String>,allowDouyin:Boolean) {
        check(!host.isFinishing && !host.isDestroyed) { "请回到助手后重试" }
        check(selected.pkg !in blocked && (selected.pkg!=DOUYIN_PACKAGE || allowDouyin)) { "已禁止启动该应用" }
        check(selected in scan(host.packageManager,host.packageName)) { "应用已变化，请刷新后再选" }
        host.startActivity(launcher().setComponent(ComponentName(selected.pkg,selected.activity))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }
}
