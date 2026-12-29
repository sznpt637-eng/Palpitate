package cn.seventzs.agent.mcp

import androidx.compose.runtime.*
import cn.seventzs.agent.Problem
import dev.xiaoman.api.ToolSpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One live connection and a local list of unprivileged saved MCP profiles. All methods are called on the main dispatcher.
 * Only a newly discovered catalog can make a saved grant live. Monotonic revisions guard
 * the interval between reasoning, dispatch, and consuming a response.
 */
class ToolDirectory(
    initial: ServiceState,
    private val persist: (ServiceState) -> Unit,
    private val makeClient: (Endpoint) -> McpClient,
    private val invalidate: () -> Unit
) : RemoteTools {
    override var state by mutableStateOf(
        if (initial.endpoint == null) ServiceState(inactive = initial.inactive.toList())
        else initial.copy(entries = emptyList(), inactive = initial.inactive.toList(),
            grants = if (initial.enabled) initial.grants.toSet() else emptySet(),
            autoGrants = if (initial.enabled) initial.autoGrants.intersect(initial.grants) else emptySet())
    )
        private set
    override var revision by mutableLongStateOf(0L)
        private set
    private var session: McpClient? = null
    private var inFlight: Job? = null

    private fun live() = state.enabled && session?.needsRefresh == false
    private fun permitted(entry: Entry) = entry.blocked == null && entry.fingerprint in state.grants
    private fun fits(entries: List<Entry>, grants: Set<String>): Boolean {
        if (grants.size > 64) return false
        val characters = entries.filter { it.fingerprint in grants }.sumOf {
            it.spec.name.length + it.spec.description.length + it.spec.parameters.toString().length
        }
        return characters <= 64 * 1024
    }

    override fun offered(): List<ToolSpec> =
        if (live()) state.entries.filter(::permitted).map { it.spec } else emptyList()

    private fun invalidatePending() {
        revision++
        val pending = inFlight
        inFlight = null
        pending?.cancel()
        invalidate()
    }

    private fun save(next: ServiceState) {
        try {
            persist(next)
            state = next
        } catch (_: Exception) {
            // A failed write must never open a tool or leave it usable after revocation.
            session = null
            // Keep a deletion retry available, but never retain the deleted secret in RAM.
            val deleting = next.endpoint == null
            val retained = if (deleting) state.endpoint?.copy(secret = "") else state.endpoint
            state = state.copy(endpoint = retained, enabled = false, entries = emptyList(), grants = emptySet(),
                autoGrants = emptySet(), inactive = state.inactive.filter { it in next.inactive })
            if (deleting) throw Problem("无法确认已删除本机凭据，已暂时停用。请检查设备存储并重试删除。")
            throw Problem("授权保存失败，已在本次运行中停用。请检查设备存储并重试。")
        }
    }

    fun setEnabled(value: Boolean) {
        if (state.endpoint == null) {
            if (value) throw Problem("请先检查并添加服务。")
            invalidatePending()
            return
        }
        if (state.enabled == value && (value || inFlight == null)) return
        invalidatePending()
        session = null
        save(state.copy(enabled = value, entries = emptyList(), grants = emptySet(), autoGrants = emptySet()))
    }

    fun grant(fingerprint: String, value: Boolean) {
        val known = state.entries.singleOrNull { it.fingerprint == fingerprint }
        if (value) {
            if (!live() || known == null) throw Problem("工具不可用，请刷新并重新核对权限。")
            known.blocked?.let { throw Problem(it) }
        } else if (known == null && fingerprint !in state.grants) {
            throw Problem("找不到该工具，请刷新工具清单。")
        }
        if ((fingerprint in state.grants) == value) return
        val grants = if (value) state.grants + fingerprint else state.grants - fingerprint
        if (value && !fits(state.entries, grants))
            throw Problem("远端工具超过 64 项或定义总长度超过 65536 个字符，请先关闭其他工具。")
        invalidatePending()
        save(state.copy(grants = grants, autoGrants = state.autoGrants.intersect(grants)))
    }

    /** Only a local control may snapshot grants. Enabling never discovers or grants tools. */
    fun setAutomatic(enabled: Boolean, expectedRevision: Long) {
        if (revision != expectedRevision) throw Problem("工具已变化，请重新核对。")
        val selected = if (enabled) {
            if (!live() || inFlight != null) throw Problem("请等工具刷新或请求结束后再开启。")
            state.entries.filter(::permitted).mapTo(mutableSetOf()) { it.fingerprint }
                .ifEmpty { throw Problem("请先授权只读工具。") }
        } else emptySet()
        if (state.autoGrants == selected) return
        invalidatePending()
        save(state.copy(autoGrants = selected))
    }

    fun delete() {
        invalidatePending()
        session = null
        save(ServiceState(inactive = state.inactive))
    }

    /** Removing a saved profile neither starts a connection nor promotes another profile. */
    fun forget(endpoint: Endpoint) {
        if (endpoint !in state.inactive) throw Problem("服务清单已变化，请重新选择。")
        invalidatePending()
        save(state.copy(inactive = state.inactive - endpoint))
    }

    // Keep a cancellable child, never cancel the caller's UI or view model scope.
    private suspend fun <T> exchange(operation: suspend () -> T): T = coroutineScope {
        if (inFlight != null) throw Problem("服务正在处理其他请求。")
        val pending = coroutineContext.job
        pending.ensureActive()
        inFlight = pending
        try {
            val result = operation()
            pending.ensureActive()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Problem) {
            throw e
        } catch (_: java.io.IOException) {
            throw Problem("MCP 连接中断，请检查网络或服务地址。", interruptedRead = true)
        } catch (_: Exception) {
            throw Problem("无法完成 MCP 请求，请检查服务后重试。")
        } finally {
            if (inFlight === pending) inFlight = null
        }
    }

    private enum class Change { REFRESH, ADD, SWITCH }
    suspend fun refresh(endpoint: Endpoint) = connect(endpoint, Change.REFRESH)
    suspend fun add(endpoint: Endpoint) = connect(endpoint, Change.ADD)
    suspend fun select(endpoint: Endpoint) = connect(endpoint, Change.SWITCH)

    private suspend fun connect(endpoint: Endpoint, change: Change) {
        endpointError(endpoint)?.let { throw Problem(it) }
        val previous = state
        val before = previous.endpoint
        if (previous.profiles.any { it.secret.length >= 6 &&
                (it.secret in endpoint.label || it.secret in endpoint.url) })
            throw Problem("服务名称或地址含有已保存的凭据。")
        val target = endpoint.url.toHttpUrlOrNull() ?: throw Problem("请核对服务地址。")
        if (target.host.trimEnd('.').equals("mcp.amap.com", true) &&
            target.pathSegments.any { it.contains("amap_car", ignoreCase = true) })
            throw Problem("高德打车请使用单独的「打车询价」入口，不会替换地图服务。")
        if (change == Change.SWITCH && endpoint !in previous.inactive)
            throw Problem("保存的服务已变化，请重新选择。")
        if (change == Change.REFRESH && !previous.enabled && before?.url == endpoint.url)
            throw Problem("服务已停用，请先启用。")
        for (other in previous.profiles) {
            val address = other.url.toHttpUrlOrNull() ?: continue
            if (address == target && !(change == Change.REFRESH && other == before) &&
                !(change == Change.SWITCH && other == endpoint))
                throw Problem("此地址已保存。请切换到对应服务，或选择「修改服务」。")
            val reused = other.secret.isNotEmpty() && (endpoint.secret == other.secret ||
                (other.secret.length >= 6 && other.secret in endpoint.secret))
            if (reused && (address.host != target.host || address.port != target.port))
                throw Problem("接收方已更改，不能转发原服务凭据。请使用新服务的专用凭据。")
        }
        val saved = when (change) {
            Change.REFRESH -> previous.inactive
            Change.ADD -> listOfNotNull(before) + previous.inactive
            Change.SWITCH -> listOfNotNull(before) + (previous.inactive - endpoint)
        }
        val original = session
        invalidatePending()
        session = null
        state = previous.copy(entries = emptyList())
        val expected = revision
        val (fresh, entries) = try {
            exchange {
                val candidate = makeClient(endpoint)
                val definitions = candidate.discover()
                if (candidate.needsRefresh) throw Problem("服务连接已失效，请刷新工具清单。")
                if (saved.any { profile -> profile.secret.length >= 6 &&
                        definitions.any { profile.secret in it.toString() } })
                    throw Problem("清单含有已保存的服务凭据，已拦截。")
                val entries = if (definitions.size > 8) withContext(Dispatchers.Default) {
                    catalog(endpoint, definitions)
                } else catalog(endpoint, definitions)
                candidate to entries
            }
        } catch (failure: Exception) {
            // A failed new connection must not replace the active profile. A failed refresh of
            // the active service, in contrast, cannot trust the previous catalog.
            if (revision == expected && change != Change.REFRESH) {
                session = original
                state = previous
                revision++
            }
            throw failure
        }
        if (revision != expected) throw Problem("服务配置已改变，已忽略旧的工具清单。")
        val eligible = entries.filter { it.blocked == null }.mapTo(mutableSetOf()) { it.fingerprint }
        val grants = if (change == Change.REFRESH && before == endpoint && previous.enabled)
            previous.grants.intersect(eligible).takeIf { fits(entries, it) }.orEmpty() else emptySet()
        save(ServiceState(endpoint, enabled = true, grants = grants, entries = entries,
            refreshed = System.currentTimeMillis(), inactive = saved,
            autoGrants = previous.autoGrants.intersect(grants)))
        session = fresh
        revision++  // Snapshots taken while discovery was pending cannot invoke the new catalog.
    }

    override suspend fun invoke(alias: String, args: JsonObject, expectedRevision: Long): String {
        val active = session
        val entry = state.entries.singleOrNull { it.spec.name == alias }
        if (revision != expectedRevision || active == null || !live() || entry == null || !permitted(entry))
            throw Problem("已拦截未知、失效或未授权的工具，请刷新并检查授权。")
        val checked = validatedArguments(entry.spec, args.toString())
        if (checked.values.any { it.stringValue()?.let(state::containsSecret) == true })
            throw Problem("工具参数含有服务凭据，已阻止发送。")
        try {
            val result = exchange { active.call(entry.name, checked) }
            if (revision != expectedRevision || active !== session || !live() || !permitted(entry))
                throw Problem("权限或工具清单已变更，已丢弃旧结果。")
            if (result.isBlank() || result.length > 64 * 1024 || state.containsSecret(result))
                throw Problem("工具结果为空、过长或含敏感信息，已阻止使用。")
            if (state.endpoint.isAmap()) checkAmapResponse(result)
            return result
        } catch (e: Problem) {
            if (session === active && active.needsRefresh && "刷新" !in e.hint)
                throw Problem(e.hint + " 请刷新工具清单后重新核对授权。")
            throw e
        } finally {
            if (session === active && active.needsRefresh) {
                // Calling invalidate() here could cancel our own caller before it shows this error.
                session = null
                state = state.copy(entries = emptyList())
                revision++
            }
        }
    }
}
