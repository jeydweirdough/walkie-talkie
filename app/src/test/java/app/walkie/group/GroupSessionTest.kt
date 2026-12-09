package app.walkie.group

import app.walkie.audio.Codecs
import app.walkie.audio.Cue
import app.walkie.audio.VoiceFrame
import app.walkie.audio.VoiceIo
import app.walkie.identity.SoftwareSigner
import app.walkie.link.LinkManager
import app.walkie.transport.FakeNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeVoice : VoiceIo {
    var capture: ((VoiceFrame) -> Unit)? = null
    val played = mutableListOf<Int>()
    var opened = false
    override fun open() { opened = true }
    override fun close() { opened = false }
    override fun startCapture(onFrame: (VoiceFrame) -> Unit): Boolean { capture = onFrame; return true }
    override fun stopCapture() { capture = null }
    override fun play(seq: Int, frame: VoiceFrame) { played += seq }
    override fun resetPlayback() = Unit
    fun speak(frames: Int) = repeat(frames) { capture?.invoke(VoiceFrame(Codecs.OPUS, byteArrayOf(1, 2, 3))) }
}

class MemStore : GroupStore {
    override val saved = MutableStateFlow<List<SavedGroup>>(emptyList())
    override fun put(group: SavedGroup) { saved.value = listOf(group) + saved.value.filter { it.info.groupId != group.info.groupId } }
    override fun remove(groupId: String) { saved.value = saved.value.filter { it.info.groupId != groupId } }
}

