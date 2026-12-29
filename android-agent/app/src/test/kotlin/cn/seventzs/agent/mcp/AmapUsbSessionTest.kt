package cn.seventzs.agent.mcp

import java.security.KeyFactory
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import org.junit.Assert.*
import org.junit.Test

class AmapUsbSessionTest {
    private val dummy = "0b".repeat(16)
    private fun packet(pub: String, text: String): String {
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getUrlDecoder().decode(pub)))
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.doFinal(text.toByteArray()))
    }

    @Test fun acceptsOnlyOnceAndNeverDisplaysTheKey() {
        val session = AmapUsbSession.create { 1000L }
        val request = packet(requireNotNull(session.offer()), "amap-web-v1:" + dummy)
        assertFalse(request.contains(dummy))
        assertEquals(dummy,session.receive(request))
        assertNull(session.offer())
        assertNull(session.receive(request))
        assertFalse(session.toString().contains(dummy))
    }

    @Test fun expiredScreenAndRepeatedOrWrongPacketsAreRefused() {
        val session = AmapUsbSession.create { 1000L }
        val valid = packet(requireNotNull(session.offer()), "amap-web-v1:" + dummy)
        session.close()
        assertNull(session.offer())
        assertNull(session.receive(valid))
        val other = AmapUsbSession.create { 1000L }
        assertNull(other.receive(valid))
        assertNull(other.offer())
        val malformed = AmapUsbSession.create { 1000L }
        assertNull(malformed.receive("x".repeat(2048)))
        assertNull(malformed.offer())
    }

    @Test fun nonAmapPayloadCannotBeUsedAsAnAmapKey() {
        val wrong = AmapUsbSession.create { 1000L }
        assertNull(wrong.receive(packet(requireNotNull(wrong.offer()), "model-v1:" + dummy)))
        val extra = AmapUsbSession.create { 1000L }
        assertNull(extra.receive(packet(requireNotNull(extra.offer()), "amap-web-v1:key=" + dummy)))
        val invalid = AmapUsbSession.create { 1000L }
        assertNull(invalid.receive(packet(requireNotNull(invalid.offer()), "amap-web-v1:" + "x".repeat(32))))
    }

    @Test fun timeoutCheckedAtReceiptEvenBeforeUiTimerRuns() {
        var tick = 1000L
        val session = AmapUsbSession.create { tick }
        val valid = packet(requireNotNull(session.offer()), "amap-web-v1:" + dummy)
        tick += 120_000L
        assertNull(session.receive(valid))
        assertNull(session.offer())
    }
}
