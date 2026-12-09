package app.walkie.link

/** Diagnostics snapshot of the secure link layer. Never claims reachability it hasn't measured. */
data class LinkState(
    val advertising: Boolean = false,
    val discovering: Boolean = false,
    val peers: List<PeerInfo> = emptyList(),
    val lastError: String? = null,
    val log: List<String> = emptyList(),
)

data class PeerInfo(
    val endpointId: String,
    val nickname: String?,
    val deviceId: String?,
    val ready: Boolean,
    val outgoing: Boolean,
    /** Last measured ping round trip, null until measured. */
    val rttMs: Long?,
    /** Missing heartbeat sequence numbers (lost or late pings). */
    val pingGaps: Int,
)

/** An authenticated peer: [deviceId] is proven by signature over a channel-bound transcript. */
data class LinkPeer(val endpointId: String, val deviceId: String, val nickname: String, val outgoing: Boolean)

data class LinkConfig(
    val heartbeatMs: Long = 2_000,
    val livenessTimeoutMs: Long = 8_000,
    val handshakeTimeoutMs: Long = 10_000,
)

/** Callbacks are always invoked on the link scope's (single) thread. */
interface LinkListener {
    fun onEndpointFound(endpointId: String, name: String) {}
    fun onEndpointLost(endpointId: String) {}
    fun onPeerReady(peer: LinkPeer) {}
    fun onPeerLost(peer: LinkPeer) {}
    fun onMessage(peer: LinkPeer, bytes: ByteArray) {}
    fun onConnectFailed(endpointId: String, reason: String) {}
}
