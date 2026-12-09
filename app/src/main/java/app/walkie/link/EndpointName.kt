package app.walkie.link

/**
 * Name advertised over Nearby before any authentication: "1|<shortId>|<nickname>".
 * Untrusted: only used for display and to recognise a previously verified peer,
 * whose full identity is then re-verified by the signed handshake.
 */
data class EndpointName(val shortId: String, val nickname: String) {
    fun encode(): String = "$FORMAT|$shortId|$nickname"

    companion object {
        private const val FORMAT = "1"
        private val SHORT_ID = Regex("^[0-9a-f]{8}$")

        fun decode(raw: String): EndpointName? {
            val parts = raw.split('|', limit = 3)
            if (parts.size != 3 || parts[0] != FORMAT || !SHORT_ID.matches(parts[1])) return null
            if (parts[2].isBlank()) return null
            return EndpointName(parts[1], parts[2])
        }
    }
}
