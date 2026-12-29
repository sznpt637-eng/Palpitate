package cn.seventzs.agent.mcp

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.seventzs.agent.Problem
import cn.seventzs.agent.subwayExample
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val refreshFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)
private val Auth.title get() = when (this) {
    Auth.NONE -> "无认证"
    Auth.BEARER -> "Bearer"
    Auth.QUERY_KEY -> "key 参数"
}

private enum class CapabilityView { CURRENT, CATALOG, PREPARE, EDIT, SAVED }
private enum class ConnectMode { ADD, SWITCH, REFRESH }

@Composable
internal fun CapabilityScreen(
    directory: ToolDirectory,
    startAdding: Boolean = false,
    startUsbAmap: Boolean = false,
    startRoutePage: RoutePage? = null,
    routeKind: RouteKind? = null,
    routeInput: String = "",
    onExample: ((String) -> Unit)? = null,
    onRide: (() -> Unit)? = null,
    close: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val state = directory.state
    val revision = directory.revision
    val saved = state.endpoint
    fun root() = when {
        directory.state.endpoint != null -> CapabilityView.CURRENT
        directory.state.inactive.isNotEmpty() -> CapabilityView.SAVED
        else -> CapabilityView.CATALOG
    }
    val map = McpPreset.AMAP
    val usbEdit = McpPreset.match(saved) == map
    val usbAllowed = startUsbAmap && (usbEdit || state.profiles.none { it.url == map.url })
    var usbWaiting by remember { mutableStateOf(usbAllowed) }
    var usbNotice by remember { mutableStateOf(
        if (startUsbAmap && !usbAllowed) "已有相同地址的服务，请先在对应配置中核对。" else ""
    ) }
    var view by remember { mutableStateOf(when {
        usbAllowed && usbEdit -> CapabilityView.EDIT
        usbAllowed -> CapabilityView.PREPARE
        startAdding || startRoutePage == RoutePage.SERVICES -> CapabilityView.CATALOG
        startRoutePage == RoutePage.SAVED && state.inactive.isNotEmpty() -> CapabilityView.SAVED
        else -> root()
    }) }
    var preset by remember { mutableStateOf(if (usbAllowed) map else null) }
    var form by remember { mutableStateOf(CapabilityForm.edit(if (usbAllowed) map.blank() else null)) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    var deleting by remember(revision) { mutableStateOf(false) }
    val busy = checking != null
    // Show the same high-priority tools from the normal card and the trip shortcut.
    val mapFocus = if (saved.isAmap()) {
        routeKind ?: if (routeInput.isBlank()) RouteKind.TRANSIT else RouteKind.forInput(routeInput)
    } else null
    val issue = mapFocus?.let { directory.routeIssue(it, routeInput) }
    val routeDraft = when {
        mapFocus == null || issue != null || busy || deleting || onExample == null -> null
        routeInput.isNotBlank() -> routeInput
        mapFocus == RouteKind.TRANSIT -> subwayExample
        else -> null
    }
    val displayedEntries = remember(state.entries, mapFocus) {
        if (mapFocus == null) state.entries else state.entries.sortedBy { mapFocus.priority(it.name) }
    }

    fun show(next: CapabilityView) {
        usbWaiting = false
        usbNotice = ""
        focus.clearFocus()
        form = CapabilityForm.edit(null)
        preset = null
        deleting = false
        error = ""
        view = next
    }
    fun prepare(choice: McpPreset?) {
        show(CapabilityView.PREPARE)
        preset = choice
        form = CapabilityForm.edit(choice?.blank())
    }
    fun stopCheck() {
        checking?.cancel()
        checking = null
        error = "已停止检查。"
    }
    fun leave() {
        when {
            checking != null -> stopCheck()
            view == CapabilityView.PREPARE -> show(CapabilityView.CATALOG)
            view == CapabilityView.EDIT -> show(root())
            view != root() -> show(root())
            else -> close()
        }
    }
    fun change(block: () -> Unit) {
        if (checking != null) return
        error = ""
        try {
            block()
        } catch (e: Problem) {
            error = e.hint
        } catch (_: Exception) {
            error = "无法更改服务，请重试。"
        }
    }
    fun connect(endpoint: Endpoint, request: ConnectMode) {
        if (checking != null) return
        focus.clearFocus()
        error = ""
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                when (request) {
                    ConnectMode.ADD -> directory.add(endpoint)
                    ConnectMode.SWITCH -> directory.select(endpoint)
                    ConnectMode.REFRESH -> {
                        if (endpoint.url == saved?.url && !state.enabled) directory.setEnabled(true)
                        directory.refresh(endpoint)
                    }
                }
                ensureActive()
                show(CapabilityView.CURRENT)
            } catch (_: TimeoutCancellationException) {
                error = "检查超时，请稍后重试。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Problem) {
                error = e.hint
            } catch (_: Exception) {
                error = "检查失败，请核对服务地址和认证方式。"
            } finally {
                if (checking === coroutineContext.job) checking = null
            }
        }
        checking = work
        work.start()
    }

    BackHandler { leave() }
    if (usbWaiting && preset == map && !busy) {
        AmapUsbImport { value, message ->
            usbWaiting = false
            if (value != null && !busy && preset == map && form.draft.secret.isEmpty()) {
                form = form.credential(value)
            }
            usbNotice = message
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::leave) {
                if (busy) Icon(Icons.Default.Close, "取消检查")
                else Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
            }
            Text("能力管理", Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            when {
                busy -> TextButton(onClick = ::stopCheck) { Text("停止检查") }
                view == CapabilityView.CURRENT || view == CapabilityView.SAVED ->
                    FilledTonalButton(onClick = { show(CapabilityView.CATALOG) }) { Text("添加 MCP") }
                else -> Text("只读 MCP", Modifier.padding(end = 12.dp), color = MaterialTheme.colorScheme.primary)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (busy) Text("检查中，按系统返回会停止检查并留在此页。", fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        if (usbWaiting || usbNotice.isNotEmpty()) {
            Text(if (usbWaiting) "等待电脑加密传入高德密钥，两分钟内有效。返回可取消。" else usbNotice,
                color = MaterialTheme.colorScheme.primary, fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        }
        if (error.isNotEmpty()) {
            Text(error, Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
        }
        key(view) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (view == CapabilityView.CATALOG) {
                    item {
                        PresetChoices(
                            state.endpoint?.url, state.inactive.map { it.url },
                            onSaved = { show(CapabilityView.SAVED) }, onPick = ::prepare, onRide = onRide
                        )
                    }
                } else if (view == CapabilityView.SAVED) {
                    item {
                        Text("已保存的服务", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        Caption("一次使用一个服务。切换会停止当前任务并清空工具授权，成功后请重新核对。")
                    }
                    val profiles = if (routeKind == null) state.inactive
                        else state.inactive.sortedBy { !it.isAmap() }
                    items(profiles, key = { it.url }) { profile ->
                        SavedProfile(profile, busy,
                            select = { connect(profile, ConnectMode.SWITCH) },
                            remove = {
                                change {
                                    directory.forget(profile)
                                    if (directory.state.inactive.isEmpty()) show(root())
                                }
                            })
                    }
                } else if (view == CapabilityView.EDIT || view == CapabilityView.PREPARE) {
                    item {
                        // Never put drafts or secrets into Android saved instance state.
                        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                            val editing = view == CapabilityView.EDIT
                            ServiceEditor(form, saved.takeIf { editing }, state.enabled, busy, preset,
                                addingAnother = !editing && saved != null,
                                edit = {
                                    usbWaiting = false
                                    usbNotice = ""
                                    form = it(form)
                                    error = ""
                                },
                                connect = {
                                    usbWaiting = false
                                    usbNotice = ""
                                    connect(it, if (editing) ConnectMode.REFRESH else ConnectMode.ADD)
                                },
                                cancel = ::leave)
                        }
                    }
                } else if (saved != null) {
                    item {
                        Panel {
                            Text(saved.label, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(recipient(saved.url).orEmpty(), color = MaterialTheme.colorScheme.primary)
                            val status = when {
                                busy -> "正在获取工具"
                                !state.enabled -> "已停用"
                                state.entries.isEmpty() -> "待刷新"
                                else -> "已连接"
                            }
                            val access = if (state.entries.isEmpty() && state.grants.isNotEmpty()) "待复核" else "已授权"
                            Text("$status  ·  ${saved.auth.title}  ·  $access ${state.grants.size} 项")
                            if (state.refreshed > 0L) {
                                val last = Instant.ofEpochMilli(state.refreshed).atZone(ZoneId.systemDefault())
                                Caption("上次刷新 ${refreshFormat.format(last)}")
                            }
                            if (!deleting) AutomaticAccess(directory, busy) { value, shown ->
                                change { directory.setAutomatic(value, shown) }
                            }
                            if (deleting) {
                                Text("删除后会清除本机保存的服务凭据、工具授权和待执行操作。")
                                Row {
                                    TextButton(onClick = { deleting = false }) { Text("取消") }
                                    TextButton(onClick = {
                                        change {
                                            directory.delete()
                                            show(root())
                                        }
                                    }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
                                }
                            } else {
                                val valid = endpointError(saved) == null
                                if (state.inactive.isNotEmpty()) {
                                    if (state.savedAmap) Caption("已保存高德地图。查路线时点下方「切换服务」，在高德地图下点「切换并检查」。")
                                    OutlinedButton({ show(CapabilityView.SAVED) }, Modifier.fillMaxWidth(), enabled = !busy) {
                                        Text("切换服务")
                                    }
                                }
                                if (!valid) Caption("无法使用已存凭据，请重试删除。")
                                else if (!state.enabled) Caption("启用后需重新授权工具。")
                                else if (state.entries.isEmpty()) Caption("当前无法调用。刷新后仅恢复定义未变的授权。")
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button({ connect(saved, ConnectMode.REFRESH) }, Modifier.weight(1f), enabled = !busy && valid) {
                                        Text(if (state.enabled) "刷新工具" else "启用并刷新")
                                    }
                                    OutlinedButton({
                                        show(CapabilityView.EDIT)
                                        form = CapabilityForm.edit(saved)
                                        preset = McpPreset.match(saved)
                                    }, Modifier.weight(1f), enabled = !busy && valid) {
                                        Text(if (McpPreset.match(saved) == McpPreset.EXA) "服务说明" else "修改服务")
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    if (state.enabled) TextButton(
                                        { change { directory.setEnabled(false) } }, enabled = !busy
                                    ) { Text("停用服务") }
                                    TextButton({ deleting = true }, enabled = !busy) { Text("删除服务") }
                                }
                            }
                        }
                    }
                    if (state.entries.isNotEmpty() && !deleting) {
                        item {
                            Text("工具权限  ·  ${state.entries.size}", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Caption("新工具默认关闭。撤销授权或停用服务会取消相关任务和待确认卡。")
                            if (mapFocus != null) {
                                Text("优先显示" + mapFocus.title + "和地点查询工具", fontWeight = FontWeight.SemiBold)
                                Caption(if (mapFocus == RouteKind.TRANSIT)
                                    "查地铁先核对公交路径规划和地理编码。按需选用地点搜索。无需整页授权。"
                                    else "按地名查询时，核对地理编码或地点搜索。无需整页授权。")
                                if (issue == null && routeInput.isNotBlank()) {
                                    Button(onClick = close, enabled = !busy) {
                                        Text("返回对话，核对原问题")
                                    }
                                } else if (issue != null && !busy) Caption(issue.message)
                            }
                            McpPreset.match(saved)?.let { choice ->
                                if (mapFocus == null) Caption(choice.suggestion)
                                if (routeKind == null && routeInput.isBlank() && routeDraft == null &&
                                    state.grants.isNotEmpty() && onExample != null) {
                                    if (choice == map) Caption("下方示例只查北京南站地址。")
                                    OutlinedButton({ onExample(choice.sample) }, enabled = !busy) {
                                        Text("把示例填入对话")
                                    }
                                }
                            }
                        }
                        items(displayedEntries, key = { it.fingerprint }) { entry ->
                            key(revision) {
                                PermissionPanel(entry, saved, entry.fingerprint in state.grants, !busy && state.enabled,
                                    mapFocus, entry.fingerprint in state.autoGrants) { allow ->
                                    change {
                                        if (directory.revision != revision) throw Problem("工具已变化，请重新核对。")
                                        directory.grant(entry.fingerprint, allow)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Keep navigation outside the scrolling catalog, including after a long permission review.
        if (view == CapabilityView.CURRENT && saved != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Surface {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (routeDraft != null) Caption("仅填入草稿，点发送后才查询。")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = close, enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 50.dp)) {
                            Text("回到对话")
                        }
                        if (routeDraft != null && onExample != null) {
                            Button(onClick = {
                                if (checking == null && directory.revision == revision) onExample(routeDraft)
                            }, modifier = Modifier.weight(1.15f).heightIn(min = 50.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)) {
                                Text(if (routeInput.isBlank()) "填入地铁问题" else "填回原问题")
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Contains only public templates. No credentials, discovery or grants on selection. */
@Composable
internal fun PresetChoices(
    currentUrl: String?, savedUrls: List<String>,
    onSaved: () -> Unit, onPick: (McpPreset?) -> Unit, onRide: (() -> Unit)? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("添加 MCP", fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Caption("选一项自动填写地址和认证方式，或添加自定义服务。点击检查前不会联网。")
        if (onRide!=null) Panel {
            Text("高德打车",fontSize=18.sp,fontWeight=FontWeight.Bold)
            Caption("独立询价，保留地图授权。只查车型和预估价，不下单。")
            OutlinedButton(onClick=onRide) { Text("打车询价") }
        }
        for (choice in McpPreset.entries) {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(choice.label, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(choice.badge, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                }
                Text(choice.use, fontSize = 15.sp, lineHeight = 22.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(recipient(choice.url).orEmpty(), Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.primary, fontSize = 14.sp)
                    when (choice.url) {
                        currentUrl -> Caption("当前服务")
                        in savedUrls -> OutlinedButton(onClick = onSaved) { Text("去已保存列表") }
                        else -> Button(onClick = { onPick(choice) }) { Text(choice.action) }
                    }
                }
            }
        }
        Panel {
            Text("已有其他服务地址？", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Caption("支持 HTTPS Streamable HTTP，认证可选无认证、Bearer 或 key 参数。暂不运行本地命令，也不支持 OAuth 登录。")
            OutlinedButton({ onPick(null) }, Modifier.fillMaxWidth()) { Text("自定义 MCP") }
        }
        Caption("手机可保存多个服务，每次仅启用一个。系统闹钟和应用启动无需添加 MCP。")
    }
}

@Composable
private fun SavedProfile(profile: Endpoint, busy: Boolean, select: () -> Unit, remove: () -> Unit) {
    var removing by remember(profile) { mutableStateOf(false) }
    Panel {
        Text(profile.label, fontWeight = FontWeight.Bold)
        Text(recipient(profile.url).orEmpty(), color = MaterialTheme.colorScheme.primary)
        Caption(profile.url)
        Caption(profile.auth.title + " · 未启用")
        if (removing) {
            Text("删除这份已保存的配置和凭据？")
            Row {
                TextButton({ removing = false }, enabled = !busy) { Text("取消") }
                TextButton(remove, enabled = !busy) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Button(select, enabled = !busy) { Text("切换并检查") }
                TextButton({ removing = true }, enabled = !busy) { Text("删除配置") }
            }
        }
    }
}

@Composable
private fun TemplateInfo(preset: McpPreset) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    Text(preset.label, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    Text(preset.url, color = MaterialTheme.colorScheme.primary)
    Text("认证方式  " + preset.auth.title)
    Caption(preset.help)
    TextButton({
        val intent = Intent(Intent.ACTION_VIEW, preset.docs.toUri())
        try { context.startActivity(intent) }
        catch (_: Exception) { failed = true }
    }) { Text(preset.docsLabel) }
    if (failed) Caption("未能打开浏览器。请访问 " + preset.docs)
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content)
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ServiceEditor(
    form: CapabilityForm, saved: Endpoint?, enabled: Boolean, busy: Boolean,
    preset: McpPreset?, addingAnother: Boolean,
    edit: ((CapabilityForm) -> CapabilityForm) -> Unit, connect: (Endpoint) -> Unit, cancel: () -> Unit
) {
    val target = form.resolve(saved)
    val validation = endpointError(target)
    val reactivate = target.url == saved?.url && !enabled
    Panel {
        if (preset == null) {
            Text(if (saved == null) "自定义 MCP" else "修改服务", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Caption("使用服务提供方的 Streamable HTTP 地址。不要粘贴 JSON、本地启动命令或带密钥的网址。")
            OutlinedTextField(form.draft.label, { value -> edit { it.label(value) } }, Modifier.fillMaxWidth(),
                enabled = !busy, singleLine = true, label = { Text("服务名称") })
            OutlinedTextField(form.draft.url, { value -> edit { it.address(value) } }, Modifier.fillMaxWidth(),
                enabled = !busy, singleLine = true, label = { Text("HTTPS 地址") },
                placeholder = { Text("https://example.org/mcp") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (form.rejectedAddress) {
                Text("请去除地址中的凭据、查询和片段，密钥需单独填写。", color = MaterialTheme.colorScheme.error)
            } else {
                recipient(target.url)?.let { Text("接收方  $it", color = MaterialTheme.colorScheme.primary) }
            }
            Text("认证方式", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Auth.entries.forEach { mode ->
                    FilterChip(selected = form.draft.auth == mode, onClick = { edit { it.auth(mode) } },
                        enabled = !busy, label = { Text(mode.title) })
                }
            }
        } else {
            TemplateInfo(preset)
        }
        if (target.auth != Auth.NONE) {
            OutlinedTextField(form.draft.secret, { value -> edit { it.credential(value) } }, Modifier.fillMaxWidth(),
                enabled = !busy, singleLine = true, label = { Text("服务密钥") },
                placeholder = { if (form.useSaved) Text("已保存，填写后替换") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Caption(if (form.useSaved) "密钥已保存。可以留空继续使用，更换地址或认证方式后需重填。"
                else "请使用独立的服务密钥。更换地址或认证方式后需重新填写。")
            if (target.auth == Auth.QUERY_KEY) {
                Caption("请求会把密钥作为 key 参数加到网址中。请仅连接可信服务。")
            }
        }
        Caption("检查只获取工具清单。成功后会加密保存配置，需逐项核对只读权限。")
        if (addingAnother) {
            Caption("检查会停止当前任务。成功后切换到新服务，保留原配置并清空原有工具授权。")
        }
        if (saved != null && saved.url != target.url) {
            Caption("更换服务后需重新授权工具。")
        }
        val awaitingKey = target.auth != Auth.NONE && target.secret.isEmpty() && preset != null
        if (!awaitingKey && validation != null && target.label.isNotBlank() && target.url.isNotBlank()) {
            Caption(validation)
        }
        Button({ connect(target) }, Modifier.fillMaxWidth(), enabled = !busy && validation == null) {
            Text(when {
                busy -> "正在检查…"
                reactivate -> "启用并刷新"
                else -> "检查并获取工具"
            })
        }
        TextButton(onClick = cancel, enabled = !busy) { Text("放弃修改") }
    }
}

@Composable
private fun PermissionPanel(entry: Entry, endpoint: Endpoint, granted: Boolean, active: Boolean,
                            mapFocus: RouteKind?, automatic: Boolean, authorize: (Boolean) -> Unit) {
    var reviewing by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    Panel {
        if (mapFocus != null) {
            val name = when (mapFocus.priority(entry.name)) {
                0 -> mapFocus.title
                1 -> "地理编码 · 地址转坐标"
                2 -> "地点搜索 · 查找候选地点"
                3 -> "地点详情 · 核对候选地点"
                else -> null
            }
            if (name != null) Text(name, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
        Text(entry.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        if (entry.blocked != null) {
            Text("不可启用 · ${entry.blocked}", color = MaterialTheme.colorScheme.error)
            return@Panel
        }
        if (granted) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("已授权只读", color = MaterialTheme.colorScheme.primary)
                    Caption(if (automatic) "免确认" else "逐次确认")
                }
                OutlinedButton({ authorize(false) }, enabled = active) { Text("撤销授权") }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .46f),
            shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Caption("服务提供的说明")
                Text(entry.spec.description, maxLines = if (reviewing) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis)
                Text("可发送的字段", fontWeight = FontWeight.SemiBold)
                Text(remember(entry.spec) { permittedFields(entry.spec) }, fontSize = 13.sp,
                    lineHeight = 19.sp, maxLines = if (reviewing) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        when {
            granted -> TextButton({ reviewing = !reviewing }) {
                Text(if (reviewing) "收起详情" else "查看全部字段")
            }
            !reviewing -> OutlinedButton({ reviewing = true }, enabled = active) { Text("核对权限") }
            else -> {
                HorizontalDivider()
                Text("接收方  ${recipient(endpoint.url)}", fontWeight = FontWeight.SemiBold)
                Text(if (entry.needsReview) "服务未标明此工具只读，请独立核实。"
                    else "服务声称只读，仍需独立核实权限。")
                Caption("请在服务端核对只读限制。模型将收到工具说明和必要结果。用途不明或可能写入时，请取消。")
                Row(Modifier.fillMaxWidth().toggleable(verified, enabled = active, role = Role.Checkbox) {
                    verified = it
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = verified, onCheckedChange = null, enabled = active)
                    Text("已核实只读限制，同意发送上述字段", Modifier.padding(start = 12.dp))
                }
                Row {
                    Button({ if (verified) authorize(true) }, enabled = active && verified) { Text("授权只读查询") }
                    TextButton({ reviewing = false; verified = false }) { Text("取消") }
                }
            }
        }
    }
}
