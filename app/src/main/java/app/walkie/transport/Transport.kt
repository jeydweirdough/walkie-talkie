package app.walkie.transport

import kotlinx.coroutines.flow.Flow

/**
 * Minimal peer-to-peer transport. Implementations: Nearby Connections (now),
 * Bluetooth RFCOMM / Wi-Fi Direct (future), in-memory fake (tests).
 *
 * Endpoint IDs are transport-local and NOT identities; identity is established
 * by the link-layer handshake.
 */
interface Transport {
    /** Single-consumer stream of transport events. */
    val events: Flow<TransportEvent>

    suspend fun startAdvertising(localName: String)
    suspend fun startDiscovery()
    fun stopAdvertising()
    fun stopDiscovery()

    suspend fun requestConnection(localName: String, endpointId: String)
    suspend fun acceptConnection(endpointId: String)
    suspend fun rejectConnection(endpointId: String)

    /**
     * Reliable, ordered, fire-and-forget delivery of a small message (< 32 KB).
     * [droppable] messages (live voice) are discarded instead of queued when the link is backed up,
     * so delay can't pile up and control messages never wait behind stale audio.
     */
    fun send(endpointId: String, bytes: ByteArray, droppable: Boolean = false)
    fun disconnect(endpointId: String)

    /** Stops advertising, discovery and drops all connections. */
    fun stopAll()
}

sealed interface TransportEvent {
    val endpointId: String

    data class EndpointFound(override val endpointId: String, val name: String) : TransportEvent
    data class EndpointLost(override val endpointId: String) : TransportEvent

    /**
     * Both sides must accept. [authToken] is identical on both devices unless someone is
     * relaying the connection (MITM); the link handshake signs it (channel binding).
     */
    class ConnectionRequested(
        override val endpointId: String,
        val name: String,
        val authToken: ByteArray,
        val incoming: Boolean,
    ) : TransportEvent

    data class Connected(override val endpointId: String) : TransportEvent
    data class ConnectionFailed(override val endpointId: String, val reason: String) : TransportEvent
    data class Disconnected(override val endpointId: String) : TransportEvent

    class Received(override val endpointId: String, val bytes: ByteArray) : TransportEvent
}

/** Transport failure with a user-facing [message] and a coarse [reason] the UI can act on. */
class TransportException(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason {
        /** A runtime permission is missing — re-run the setup checklist. */
        PERMISSION,

        /** Bluetooth/Wi-Fi radio unavailable or stuck — turn radios on or toggle them. */
        RADIO,

        /** Already advertising/discovering — safe to treat as success. */
        ALREADY_ACTIVE,
        OTHER,
    }
}
