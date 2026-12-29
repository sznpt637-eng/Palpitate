package cn.seventzs.agent.mcp

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cn.seventzs.agent.Problem
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** An atomic encrypted record for the active MCP profile plus unprivileged saved profiles.
 * A v0.5.0 record has just the active fields. Never persist a session, draft or tool result. */
class CapabilityVault internal constructor(
    private val prefs: SharedPreferences,
    private val getKey: () -> SecretKey,
    private val eraseKey: () -> Unit
) {
    constructor(context: Context) : this(context, "mcp_private", ALIAS)

    private constructor(context: Context, file: String, alias: String) : this(
        context.getSharedPreferences(file, Context.MODE_PRIVATE),
        { deviceKey(alias) }, { store().deleteEntry(alias) }
    )

    internal companion object {
        // Deleting a ride credential must not erase a user’s map session or its encryption key.
        fun forRides(context: Context) = CapabilityVault(context, "ride_private", "agent.ride.v1")
        const val ALIAS = "agent.mcp.v1"
        const val RECORD = "connection"
        const val IV_BYTES = 12
        const val CIPHER = "AES/GCM/NoPadding"

        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        private fun deviceKey(alias: String): SecretKey {
            (store().getKey(alias, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
        }
    }

    private fun pack(endpoint: Endpoint): JSONObject {
        check(endpointError(endpoint) == null)
        return JSONObject().put("label", endpoint.label).put("url", endpoint.url)
            .put("auth", endpoint.auth.name).put("secret", endpoint.secret)
    }

    private fun unpack(record: JSONObject): Endpoint = Endpoint(record.getString("label"),
        record.getString("url"), Auth.valueOf(record.getString("auth")), record.getString("secret"))
        .also { check(endpointError(it) == null) }

    fun read(): ServiceState {
        try {
            val encoded = prefs.getString(RECORD, null) ?: return ServiceState()
            val data = Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(128, data, 0, IV_BYTES))
            val plain = cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES)
            val record = JSONObject(plain.toString(Charsets.UTF_8))
            val inactive = if (record.has("inactive")) {
                val endpoints = record.getJSONArray("inactive")
                List(endpoints.length()) { unpack(endpoints.getJSONObject(it)) }
            } else emptyList()
            val endpoint = if (record.has("url")) unpack(record) else null
            val keys = record.getJSONArray("grants")
            val enabled = endpoint != null && record.getBoolean("enabled")
            val grants = if (enabled) (0 until keys.length()).map { keys.getString(it) }.toSet() else emptySet()
            // No field in v0.5.8 and earlier. A malformed optional field cannot grant automatic calls.
            val automatic = record.optJSONArray("autoGrants")?.let { array ->
                if (array.length() > 64) return@let emptySet()
                val selected = (0 until array.length()).map { array.opt(it) as? String ?: return@let emptySet() }
                selected.intersect(grants)
            }.orEmpty()
            return ServiceState(endpoint, enabled, grants = grants, autoGrants = automatic,
                refreshed = if (endpoint != null) record.getLong("refreshed") else 0L,
                inactive = inactive)
        } catch (_: Exception) {
            throw Problem("无法读取能力配置，请重新连接并核对授权。")
        }
    }

    // KTX edit returns Unit. Revocation must observe a failed synchronous commit.
    private fun persist(editor: SharedPreferences.Editor) = check(editor.commit())

    fun save(value: ServiceState) {
        try {
            val endpoint = value.endpoint
            if (endpoint == null && value.inactive.isEmpty()) {
                // If storage fails, still invalidate any ciphertext left on disk.
                try {
                    persist(prefs.edit().clear())
                } finally {
                    eraseKey()
                }
                return
            }
            val record = endpoint?.let(::pack) ?: JSONObject()
            if (value.inactive.isNotEmpty()) {
                record.put("inactive", JSONArray().also { list -> value.inactive.forEach { list.put(pack(it)) } })
            }
            val enabled = endpoint != null && value.enabled
            val automatic = if (enabled) value.autoGrants.intersect(value.grants) else emptySet()
            if (automatic.isNotEmpty()) record.put("autoGrants", JSONArray(automatic.toList()))
            val plain = record.put("enabled", enabled)
                .put("grants", JSONArray(if (enabled) value.grants.toList() else emptyList<String>()))
                .put("refreshed", value.refreshed).toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, getKey())
            check(cipher.iv.size == IV_BYTES)
            val encrypted = Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
            try {
                persist(prefs.edit().putString(RECORD, encrypted))
            } catch (failure: Exception) {
                // On a failed revocation the old record on disk may still contain grants.
                eraseKey()
                throw failure
            }
        } catch (_: Exception) {
            throw Problem("无法保存能力配置，请检查设备密钥存储后重试。")
        }
    }
}
