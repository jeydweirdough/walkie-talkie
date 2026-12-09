package app.walkie.group

import app.walkie.audio.Cue
import app.walkie.audio.Feedback
import app.walkie.audio.VoiceFrame
import app.walkie.audio.VoiceIo
import app.walkie.identity.IdentityCrypto
import app.walkie.link.LinkListener
import app.walkie.link.LinkManager
import app.walkie.link.LinkPeer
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

enum class GroupPhase { IDLE, CONNECTING, JOINED, RECOVERING }
enum class TxState { IDLE, REQUESTING, TALKING, DENIED }

data class GroupUiState(
    val selfId: String,
    val phase: GroupPhase = GroupPhase.IDLE,
    val info: GroupInfo? = null,
    val isCoordinator: Boolean = false,
    val channelId: Int = 1,
    val previousChannelId: Int? = null,
    val favorites: Set<Int> = emptySet(),
    val floors: List<Floor> = emptyList(),
    val tx: TxState = TxState.IDLE,
    val txStartedAt: Long? = null,
    val radar: List<RadarEntry> = emptyList(),
    val scanning: Boolean = false,
    val joiningName: String? = null,
    val message: String? = null,
    /** Set when the radios failed for a reason the setup checklist can fix. */
    val radioProblem: Boolean = false,
    val reconnectAttempts: Int = 0,
    val sentFrames: Long = 0,
    val sentBytes: Long = 0,
    val receivedFrames: Long = 0,
    val relayedFrames: Long = 0,
    val lastTxBitrate: Int? = null,
) {
    val isCreator: Boolean get() = info?.creatorId == selfId
    val channel: Channel? get() = info?.channel(channelId)
    val speaker: Floor? get() = floors.firstOrNull { it.channelId == channelId }
    val incomingSpeaker: Floor? get() = speaker?.takeIf { it.speakerId != selfId }
    fun busy(channelId: Int) = floors.any { it.channelId == channelId }
    fun listeners(channelId: Int) = info?.members?.count { it.online && it.channelId == channelId } ?: 0
}

/**
 * Group membership, virtual frequencies, floor control and voice relay over a star topology:
 * one member is the temporary coordinator (advertises, admits, arbitrates the floor, relays audio).
 * If it disappears, the remaining members elect a new one deterministically.
 *
 * Confinement: call everything on [scope]'s single thread.
 */
