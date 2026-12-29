package cn.seventzs.agent.mcp

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

/** Only the DUMP-protected USB launcher can reach this UI. The receiver is foreground-only.
 * Caller permissions and an explicit package constrain both directions of the transfer.
 * A received value is a draft. This module cannot write the vault or access the network. */
@Composable
internal fun AmapUsbImport(onFinish: (String?, String) -> Unit) {
    val activity = LocalContext.current as? ComponentActivity
    val callback by rememberUpdatedState(onFinish)
    val scope = rememberCoroutineScope()
    DisposableEffect(activity) {
        if (activity == null) {
            callback(null, "此窗口不支持 USB 导入，请直接手动填写。")
            return@DisposableEffect onDispose {}
        }
        val window = activity.window
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val alreadyOn = (window.attributes.flags and keepOn) != 0
        val offerAction = activity.packageName + ".usb.AMAP_OFFER"
        val fillAction = activity.packageName + ".usb.AMAP_SEALED"
        var completed = false
        var session: AmapUsbSession? = null
        var receiver: BroadcastReceiver? = null
        var job: Job? = null

        fun stop() {
            completed = true
            job?.cancel()
            session?.close()
            session = null
            receiver?.let { activity.unregisterReceiver(it) }
            receiver = null
            if (!alreadyOn) window.clearFlags(keepOn)
        }
        fun finish(value: String?, hint: String) {
            if (completed) return
            stop()
            callback(value, hint)
        }

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                finish(null, "已离开前台，USB 导入已关闭。")
            }
        }
        activity.lifecycle.addObserver(observer)
        window.addFlags(secure or keepOn)
        job = scope.launch {
            try {
                val generated = withContext(Dispatchers.Default) { AmapUsbSession.create() }
                ensureActive()
                if (completed) { generated.close(); return@launch }
                session = generated
                val bridge = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (completed || !isOrderedBroadcast || intent.`package` != activity.packageName ||
                            activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
                            !window.decorView.hasWindowFocus() || (window.attributes.flags and secure) == 0) return
                        when (intent.action) {
                            offerAction -> {
                                val offer = session?.offer() ?: return
                                setResult(210, offer, null)
                            }
                            fillAction -> {
                                val value = try {
                                    session?.receive(intent.getStringExtra("sealed").orEmpty())
                                } catch (_: Exception) { null }
                                if (value == null) {
                                    setResult(400, "REJECTED", null)
                                    finish(null, "USB 凭据无效或已过期，请重新发起导入。")
                                } else {
                                    setResult(211, "STAGED", null)
                                    finish(value, "高德密钥已填入，尚未联网或保存。请核对后点「检查并获取工具」。")
                                }
                            }
                        }
                    }
                }
                ContextCompat.registerReceiver(activity, bridge, IntentFilter(offerAction).apply {
                    addAction(fillAction)
                }, Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED)
                receiver = bridge
                delay(AmapUsbSession.TTL)
                finish(null, "USB 导入已超时，请在电脑上重新发起。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                finish(null, "USB 导入不可用，请重新发起或手动填写。")
            }
        }
        onDispose {
            activity.lifecycle.removeObserver(observer)
            stop()
        }
    }
}
