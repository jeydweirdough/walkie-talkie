package app.walkie.link

/**
 * Per-peer connection state machine:
 *
 *   REQUESTING ──► CONFIRM_CODE ──► AWAITING_PEER ──► HANDSHAKING ──► READY
 *        │               │                │                 │            │
 *        └───────────────┴──── failure / reject / timeout / disconnect ──┴──► (removed)
 *
 * A peer is only *reachable* once the signed identity handshake succeeded (READY)
 * and it has been heard from within the liveness window.
 */
enum class PeerPhase { REQUESTING, CONFIRM_CODE, AWAITING_PEER, HANDSHAKING, READY }

/** Discovered but not yet connected. Name/ID are unauthenticated advertisement data. */
data class NearbyEndpoint(val endpointId: String, val shortId: String, val nickname: String)

data class Peer(
    val endpointId: String,
    /** Advertised nickname until verified, then the nickname from the signed handshake. */
    val nickname: String,
    val phase: PeerPhase,
    val outgoing: Boolean,
    /** Nearby authentication code; must match on both screens. */
    val authDigits: String? = null,
    /** Verified device ID (set only in READY). */
    val deviceId: String? = null,
    val responsive: Boolean = false,
    val rttMs: Long? = null,
    val pingsSent: Int = 0,
    val pongsReceived: Int = 0,
    val seqGaps: Int = 0,
) {
    val reachable: Boolean get() = phase == PeerPhase.READY && responsive
}

data class LinkState(
    val advertising: Boolean = false,
    val discovering: Boolean = false,
    val nearby: List<NearbyEndpoint> = emptyList(),
    val peers: List<Peer> = emptyList(),
    /** Nicknames of verified peers we are trying to get back after an unexpected loss. */
    val reconnecting: List<String> = emptyList(),
    val reconnectAttempts: Int = 0,
    val lastError: String? = null,
    /** The last error was a permission/radio problem the setup checklist can fix. */
    val setupNeeded: Boolean = false,
    val log: List<String> = emptyList(),
)

data class LinkConfig(
    val heartbeatMs: Long = 2_000,
    val livenessTimeoutMs: Long = 6_000,
    val handshakeTimeoutMs: Long = 10_000,
    val maxReconnectAttempts: Int = 3,
    val reconnectDelayMs: Long = 3_000,
)
