package jav.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Jav link protocol v1: device (DCM) ⇄ proxy (CAP). One JSON object per line over TLS. See PROTOCOL.md.
 *
 *  hello  → both sides, first: role, uuid, nonce (+ device: name, platform, caps)
 *  auth   → both sides: mac = HMAC-SHA256(key, "jav-link/1|role|deviceNonce|proxyNonce|serverCertFingerprint")
 *  ready  → both sides once the peer's mac checked out
 *  req / res   → proxy asks the device to do something
 *  event  → device tells the proxy something (unsolicited)
 *  ping / pong, error
 */
@Serializable
data class Frame(
    val t: String,
    val v: Int? = null,
    val id: Long? = null,
    val role: String? = null,
    val uuid: String? = null,
    val name: String? = null,
    val platform: String? = null,
    val caps: List<String>? = null,
    val nonce: String? = null,
    val mac: String? = null,
    val action: String? = null,
    val args: JsonObject? = null,
    val ok: Boolean? = null,
    val data: JsonObject? = null,
    val error: String? = null,
)

object Roles {
    const val DEVICE = "device"
    const val PROXY = "proxy"
}

const val LINK_VERSION = 1

val LinkJson = Json {
    encodeDefaults = false
    explicitNulls = false
    ignoreUnknownKeys = true
}
