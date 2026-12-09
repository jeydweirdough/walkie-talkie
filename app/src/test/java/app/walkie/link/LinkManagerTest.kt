package app.walkie.link

import app.walkie.identity.SoftwareSigner
import app.walkie.transport.FakeNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SIMULATED transport only — this does not validate real radios. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkManagerTest {
    private class Recorder : LinkListener {
        val ready = mutableListOf<LinkPeer>()
        val lost = mutableListOf<LinkPeer>()
        val failed = mutableListOf<String>()
        val messages = mutableListOf<String>()
        override fun onPeerReady(peer: LinkPeer) { ready += peer }
        override fun onPeerLost(peer: LinkPeer) { lost += peer }
        override fun onConnectFailed(endpointId: String, reason: String) { failed += reason }
        override fun onMessage(peer: LinkPeer, bytes: ByteArray) { messages += String(bytes) }
    }

    private class Side(net: FakeNetwork, id: String, scope: CoroutineScope, clock: () -> Long, signer: SoftwareSigner = SoftwareSigner()) {
        val transport = net.node(id)
        val link = LinkManager(transport, signer, { id }, scope, clock)
        val rec = Recorder().also { link.listener = it }
    }

    private fun TestScope.setup(hostSigner: SoftwareSigner = SoftwareSigner()): Triple<FakeNetwork, Side, Side> {
        val net = FakeNetwork()
        val clock = { testScheduler.currentTime }
        return Triple(net, Side(net, "H", backgroundScope, clock, hostSigner), Side(net, "C", backgroundScope, clock))
    }

    @Test fun mutualHandshakeAuthenticatesBothSides() = runTest {
        val (_, host, client) = setup()
        host.link.startAdvertising("G1|x")
        client.link.connect("H")
        runCurrent()
        assertEquals(client.link.localDeviceId, host.rec.ready.single().deviceId)
        assertEquals(host.link.localDeviceId, client.rec.ready.single().deviceId)
    }

    @Test fun appMessagesFlowOnlyAfterAuthentication() = runTest {
        val (_, host, client) = setup()
        host.link.startAdvertising("G1|x")
        client.link.connect("H")
        runCurrent()
        client.link.send(client.rec.ready.single(), "hello".toByteArray())
        runCurrent()
        assertEquals(listOf("hello"), host.rec.messages)
    }

    @Test fun relayedConnectionWithDifferentChannelTokensIsRejected() = runTest {
        val (net, host, client) = setup()
        net.tokenFor = { self, _ -> self.toByteArray() } // each side sees a different channel: MITM
        host.link.startAdvertising("G1|x")
        client.link.connect("H")
        runCurrent()
        assertTrue(host.rec.ready.isEmpty() && client.rec.ready.isEmpty())
    }

    @Test fun impostorKeyIsRejected() = runTest {
        val (_, host, client) = setup(hostSigner = SoftwareSigner.impostor())
        host.link.startAdvertising("G1|x")
        client.link.connect("H")
        runCurrent()
        assertTrue(client.rec.ready.isEmpty())
        assertTrue(client.rec.failed.isNotEmpty())
    }

    @Test fun incomingConnectionRejectedWhenNotHosting() = runTest {
        val (_, host, client) = setup()
        host.transport.advertisingName = "stale" // radio says advertising, link layer isn't hosting
        client.link.connect("H")
        runCurrent()
        assertTrue(host.rec.ready.isEmpty() && client.rec.ready.isEmpty())
    }

    @Test fun silentPeerIsReportedLostAfterLivenessTimeout() = runTest {
        val (_, host, client) = setup()
        host.link.startAdvertising("G1|x")
        client.link.connect("H")
        runCurrent()
        host.transport.outgoingFilter = { null } // host goes silent but the radio link stays "up"
        advanceTimeBy(12_000)
        runCurrent()
        assertEquals(1, client.rec.lost.size)
        assertTrue(client.link.state.value.peers.none { it.ready })
    }
}
