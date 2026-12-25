package jav.link

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Auth {
    private val random = SecureRandom()
    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun newNonce(): String = b64(ByteArray(24).also(random::nextBytes))

    /** A device's pairing key: 32 random bytes, base64url (43 chars). */
    fun newKey(): String = b64(ByteArray(32).also(random::nextBytes))

    fun newUuid(): String = UUID.randomUUID().toString()

    fun isUuid(s: String) = runCatching { UUID.fromString(s) }.isSuccess && s.length == 36

    /** Proof that the sender of [role] knows [key], bound to both nonces and to this TLS connection. */
    fun mac(key: String, role: String, deviceNonce: String, proxyNonce: String, serverFingerprint: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return b64(m.doFinal("jav-link/$LINK_VERSION|$role|$deviceNonce|$proxyNonce|$serverFingerprint".toByteArray()))
    }

    fun equal(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