class GroupSession(
    private val link: LinkManager,
    private val nickname: () -> String,
    private val voice: VoiceIo,
    private val feedback: Feedback,
    private val store: GroupStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val joinTimeoutMs: Long = 30_000,
    maxTalkMs: Long = 60_000,
) : LinkListener {
    private val selfId = link.localDeviceId
    private val selfShort = IdentityCrypto.shortIdOf(selfId)
    private val random = SecureRandom()

    private val _state = MutableStateFlow(GroupUiState(selfId))
    val state: StateFlow<GroupUiState> = _state.asStateFlow()
    private val s get() = _state.value

    // Coordinator role
    private val floorControl = FloorControl(maxTalkMs)
    private val members = mutableMapOf<String, LinkPeer>()
    private val unjoined = mutableMapOf<String, LinkPeer>()
    private var coordinatorJob: Job? = null

    // Member role
    private var coordinator: LinkPeer? = null
    private var target: JoinTarget? = null
    private var timeoutJob: Job? = null

    private val radar = linkedMapOf<String, RadarEntry>()

    // TX
    private var txSeq = 0
    private val pending = ArrayDeque<VoiceFrame>()
    private var txBytesThisTurn = 0L
    private var deniedJob: Job? = null

    private class JoinTarget(
        val groupPrefix: String,
        val invite: InviteCode? = null,
        var endpointId: String? = null,
        var attempts: Int = 0,
    )

    init {
        link.listener = this
    }

    // =============================== public API ===============================

    fun startRadar() {
        if (s.scanning) return
        _state.update { it.copy(scanning = true) }
        scope.launch {
            val err = link.startDiscovery()
            if (err != null) _state.update { it.copy(scanning = false, message = err.message, radioProblem = err.reason.fixable()) }
        }
    }

    fun stopRadar() {
        if (s.phase == GroupPhase.IDLE || (s.isCoordinator && members.isNotEmpty())) link.stopDiscovery()
        radar.clear()
        _state.update { it.copy(scanning = false, radar = emptyList()) }
    }

    fun createGroup(name: String, inviteOnly: Boolean) {
        if (s.phase != GroupPhase.IDLE) return
        val nick = nickname()
        val info = GroupInfo(
            groupId = randomHex(16),
            name = name.trim().replace('|', ' ').take(24).ifBlank { "$nick's group" },
            creatorId = selfId,
            visibility = if (inviteOnly) Visibility.INVITE_ONLY else Visibility.OPEN,
            coordinatorId = selfId,
            epoch = 1,
            channels = GroupInfo.DEFAULT_CHANNELS,
            members = listOf(Member(selfId, nick, 1, true)),
            inviteToken = randomHex(16),
            inviteExpiresAt = wallClock() + Invites.VALIDITY_MS,
        )
        _state.update { it.copy(favorites = emptySet(), previousChannelId = null) }
        becomeCoordinator(info, channelId = 1)
    }

    /** Join a group seen on the radar. */
    fun join(entry: RadarEntry) {
        if (s.phase != GroupPhase.IDLE) return
        if (!entry.open && savedFor(entry.groupPrefix) == null) {
            _state.update { it.copy(message = "${entry.name} is invite-only. Scan the host's QR code.") }
            return
        }
        startJoin(JoinTarget(entry.groupPrefix), entry.name)
    }

    /** Join from a scanned QR invite: find the group nearby, then prove the invite. */
    fun joinWithInvite(code: InviteCode) {
        if (s.phase != GroupPhase.IDLE) return
        if (wallClock() > code.expiresAt) {
            _state.update { it.copy(message = "That invite has expired. Ask for a fresh QR code.") }
            return
        }
        startJoin(JoinTarget(code.groupId.take(Advert.PREFIX_LEN), invite = code), code.name)
    }

    /** Rejoin a group this device belonged to. */
    fun rejoin(groupId: String) {
        if (s.phase != GroupPhase.IDLE) return
        val saved = store.saved.value.firstOrNull { it.info.groupId == groupId } ?: return
        startJoin(JoinTarget(groupId.take(Advert.PREFIX_LEN)), saved.info.name)
    }

    /** Nobody is hosting a saved group nearby: host it from this phone. */
    fun hostSaved(groupId: String) {
        if (s.phase != GroupPhase.IDLE) return
        val saved = store.saved.value.firstOrNull { it.info.groupId == groupId } ?: return
        _state.update { it.copy(favorites = saved.favorites, previousChannelId = null) }
        becomeCoordinator(saved.info.copy(epoch = saved.info.epoch + 1), saved.channelId)
    }

    fun forget(groupId: String) = store.remove(groupId)

    fun leave() {
        if (s.phase == GroupPhase.IDLE) return
        if (s.tx == TxState.REQUESTING || s.tx == TxState.TALKING) pttUp()
        coordinator?.let { link.send(it, GroupCodec.encode(GroupMsg.Leave)) }
        resetToIdle(null)
    }

    fun pttDown() {
        if (s.phase != GroupPhase.JOINED || s.tx == TxState.REQUESTING || s.tx == TxState.TALKING) return
        deniedJob?.cancel()
        pending.clear()
        txBytesThisTurn = 0
        _state.update { it.copy(tx = TxState.REQUESTING, txStartedAt = null) }
        val ok = voice.startCapture { frame -> scope.launch { onLocalFrame(frame) } }
        if (!ok) {
            _state.update { it.copy(tx = TxState.IDLE, message = "Microphone unavailable. Check the microphone permission.") }
            return
        }
        toCoordinator(GroupMsg.FloorRequest(s.channelId))
    }

    fun pttUp() {
        val tx = s.tx
        if (tx != TxState.REQUESTING && tx != TxState.TALKING) return
        voice.stopCapture()
        pending.clear()
        val started = s.txStartedAt
        val bitrate = if (tx == TxState.TALKING && started != null) {
            val ms = (clock() - started).coerceAtLeast(1)
            (txBytesThisTurn * 8_000 / ms).toInt()
        } else s.lastTxBitrate
        _state.update { it.copy(tx = TxState.IDLE, txStartedAt = null, lastTxBitrate = bitrate) }
        if (tx == TxState.TALKING) feedback.cue(Cue.TALK_END)
        toCoordinator(GroupMsg.FloorRelease(s.channelId))
    }

    /** Switch frequency. Releases the floor first; the peer connection stays up. */
    fun tune(channelId: Int) {
        val info = s.info ?: return
        if (info.channel(channelId) == null || channelId == s.channelId) return
        if (s.tx == TxState.REQUESTING || s.tx == TxState.TALKING) pttUp()
        voice.resetPlayback()
        _state.update { it.copy(previousChannelId = it.channelId, channelId = channelId) }
        persist()
        toCoordinator(GroupMsg.Tune(channelId))
    }

    fun nextChannel() = stepChannel(+1)
    fun previousChannel() = stepChannel(-1)
    fun jumpBack() {
        s.previousChannelId?.let(::tune)
    }

    fun toggleFavorite(channelId: Int) {
        _state.update { it.copy(favorites = if (channelId in it.favorites) it.favorites - channelId else it.favorites + channelId) }
        persist()
    }

    fun addChannel(name: String) = toCoordinator(GroupMsg.EditChannel(0, name.trim().take(20).ifBlank { "Channel" }))
    fun renameChannel(id: Int, name: String) {
        if (name.isNotBlank()) toCoordinator(GroupMsg.EditChannel(id, name.trim().take(20)))
    }
    fun removeChannel(id: Int) = toCoordinator(GroupMsg.EditChannel(id, null))
    fun rotateInvite() = toCoordinator(GroupMsg.RotateInvite)
    fun clearMessage() = _state.update { it.copy(message = null, radioProblem = false) }

    fun currentInvite(): InviteCode? = s.info?.let { InviteCode(it.groupId, it.name, it.inviteToken, it.inviteExpiresAt) }

    // =============================== link callbacks ===============================

    override fun onEndpointFound(endpointId: String, name: String) {
        val entry = Advert.decode(endpointId, name) ?: return
        if (entry.coordinatorShort == selfShort) return
        val known = savedFor(entry.groupPrefix) != null
        radar[endpointId] = entry.copy(known = known)
        publishRadar()

        val info = s.info
        // Duplicate coordinator after a partition heals: the lonely, older/lower one yields.
        if (s.isCoordinator && info != null && info.groupId.startsWith(entry.groupPrefix) && members.isEmpty() &&
            Election.shouldYield(info.epoch, selfShort, entry.epoch, entry.coordinatorShort)
        ) {
            link.log("Yielding to coordinator ${entry.coordinatorShort} (epoch ${entry.epoch})")
            stopCoordinating()
            target = JoinTarget(entry.groupPrefix)
            _state.update { it.copy(phase = GroupPhase.RECOVERING, isCoordinator = false, floors = emptyList()) }
            connectTo(entry)
            return
        }
        val t = target ?: return
        if (t.endpointId == null && entry.groupPrefix == t.groupPrefix) connectTo(entry)
    }

    override fun onEndpointLost(endpointId: String) {
        if (radar.remove(endpointId) != null) publishRadar()
    }

    override fun onPeerReady(peer: LinkPeer) {
        if (s.isCoordinator) {
            unjoined[peer.deviceId] = peer
            scope.launch {
                delay(10_000)
                if (unjoined[peer.deviceId] === peer) {
                    unjoined.remove(peer.deviceId)
                    link.disconnect(peer.endpointId)
                }
            }
            return
        }
        val t = target
        if (t == null || t.endpointId != peer.endpointId) {
            link.disconnect(peer.endpointId)
            return
        }
        val proof = t.invite?.let { Invites.proof(it.token, it.groupId, selfId, peer.deviceId) }
        coordinator = peer
        link.send(peer, GroupCodec.encode(GroupMsg.Join(t.groupPrefix, nickname(), s.channelId, proof)))
    }

    override fun onPeerLost(peer: LinkPeer) {
        unjoined.remove(peer.deviceId)
        if (s.isCoordinator) {
            if (members[peer.deviceId]?.endpointId == peer.endpointId) {
                members.remove(peer.deviceId)
                memberGone(peer.deviceId)
            }
            return
        }
        if (coordinator?.endpointId == peer.endpointId) {
            coordinator = null
            if (s.phase == GroupPhase.JOINED) coordinatorLost()
            else retryConnect("connection lost while joining")
        }
    }

    override fun onConnectFailed(endpointId: String, reason: String) {
        if (target?.endpointId == endpointId) retryConnect(reason)
    }

    override fun onMessage(peer: LinkPeer, bytes: ByteArray) {
        val msg = try {
            GroupCodec.decode(bytes)
        } catch (e: GroupCodecException) {
            link.log("Bad group message from ${peer.nickname}: ${e.message}")
            return
        }
        if (s.isCoordinator) {
            if (msg is GroupMsg.Join) return onJoin(peer, msg)
            if (members[peer.deviceId]?.endpointId != peer.endpointId) return // not admitted
            fromMember(peer.deviceId, msg)
        } else if (coordinator?.endpointId == peer.endpointId) {
            fromCoordinator(msg)
        }
    }

    // =============================== coordinator ===============================

    private fun becomeCoordinator(base: GroupInfo, channelId: Int) {
        val nick = nickname()
        val others = base.members.filter { it.deviceId != selfId }.map { it.copy(online = false) }
        val channel = if (base.channel(channelId) != null) channelId else base.channels.first().id
        val info = base.copy(coordinatorId = selfId, members = listOf(Member(selfId, nick, channel, true)) + others)
        coordinator = null
        target = null
        timeoutJob?.cancel()
        floorControl.clear()
        members.clear()
        _state.update {
            it.copy(phase = GroupPhase.JOINED, info = info, isCoordinator = true, channelId = channel, floors = emptyList(),
                joiningName = null, tx = TxState.IDLE, message = null)
        }
        persist()
        voice.open()
        feedback.cue(Cue.JOINED)
        link.log("Coordinating ${info.name} (epoch ${info.epoch})")
        scope.launch {
            val err = link.startAdvertising(Advert.encode(info))
            if (err != null) _state.update { it.copy(message = err.message, radioProblem = err.reason.fixable()) }
        }
        updateLonelyScan()
        coordinatorJob?.cancel()
        coordinatorJob = scope.launch {
            while (isActive) {
                delay(1_000)
                val expired = floorControl.expire(clock())
                expired.forEach { deliver(it.speakerId, GroupMsg.FloorDeny(it.channelId, "Time limit reached")) }
                if (expired.isNotEmpty()) broadcastFloors()
            }
        }
    }

    private fun stopCoordinating() {
        coordinatorJob?.cancel()
        link.stopAdvertising()
        // Clear first: disconnect() calls back into onPeerLost.
        val peers = members.values + unjoined.values
        members.clear()
        unjoined.clear()
        floorControl.clear()
        peers.forEach { link.disconnect(it.endpointId) }
    }

    /** While nobody is connected, look for a duplicate coordinator of this group (partition healing). */
    private fun updateLonelyScan() {
        if (!s.isCoordinator) return
        if (members.isEmpty()) scope.launch { link.startDiscovery() }
        else if (!s.scanning) link.stopDiscovery()
    }

    private fun onJoin(peer: LinkPeer, msg: GroupMsg.Join) {
        val info = s.info ?: return
        unjoined.remove(peer.deviceId)
        val known = info.member(peer.deviceId) != null
        val reason = when {
            !info.groupId.startsWith(msg.groupPrefix) -> "Different group"
            !known && info.onlineCount >= GroupInfo.MAX_MEMBERS -> "Group is full"
            info.visibility == Visibility.OPEN || known -> null
            msg.proof == null -> "Invite-only. Scan the host's QR code."
            !Invites.verify(info, msg.proof, peer.deviceId, wallClock()) -> "Invite expired or invalid. Ask for a fresh QR code."
            else -> null
        }
        if (reason != null) {
            link.log("Refused ${peer.nickname}: $reason")
            link.send(peer, GroupCodec.encode(GroupMsg.Reject(reason)))
            scope.launch {
                delay(1_000)
                link.disconnect(peer.endpointId)
            }
            return
        }
        members[peer.deviceId] = peer
        val channel = if (info.channel(msg.channelId) != null) msg.channelId else info.channels.first().id
        val member = Member(peer.deviceId, msg.nickname.ifBlank { peer.nickname }, channel, true)
        val updated = info.copy(members = info.members.filter { it.deviceId != peer.deviceId } + member)
        setInfo(updated)
        link.log("${member.nickname} joined")
        link.send(peer, GroupCodec.encode(GroupMsg.Welcome(updated, floorControl.floors)))
        broadcast(GroupMsg.Update(updated), except = peer.deviceId)
        updateLonelyScan()
    }

    private fun memberGone(deviceId: String) {
        val info = s.info ?: return
        setInfo(info.copy(members = info.members.map { if (it.deviceId == deviceId) it.copy(online = false) else it }))
        broadcast(GroupMsg.Update(s.info!!))
        if (floorControl.releaseAll(deviceId)) broadcastFloors()
        updateLonelyScan()
    }

    private fun fromMember(from: String, msg: GroupMsg) {
        val info = s.info ?: return
        val member = info.member(from) ?: return
        when (msg) {
            is GroupMsg.Tune -> {
                if (info.channel(msg.channelId) == null) return
                if (floorControl.releaseAll(from)) broadcastFloors()
                updateMembers { if (it.deviceId == from) it.copy(channelId = msg.channelId) else it }
            }
            is GroupMsg.FloorRequest -> {
                val granted = member.channelId == msg.channelId &&
                    floorControl.request(msg.channelId, from, member.nickname, clock())
                if (granted) {
                    deliver(from, GroupMsg.FloorGrant(msg.channelId))
                    broadcastFloors()
                } else {
                    deliver(from, GroupMsg.FloorDeny(msg.channelId, "Channel busy"))
                }
            }
            is GroupMsg.FloorRelease -> if (floorControl.release(msg.channelId, from)) broadcastFloors()
            is GroupMsg.Audio -> relay(from, msg)
            is GroupMsg.EditChannel -> if (from == info.creatorId) editChannel(info, msg)
            GroupMsg.RotateInvite -> if (from == info.creatorId) {
                setInfo(info.copy(inviteToken = randomHex(16), inviteExpiresAt = wallClock() + Invites.VALIDITY_MS))
                broadcast(GroupMsg.Update(s.info!!))
            }
            GroupMsg.Leave -> members.remove(from)?.let {
                link.disconnect(it.endpointId)
                memberGone(from)
            }
            else -> Unit
        }
    }

    private fun editChannel(info: GroupInfo, msg: GroupMsg.EditChannel) {
        val name = msg.name
        val channels = when {
            msg.channelId == 0 && name != null -> {
                if (info.channels.size >= GroupInfo.MAX_CHANNELS) return
                val id = (1..99).first { id -> info.channels.none { it.id == id } }
                (info.channels + Channel(id, name)).sortedBy { it.id }
            }
            name == null -> {
                if (info.channels.size <= 1 || info.channel(msg.channelId) == null) return
                info.channels.filter { it.id != msg.channelId }
            }
            else -> info.channels.map { if (it.id == msg.channelId) it.copy(name = name) else it }
        }
        val fallback = channels.first().id
        val members = info.members.map { m -> if (channels.none { it.id == m.channelId }) m.copy(channelId = fallback) else m }
        floorControl.floors.filter { f -> channels.none { it.id == f.channelId } }
            .forEach { floorControl.release(it.channelId, it.speakerId) }
        setInfo(info.copy(channels = channels, members = members))
        broadcast(GroupMsg.Update(s.info!!))
        broadcastFloors()
        // The coordinator's own view follows the same rule members apply on Update.
        if (channels.none { it.id == s.channelId }) {
            _state.update { it.copy(channelId = fallback, previousChannelId = null) }
            voice.resetPlayback()
            persist()
        }
    }

    private fun relay(from: String, msg: GroupMsg.Audio) {
        val info = s.info ?: return
        if (floorControl.holder(msg.channelId) != from) return // only the floor holder may transmit
        val bytes = GroupCodec.encode(msg)
        var relayed = 0
        for (m in info.members) {
            if (!m.online || m.channelId != msg.channelId || m.deviceId == from) continue
            if (m.deviceId == selfId) playIfListening(msg)
            else members[m.deviceId]?.let { link.send(it, bytes, droppable = true); relayed++ }
        }
        if (relayed > 0) _state.update { it.copy(relayedFrames = it.relayedFrames + relayed) }
    }

    private fun updateMembers(transform: (Member) -> Member) {
        val info = s.info ?: return
        setInfo(info.copy(members = info.members.map(transform)))
        broadcast(GroupMsg.Update(s.info!!))
    }

    private fun broadcastFloors() {
        val floors = floorControl.floors
        broadcast(GroupMsg.Floors(floors))
        applyFloors(floors)
    }

    private fun broadcast(msg: GroupMsg, except: String? = null) {
        val bytes = GroupCodec.encode(msg)
        members.forEach { (id, peer) -> if (id != except) link.send(peer, bytes) }
    }

    /** Coordinator -> one member, including itself. */
    private fun deliver(to: String, msg: GroupMsg) {
        if (to == selfId) fromCoordinator(msg) else members[to]?.let { link.send(it, GroupCodec.encode(msg)) }
    }

    /** Member -> coordinator, including when this device is the coordinator. */
    private fun toCoordinator(msg: GroupMsg) {
        if (s.phase != GroupPhase.JOINED) return
        if (s.isCoordinator) fromMember(selfId, msg)
        else coordinator?.let { link.send(it, GroupCodec.encode(msg)) }
    }

    // =============================== member ===============================

    private fun startJoin(t: JoinTarget, name: String) {
        target = t
        _state.update { it.copy(phase = GroupPhase.CONNECTING, joiningName = name, message = null) }
        startRadar()
        radar.values.firstOrNull { it.groupPrefix == t.groupPrefix }?.let(::connectTo)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(joinTimeoutMs)
            if (s.phase == GroupPhase.CONNECTING) {
                resetToIdle("Couldn't join $name. Make sure the host has the group open and is within range.")
            }
        }
    }

    private fun connectTo(entry: RadarEntry) {
        val t = target ?: return
        t.endpointId = entry.endpointId
        t.attempts++
        link.connect(entry.endpointId)
    }

    private fun retryConnect(reason: String) {
        val t = target ?: return
        val endpoint = t.endpointId
        t.endpointId = null
        coordinator = null
        if (s.phase == GroupPhase.RECOVERING) {
            // Keep scanning; the election timer decides if we take over.
            scope.launch {
                delay(1_500)
                if (target === t && t.endpointId == null) radar.values.firstOrNull { it.groupPrefix == t.groupPrefix }?.let(::connectTo)
            }
            return
        }
        if (t.attempts >= 3 || endpoint == null) {
            resetToIdle("Couldn't connect: $reason")
            return
        }
        scope.launch {
            delay(1_500)
            if (target === t && t.endpointId == null) radar[endpoint]?.let(::connectTo)
        }
    }

    private fun fromCoordinator(msg: GroupMsg) {
        when (msg) {
            is GroupMsg.Welcome -> onWelcome(msg)
            is GroupMsg.Update -> {
                val channelGone = msg.info.channel(s.channelId) == null
                setInfo(msg.info)
                if (channelGone) {
                    _state.update { it.copy(channelId = msg.info.channels.first().id, previousChannelId = null) }
                    voice.resetPlayback()
                    persist()
                }
            }
            is GroupMsg.Floors -> applyFloors(msg.floors)
            is GroupMsg.Reject -> resetToIdle(msg.reason)
            is GroupMsg.FloorGrant -> if (s.tx == TxState.REQUESTING && msg.channelId == s.channelId) {
                _state.update { it.copy(tx = TxState.TALKING, txStartedAt = clock()) }
                feedback.cue(Cue.TALK_PERMIT)
                while (pending.isNotEmpty()) sendAudio(pending.removeFirst())
            }
            is GroupMsg.FloorDeny -> if (s.tx == TxState.REQUESTING || s.tx == TxState.TALKING) {
                voice.stopCapture()
                pending.clear()
                feedback.cue(Cue.BUSY)
                val note = msg.reason.takeIf { it != "Channel busy" }
                _state.update { it.copy(tx = TxState.DENIED, txStartedAt = null, message = note ?: it.message) }
                deniedJob = scope.launch {
                    delay(1_200)
                    if (s.tx == TxState.DENIED) _state.update { it.copy(tx = TxState.IDLE) }
                }
            }
            is GroupMsg.Audio -> playIfListening(msg)
            else -> Unit
        }
    }

    private fun onWelcome(msg: GroupMsg.Welcome) {
        timeoutJob?.cancel()
        val wasRecovering = s.phase == GroupPhase.RECOVERING
        target = null
        val saved = savedFor(msg.info.groupId)
        val wanted = if (wasRecovering) s.channelId else saved?.channelId ?: s.channelId
        val channel = if (msg.info.channel(wanted) != null) wanted else msg.info.member(selfId)?.channelId ?: msg.info.channels.first().id
        _state.update {
            it.copy(
                phase = GroupPhase.JOINED, info = msg.info, isCoordinator = false, channelId = channel,
                favorites = if (wasRecovering) it.favorites else saved?.favorites ?: emptySet(),
                joiningName = null, message = null, scanning = false,
            )
        }
        applyFloors(msg.floors)
        if (!wasRecovering) voice.open()
        link.stopDiscovery()
        radar.clear()
        publishRadar()
        persist()
        feedback.cue(Cue.JOINED)
        if (msg.info.member(selfId)?.channelId != channel) toCoordinator(GroupMsg.Tune(channel))
    }

    /** The coordinator vanished: wait for a successor, or become it if we rank first. */
    private fun coordinatorLost() {
        val info = s.info ?: return
        if (s.tx != TxState.IDLE) {
            voice.stopCapture()
            pending.clear()
        }
        voice.resetPlayback()
        feedback.cue(Cue.LOST)
        val rank = Election.rank(info, selfId, info.coordinatorId)
        link.log("Coordinator lost; my takeover rank is $rank")
        _state.update {
            it.copy(phase = GroupPhase.RECOVERING, tx = TxState.IDLE, txStartedAt = null, floors = emptyList(),
                reconnectAttempts = it.reconnectAttempts + 1)
        }
        val t = JoinTarget(info.groupId.take(Advert.PREFIX_LEN))
        target = t
        startRadar()
        radar.values.firstOrNull { it.groupPrefix == t.groupPrefix }?.let(::connectTo)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(Election.waitMs(rank))
            if (s.phase == GroupPhase.RECOVERING && coordinator == null) {
                if (t.endpointId != null) link.disconnect(t.endpointId!!)
                link.stopDiscovery()
                _state.update { it.copy(scanning = false) }
                becomeCoordinator(info.copy(epoch = info.epoch + 1), s.channelId)
            }
        }
    }

    // =============================== shared ===============================

    private fun onLocalFrame(frame: VoiceFrame) {
        when (s.tx) {
            TxState.TALKING -> sendAudio(frame)
            TxState.REQUESTING -> {
                pending.addLast(frame)
                // Keep only the newest 100 ms: older speech would make every listener lag behind for the whole turn.
                while (pending.size > MAX_PENDING_FRAMES) pending.removeFirst()
            }
            else -> Unit
        }
    }

    private fun sendAudio(frame: VoiceFrame) {
        val msg = GroupMsg.Audio(s.channelId, txSeq++, frame.codec, frame.payload)
        txBytesThisTurn += frame.payload.size
        _state.update { it.copy(sentFrames = it.sentFrames + 1, sentBytes = it.sentBytes + frame.payload.size) }
        if (s.isCoordinator) relay(selfId, msg) else coordinator?.let { link.send(it, GroupCodec.encode(msg), droppable = true) }
    }

    private fun playIfListening(msg: GroupMsg.Audio) {
        if (msg.channelId != s.channelId) return // frequency isolation
        val speaker = s.floors.firstOrNull { it.channelId == msg.channelId } ?: return
        if (speaker.speakerId == selfId) return
        _state.update { it.copy(receivedFrames = it.receivedFrames + 1) }
        voice.play(msg.seq, VoiceFrame(msg.codec, msg.payload))
    }

    private fun applyFloors(floors: List<Floor>) {
        val before = s.incomingSpeaker
        _state.update { it.copy(floors = floors) }
        val after = s.incomingSpeaker
        if (before?.speakerId != after?.speakerId) {
            voice.resetPlayback()
            if (after != null) feedback.cue(Cue.INCOMING)
        }
    }

    private fun setInfo(info: GroupInfo) {
        _state.update { it.copy(info = info) }
        persist()
    }

    private fun persist() {
        val info = s.info ?: return
        if (s.phase == GroupPhase.IDLE || s.phase == GroupPhase.CONNECTING) return
        store.put(SavedGroup(info, s.channelId, s.favorites))
    }

    private fun stepChannel(delta: Int) {
        val channels = s.info?.channels ?: return
        val i = channels.indexOfFirst { it.id == s.channelId }
        tune(channels[Math.floorMod(i + delta, channels.size)].id)
    }

    private fun resetToIdle(message: String?) {
        timeoutJob?.cancel()
        deniedJob?.cancel()
        val wasCoordinator = s.isCoordinator
        val endpoints = listOfNotNull(coordinator?.endpointId, target?.endpointId).distinct()
        coordinator = null
        target = null
        _state.update { it.copy(phase = GroupPhase.IDLE) }
        if (wasCoordinator) stopCoordinating()
        endpoints.forEach { link.disconnect(it) }
        voice.stopCapture()
        voice.close()
        link.stopDiscovery()
        radar.clear()
        _state.value = GroupUiState(selfId, message = message, reconnectAttempts = s.reconnectAttempts)
    }

    private fun savedFor(prefix: String) = store.saved.value.firstOrNull { it.info.groupId.startsWith(prefix) }

    private fun publishRadar() = _state.update { it.copy(radar = radar.values.toList()) }

    private fun randomHex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).toHex()
}

private const val MAX_PENDING_FRAMES = 5

private fun TransportException.Reason.fixable() =
    this == TransportException.Reason.PERMISSION || this == TransportException.Reason.RADIO
