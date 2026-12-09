package app.walkie.link

import app.walkie.identity.IdentityCrypto
import app.walkie.identity.IdentitySigner
import app.walkie.transport.Transport
import app.walkie.transport.TransportEvent
import app.walkie.transport.TransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * Secure link layer over any [Transport]: accepts/initiates connections, runs a mutual
 * signed handshake bound to the transport's auth token, keeps heartbeats, and carries
 * opaque application messages between authenticated peers only.
 *
 * Confinement: every method must be called on [scope]'s single thread.
 */
class LinkManager(
    private val transport: Transport,
    private val identity: IdentitySigner,
    private val localNickname: () -> String,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val config: LinkConfig = LinkConfig(),
) {
    val localDeviceId: String = IdentityCrypto.deviceIdOf(identity.publicKey)
    var listener: LinkListener = object : LinkListener {}

    private val _state = MutableStateFlow(LinkState())
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val random = SecureRandom()
    private val sessions = mutableMapOf<String, Session>()
    private var heartbeat: Job? = null

    private class Session(val endpointId: String, val outgoing: Boolean, val authToken: ByteArray, val startedAt: Long) {
        var connected = false
        val myNonce = ByteArray(WireCodec.NONCE_BYTES)
        var peerHello: WireMessage.Hello? = null
        var peer: LinkPeer? = null
        var lastHeard = 0L
        var pingSeq = 0
        var lastPongSeq = 0
        var gaps = 0
        var rttMs: Long? = null
    }

    init {
        scope.launch { transport.events.collect(::onEvent) }
        heartbeat = scope.launch {
            while (isActive) {
                delay(config.heartbeatMs)
                tick()
            }
        }
    }

    val readyPeers: List<LinkPeer> get() = sessions.values.mapNotNull { it.peer }

    // ---- radio control -------------------------------------------------------------

    /** @return null on success, or a user-facing error. */
    suspend fun startAdvertising(name: String): TransportException? = radio("Host") {
        transport.startAdvertising(name)
    }.also { if (it == null) _state.update { s -> s.copy(advertising = true) } }

    suspend fun startDiscovery(): TransportException? = radio("Search") {
        transport.startDiscovery()
    }.also { if (it == null) _state.update { s -> s.copy(discovering = true) } }

    fun stopAdvertising() {
        transport.stopAdvertising()
        _state.update { it.copy(advertising = false) }
    }

    fun stopDiscovery() {
        transport.stopDiscovery()
        _state.update { it.copy(discovering = false) }
    }

    private suspend fun radio(what: String, block: suspend () -> Unit): TransportException? = try {
        block()
        null
    } catch (e: Exception) {
        val te = e as? TransportException ?: TransportException(TransportException.Reason.OTHER, e.message ?: "error", e)
        if (te.reason == TransportException.Reason.ALREADY_ACTIVE) null
        else {
            log("$what failed: ${te.message}")
            _state.update { it.copy(lastError = te.message) }
            te
        }
    }

    fun clearError() = _state.update { it.copy(lastError = null) }

    // ---- connections ---------------------------------------------------------------

    fun connect(endpointId: String) {
        if (sessions.containsKey(endpointId)) return
        log("Connecting to $endpointId")
        scope.launch {
            try {
                transport.requestConnection(localNickname(), endpointId)
            } catch (e: Exception) {
                sessions.remove(endpointId)
                publish()
                listener.onConnectFailed(endpointId, (e as? TransportException)?.message ?: "Couldn't reach that phone")
            }
        }
    }

    fun disconnect(endpointId: String) {
        transport.disconnect(endpointId)
        drop(endpointId, "disconnected")
    }

    fun stopAll() {
        transport.stopAll()
        sessions.keys.toList().forEach { drop(it, "stopped") }
        _state.update { it.copy(advertising = false, discovering = false) }
    }

    fun send(peer: LinkPeer, payload: ByteArray, droppable: Boolean = false) =
        send(peer.endpointId, WireMessage.App(payload), droppable)

    // ---- events --------------------------------------------------------------------

    private fun onEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.EndpointFound -> listener.onEndpointFound(event.endpointId, event.name)
            is TransportEvent.EndpointLost -> listener.onEndpointLost(event.endpointId)
            is TransportEvent.ConnectionRequested -> onRequested(event)
            is TransportEvent.Connected -> onConnected(event.endpointId)
            is TransportEvent.ConnectionFailed -> drop(event.endpointId, "failed: ${event.reason}")
            is TransportEvent.Disconnected -> drop(event.endpointId, "disconnected")
            is TransportEvent.Received -> onReceived(event.endpointId, event.bytes)
        }
    }

    private fun onRequested(event: TransportEvent.ConnectionRequested) {
        if (event.incoming && !_state.value.advertising) {
            scope.launch { runCatching { transport.rejectConnection(event.endpointId) } }
            return
        }
        val session = Session(event.endpointId, !event.incoming, event.authToken, clock())
        random.nextBytes(session.myNonce)
        sessions[event.endpointId] = session
        publish()
        scope.launch {
            try {
                transport.acceptConnection(event.endpointId)
            } catch (e: Exception) {
                drop(event.endpointId, "accept failed: ${e.message}")
            }
        }
    }

    private fun onConnected(endpointId: String) {
        val session = sessions[endpointId] ?: return transport.disconnect(endpointId)
        session.connected = true
        session.lastHeard = clock()
        send(endpointId, WireMessage.Hello(localNickname(), identity.publicKey, session.myNonce))
    }

    private fun onReceived(endpointId: String, bytes: ByteArray) {
        val session = sessions[endpointId] ?: return
        val message = try {
            WireCodec.decode(bytes)
        } catch (e: WireException) {
            log("Bad frame from $endpointId: ${e.message}")
            return
        }
        session.lastHeard = clock()
        when (message) {
            is WireMessage.Hello -> {
                if (session.peerHello != null) return
                session.peerHello = message
                val signature = identity.sign(transcript(message.nonce, session.myNonce, session.authToken))
                send(endpointId, WireMessage.Auth(signature))
            }
            is WireMessage.Auth -> {
                val hello = session.peerHello ?: return reject(session, "auth before hello")
                if (session.peer != null) return
                val ok = IdentityCrypto.verify(hello.publicKey, transcript(session.myNonce, hello.nonce, session.authToken), message.signature)
                if (!ok) return reject(session, "identity check failed")
                val deviceId = IdentityCrypto.deviceIdOf(hello.publicKey)
                if (deviceId == localDeviceId) return reject(session, "connected to self")
                // A device reconnecting replaces its stale session.
                sessions.values.firstOrNull { it !== session && it.peer?.deviceId == deviceId }?.let {
                    transport.disconnect(it.endpointId)
                    drop(it.endpointId, "replaced")
                }
                val peer = LinkPeer(endpointId, deviceId, hello.nickname.take(24), session.outgoing)
                session.peer = peer
                log("Secure link with ${peer.nickname} (${IdentityCrypto.shortIdOf(deviceId)})")
                publish()
                listener.onPeerReady(peer)
            }
            is WireMessage.Ping -> send(endpointId, WireMessage.Pong(message.seq, message.sentAtMs))
            is WireMessage.Pong -> {
                if (message.seq > session.lastPongSeq + 1) session.gaps += message.seq - session.lastPongSeq - 1
                session.lastPongSeq = maxOf(session.lastPongSeq, message.seq)
                session.rttMs = clock() - message.sentAtMs
                publish()
            }
            is WireMessage.App -> session.peer?.let { listener.onMessage(it, message.payload) }
        }
    }

    private fun reject(session: Session, reason: String) {
        log("Rejected ${session.endpointId}: $reason")
        transport.disconnect(session.endpointId)
        drop(session.endpointId, reason)
    }

    private fun drop(endpointId: String, reason: String) {
        val session = sessions.remove(endpointId) ?: return
        publish()
        val peer = session.peer
        if (peer != null) {
            log("Lost ${peer.nickname}: $reason")
            listener.onPeerLost(peer)
        } else {
            listener.onConnectFailed(endpointId, reason)
        }
    }

    private fun tick() {
        val now = clock()
        for (session in sessions.values.toList()) {
            when {
                session.peer == null && now - session.startedAt > config.handshakeTimeoutMs -> {
                    transport.disconnect(session.endpointId); drop(session.endpointId, "handshake timeout")
                }
                session.peer != null && now - session.lastHeard > config.livenessTimeoutMs -> {
                    transport.disconnect(session.endpointId); drop(session.endpointId, "no response")
                }
                session.peer != null -> send(session.endpointId, WireMessage.Ping(++session.pingSeq, now))
            }
        }
    }

    private fun send(endpointId: String, message: WireMessage, droppable: Boolean = false) {
        try {
            transport.send(endpointId, WireCodec.encode(message), droppable)
        } catch (e: Exception) {
            log("Send failed: ${e.message}")
        }
    }

    private fun publish() = _state.update { s ->
        s.copy(peers = sessions.values.map {
            PeerInfo(it.endpointId, it.peer?.nickname ?: it.peerHello?.nickname, it.peer?.deviceId, it.peer != null, it.outgoing, it.rttMs, it.gaps)
        })
    }

    fun log(line: String) = _state.update { it.copy(log = (it.log + line).takeLast(40)) }

    companion object {
        private val CONTEXT = "walkie-auth-v2".toByteArray()

        /** What the signer signs: verifier's nonce, signer's nonce, and the transport channel token. */
        fun transcript(verifierNonce: ByteArray, signerNonce: ByteArray, authToken: ByteArray): ByteArray =
            CONTEXT + verifierNonce + signerNonce + authToken
    }
}
