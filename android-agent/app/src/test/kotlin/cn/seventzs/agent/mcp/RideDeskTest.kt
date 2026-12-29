package cn.seventzs.agent.mcp

import cn.seventzs.agent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RideDeskTest {
    private var saved=ServiceState()
    private var failSave=false
    private var probes=0
    private var offers=listOf(rideTool(),rideTool(name="confirm_order"),rideTool(name="cancel_order"))
    private var calls=mutableListOf<Pair<String,JsonObject>>()
    private val map=McpPreset.AMAP.blank().copy(secret="fixture-map-credential")
    private val mapper=ServiceState(map,true,setOf("map"),autoGrants=setOf("map"))
    private var respond:suspend ()->String={planResult}
    private var invalid=false
    private val api=object:McpClient {
        override val needsRefresh get()=invalid
        override suspend fun discover():List<JsonObject> { probes++;return offers }
        override suspend fun call(name:String,arguments:JsonObject):String {
            calls+=name to arguments
            return respond()
        }
    }
    private fun desk(scope:CoroutineScope)=RideDesk(scope,{saved},{if (failSave) error("storage") else saved=it},
        {endpoint->check(endpoint==rideEndpoint);api},
        {text->mapper.containsSecret(text) || "test-model-key" in text})
    @Test fun quoteDoesNotReplaceAMapSessionOrSendASecondRequest()=runTest {
        val d=desk(this)
        d.open(sampleRide)
        d.connect(rideSecret)
        advanceUntilIdle()
        assertTrue(d.connected)
        assertEquals(1,probes)
        assertTrue(calls.isEmpty())
        assertFalse(d.automatic)
        d.request()
        d.request()
        advanceUntilIdle()
        assertEquals(1,calls.size)
        assertEquals(RIDE_TOOL,calls.single().first)
        assertEquals("北邮西门",calls.first().second["origin"]!!.jsonPrimitive.content)
        assertEquals("特惠",(d.result as RideOutcome.Prices).items.first().name)
        assertTrue(mapper.enabled)
        assertEquals(setOf("map"),mapper.autoGrants)
        assertFalse(saved.toString().contains("private-plan-id"))
        d.close()
        assertNull(d.result)
    }
    @Test fun restartNeedsFreshDiscoveryAndAutomaticGrantTracksDefinition()=runTest {
        val d=desk(this)
        d.open(sampleRide)
        d.connect(rideSecret)
        advanceUntilIdle()
        d.setAutomatic(true)
        assertTrue(d.automatic)
        d.close()
        d.open(sampleRide,fromChat=true)
        advanceUntilIdle()
        assertEquals(1,calls.size)
        d.close()
        val cold=desk(this)
        cold.open(sampleRide,fromChat=true)
        advanceUntilIdle()
        assertEquals(1,probes)
        assertFalse(cold.connected)
        cold.connect("")
        advanceUntilIdle()
        assertTrue(cold.automatic)
        assertEquals(1,calls.size)
        offers=listOf(rideTool("新的行前规划"))
        cold.connect("")
        advanceUntilIdle()
        assertFalse(cold.automatic)
        assertEquals(1,calls.size)
    }
    @Test fun noStoredCredentialOrPrivateResultCanCrossProviders()=runTest {
        val d=desk(this)
        d.open(sampleRide)
        for(secret in listOf(map.secret,"test-model-key","https://site.invalid?key=abc","")) {
            d.connect(secret)
            advanceUntilIdle()
            assertFalse(d.connected)
        }
        assertEquals(0,probes)
        d.connect(rideSecret)
        advanceUntilIdle()
        assertTrue(d.containsSecret("Hi "+rideSecret))
        for(value in listOf(rideSecret,map.secret,"test-model-key")) {
            d.edit(sampleRide.copy(origin=value))
            d.request()
            advanceUntilIdle()
        }
        assertTrue(calls.isEmpty())
        d.edit(sampleRide)
        respond={planResult.replace("private-plan-id",map.secret)}
        d.request()
        advanceUntilIdle()
        assertNull(d.result)
        assertTrue(d.error.isNotBlank())
        assertFalse(d.error.contains(map.secret))
    }
    @Test fun staleResponseCannotSurviveBackOrDeletionAndStorageFailureLocksAccess()=runTest {
        val d=desk(this)
        d.open(sampleRide);d.connect(rideSecret);advanceUntilIdle()
        respond={ delay(500);planResult }
        d.request();runCurrent()
        assertTrue(d.busy)
        d.close();advanceUntilIdle()
        assertFalse(d.busy)
        assertNull(d.result)
        d.open(sampleRide)
        d.request();runCurrent()
        d.delete()
        advanceUntilIdle()
        assertEquals(ServiceState(),saved)
        assertNull(d.result)
        assertFalse(d.connected)
        failSave=true
        d.connect(rideSecret)
        advanceUntilIdle()
        assertFalse(d.connected)
        assertFalse(d.automatic)
    }
    @Test fun noBlindRetriesIfServerHasOnlyOrdersOrFails()=runTest {
        val d=desk(this)
        d.open(sampleRide)
        offers=listOf(rideTool(name="confirm_order"))
        d.connect(rideSecret);advanceUntilIdle()
        assertFalse(d.connected)
        assertEquals(ServiceState(),saved)
        offers=listOf(rideTool())
        d.connect(rideSecret);advanceUntilIdle()
        respond={invalid=true;throw Problem("服务已失效")}
        d.request();advanceUntilIdle()
        assertFalse(d.connected)
        assertNull(d.result)
        assertEquals(1,calls.size)
        assertEquals(2,probes)
    }
}
