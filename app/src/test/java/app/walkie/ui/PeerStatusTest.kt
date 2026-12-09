package app.walkie.ui

import app.walkie.link.Peer
import app.walkie.link.PeerPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerStatusTest {
    private fun peer(phase: PeerPhase, responsive: Boolean) = Peer("e", "Ana", phase, outgoing = true, responsive = responsive)

    @Test fun onlyResponsiveReadyPeerIsReachable() {
        PeerPhase.entries.forEach { phase ->
            listOf(true, false).forEach { responsive ->
                val p = peer(phase, responsive)
                val expected = phase == PeerPhase.READY && responsive
                assertEquals(expected, p.reachable)
                assertEquals(expected, peerStatus(p).contains("Reachable"))
            }
        }
    }

    @Test fun unresponsiveReadyPeerSaysNotResponding() {
        assertTrue(peerStatus(peer(PeerPhase.READY, false)).contains("Not responding"))
        assertFalse(peer(PeerPhase.HANDSHAKING, true).reachable)
    }
}
