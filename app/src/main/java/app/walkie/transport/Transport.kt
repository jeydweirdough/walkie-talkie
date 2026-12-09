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

    /** Reliable, ordered delivery of a small control message. */
    suspend fun send(endpointId: String, bytes: ByteArray)
    fun disconnect(endpointId: String)

    /** Stops advertising, discovery and drops all connections. */
    fun stopAll()
}

sealed interface TransportEvent {
    val endpointId: String

    data class EndpointFound(override val endpointId: String, val name: String) : TransportEvent
    data class EndpointLost(override val endpointId: String) : TransportEvent

    /** Both sides must accept. [authDigits] is identical on both devices if no MITM. */
    data class ConnectionRequested(
        override val endpointId: String,
        val name: String,
        val authDigits: String,
        val incoming: Boolean,
    ) : TransportEvent

    data class Connected(override val endpointId: String) : TransportEvent
    data class ConnectionFailed(override val endpointId: String, val reason: String) : TransportEvent
    data class Disconnected(override val endpointId: String) : TransportEvent

    class Received(override val endpointId: String, val bytes: ByteArray) : TransportEvent
}
