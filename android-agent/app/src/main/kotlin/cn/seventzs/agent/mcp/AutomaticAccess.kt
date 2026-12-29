package cn.seventzs.agent.mcp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The click is bound to the exact list shown. No discovery, model call or grant happens here. */
@Composable
internal fun AutomaticAccess(
    directory: ToolDirectory, busy: Boolean, modifier: Modifier = Modifier,
    change: (enabled: Boolean, revision: Long) -> Unit
) {
    val service = directory.state
    val host = service.endpoint?.url?.let(::recipient) ?: return
    if (!service.enabled || service.grants.isEmpty()) return
    val revision = directory.revision
    val total = directory.offered().size
    val count = directory.automaticCount
    val saved = service.autoGrants.size
    val checked = saved > 0
    val enabled = !busy && (total > 0 || checked)
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch) {
            change(it, revision)
        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("只读工具免确认", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            if (total > 0) Text("$count / $total", Modifier.padding(horizontal = 8.dp),
                fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            Switch(checked, onCheckedChange = null, enabled = enabled)
        }
        val description = when {
            total == 0 && checked -> "已保存 $saved 项免确认。刷新后只恢复定义未变的工具，当前不会调用。"
            total == 0 -> "刷新并核对工具后可开启。"
            count == 0 -> "开启后，模型可直接向 $host 发送这 $total 项工具的查询参数，可能消耗配额。"
            count < total -> "已有 $count 项可直接向 $host 发送参数，可能消耗配额。其余工具仍需确认。"
            else -> "模型可直接向 $host 发送查询参数，可能消耗配额。新授权仍需确认。"
        }
        Text(description, fontSize = 13.sp, lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (count in 1 until total) {
            TextButton({ change(true, revision) }, enabled = enabled) { Text("全部 $total 项开启免确认") }
        }
    }
}
