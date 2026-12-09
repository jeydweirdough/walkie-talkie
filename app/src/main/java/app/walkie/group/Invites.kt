package app.walkie.group

import java.net.URLDecoder
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * QR invitation. Carries a temporary invite token — never a group key — plus enough to find
 * the group. The token itself is never sent over the air: joiners send an HMAC proof bound to
 * their own identity and the coordinator's identity, so a recorded proof can't be replayed.
 */
data class InviteCode(val groupId: String, val name: String, val token: String, val expiresAt: Long) {
    fun toUri(): String =
        "walkie://join?v=1&g=$groupId&n=${URLEncoder.encode(name, "UTF-8")}&t=$token&e=$expiresAt"

    companion object {
        fun parse(text: String): InviteCode? {
            if (!text.startsWith("walkie://join?")) return null
            val q = text.substringAfter('?').split('&').mapNotNull {
                val i = it.indexOf('='); if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
            }.toMap()
            if (q["v"] != "1") return null
            val g = q["g"]?.takeIf { it.isHex(32) } ?: return null
            val t = q["t"]?.takeIf { it.isHex(32) } ?: return null
            val e = q["e"]?.toLongOrNull() ?: return null
            val n = runCatching { URLDecoder.decode(q["n"].orEmpty(), "UTF-8") }.getOrDefault("Group").take(24)
            return InviteCode(g, n, t, e)
        }
    }
}

object Invites {
    const val VALIDITY_MS = 12 * 60 * 60 * 1000L

    fun proof(tokenHex: String, groupId: String, joinerId: String, coordinatorId: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(tokenHex.hexToBytes(), "HmacSHA256"))
        return mac.doFinal("walkie-join-v1|$groupId|$joinerId|$coordinatorId".toByteArray()).toHex()
    }

    fun verify(info: GroupInfo, proof: String?, joinerId: String, now: Long): Boolean {
        if (proof == null || now > info.inviteExpiresAt) return false
        val expected = proof(info.inviteToken, info.groupId, joinerId, info.coordinatorId)
        return java.security.MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray())
    }
}

internal fun String.isHex(len: Int) = length == len && all { it in "0123456789abcdef" }
internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
internal fun String.hexToBytes() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
