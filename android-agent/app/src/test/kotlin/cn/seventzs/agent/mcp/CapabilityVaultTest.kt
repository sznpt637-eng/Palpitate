package cn.seventzs.agent.mcp

import android.content.Context
import android.content.SharedPreferences
import cn.seventzs.agent.Problem
import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CapabilityVaultTest {
    private val endpoint = Endpoint("测试服务", "https://private.example.org/mcp",
        Auth.QUERY_KEY, "test-only-credential")
    private val state = ServiceState(endpoint, enabled = true, grants = setOf("fp-a", "fp-b"),
        entries = listOf(Entry("private_tool", ToolSpec("alias", "test", JsonObject(emptyMap())), "fp-a")),
        refreshed = 1746011000000)
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("vault-test", Context.MODE_PRIVATE)
    private fun newKey() = KeyGenerator.getInstance("AES").generateKey()

    @Test fun savesOnlyEncryptedConfigAndRequiresLiveDiscoveryAfterRestart() {
        val key = newKey()
        var erasures = 0
        val vault = CapabilityVault(prefs, { key }, { erasures++ })
        assertEquals(ServiceState(), vault.read())
        vault.save(state)
        val first = prefs.all.values.single() as String
        for (plain in listOf(endpoint.url, endpoint.secret, endpoint.label, "fp-a", "private_tool")) {
            assertFalse(first.contains(plain))
        }
        vault.save(state)
        assertNotEquals(first, prefs.all.values.single())
        val restored = CapabilityVault(prefs, { key }, {}).read()
        assertEquals(state.copy(entries = emptyList()), restored)
        assertFalse(restored.toString().contains(endpoint.secret))
        vault.save(ServiceState())
        assertEquals(1, erasures)
        assertTrue(prefs.all.isEmpty())
        assertEquals(ServiceState(), vault.read())
    }

    @Test fun wrongKeyAndCorruptionNeverRestoreGrantsOrLeakCredentials() {
        val key = newKey()
        val vault = CapabilityVault(prefs, { key }, {})
        vault.save(state)
        val error = assertThrows(Problem::class.java) { CapabilityVault(prefs, ::newKey, {}).read() }
        assertFalse(error.hint.contains(endpoint.secret))
        val field = prefs.all.keys.single()
        prefs.edit().putString(field, "truncated").commit()
        assertThrows(Problem::class.java) { vault.read() }
        vault.save(ServiceState())
        assertEquals(ServiceState(), vault.read())
    }

    @Test fun refusesPlaintextFallbackWhenTheKeystoreIsUnavailable() {
        val vault = CapabilityVault(prefs, { error("unexpected " + endpoint.secret) }, {})
        val error = assertThrows(Problem::class.java) { vault.save(state) }
        assertFalse(error.hint.contains(endpoint.secret))
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun disableAndRestartNeverRestoreOldGrants() {
        val key = newKey()
        val vault = CapabilityVault(prefs, { key }, {})
        vault.save(state.copy(enabled = false))
        val disabled = vault.read()
        assertFalse(disabled.enabled)
        assertTrue(disabled.grants.isEmpty())
        assertEquals(endpoint, disabled.endpoint)
    }

    @Test fun deleteInvalidatesCiphertextEvenIfPreferencesCannotBeCleared() {
        var key = newKey()
        val safe = CapabilityVault(prefs, { key }, {})
        safe.save(state)
        val noSpace = object : SharedPreferences by prefs {
            override fun edit() = object : SharedPreferences.Editor by prefs.edit() {
                override fun clear() = this
                override fun commit() = false
            }
        }
        val vault = CapabilityVault(noSpace, { key }, { key = newKey() })
        assertThrows(Problem::class.java) { vault.save(ServiceState()) }
        assertThrows(Problem::class.java) { safe.read() }
    }

    @Test fun failedRevocationCannotRestoreOlderGrantsOnRestart() {
        var key = newKey()
        val saved = CapabilityVault(prefs, { key }, {})
        saved.save(state)
        val failedWrite = object : SharedPreferences by prefs {
            override fun edit() = object : SharedPreferences.Editor by prefs.edit() {
                override fun putString(key: String?, value: String?) = this
                override fun commit() = false
            }
        }
        val revoking = CapabilityVault(failedWrite, { key }, { key = newKey() })
        assertThrows(Problem::class.java) { revoking.save(state.copy(grants = emptySet())) }
        assertThrows(Problem::class.java) { saved.read() }
    }

    @Test fun upgradeFromSingleProfileAndSwitchBackAfterRestart() {
        val key = newKey()
        val vault = CapabilityVault(prefs,{key},{})
        // With no inactive profiles the vault uses exactly the v0.5.0 layout.
        vault.save(state)
        val legacy=vault.read()
        assertTrue(legacy.inactive.isEmpty())
        val switched=ServiceState(McpPreset.EXA.blank(),enabled=true,inactive=listOf(endpoint))
        vault.save(switched)
        val encoded=prefs.all.values.single() as String
        assertTrue(listOf(endpoint.secret,endpoint.url,endpoint.label,McpPreset.EXA.url).none { it in encoded })
        val reloaded=CapabilityVault(prefs,{key},{})
        assertEquals(switched,reloaded.read())
        val remaining=ServiceState(inactive=listOf(endpoint))
        reloaded.save(remaining)
        assertEquals(remaining,vault.read())
        vault.save(ServiceState())
        assertEquals(ServiceState(),reloaded.read())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun inactiveOnlyProfileIsNeverTrustedWithSessionOrGrants() {
        val key=newKey()
        val vault=CapabilityVault(prefs,{key},{})
        vault.save(state.copy(endpoint=null,inactive=listOf(endpoint)))
        val restored=vault.read()
        assertNull(restored.endpoint)
        assertFalse(restored.enabled)
        assertTrue(restored.grants.isEmpty() && restored.entries.isEmpty())
        assertEquals(0L,restored.refreshed)
        assertEquals(endpoint,restored.inactive.single())
    }


    @Test fun automaticSelectionIsEncryptedAndCannotExceedExplicitGrants() {
        val key = newKey()
        val vault = CapabilityVault(prefs, { key }, {})
        vault.save(state)
        assertTrue(vault.read().autoGrants.isEmpty())
        vault.save(state.copy(autoGrants = setOf("fp-b", "not-authorized")))
        assertFalse((prefs.all.values.single() as String).contains("fp-b"))
        val restored = CapabilityVault(prefs, { key }, {}).read()
        assertEquals(setOf("fp-b"), restored.autoGrants)
        assertTrue(restored.entries.isEmpty())
        assertEquals(state.grants, restored.grants)
        vault.save(restored.copy(enabled = false))
        assertTrue(vault.read().autoGrants.isEmpty())
    }
}
