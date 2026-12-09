package app.walkie.link

import android.util.Log
import app.walkie.identity.IdentityCrypto
import app.walkie.identity.IdentitySigner
import app.walkie.identity.Nickname
import app.walkie.transport.Transport
import app.walkie.transport.TransportEvent
import app.walkie.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * Offline point-to-point link PoC: discovery, user-confirmed pairing, signed identity
 * handshake, heartbeat/latency and automatic reconnection to previously verified peers.
 *
 * Threading: all state is confined to [scope], which MUST be single-threaded
 * (Dispatchers.Main in the app, a test dispatcher in unit tests).
 */
class LinkManager(
    private val transport: Transport,
    private val identity: IdentitySigner,
    private val localNickname: () -> String,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val config: LinkConfig = LinkConfig(),
    private val nonceSource: () -> ByteArray = { ByteArray(WireCodec.NONCE_BYTES).also { secureRandom.nextBytes(it) } },
) {
    val localDeviceId: String = IdentityCrypto.deviceIdOf(identity.publicKey)
    private val localShortId = IdentityCrypto.shortIdOf(localDeviceId)

    private val _state = MutableStateFlow(LinkState())
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private class Session(val endpointId: String, val outgoing: Boolean, var expectedDeviceId: String?) {
        var localNonce: ByteArray? = null
        var peerHello: WireMessage.Hello? = null
        var peerDeviceId: String? = null
        var peerNickname: String? = null
        var authSent = false
        var handshakeStartedAt = 0L
        var lastHeardAt = 0L
        var nextPingSeq = 0
        var lastPeerPingSeq = -1
    }

    private class ReconnectTarget(val deviceId: String, val nickname: String, var attempts: Int, var nextAttemptAt: Long)

    private val sessions = mutableMapOf<String, Session>()

    /** shortId -> verified full deviceId, for peers verified during this app session (memory only). */
    private val trusted = mutableMapOf<String, String>()
    private val reconnect = mutableMapOf<String, ReconnectTarget>()

    init {
        scope.launch { transport.events.collect { handle(it) } }
        scope.launch {
            while (isActive) {
                delay(config.heartbeatMs)
                tick()
            }
        }
    }

    // ---------------------------------------------------------------- commands

    fun startHosting() = scope.launch {
        if (_state.value.advertising) return@launch
        startRadio("Can't host", { transport.startAdvertising(localName()) }) {
            _state.update { it.copy(advertising = true) }
            log("Hosting as ${localNickname()} ($localShortId)")
        }
    }

    fun stopHosting() = scope.launch {
        transport.stopAdvertising()
        _state.update { it.copy(advertising = false) }
        log("Stopped hosting")
    }

    fun startFinding() = scope.launch { ensureDiscovery() }

    fun stopFinding() = scope.launch {
        transport.stopDiscovery()
        reconnect.clear()
        _state.update { it.copy(discovering = false, nearby = emptyList(), reconnecting = emptyList()) }
        log("Stopped finding")
    }

    fun connect(endpointId: String) = scope.launch {
        val ep = _state.value.nearby.firstOrNull { it.endpointId == endpointId } ?: return@launch
        if (sessions.containsKey(endpointId)) return@launch
        requestConnection(ep, trusted[ep.shortId])
    }

    /** User confirmed the authentication code matches on both devices. */
    fun confirm(endpointId: String) = scope.launch {
        if (peer(endpointId)?.phase == PeerPhase.CONFIRM_CODE) accept(endpointId)
    }

    fun reject(endpointId: String) = scope.launch {
        runCatchingTransport("Reject failed") { transport.rejectConnection(endpointId) }
        dropPeer(endpointId, allowReconnect = false)
        log("Rejected $endpointId")
    }

    fun disconnect(endpointId: String) = scope.launch {
        transport.disconnect(endpointId)
        dropPeer(endpointId, allowReconnect = false)
        log("Disconnected $endpointId")
    }

    fun pingNow() = scope.launch {
        sessions.values.toList().filter { peer(it.endpointId)?.phase == PeerPhase.READY }.forEach { sendPing(it) }
    }

    fun stopAll() = scope.launch {
        transport.stopAll()
        sessions.clear()
        reconnect.clear()
        _state.update { LinkState(reconnectAttempts = it.reconnectAttempts, log = it.log) }
        log("Stopped everything")
    }

    fun clearError() = _state.update { it.copy(lastError = null, setupNeeded = false) }

    // ---------------------------------------------------------------- transport events

    private suspend fun handle(event: TransportEvent) {
        when (event) {
            is TransportEvent.EndpointFound -> {
                val name = EndpointName.decode(event.name)
                if (name == null || name.shortId == localShortId) return
                val ep = NearbyEndpoint(event.endpointId, name.shortId, name.nickname)
                _state.update { s -> s.copy(nearby = s.nearby.filterNot { it.endpointId == ep.endpointId } + ep) }
                log("Found ${ep.nickname} (${ep.shortId})")
                pumpReconnects()
            }

            is TransportEvent.EndpointLost ->
                _state.update { s -> s.copy(nearby = s.nearby.filterNot { it.endpointId == event.endpointId }) }

            is TransportEvent.ConnectionRequested -> onConnectionRequested(event)

            is TransportEvent.Connected -> {
                val session = sessions.getOrPut(event.endpointId) { Session(event.endpointId, outgoing = false, expectedDeviceId = null) }
                startHandshake(session)
            }

            is TransportEvent.ConnectionFailed -> {
                if (sessions.containsKey(event.endpointId)) {
                    fail(event.endpointId, "Connection failed: ${event.reason}", notifyTransport = false)
                }
            }

            is TransportEvent.Disconnected -> {
                if (sessions.containsKey(event.endpointId)) {
                    log("Lost ${peer(event.endpointId)?.nickname ?: event.endpointId}")
                    dropPeer(event.endpointId, allowReconnect = true)
                }
            }

            is TransportEvent.Received -> onReceived(event.endpointId, event.bytes)
        }
    }

    private suspend fun onConnectionRequested(event: TransportEvent.ConnectionRequested) {
        val name = EndpointName.decode(event.name)
        if (name == null) {
            log("Rejected malformed endpoint name")
            runCatchingTransport("Reject failed") { transport.rejectConnection(event.endpointId) }
            return
        }
        val trustedId = trusted[name.shortId]
        val session = sessions.getOrPut(event.endpointId) {
            Session(event.endpointId, outgoing = !event.incoming, expectedDeviceId = trustedId)
        }
        if (session.expectedDeviceId == null) session.expectedDeviceId = trustedId
        upsertPeer(
            Peer(
                endpointId = event.endpointId,
                nickname = name.nickname,
                phase = PeerPhase.CONFIRM_CODE,
                outgoing = session.outgoing,
                authDigits = event.authDigits,
            )
        )
        if (session.expectedDeviceId != null) {
            // Previously verified this session: accept, the signed handshake re-verifies the full identity.
            log("Auto-accepting known peer ${name.nickname} (re-verifying identity)")
            accept(event.endpointId)
        } else {
            log("Confirm code ${event.authDigits} with ${name.nickname}")
        }
    }

    // ---------------------------------------------------------------- handshake

    private suspend fun requestConnection(ep: NearbyEndpoint, expectedDeviceId: String?) {
        val session = Session(ep.endpointId, outgoing = true, expectedDeviceId = expectedDeviceId)
        sessions[ep.endpointId] = session
        upsertPeer(Peer(ep.endpointId, ep.nickname, PeerPhase.REQUESTING, outgoing = true))
        log("Requesting ${ep.nickname}")
        try {
            transport.requestConnection(localName(), ep.endpointId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (sessions[ep.endpointId] === session) fail(ep.endpointId, "Connect failed: ${e.message}", notifyTransport = false)
        }
    }

    private suspend fun accept(endpointId: String) {
        updatePeer(endpointId) { it.copy(phase = PeerPhase.AWAITING_PEER) }
        try {
            transport.acceptConnection(endpointId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(endpointId, "Accept failed: ${e.message}", notifyTransport = false)
        }
    }

    private suspend fun startHandshake(session: Session) {
        val now = clock()
        session.localNonce = nonceSource()
        session.handshakeStartedAt = now
        session.lastHeardAt = now
        updatePeer(session.endpointId) { it.copy(phase = PeerPhase.HANDSHAKING, authDigits = null) }
        send(session.endpointId, WireMessage.Hello(localNickname(), identity.publicKey, session.localNonce!!))
        if (session.peerHello != null) sendAuth(session)
    }

    private suspend fun sendAuth(session: Session) {
        val peerNonce = session.peerHello?.nonce ?: return
        val ownNonce = session.localNonce ?: return
        if (session.authSent) return
        session.authSent = true
        send(session.endpointId, WireMessage.Auth(identity.sign(authTranscript(verifierNonce = peerNonce, signerNonce = ownNonce))))
    }

    private suspend fun onReceived(endpointId: String, bytes: ByteArray) {
        val session = sessions[endpointId] ?: return
        val message = try {
            WireCodec.decode(bytes)
        } catch (e: WireException) {
            fail(endpointId, "Protocol error: ${e.message}")
            return
        }
        session.lastHeardAt = clock()
        val ready = peer(endpointId)?.phase == PeerPhase.READY

        when (message) {
            is WireMessage.Hello -> {
                if (session.peerHello != null) return fail(endpointId, "Duplicate hello")
                val peerId = IdentityCrypto.deviceIdOf(message.publicKey)
                if (peerId == localDeviceId) return fail(endpointId, "Connected to self")
                val nick = Nickname.normalize(message.nickname) ?: return fail(endpointId, "Invalid peer nickname")
                val expected = session.expectedDeviceId
                if (expected != null && expected != peerId) return fail(endpointId, "Identity mismatch for known peer")
                session.peerHello = message
                session.peerDeviceId = peerId
                session.peerNickname = nick
                sendAuth(session)
            }

            is WireMessage.Auth -> {
                val hello = session.peerHello ?: return fail(endpointId, "Auth before hello")
                val ownNonce = session.localNonce ?: return fail(endpointId, "Auth before handshake")
                if (ready) return fail(endpointId, "Duplicate auth")
                val valid = IdentityCrypto.verify(
                    hello.publicKey,
                    authTranscript(verifierNonce = ownNonce, signerNonce = hello.nonce),
                    message.signature,
                )
                if (!valid) return fail(endpointId, "Peer identity signature invalid")
                markReady(session)
            }

            is WireMessage.Ping -> {
                if (!ready) return
                val last = session.lastPeerPingSeq
                if (last >= 0 && message.seq > last + 1) {
                    val gap = message.seq - last - 1
                    updatePeer(endpointId) { it.copy(seqGaps = it.seqGaps + gap) }
                }
                session.lastPeerPingSeq = maxOf(last, message.seq)
                send(endpointId, WireMessage.Pong(message.seq, message.sentAtMs))
            }

            is WireMessage.Pong -> {
                if (!ready) return
                val rtt = (clock() - message.sentAtMs).coerceAtLeast(0)
                updatePeer(endpointId) { it.copy(rttMs = rtt, pongsReceived = it.pongsReceived + 1, responsive = true) }
            }
        }
    }

    private fun markReady(session: Session) {
        val peerId = session.peerDeviceId ?: return
        val nick = session.peerNickname ?: return
        val shortId = IdentityCrypto.shortIdOf(peerId)
        trusted[shortId] = peerId
        reconnect.remove(shortId)
        updatePeer(session.endpointId) {
            it.copy(phase = PeerPhase.READY, deviceId = peerId, nickname = nick, authDigits = null, responsive = true)
        }
        publishReconnecting()
        log("Verified $nick ($shortId) — link ready")
        if (session.outgoing && reconnect.isEmpty() && _state.value.discovering) {
            // Battery: discovery is no longer needed once linked.
            transport.stopDiscovery()
            _state.update { it.copy(discovering = false, nearby = emptyList()) }
            log("Discovery stopped (linked)")
        }
    }

    // ---------------------------------------------------------------- heartbeat & recovery

    private suspend fun tick() {
        val now = clock()
        for (session in sessions.values.toList()) {
            val peer = peer(session.endpointId) ?: continue
            when (peer.phase) {
                PeerPhase.HANDSHAKING -> if (now - session.handshakeStartedAt > config.handshakeTimeoutMs) {
                    fail(session.endpointId, "Handshake timed out")
                }

                PeerPhase.READY -> {
                    val responsive = now - session.lastHeardAt <= config.livenessTimeoutMs
                    if (responsive != peer.responsive) {
                        updatePeer(session.endpointId) { it.copy(responsive = responsive) }
                        log(if (responsive) "${peer.nickname} responsive again" else "${peer.nickname} not responding")
                    }
                    sendPing(session)
                }

                else -> Unit
            }
        }
        pumpReconnects()
    }

    private suspend fun sendPing(session: Session) {
        val seq = session.nextPingSeq++
        updatePeer(session.endpointId) { it.copy(pingsSent = it.pingsSent + 1) }
        send(session.endpointId, WireMessage.Ping(seq, clock()))
    }

    private suspend fun pumpReconnects() {
        val now = clock()
        val iterator = reconnect.entries.iterator()
        val toRequest = mutableListOf<Pair<NearbyEndpoint, String>>()
        while (iterator.hasNext()) {
            val (shortId, target) = iterator.next()
            if (sessions.values.any { it.expectedDeviceId == target.deviceId }) continue
            if (target.attempts >= config.maxReconnectAttempts) {
                iterator.remove()
                setError("Could not reconnect to ${target.nickname}")
                continue
            }
            if (now < target.nextAttemptAt) continue
            val ep = _state.value.nearby.firstOrNull { it.shortId == shortId } ?: continue
            target.attempts++
            target.nextAttemptAt = now + config.reconnectDelayMs
            _state.update { it.copy(reconnectAttempts = it.reconnectAttempts + 1) }
            log("Reconnect attempt ${target.attempts}/${config.maxReconnectAttempts} to ${target.nickname}")
            toRequest += ep to target.deviceId
        }
        publishReconnecting()
        toRequest.forEach { (ep, id) -> requestConnection(ep, id) }
    }

    private suspend fun ensureDiscovery() {
        if (_state.value.discovering) return
        startRadio("Can't search", { transport.startDiscovery() }) {
            _state.update { it.copy(discovering = true) }
            log("Finding nearby devices")
        }
    }

    /** Starts advertising/discovery; "already running" counts as success, setup problems are flagged. */
    private suspend fun startRadio(what: String, start: suspend () -> Unit, onStarted: () -> Unit) {
        try {
            start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportException) {
            if (e.reason != TransportException.Reason.ALREADY_ACTIVE) {
                setError("$what. ${e.message}")
                val fixable = e.reason == TransportException.Reason.PERMISSION || e.reason == TransportException.Reason.RADIO
                _state.update { it.copy(setupNeeded = fixable) }
                return
            }
        } catch (e: Exception) {
            setError("$what: ${e.message}")
            return
        }
        _state.update { it.copy(lastError = null, setupNeeded = false) }
        onStarted()
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun fail(endpointId: String, reason: String, notifyTransport: Boolean = true) {
        setError(reason)
        if (notifyTransport) transport.disconnect(endpointId)
        dropPeer(endpointId, allowReconnect = false)
    }

    private suspend fun dropPeer(endpointId: String, allowReconnect: Boolean) {
        val session = sessions.remove(endpointId)
        val peer = peer(endpointId)
        _state.update { s -> s.copy(peers = s.peers.filterNot { it.endpointId == endpointId }) }
        if (session == null || peer == null) return

        val peerId = session.peerDeviceId
        if (allowReconnect && peer.phase == PeerPhase.READY && session.outgoing && peerId != null) {
            reconnect[IdentityCrypto.shortIdOf(peerId)] =
                ReconnectTarget(peerId, peer.nickname, attempts = 0, nextAttemptAt = clock() + config.reconnectDelayMs)
            publishReconnecting()
            ensureDiscovery()
        } else {
            // A failed reconnect attempt keeps its target; back off before the next one.
            session.expectedDeviceId?.let { id ->
                reconnect.values.firstOrNull { it.deviceId == id }?.nextAttemptAt = clock() + config.reconnectDelayMs
            }
        }
    }

    private suspend fun send(endpointId: String, message: WireMessage) {
        try {
            transport.send(endpointId, WireCodec.encode(message))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Send to $endpointId failed: ${e.message}")
        }
    }

    private suspend fun runCatchingTransport(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setError("$what: ${e.message}")
        }
    }

    private fun localName() = EndpointName(localShortId, localNickname()).encode()

    private fun peer(endpointId: String) = _state.value.peers.firstOrNull { it.endpointId == endpointId }

    private fun upsertPeer(peer: Peer) =
        _state.update { s -> s.copy(peers = s.peers.filterNot { it.endpointId == peer.endpointId } + peer) }

    private fun updatePeer(endpointId: String, transform: (Peer) -> Peer) =
        _state.update { s -> s.copy(peers = s.peers.map { if (it.endpointId == endpointId) transform(it) else it }) }

    private fun publishReconnecting() =
        _state.update { it.copy(reconnecting = reconnect.values.map { t -> t.nickname }) }

    private fun setError(message: String) {
        log("ERROR $message")
        _state.update { it.copy(lastError = message) }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        val line = "${clock() / 1000}s $message"
        _state.update { it.copy(log = (it.log + line).takeLast(MAX_LOG_LINES)) }
    }

    companion object {
        private const val TAG = "WT.Link"
        private const val MAX_LOG_LINES = 40
        private val secureRandom = SecureRandom()
        private val AUTH_CONTEXT = "walkie-auth-v1".toByteArray(Charsets.US_ASCII)

        /** Signer proves key possession over the verifier's fresh nonce (bound to its own nonce). */
        internal fun authTranscript(verifierNonce: ByteArray, signerNonce: ByteArray): ByteArray =
            AUTH_CONTEXT + verifierNonce + signerNonce
    }
}
