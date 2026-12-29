package cn.seventzs.agent.mcp

import android.os.SystemClock
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** In-memory, single-use envelope for one Amap Web key. No file, logging or network access. */
internal class AmapUsbSession private constructor(
    private var pair: KeyPair?, private val clock: () -> Long, private val started: Long
) : AutoCloseable {
    companion object {
        const val TTL = 120_000L
        private const val PREFIX = "amap-web-v1:"
        fun create(clock: () -> Long = SystemClock::elapsedRealtime): AmapUsbSession {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            return AmapUsbSession(pair,clock,clock())
        }
    }

    private fun active(): KeyPair? {
        if (clock() - started !in 0L until TTL) close()
        return pair
    }

    @Synchronized
    fun offer(): String? = active()?.public?.encoded?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    @Synchronized
    fun receive(encoded: String): String? {
        val key = active()?.private ?: return null
        close()
        if (encoded.length != 342) return null
        return try {
            val spec = OAEPParameterSpec("SHA-256","MGF1",MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
            val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            val bytes = cipher.doFinal(Base64.getUrlDecoder().decode(encoded))
            try {
                if (bytes.size != PREFIX.length + 32 || PREFIX.indices.any { bytes[it].toInt() != PREFIX[it].code })
                    return null
                for (i in PREFIX.length until bytes.size) {
                    val c = bytes[i].toInt().toChar()
                    if (c !in '0'..'9' && c !in 'A'..'F' && c !in 'a'..'f') return null
                }
                String(bytes, PREFIX.length, 32, Charsets.US_ASCII)
            } finally { bytes.fill(0) }
        } catch (_: Exception) { null }
    }

    @Synchronized
    override fun close() { pair = null }
}
