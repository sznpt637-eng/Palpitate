package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DirectoryTest {
    private val endpoint = Endpoint("测试服务", "https://tools.example.org/mcp", Auth.BEARER, "local-fixture-secret")
    private val input = """{"type":"object","properties":{"value":{"type":"integer"}},"required":["value"]}"""
    private val payload = buildJsonObject { put("value", 12) }

    private fun tool(name: String = "lookup", schema: String = input, description: String = "查询数量",
                     hints: String = """{"readOnlyHint":true}""") = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", Json.parseToJsonElement(schema))
        if (hints.isNotEmpty()) put("annotations", Json.parseToJsonElement(hints))
    }

    private inner class Server : McpClient {
        var tools = listOf(tool())
        var calls = mutableListOf<Pair<String, JsonObject>>()
        var fetch: suspend () -> List<JsonObject> = { tools }
        var read: suspend () -> String = { "答复" }
        override var needsRefresh: Boolean = false
        override suspend fun discover() = fetch()
        override suspend fun call(name: String, arguments: JsonObject): String {
            calls += name to arguments
            return read()
        }
    }

    private val fake = Server()
    private var savesFail = false
    private var stored = ServiceState()
    private var invalidations = 0
    private fun directory() = ToolDirectory(stored, {
        if (savesFail) error("simulated storage failure")
        stored = it
    }, { fake }, { invalidations++ })

    private val directory = directory()
    private val first get() = directory.state.entries.first()
    private suspend fun enable() {
        directory.refresh(endpoint)
        directory.grant(first.fingerprint, true)
    }
    private suspend fun denied(block: suspend () -> Unit): Problem {
        try { block() } catch (e: Problem) { return e }
        throw AssertionError("预期本机拒绝此请求。")
    }

    @Test fun discoverIsNotPermissionAndOnlyAliasIsInvocable() = runTest {
        fake.tools = listOf(tool("prepare_alarm"), tool("look.up"), tool("look_up"))
        directory.refresh(endpoint)
        assertTrue(directory.state.enabled)
        assertTrue(directory.offered().isEmpty())
        assertTrue(fake.calls.isEmpty())
        val names = directory.state.entries.map { it.spec.name }
        assertTrue(names.all { it.matches(Regex("mcp_[A-Za-z0-9_-]{1,60}")) })
        assertEquals(3, names.toSet().size)
        assertFalse(first.needsReview)
        denied { directory.invoke(first.spec.name, payload, directory.revision) }
        val staleRevision = directory.revision
        directory.grant(first.fingerprint, true)
        assertEquals(listOf(first.spec), directory.offered())
        denied { directory.invoke(first.name, payload, directory.revision) }
        denied { directory.invoke(first.spec.name, payload, staleRevision) }
        denied { directory.invoke(first.spec.name, buildJsonObject { put("value", "12") }, directory.revision) }
        assertEquals("答复", directory.invoke(first.spec.name, payload, directory.revision))
        assertEquals(listOf("prepare_alarm" to payload), fake.calls)
        assertTrue(invalidations >= 2)
    }

    @Test fun repeatedNamesDoNotShadowOtherValidTools() = runTest {
        fake.tools = listOf(tool(), tool(description = "另一个定义"), tool("other", hints = ""))
        directory.refresh(endpoint)
        val duplicates = directory.state.entries.filter { it.name == "lookup" }
        assertTrue(duplicates.isNotEmpty())
        for (entry in duplicates) {
            assertNotNull(entry.blocked)
            denied { directory.grant(entry.fingerprint, true) }
        }
        val other = directory.state.entries.single { it.name == "other" }
        assertTrue(other.needsReview)
        directory.grant(other.fingerprint, true)
        assertEquals(listOf(other.spec), directory.offered())
    }

    @Test fun unsafeAndUnrepresentableToolsCannotBeGranted() = runTest {
        fake.tools = listOf(
            tool("unknown", description = ""),
            tool("explicit", hints = """{"readOnlyHint":false}"""),
            tool("danger", hints = """{"readOnlyHint":true,"destructiveHint":true}"""),
            tool("bad_hint", hints = """{"readOnlyHint":"true"}"""),
            tool("delete_item", hints = ""),
            tool("pay_order", description = "支付订单"),
            tool("nested", """{"type":"object","properties":{"q":{"type":"object"}}}"""),
            tool("array", """{"type":"object","properties":{"q":{"type":"array"}}}"""),
            tool("patterns", """{"type":"object","properties":{"q":{"type":"string","pattern":"."}}}"""),
            tool("missing", """{"type":"object","properties":{},"required":["where"]}"""),
            tool("duplicate", """{"type":"object","properties":{"x":{"type":"string"}},"required":["x","x"]}"""),
            tool("wrong_type", """{"type":"object","properties":{"x":{"type":"integer","enum":[1,"2"]}}}"""),
            tool("invalid", """{"type":"object","properties":{"x":{"type":"number","minimum":5,"maximum":4}}}""")
        )
        directory.refresh(endpoint)
        assertEquals(fake.tools.size, directory.state.entries.size)
        for (e in directory.state.entries) {
            assertNotNull(e.name, e.blocked)
            denied { directory.grant(e.fingerprint, true) }
        }
        assertTrue(directory.offered().isEmpty())
    }

    @Test fun sameGrantRequiresSameServiceAndUnchangedDefinition() = runTest {
        enable()
        val old = first
        fake.tools = listOf(tool(schema = """{"required":["value"],"properties":{"value":{"type":"integer"}},"type":"object"}"""))
        directory.refresh(endpoint)
        assertEquals(old.fingerprint, first.fingerprint)
        assertEquals(1, directory.offered().size)
        fake.tools = listOf(tool(description = "不同用途"))
        directory.refresh(endpoint)
        assertNotEquals(old.fingerprint, first.fingerprint)
        assertTrue(directory.state.grants.isEmpty())
        denied { directory.grant(old.fingerprint, true) }
        directory.grant(first.fingerprint, true)
        fake.tools = listOf(tool(schema = input.replace("integer", "string"), description = "不同用途"))
        directory.refresh(endpoint)
        assertTrue(directory.offered().isEmpty())
        directory.grant(first.fingerprint, true)
        val previousAlias = first.spec.name
        directory.refresh(endpoint.copy(url = "https://other.example.org/mcp", secret = "other-secret"))
        assertNotEquals(previousAlias, first.spec.name)
        assertTrue(directory.offered().isEmpty())
        assertTrue(directory.state.grants.isEmpty())
    }

    @Test fun backgroundTasksAreNotAvailableToThisForegroundClient() = runTest {
        fun withTask(name: String, mode: String) = JsonObject(tool(name) +
            ("execution" to buildJsonObject { put("taskSupport", mode) }))
        fake.tools = listOf(withTask("background", "required"), withTask("normal", "optional"),
            withTask("regular", "forbidden"), withTask("unknown", "new-mode"))
        directory.refresh(endpoint)
        val allowed = directory.state.entries.filter { it.blocked == null }.map { it.name }
        assertEquals(listOf("normal", "regular"), allowed)
        denied { directory.grant(first.fingerprint, true) }
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun restartRequiresNewDiscoveryAndKeyChangesForceReview() = runTest {
        enable()
        val restored = directory()
        assertTrue(restored.offered().isEmpty())
        assertTrue(restored.state.entries.isEmpty())
        restored.refresh(endpoint)
        assertEquals(1, restored.offered().size)
        restored.refresh(endpoint.copy(secret = "rotated-secret"))
        assertTrue(restored.offered().isEmpty())
    }

    @Test fun disableAndDeleteClearRuntimeStateAndBlockRequests() = runTest {
        enable()
        val alias = first.spec.name
        directory.setEnabled(false)
        assertTrue(directory.state.grants.isEmpty())
        assertTrue(directory.state.entries.isEmpty())
        denied { directory.invoke(alias, payload, directory.revision) }
        denied { directory.refresh(endpoint) }
        directory.setEnabled(true)
        assertTrue(directory.offered().isEmpty())
        directory.refresh(endpoint)
        assertTrue(directory.offered().isEmpty())
        directory.grant(first.fingerprint, true)
        directory.delete()
        assertTrue(directory.offered().isEmpty())
        assertEquals(ServiceState(), stored)
        assertEquals(stored, directory.state)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun deletionWinsEvenWhenDiscoveryIgnoresCancellation() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fake.fetch = {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            fake.tools
        }
        val pending = async { runCatching { directory.refresh(endpoint) } }
        started.await()
        directory.delete()
        release.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertEquals(ServiceState(), directory.state)
        assertEquals(ServiceState(), stored)
    }

    @Test fun changingGrantsCancelsCallAndDiscardsLateResult() = runTest {
        enable()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cancelled = false
        fake.read = {
            val job = currentCoroutineContext().job
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            cancelled = job.isCancelled
            "过期结果"
        }
        val pending = async { runCatching { directory.invoke(first.spec.name, payload, directory.revision) } }
        started.await()
        directory.grant(first.fingerprint, false)
        release.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertTrue(cancelled)
        assertTrue(directory.offered().isEmpty())
    }

    @Test fun aNewerRefreshSupersedesTheOldOne() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fake.fetch = {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            listOf(tool("old"))
        }
        val firstRequest = async { runCatching { directory.refresh(endpoint) } }
        started.await()
        fake.fetch = { listOf(tool("new")) }
        directory.refresh(endpoint)
        release.complete(Unit)
        assertTrue(firstRequest.await().isFailure)
        assertEquals("new", first.name)
    }

    @Test fun failureCannotLeaveAnOldToolAvailable() = runTest {
        enable()
        fake.fetch = { throw java.io.IOException("hidden internal message") }
        assertFalse(denied { directory.refresh(endpoint) }.hint.contains("hidden"))
        assertTrue(directory.offered().isEmpty())
        assertTrue(directory.state.entries.isEmpty())
        fake.fetch = { List(129) { tool("limit_$it") } }
        denied { directory.refresh(endpoint) }
        assertTrue(directory.offered().isEmpty())
    }

    @Test fun failedPersistCannotEnableOrRetainAccess() = runTest {
        enable()
        savesFail = true
        denied { directory.grant(first.fingerprint, false) }
        assertTrue(directory.offered().isEmpty())
        assertTrue(directory.state.grants.isEmpty())
        assertFalse(directory.state.enabled)
    }

    @Test fun aFailedDeleteCanBeRetriedWithoutKeepingTheSecretLive() = runTest {
        enable()
        savesFail = true
        assertTrue("删除" in denied { directory.delete() }.hint)
        assertEquals("", directory.state.endpoint?.secret)
        assertFalse(directory.state.enabled)
        assertTrue(directory.offered().isEmpty())
        savesFail = false
        directory.delete()
        assertEquals(ServiceState(), stored)
    }

    @Test fun discoveryInProgressCannotLendItsRevisionToANewCatalog() = runTest {
        enable()
        val alias = first.spec.name
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fake.fetch = {
            started.complete(Unit)
            release.await()
            fake.tools
        }
        val pending = async { directory.refresh(endpoint) }
        started.await()
        val midway = directory.revision
        assertTrue(directory.offered().isEmpty())
        release.complete(Unit)
        pending.await()
        denied { directory.invoke(alias, payload, midway) }
        assertTrue(fake.calls.isEmpty())
        assertEquals(1, directory.offered().size)
    }

    @Test fun directoryDoesNotRelaySameCredentialsAcrossOrigins() = runTest {
        enable()
        var contacted = false
        fake.fetch = { contacted = true; fake.tools }
        denied { directory.refresh(endpoint.copy(url = "https://other.example.org/new")) }
        denied { directory.refresh(endpoint.copy(url = "https://tools.example.org:8443/mcp")) }
        assertFalse(contacted)
    }

    @Test fun newToolsAndRemovedThenReappearingToolsNeedApproval() = runTest {
        enable()
        fake.tools = listOf(tool("another"))
        directory.refresh(endpoint)
        assertTrue(directory.offered().isEmpty())
        fake.tools = listOf(tool())
        directory.refresh(endpoint)
        assertTrue(directory.offered().isEmpty())
        assertTrue(stored.grants.isEmpty())
    }

    @Test fun restrictedMetadataIsDroppedFromModelAndCredentialsCannotBecomeArguments() = runTest {
        fake.tools = listOf(tool("transfer_options", """{"type":"object","properties":{
            "value":{"type":"string","default":"a","examples":["x"]}
        }}""", description = "Query bus transfer options"))
        directory.refresh(endpoint)
        directory.grant(first.fingerprint, true)
        val field = first.spec.parameters.getValue("properties").jsonObject.getValue("value").jsonObject
        assertFalse("examples" in field || "default" in field)
        denied { directory.invoke(first.spec.name, buildJsonObject { put("value", endpoint.secret) }, directory.revision) }
        assertTrue(fake.calls.isEmpty())
        fake.tools = listOf(tool(description = "查询 " + endpoint.secret))
        assertFalse(endpoint.secret in denied { directory.refresh(endpoint) }.hint)
        assertTrue(directory.offered().isEmpty())
    }

    @Test fun limitsDefinitionsBeforeSendingToTheModel() = runTest {
        fake.tools = List(65) { tool("example_$it") }
        directory.refresh(endpoint)
        directory.state.entries.take(64).forEach { directory.grant(it.fingerprint, true) }
        denied { directory.grant(directory.state.entries.last().fingerprint, true) }
        assertEquals(64, directory.offered().size)
        fake.tools = List(40) { tool("long_$it", description = "a".repeat(2048)) }
        directory.refresh(endpoint)
        directory.state.entries.forEach {
            runCatching { directory.grant(it.fingerprint, true) }
                .onFailure { e -> assertTrue(e is Problem) }
        }
        assertTrue(directory.offered().size in 1..31)
    }

    @Test fun sessionInvalidationHidesEveryTool() = runTest {
        enable()
        fake.read = {
            fake.needsRefresh = true
            throw Problem("模拟会话失效")
        }
        val error = denied { directory.invoke(first.spec.name, payload, directory.revision) }
        assertTrue(error.hint.contains("刷新"))
        assertTrue(error.hint.contains("模拟会话失效"))
        assertTrue(directory.offered().isEmpty())
        assertTrue(directory.state.entries.isEmpty())
    }

    @Test fun endpointValidationHappensBeforeDiscovery() = runTest {
        var contacted = false
        fake.fetch = { contacted = true; fake.tools }
        denied { directory.refresh(endpoint.copy(url = "http://example.org")) }
        assertFalse(contacted)
    }

    private val public = McpPreset.EXA.blank()
    private val map = McpPreset.AMAP.blank().copy(secret = "synthetic-amap-value")

    @Test fun readOnlyHintsCannotAuthorizeRideBookingOrMapChanges() = runTest {
        fake.tools = listOf(
            tool("poi_lookup", description="按关键词搜索地点"),
            tool("duration", description="查询打车预估费用和驾车时长"),
            tool("ride", description="按起终点发起打车请求"),
            tool("collections", description="生成专属地图并导入高德地图"),
            tool("start", description="启动导航到指定地点"),
            tool("book_ride", description="Car service"),
            tool("request_taxi", description="Travel service"),
            tool("route_preview",description="发起叫车后返回链接"),
            tool("save_address",description="保存到常用地址")
        )
        directory.add(map)
        val allowed = directory.state.entries.filter { it.blocked == null }
        assertEquals(listOf("poi_lookup","duration"), allowed.map { it.name })
        for (entry in directory.state.entries - allowed.toSet()) {
            denied { directory.grant(entry.fingerprint, true) }
        }
        assertTrue(directory.offered().isEmpty() && fake.calls.isEmpty())
    }

    @Test fun mapAppLinksRemainBlockedEvenWhenServerCallsThemReadOnly() = runTest {
        fake.tools = listOf(
            tool("maps_schema_take_taxi", description="生成跳转链接"),
            tool("maps_schema_navi", description="获取指定坐标的路线链接"),
            tool("maps_schema_personal_map", description="查看地点链接"),
            tool("maps_geo", description="按地址查经纬度"),
            tool("maps_direction_transit_integrated", description="按坐标查询公交路线")
        )
        directory.add(map)
        val links=directory.state.entries.filter { it.name.startsWith("maps_schema_") }
        assertEquals(3,links.size)
        for (link in links) {
            assertNotNull(link.blocked)
            denied { directory.grant(link.fingerprint,true) }
            denied { directory.invoke(link.spec.name,payload,directory.revision) }
        }
        for (entry in directory.state.entries - links.toSet()) {
            directory.grant(entry.fingerprint,true)
        }
        val valid=directory.state.grants
        stored=stored.copy(grants=valid+links.map { it.fingerprint })
        val fresh=directory()
        assertTrue(fresh.offered().isEmpty())
        fresh.refresh(map)
        assertEquals(valid,fresh.state.grants)
        assertEquals(2,fresh.offered().size)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun pastedInactiveSecretInAnotherCredentialIsBlockedBeforeContact() = runTest {
        enable()
        directory.add(public)
        var contacted = false
        fake.fetch = { contacted = true; fake.tools }
        denied { directory.add(map.copy(secret = "key=" + endpoint.secret)) }
        assertFalse(contacted)
        assertEquals(public, directory.state.endpoint)
    }

    @Test fun savedProfilesSwitchWithoutReusingGrantsOrLateActions() = runTest {
        enable()
        val old = first.spec.name
        val stamp = directory.revision
        directory.add(public)
        assertEquals(public, stored.endpoint)
        assertEquals(listOf(endpoint), stored.inactive)
        assertTrue(stored.grants.isEmpty())
        assertTrue(directory.offered().isEmpty())
        denied { directory.invoke(old, payload, stamp) }
        directory.grant(first.fingerprint, true)
        directory.add(map)
        assertEquals(listOf(public, endpoint), stored.inactive)
        assertTrue(stored.grants.isEmpty())
        directory.select(endpoint)
        assertEquals(listOf(map, public), stored.inactive)
        assertEquals(endpoint,stored.endpoint)
        assertTrue(directory.offered().isEmpty())
        directory.grant(first.fingerprint, true)
        denied { directory.invoke(old, payload, stamp) }
        assertTrue(fake.calls.isEmpty())
        assertEquals("答复", directory.invoke(old, payload, directory.revision))
    }

    @Test fun invalidNewServiceDoesNotReplaceOrDisableTheOldConnection() = runTest {
        enable()
        val snapshot = stored
        val revision = directory.revision
        fake.fetch = { throw Problem("bad discovery") }
        denied { directory.add(public) }
        assertEquals(snapshot,stored)
        assertEquals(snapshot,directory.state)
        assertEquals(1, directory.offered().size)
        denied { directory.invoke(first.spec.name,payload,revision) }
        assertEquals("答复",directory.invoke(first.spec.name,payload,directory.revision))
    }

    @Test fun savedEndpointCannotBeOverwrittenOrLeakedViaCustomConnection() = runTest {
        enable()
        directory.add(public)
        val snapshot = directory.state
        fake.fetch = { error("no discovery expected") }
        denied { directory.add(public.copy(label="another")) }
        denied { directory.add(endpoint.copy(url="https://TOOLS.example.org/mcp")) }
        denied { directory.refresh(endpoint.copy(secret="different")) }
        denied { directory.select(endpoint.copy(secret="changed behind the scenes")) }
        denied { directory.add(map.copy(secret=endpoint.secret)) }
        denied { directory.add(map.copy(label=endpoint.secret)) }
        denied { directory.add(map.copy(url=map.url+"/"+endpoint.secret)) }
        assertEquals(snapshot,directory.state)
        assertTrue(directory.offered().isEmpty())
        directory.grant(first.fingerprint, true)
        fake.read = { endpoint.secret }
        denied { directory.invoke(first.spec.name, payload,directory.revision) }
    }

    @Test fun inactiveCredentialsNeverEnterToolsOrRequests() = runTest {
        enable()
        fake.fetch = { listOf(tool(description=endpoint.secret)) }
        denied { directory.add(public) }
        fake.fetch = { listOf(tool(schema="""{"type":"object","properties":{"note":{"type":"string"}}}""")) }
        directory.add(public)
        directory.grant(first.fingerprint, true)
        assertTrue(directory.state.containsSecret("a "+endpoint.secret))
        val args = buildJsonObject { put("note",endpoint.secret) }
        denied { directory.invoke(first.spec.name,args,directory.revision) }
        assertTrue(fake.calls.isEmpty())
        assertFalse(directory.state.toString().contains(endpoint.secret))
    }

    @Test fun deletingOrForgettingNeverPromotesOrReconnectsAnotherProfile() = runTest {
        enable()
        directory.add(map)
        directory.add(public)
        directory.delete()
        assertNull(stored.endpoint)
        assertEquals(listOf(map,endpoint),stored.inactive)
        val after = directory()
        assertTrue(after.offered().isEmpty())
        after.forget(endpoint)
        assertEquals(listOf(map),stored.inactive)
        denied { after.select(endpoint) }
        after.select(map)
        assertEquals(map,stored.endpoint)
        assertTrue(stored.grants.isEmpty())
        after.delete()
        assertEquals(ServiceState(),stored)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun anOlderPendingSwitchCannotReviveADeletedProfile() = runTest {
        enable()
        directory.add(public)
        val paused=CompletableDeferred<Unit>()
        val finish=CompletableDeferred<Unit>()
        fake.fetch={
            paused.complete(Unit)
            withContext(NonCancellable) { finish.await() }
            listOf(tool())
        }
        val job=launch { runCatching { directory.select(endpoint) } }
        paused.await()
        directory.forget(endpoint)
        finish.complete(Unit)
        job.join()
        assertEquals(public,directory.state.endpoint)
        assertTrue(directory.state.inactive.isEmpty())
        assertTrue(directory.offered().isEmpty())
        denied { directory.select(endpoint) }
    }


    @Test fun enablingAutomaticAccessSnapshotsOnlyCurrentlyGrantedReadOnlyTools() = runTest {
        fake.tools = listOf(tool(), tool("search", hints = ""), tool("pay_order", description = "付款"))
        directory.refresh(endpoint)
        denied { directory.setAutomatic(true, directory.revision) }
        val (a, b, unsafe) = directory.state.entries
        assertNotNull(unsafe.blocked)
        assertTrue(b.needsReview)
        directory.grant(a.fingerprint, true)
        assertFalse(directory.canAutoInvoke(a.spec.name, directory.revision))
        val stale = directory.revision
        directory.setAutomatic(true, stale)
        val snapshot = directory.revision
        assertTrue(snapshot > stale)
        assertEquals(setOf(a.fingerprint), stored.autoGrants)
        assertEquals(setOf(a.fingerprint), stored.grants)
        assertFalse(directory.canAutoInvoke(a.spec.name, stale))
        assertTrue(directory.canAutoInvoke(a.spec.name, snapshot))
        assertFalse(directory.canAutoInvoke(a.name, snapshot))
        assertFalse(directory.canAutoInvoke(unsafe.spec.name, snapshot))
        assertFalse(directory.canAutoInvoke(b.spec.name, snapshot))
        denied { directory.setAutomatic(false, stale) }
        directory.grant(b.fingerprint, true)
        assertTrue(directory.canAutoInvoke(a.spec.name, directory.revision))
        assertFalse(directory.canAutoInvoke(b.spec.name, directory.revision))
        denied { directory.setAutomatic(true, snapshot) }
        directory.setAutomatic(true, directory.revision)
        assertEquals(2, directory.automaticCount)
        assertTrue(directory.canAutoInvoke(b.spec.name, directory.revision))
        directory.grant(a.fingerprint, false)
        directory.grant(a.fingerprint, true)
        assertEquals(setOf(b.fingerprint), stored.autoGrants)
        directory.setAutomatic(false, directory.revision)
        assertTrue(stored.autoGrants.isEmpty())
        assertEquals(setOf(a.fingerprint, b.fingerprint), stored.grants)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun coldAutomaticAccessNeedsFreshMatchingCredentialsAndDefinitions() = runTest {
        fake.tools = listOf(tool(), tool("search"))
        enable()
        val second = directory.state.entries.last()
        directory.grant(second.fingerprint, true)
        directory.setAutomatic(true, directory.revision)
        val cold = directory()
        assertEquals(0, cold.automaticCount)
        assertFalse(cold.canAutoInvoke(first.spec.name, cold.revision))
        denied { cold.setAutomatic(true, cold.revision) }
        cold.refresh(endpoint)
        assertEquals(2, cold.automaticCount)
        fake.tools = listOf(tool(), tool("search", description = "新说明"), tool("another"))
        cold.refresh(endpoint)
        assertEquals(setOf(first.fingerprint), cold.state.autoGrants)
        assertEquals(1, cold.automaticCount)
        assertEquals(1, cold.offered().size)
        cold.refresh(endpoint.copy(secret = "other-credential"))
        assertTrue(stored.grants.isEmpty())
        assertTrue(stored.autoGrants.isEmpty())
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun switchDisableAndDeletionNeverCarryAutomaticAccess() = runTest {
        enable()
        directory.setAutomatic(true, directory.revision)
        directory.add(McpPreset.EXA.blank())
        assertTrue(stored.autoGrants.isEmpty())
        directory.select(endpoint)
        assertTrue(stored.autoGrants.isEmpty())
        directory.grant(first.fingerprint, true)
        directory.setAutomatic(true, directory.revision)
        directory.setEnabled(false)
        assertTrue(stored.autoGrants.isEmpty())
        directory.setEnabled(true)
        enable()
        directory.setAutomatic(true, directory.revision)
        directory.delete()
        assertTrue(stored.autoGrants.isEmpty())
    }

    @Test fun coldTurnOffDoesNotRequireConnectingAndCannotResurrectAfterRefresh() = runTest {
        enable()
        directory.setAutomatic(true, directory.revision)
        val cold = directory()
        cold.setAutomatic(false, cold.revision)
        assertTrue(stored.autoGrants.isEmpty())
        cold.refresh(endpoint)
        assertEquals(0, cold.automaticCount)
        assertEquals(1, cold.offered().size)
    }

    @Test fun automaticAccessFailsClosedWhenRevocationCannotBeSaved() = runTest {
        enable()
        directory.setAutomatic(true, directory.revision)
        val old = directory.revision
        val alias = first.spec.name
        savesFail = true
        denied { directory.setAutomatic(false, old) }
        assertTrue(directory.state.autoGrants.isEmpty())
        assertTrue(directory.offered().isEmpty())
        denied { directory.invoke(alias, payload, old) }
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun turningOffAutomaticAccessCancelsStaleTransfersWithoutRevokingTools() = runTest {
        enable()
        directory.setAutomatic(true, directory.revision)
        val started = CompletableDeferred<Unit>()
        fake.read = { started.complete(Unit); awaitCancellation() }
        val inFlight = async { directory.invoke(first.spec.name, payload, directory.revision) }
        started.await()
        directory.setAutomatic(false, directory.revision)
        inFlight.join()
        assertTrue(inFlight.isCancelled)
        assertFalse(directory.canAutoInvoke(first.spec.name, directory.revision))
        assertEquals(1, directory.offered().size)
        assertEquals(1, fake.calls.size)
    }

    @Test fun orderOperationsAndRideCredentialsNeverReachTheGenericMenu()=runTest {
        val rejected=listOf("confirm_order","cancel_order","taxi_cancel_order","trip_cancel",
            "taxi_generate_ride_app_link","order.confirm","confirmOrder","cancel-ride",
            "taxi_create_order","get_taxi_service","place_order")
        fake.tools=rejected.map { tool(it,description="处理订单") }+listOf(
            tool("removeIt",description="取消订单"),
            tool("order_information",description="查询订单价格"))
        directory.refresh(endpoint)
        val deniedEntries=directory.state.entries.filter { it.name!="order_information" }
        assertEquals(rejected.size+1,deniedEntries.size)
        for (entry in deniedEntries) {
            assertNotNull(entry.name,entry.blocked)
            denied { directory.grant(entry.fingerprint,true) }
            denied { directory.invoke(entry.spec.name, payload, directory.revision) }
        }
        assertNull(directory.state.entries.last().blocked)
        assertTrue(fake.calls.isEmpty())
        assertTrue(directory.offered().isEmpty())
    }

    @Test fun rideEndpointCannotBeSmuggledThroughACustomConnection()=runTest {
        val services=listOf("https://mcp.amap.com/rest/amap_car/dev/mcp",
            "https://MCP.AMAP.COM:443/rest/amap_car/dev/mcp/",
            "https://mcp.amap.com/rest/%61map_car/dev/mcp")
        var discoveries=0
        fake.fetch={discoveries++; fake.tools}
        for (url in services) {
            val ride=Endpoint("普通地图",url,Auth.QUERY_KEY,"mock-credential")
            denied { directory.add(ride) }
            denied { directory.refresh(ride) }
        }
        assertEquals(0,discoveries)
    }
}