/**
 * Multi-phone group scenarios over the in-memory FakeNetwork.
 * SIMULATION ONLY — these do not count as physical-device validation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupSessionTest {
    private class Node(net: FakeNetwork, val id: String, scope: CoroutineScope, clock: () -> Long, maxTalkMs: Long) {
        val voice = FakeVoice()
        val cues = mutableListOf<Cue>()
        val store = MemStore()
        val link = LinkManager(net.node(id), SoftwareSigner(), { id }, scope, clock)
        val group = GroupSession(link, { id }, voice, { cues += it }, store, scope, clock, { 1_000_000L }, maxTalkMs = maxTalkMs)
        val s get() = group.state.value
    }

    private fun TestScope.nodes(vararg ids: String, maxTalkMs: Long = 60_000): List<Node> {
        val net = FakeNetwork()
        return ids.map { Node(net, it, backgroundScope, { testScheduler.currentTime }, maxTalkMs) }
    }

    private fun TestScope.joinOpen(member: Node) {
        member.group.startRadar(); runCurrent()
        member.group.join(member.s.radar.single()); runCurrent()
        assertEquals(GroupPhase.JOINED, member.s.phase)
    }

    @Test fun openGroupCanBeJoinedFromRadar() = runTest {
        val (host, member) = nodes("A", "B")
        host.group.createGroup("Crew", inviteOnly = false); runCurrent()
        joinOpen(member)
        assertEquals("Crew", member.s.info!!.name)
        assertEquals(2, host.s.info!!.onlineCount)
        assertEquals(5, member.s.info!!.channels.size)
        assertTrue(member.voice.opened)
        assertEquals(1, member.store.saved.value.size)
    }

    @Test fun inviteOnlyGroupNeedsValidQrInvite() = runTest {
        val (host, member, stranger) = nodes("A", "B", "C")
        host.group.createGroup("Stage", inviteOnly = true); runCurrent()
        member.group.startRadar(); runCurrent()
        member.group.join(member.s.radar.single()); runCurrent()
        assertEquals(GroupPhase.IDLE, member.s.phase)
        assertNotNull(member.s.message)

        member.group.joinWithInvite(host.group.currentInvite()!!); runCurrent()
        assertEquals(GroupPhase.JOINED, member.s.phase)

        val forged = host.group.currentInvite()!!.copy(token = "00".repeat(16))
        stranger.group.joinWithInvite(forged); runCurrent()
        assertEquals(GroupPhase.IDLE, stranger.s.phase)
        assertTrue(stranger.s.message!!.contains("invalid"))
        assertEquals(2, host.s.info!!.onlineCount)
    }

    @Test fun audioOnlyReachesListenersOnTheSameFrequency() = runTest {
        val (a, b, c) = nodes("A", "B", "C")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b); joinOpen(c)
        c.group.tune(2); runCurrent()

        a.group.pttDown(); runCurrent()
        assertEquals(TxState.TALKING, a.s.tx)
        a.voice.speak(3); runCurrent()
        assertEquals(listOf(0, 1, 2), b.voice.played)
        assertTrue(c.voice.played.isEmpty())
        assertEquals("A", b.s.incomingSpeaker?.speakerName)
        assertTrue(c.s.busy(1))
        assertFalse(c.s.busy(2))
    }

    @Test fun secondTalkerOnSameChannelIsDenied() = runTest {
        val (a, b) = nodes("A", "B")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b)
        a.group.pttDown(); runCurrent()
        b.group.pttDown(); runCurrent()
        assertEquals(TxState.DENIED, b.s.tx)
        assertTrue(Cue.BUSY in b.cues)
        a.group.pttUp(); runCurrent()
        advanceTimeBy(1_500); runCurrent()
        b.group.pttDown(); runCurrent()
        assertEquals(TxState.TALKING, b.s.tx)
    }

    @Test fun framesCapturedWhileWaitingForTheFloorAreSentAfterGrant() = runTest {
        val (a, b) = nodes("A", "B")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b)
        b.group.pttDown()
        b.voice.speak(2)
        runCurrent()
        assertEquals(TxState.TALKING, b.s.tx)
        assertEquals(listOf(0, 1), a.voice.played)
    }

    @Test fun switchingChannelReleasesTheFloor() = runTest {
        val (a, b) = nodes("A", "B")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b)
        b.group.pttDown(); runCurrent()
        assertTrue(a.s.busy(1))
        b.group.tune(3); runCurrent()
        assertEquals(TxState.IDLE, b.s.tx)
        assertFalse(a.s.busy(1))
        b.group.jumpBack(); runCurrent()
        assertEquals(1, b.s.channelId)
    }

    @Test fun transmissionTimeoutRevokesTheFloor() = runTest {
        val (a, b) = nodes("A", "B", maxTalkMs = 5_000)
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b)
        b.group.pttDown(); runCurrent()
        advanceTimeBy(6_500); runCurrent()
        assertTrue(b.s.tx == TxState.DENIED || b.s.tx == TxState.IDLE)
        assertTrue(a.s.floors.isEmpty())
    }

    @Test fun onlyTheCreatorEditsChannels() = runTest {
        val (a, b) = nodes("A", "B")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b)
        b.group.addChannel("Hack"); runCurrent()
        assertEquals(5, a.s.info!!.channels.size)
        a.group.addChannel("Stage"); runCurrent()
        assertEquals(6, b.s.info!!.channels.size)
        b.group.tune(2); runCurrent()
        a.group.removeChannel(2); runCurrent()
        assertEquals(1, b.s.channelId)
        assertEquals(1, a.s.info!!.member(b.link.localDeviceId)!!.channelId)
    }

    @Test fun membersElectANewCoordinatorWhenTheHostLeaves() = runTest {
        val (a, b, c) = nodes("A", "B", "C")
        a.group.createGroup("Crew", false); runCurrent()
        joinOpen(b); joinOpen(c)
        c.group.tune(4); runCurrent()

        a.group.leave(); runCurrent()
        assertEquals(GroupPhase.RECOVERING, b.s.phase)
        assertEquals(GroupPhase.RECOVERING, c.s.phase)

        advanceTimeBy(20_000); runCurrent()
        val (first, second) = listOf(b, c).sortedBy { it.link.localDeviceId }
        assertTrue(first.s.isCoordinator)
        assertEquals(GroupPhase.JOINED, second.s.phase)
        assertEquals(first.link.localDeviceId, second.s.info!!.coordinatorId)
        assertEquals(2, second.s.info!!.epoch)
        assertEquals(4, c.s.channelId) // kept its frequency through the failover
        assertEquals(1, second.s.reconnectAttempts)
    }
}
