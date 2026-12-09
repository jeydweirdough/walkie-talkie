package app.walkie.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.IOException

/**
 * In-memory simulation of Nearby Connections semantics for JVM tests:
 * advertise/discover, two-sided accept, reliable ordered bytes, disconnects.
 * This is a SIMULATION — it does not validate any real radio behaviour.
 */
class FakeNetwork {
    /** Channel token each side sees. Different tokens per side simulate a relaying MITM. */
    var tokenFor: (self: String, other: String) -> ByteArray = { a, b -> (minOf(a, b) + maxOf(a, b)).toByteArray() }
    internal val nodes = mutableMapOf<String, FakeTransport>()

    fun node(endpointId: String) = FakeTransport(endpointId, this).also { nodes[endpointId] = it }

    /** Both sides observe an unexpected disconnect (e.g. out of range). */
    fun breakLink(a: String, b: String) {
        val ta = nodes.getValue(a)
        val tb = nodes.getValue(b)
        if (ta.connected.remove(b) && tb.connected.remove(a)) {
            ta.emit(TransportEvent.Disconnected(b))
            tb.emit(TransportEvent.Disconnected(a))
        }
        ta.accepted.remove(b); tb.accepted.remove(a)
    }
}

class FakeTransport(val endpointId: String, private val net: FakeNetwork) : Transport {
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: Flow<TransportEvent> = channel.receiveAsFlow()

    var advertisingName: String? = null
    var discovering = false
    internal val accepted = mutableSetOf<String>()
    internal val connected = mutableSetOf<String>()

    /** Thrown by the next startAdvertising/startDiscovery call, then cleared. */
    var nextStartFailure: Exception? = null

    /** Outgoing byte filter: return null to drop, or modified bytes. */
    var outgoingFilter: (ByteArray) -> ByteArray? = { it }

    fun emit(event: TransportEvent) {
        channel.trySend(event)
    }

    private fun other(id: String) = net.nodes[id] ?: throw IOException("unknown endpoint $id")

    private fun failIfScheduled() {
        nextStartFailure?.let { nextStartFailure = null; throw it }
    }

    override suspend fun startAdvertising(localName: String) {
        failIfScheduled()
        advertisingName = localName
        net.nodes.values.filter { it !== this && it.discovering }
            .forEach { it.emit(TransportEvent.EndpointFound(endpointId, localName)) }
    }

    override suspend fun startDiscovery() {
        failIfScheduled()
        discovering = true
        net.nodes.values.filter { it !== this && it.advertisingName != null }
            .forEach { emit(TransportEvent.EndpointFound(it.endpointId, it.advertisingName!!)) }
    }

    override fun stopAdvertising() { advertisingName = null }
    override fun stopDiscovery() { discovering = false }

    override suspend fun requestConnection(localName: String, endpointId: String) {
        val other = other(endpointId)
        val remoteName = other.advertisingName ?: throw IOException("endpoint not advertising")
        emit(TransportEvent.ConnectionRequested(endpointId, remoteName, net.tokenFor(this.endpointId, endpointId), incoming = false))
        other.emit(TransportEvent.ConnectionRequested(this.endpointId, localName, net.tokenFor(endpointId, this.endpointId), incoming = true))
    }

    override suspend fun acceptConnection(endpointId: String) {
        val other = other(endpointId)
        accepted += endpointId
        if (this.endpointId in other.accepted) {
            connected += endpointId
            other.connected += this.endpointId
            emit(TransportEvent.Connected(endpointId))
            other.emit(TransportEvent.Connected(this.endpointId))
        }
    }

    override suspend fun rejectConnection(endpointId: String) {
        val other = other(endpointId)
        accepted -= endpointId
        other.accepted -= this.endpointId
        emit(TransportEvent.ConnectionFailed(endpointId, "rejected"))
        other.emit(TransportEvent.ConnectionFailed(this.endpointId, "rejected"))
    }

    var sentBytes = 0L

    override fun send(endpointId: String, bytes: ByteArray, droppable: Boolean) {
        if (endpointId !in connected) return // Nearby fails the task asynchronously; nothing delivered
        sentBytes += bytes.size
        val out = outgoingFilter(bytes) ?: return
        other(endpointId).emit(TransportEvent.Received(this.endpointId, out))
    }

    /** Like Nearby: the initiator gets no Disconnected callback, the remote does. */
    override fun disconnect(endpointId: String) {
        val other = net.nodes[endpointId] ?: return
        accepted -= endpointId
        other.accepted -= this.endpointId
        if (connected.remove(endpointId) && other.connected.remove(this.endpointId)) {
            other.emit(TransportEvent.Disconnected(this.endpointId))
        }
    }

    override fun stopAll() {
        connected.toList().forEach(::disconnect)
        stopAdvertising()
        stopDiscovery()
    }
}
