package cn.seventzs.agent

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import cn.seventzs.agent.lab.*

/** The only writable port. It accepts no caller-supplied package, selector or text. */
internal class AndroidDevice(private val host:PracticeActivity,private val service:PriceAccessService):DevicePort {
    private fun <T> withRoot(block:(AccessibilityNodeInfo)->T):T {
        check(PriceAccessService.active===service && service.unlocked && host.hasWindowFocus() &&
            !host.isFinishing && !host.isDestroyed) { "练习页不在前台或授权已断开" }
        val root=checkNotNull(service.rootInActiveWindow) { "没有可用的练习窗口" }
        try {
            check(root.packageName?.toString()==host.packageName && root.refresh() &&
                root.packageName?.toString()==host.packageName &&
                root.windowId>=0 && find(root,R.id.ride_a){true}==true) { "窗口已变化" }
            return block(root)
        } finally { root.releaseNode() }
    }
    private fun <T> find(root:AccessibilityNodeInfo,id:Int,block:(AccessibilityNodeInfo)->T):T? {
        val name=host.resources.getResourceName(id)
        val matches=root.findAccessibilityNodeInfosByViewId(name)
        try {
            if(matches.isEmpty()) return null
            val n=matches.single()
            check(n.refresh() && n.windowId==root.windowId && n.packageName?.toString()==host.packageName &&
                n.viewIdResourceName==name && !n.isPassword) { "练习控件已变化" }
            return if(n.isVisibleToUser && n.isEnabled) block(n) else null
        } finally { matches.forEach { it.releaseNode() } }
    }
    private fun action(id:Int,code:Int,args:Bundle?=null)=withRoot { root ->
        check(find(root,id) { it.performAction(code,args) }==true) { "控件未接受操作" }
    }
    override fun launch(app:Provider) {
        val id=when(app) {
            Provider.A->R.id.ride_a
            Provider.B->R.id.ride_b
            else->error("练习仅限两个示例平台")
        }
        action(id,AccessibilityNodeInfo.ACTION_CLICK)
    }
    override fun tapSearch()=action(R.id.ride_search,AccessibilityNodeInfo.ACTION_CLICK)
    override fun input(text:String) {
        check(text==Scenario.RIDE.query)
        action(R.id.ride_input,AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)
        })
    }
    override fun swipe()=action(R.id.ride_list,AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)

    override fun capture():Screen=withRoot { root ->
        fun label(id:Int)=find(root,id) { it.text?.toString().orEmpty() }
        val source=label(R.id.ride_source)
        val provider=listOf(Provider.A,Provider.B).singleOrNull { it.label==source }
            ?: error("尚未进入示例平台")
        val input=label(R.id.ride_input)
        val price=label(R.id.ride_price)
        val minutes=label(R.id.ride_minutes)
        val page=when {
            price!=null && minutes!=null -> Page.DETAIL
            input==Scenario.RIDE.query && find(root,R.id.ride_list){it.isScrollable}==true -> Page.LIST
            input!=null -> Page.INPUT
            label(R.id.ride_search)!=null -> Page.HOME
            else -> error("练习页面未就绪")
        }
        val values=if(page==Page.DETAIL) listOf(UiNode("price",price!!.removePrefix("¥")),
            UiNode("minutes",minutes!!.removeSuffix(" 分钟"))) else emptyList()
        Screen(provider,input.orEmpty(),page,UiNode("page","",children=values))
    }
}
