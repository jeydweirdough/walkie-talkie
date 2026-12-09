package app.walkie.group

import app.walkie.audio.Codecs
import app.walkie.audio.JitterBuffer
import app.walkie.audio.MuLaw
import app.walkie.audio.Resampler
import app.walkie.audio.VoiceDsp
import app.walkie.audio.VoiceFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class GroupPureTest {
    private val gid = "0123456789abcdef0123456789abcdef"
    private val info = GroupInfo(
        groupId = gid, name = "Crew", creatorId = "c".repeat(32), visibility = Visibility.INVITE_ONLY,
        coordinatorId = "a".repeat(32), epoch = 3, channels = GroupInfo.DEFAULT_CHANNELS,
        members = listOf(Member("a".repeat(32), "Ana", 1, true), Member("b".repeat(32), "Ben", 2, false)),
        inviteToken = "ff".repeat(16), inviteExpiresAt = 5_000,
    )

    @Test fun controlMessagesRoundTrip() {
        val msgs = listOf(
            GroupMsg.Join("0123456789ab", "Ana", 2, "proof"), GroupMsg.Join("0123456789ab", "Ana", 1, null),
            GroupMsg.Welcome(info, listOf(Floor(1, "x", "Xi"))), GroupMsg.Update(info), GroupMsg.Floors(emptyList()),
            GroupMsg.Reject("no"), GroupMsg.Tune(3), GroupMsg.FloorRequest(1), GroupMsg.FloorRelease(1),
            GroupMsg.FloorGrant(1), GroupMsg.FloorDeny(1, "busy"), GroupMsg.EditChannel(0, "New"),
            GroupMsg.EditChannel(2, null), GroupMsg.RotateInvite, GroupMsg.Leave,
        )
        msgs.forEach { assertEquals(it, GroupCodec.decode(GroupCodec.encode(it))) }
    }

    @Test fun audioRoundTripsCompactly() {
        val a = GroupMsg.Audio(5, 123456, Codecs.OPUS, ByteArray(50) { it.toByte() })
        val bytes = GroupCodec.encode(a)
        assertEquals(57, bytes.size)
        val b = GroupCodec.decode(bytes) as GroupMsg.Audio
        assertEquals(listOf(5, 123456, Codecs.OPUS), listOf(b.channelId, b.seq, b.codec))
        assertArrayEquals(a.payload, b.payload)
    }

    @Test(expected = GroupCodecException::class) fun garbageIsRejected() {
        GroupCodec.decode(byteArrayOf(1, '{'.code.toByte()))
    }

    @Test fun advertRoundTripAndRejectsJunk() {
        val e = Advert.decode("ep", Advert.encode(info))!!
        assertEquals(gid.take(12), e.groupPrefix)
        assertFalse(e.open)
        assertEquals(3, e.epoch)
        assertEquals("aaaaaaaa", e.coordinatorShort)
        assertEquals("Crew", e.name)
        assertNull(Advert.decode("ep", "1|abcd|Ben"))
        assertNull(Advert.decode("ep", "G1|XYZ|o|1|aaaa|x"))
    }

    @Test fun inviteUriRoundTripAndProofBinding() {
        val code = InviteCode(gid, "Crew & co", "ff".repeat(16), 5_000)
        assertEquals(code, InviteCode.parse(code.toUri()))
        assertNull(InviteCode.parse("https://example.com"))
        val joiner = "b".repeat(32)
        val proof = Invites.proof(code.token, gid, joiner, info.coordinatorId)
        assertTrue(Invites.verify(info, proof, joiner, now = 1_000))
        assertFalse(Invites.verify(info, proof, "d".repeat(32), now = 1_000)) // replay by someone else
        assertFalse(Invites.verify(info, proof, joiner, now = 6_000)) // expired
        assertFalse(Invites.verify(info.copy(inviteToken = "ee".repeat(16)), proof, joiner, now = 1_000)) // rotated
        assertFalse(code.toUri().contains("key"))
    }

    @Test fun floorIsExclusivePerChannelAndTimesOut() {
        val f = FloorControl(maxTalkMs = 1_000)
        assertTrue(f.request(1, "a", "A", 0))
        assertFalse(f.request(1, "b", "B", 10))
        assertTrue(f.request(2, "b", "B", 10)) // other frequency is independent
        assertTrue(f.request(1, "a", "A", 20)) // re-request by holder is fine
        assertEquals(listOf(1, 2), f.expire(1_100).map { it.channelId }.sorted())
        assertTrue(f.floors.isEmpty())
        f.request(3, "a", "A", 0)
        assertTrue(f.request(4, "a", "A", 0)) // moving releases the old one
        assertEquals(listOf(4), f.floors.map { it.channelId })
    }

    @Test fun electionIsDeterministicAndExcludesLostCoordinator() {
        val members = listOf("c1", "a1", "b1", "d1").map { Member(it, it, 1, it != "d1") }
        val i = info.copy(members = members, coordinatorId = "a1")
        assertEquals(0, Election.rank(i, "b1", lostCoordinatorId = "a1"))
        assertEquals(1, Election.rank(i, "c1", lostCoordinatorId = "a1"))
        assertTrue(Election.waitMs(0) < Election.waitMs(1))
        assertTrue(Election.shouldYield(1, "aaaa", 2, "ffff"))
        assertTrue(Election.shouldYield(2, "bbbb", 2, "aaaa"))
        assertFalse(Election.shouldYield(2, "aaaa", 2, "bbbb"))
    }

    private fun frame(n: Int) = VoiceFrame(Codecs.OPUS, byteArrayOf(n.toByte()))

    @Test fun jitterBufferReordersAndDropsStale() {
        val j = JitterBuffer(targetFrames = 3)
        j.push(1, frame(1)); j.push(0, frame(0))
        assertNull(j.pop()) // still pre-buffering
        j.push(2, frame(2))
        assertEquals(listOf<Byte>(0, 1, 2), List(3) { j.pop()!!.payload[0] })
        j.push(1, frame(1)) // late duplicate
        assertEquals(1, j.lateOrStale)
    }

    @Test fun jitterBufferSkipsGapsAndIsBounded() {
        val j = JitterBuffer(targetFrames = 1, capacity = 4)
        j.push(0, frame(0))
        assertEquals(0.toByte(), j.pop()!!.payload[0])
        j.push(5, frame(5))
        assertNull(j.pop()); assertNull(j.pop())
        assertEquals(5.toByte(), j.pop()!!.payload[0])
        repeat(10) { j.push(100 + it, frame(it)) }
        assertEquals(4, j.size)
        assertEquals(6, j.overflow)
    }

    @Test fun jitterBufferCatchesUpAfterABurstInsteadOfStayingLate() {
        val j = JitterBuffer(targetFrames = 3)
        repeat(3) { j.push(it, frame(it)) }
        j.pop() // playing
        repeat(12) { j.push(3 + it, frame(3 + it)) } // radio stalled, then flushed 240 ms at once
        j.pop()
        assertTrue("backlog trimmed to target", j.size <= 3)
        assertTrue(j.trimmed > 0)
    }

    @Test fun muLawRoundTripIsClose() {
        val pcm = ShortArray(320) { (8_000 * sin(it / 5.0)).toInt().toShort() }
        val back = MuLaw.decode(MuLaw.encode(pcm))
        pcm.indices.forEach { assertTrue(abs(pcm[it] - back[it]) <= maxOf(64, abs(pcm[it].toInt()) / 16)) }
    }

    @Test fun resamplerChangesLength() {
        assertEquals(320, Resampler.resample(ShortArray(960), 48_000, 16_000).size)
    }

    @Test fun dspAttenuatesSteadyNoiseButPassesSpeech() {
        val dsp = VoiceDsp()
        val rnd = java.util.Random(1)
        var noiseOut = 0.0
        repeat(100) {
            val n = ShortArray(320) { (rnd.nextGaussian() * 200).toInt().toShort() }
            dsp.process(n)
            if (it >= 90) noiseOut += n.sumOf { s -> abs(s.toInt()) }.toDouble() / 320
        }
        assertFalse(dsp.gateOpen)
        assertTrue(noiseOut / 10 < 120) // attenuated below input level (~160 mean abs)
        val speech = ShortArray(320) { (6_000 * sin(it * 2 * Math.PI * 300 / 16_000)).toInt().toShort() }
        dsp.process(speech)
        assertTrue(dsp.gateOpen)
    }
}
