package app.walkie.link

import app.walkie.identity.IdentitySigner
import app.walkie.identity.SoftwareSigner
import app.walkie.transport.FakeNetwork
import app.walkie.transport.FakeTransport
import app.walkie.transport.TransportEvent
import app.walkie.transport.TransportException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two-node link tests over a SIMULATED transport (not physical-device validation). */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkManagerTest {

    private class Node(val manager: LinkManager, val transport: FakeTransport, val signer: IdentitySigner) {
        val state get() = manager.state.value
        fun peer() = state.peers.single()
    }

    private val net = FakeNetwork()

    private fun TestScope.node(id: String, nick: String, signer: IdentitySigner = SoftwareSigner()): Node {
        val transport = net.node(id)
        val manager = LinkManager(transport, signer, { nick }, backgroundScope, clock = { testScheduler.currentTime })
        return Node(manager, transport, signer)
    }

    /** host = advertiser "A", finder = discoverer "B". Returns after both confirmed codes. */
    private fun TestScope.pair(host: Node, finder: Node) {
        host.manager.startHosting(); finder.manager.startFinding(); runCurrent()
        finder.manager.connect("A"); runCurrent()
        host.manager.confirm("B"); finder.manager.confirm("A"); runCurrent()
    }

    @Test fun twoDevicesDiscoverPairAndVerifyIdentities() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        a.manager.startHosting(); b.manager.startFinding(); runCurrent()

        assertEquals(listOf(NearbyEndpoint("A", a.manager.localDeviceId.take(8), "Ana")), b.state.nearby)

        b.manager.connect("A"); runCurrent()
        assertEquals(PeerPhase.CONFIRM_CODE, a.peer().phase)
        assertEquals(PeerPhase.CONFIRM_CODE, b.peer().phase)
        assertEquals(a.peer().authDigits, b.peer().authDigits)

        a.manager.confirm("B"); b.manager.confirm("A"); runCurrent()

        assertEquals(PeerPhase.READY, a.peer().phase)
        assertEquals(PeerPhase.READY, b.peer().phase)
        assertEquals(b.manager.localDeviceId, a.peer().deviceId)
        assertEquals(a.manager.localDeviceId, b.peer().deviceId)
        assertEquals("Ben", a.peer().nickname)
        assertTrue(a.peer().reachable && b.peer().reachable)
    }

    @Test fun nothingIsReachableUntilBothSidesConfirm() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        a.manager.startHosting(); b.manager.startFinding(); runCurrent()
        b.manager.connect("A"); runCurrent()
        b.manager.confirm("A"); runCurrent()

        assertEquals(PeerPhase.AWAITING_PEER, b.peer().phase)
        assertEquals(PeerPhase.CONFIRM_CODE, a.peer().phase)
        assertFalse(b.peer().reachable)
    }

    @Test fun rejectingCodeRemovesPeerOnBothSides() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        a.manager.startHosting(); b.manager.startFinding(); runCurrent()
        b.manager.connect("A"); runCurrent()
        a.manager.reject("B"); runCurrent()

        assertTrue(a.state.peers.isEmpty())
        assertTrue(b.state.peers.isEmpty())
    }

    @Test fun duplicateNicknamesAreDistinguishedByDeviceId() = runTest {
        val a = node("A", "Sam"); val b = node("B", "Sam")
        pair(a, b)
        assertEquals("Sam", a.peer().nickname)
        assertEquals(b.manager.localDeviceId, a.peer().deviceId)
        assertTrue(a.peer().deviceId != a.manager.localDeviceId)
    }

    @Test fun impostorSignatureIsRejected() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Mallory", SoftwareSigner.impostor())
        pair(a, b)

        assertTrue(a.state.peers.isEmpty())
        assertEquals("Peer identity signature invalid", a.state.lastError)
        assertTrue(b.state.peers.none { it.phase == PeerPhase.READY })
    }

    @Test fun handshakeTimesOutWhenPeerIsSilent() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        b.transport.outgoingFilter = { null }
        pair(a, b)
        assertEquals(PeerPhase.HANDSHAKING, a.peer().phase)

        advanceTimeBy(12_000); runCurrent()
        assertTrue(a.state.peers.isEmpty())
        assertEquals("Handshake timed out", a.state.lastError)
    }

    @Test fun heartbeatMeasuresLatencyWithoutSequenceGaps() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        advanceTimeBy(10_100); runCurrent()

        val p = b.peer()
        assertEquals(5, p.pingsSent)
        assertEquals(5, p.pongsReceived)
        assertEquals(0L, p.rttMs)
        assertEquals(0, a.peer().seqGaps)
    }

    @Test fun silentPeerBecomesUnreachableThenRecovers() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        a.transport.outgoingFilter = { null }
        advanceTimeBy(8_100); runCurrent()
        assertFalse(b.peer().reachable)
        assertEquals(PeerPhase.READY, b.peer().phase)

        a.transport.outgoingFilter = { it }
        advanceTimeBy(4_100); runCurrent()
        assertTrue(b.peer().reachable)
    }

    @Test fun sequenceGapsAreCounted() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        var n = 0
        a.transport.outgoingFilter = { bytes -> if (bytes[1].toInt() == 3 && n++ == 1) null else bytes } // drop 2nd ping
        advanceTimeBy(6_100); runCurrent()
        assertEquals(1, b.peer().seqGaps)
    }

    @Test fun malformedFrameDropsTheLink() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        a.transport.emit(TransportEvent.Received("B", byteArrayOf(7, 7, 7))); runCurrent()
        assertTrue(a.state.peers.isEmpty())
        assertNotNull(a.state.lastError)
    }

    @Test fun discoveryStopsOnceLinkedToSaveBattery() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        assertFalse(b.state.discovering)
        assertFalse(b.transport.discovering)
        assertTrue(a.state.advertising)
    }

    @Test fun unexpectedLossAutoReconnectsAndReverifiesWithoutPrompt() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)

        net.breakLink("A", "B"); runCurrent()
        assertTrue(a.state.peers.isEmpty())
        assertEquals(listOf("Ana"), b.state.reconnecting)
        assertTrue(b.state.discovering)

        advanceTimeBy(4_100); runCurrent()
        assertEquals(1, b.state.reconnectAttempts)
        assertEquals(PeerPhase.READY, b.peer().phase)
        assertEquals(PeerPhase.READY, a.peer().phase)
        assertEquals(a.manager.localDeviceId, b.peer().deviceId)
        assertTrue(b.state.reconnecting.isEmpty())
    }

    @Test fun manualDisconnectDoesNotReconnect() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        b.manager.disconnect("A"); runCurrent()
        advanceTimeBy(10_000); runCurrent()

        assertTrue(a.state.peers.isEmpty())
        assertTrue(b.state.peers.isEmpty())
        assertEquals(0, b.state.reconnectAttempts)
    }

    @Test fun reconnectGivesUpAfterMaxAttempts() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        net.breakLink("A", "B"); runCurrent()
        a.transport.outgoingFilter = { null } // host comes back but never completes a handshake

        advanceTimeBy(60_000); runCurrent()
        assertEquals(3, b.state.reconnectAttempts)
        assertTrue(b.state.reconnecting.isEmpty())
        assertEquals("Could not reconnect to Ana", b.state.lastError)
    }

    @Test fun stopAllResetsState() = runTest {
        val a = node("A", "Ana"); val b = node("B", "Ben")
        pair(a, b)
        a.manager.stopAll(); runCurrent()
        assertFalse(a.state.advertising)
        assertTrue(a.state.peers.isEmpty())
        assertTrue(b.state.peers.isEmpty() || b.state.reconnecting.isNotEmpty())
        assertNull(a.transport.advertisingName)
    }

    @Test fun alreadyRunningCountsAsStarted() = runTest {
        val a = node("A", "Ana")
        a.transport.nextStartFailure = TransportException(TransportException.Reason.ALREADY_ACTIVE, "Already running")
        a.manager.startHosting(); runCurrent()
        assertTrue(a.state.advertising)
        assertNull(a.state.lastError)
    }

    @Test fun radioErrorIsReportedAsFixableSetupProblem() = runTest {
        val a = node("A", "Ana")
        a.transport.nextStartFailure = TransportException(TransportException.Reason.RADIO, "Bluetooth or Wi-Fi isn't ready.")
        a.manager.startFinding(); runCurrent()
        assertFalse(a.state.discovering)
        assertTrue(a.state.setupNeeded)
        assertEquals("Can't search. Bluetooth or Wi-Fi isn't ready.", a.state.lastError)

        a.manager.startFinding(); runCurrent() // retry after fixing
        assertTrue(a.state.discovering)
        assertFalse(a.state.setupNeeded)
        assertNull(a.state.lastError)
    }

    @Test fun permissionErrorIsFixableButOtherErrorsAreNot() = runTest {
        val a = node("A", "Ana")
        a.transport.nextStartFailure = TransportException(TransportException.Reason.PERMISSION, "Permission needed.")
        a.manager.startHosting(); runCurrent()
        assertTrue(a.state.setupNeeded)

        a.manager.clearError()
        a.transport.nextStartFailure = TransportException(TransportException.Reason.OTHER, "Nearby error 13")
        a.manager.startHosting(); runCurrent()
        assertFalse(a.state.setupNeeded)
        assertFalse(a.state.advertising)
    }
}
