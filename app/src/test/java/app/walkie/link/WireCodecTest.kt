package app.walkie.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WireCodecTest {
    private val nonce = ByteArray(WireCodec.NONCE_BYTES) { it.toByte() }

    @Test fun helloRoundTrip() {
        val hello = WireMessage.Hello("Zoë", byteArrayOf(1, 2, 3), nonce)
        val decoded = WireCodec.decode(WireCodec.encode(hello)) as WireMessage.Hello
        assertEquals("Zoë", decoded.nickname)
        assertArrayEquals(hello.publicKey, decoded.publicKey)
        assertArrayEquals(nonce, decoded.nonce)
    }

    @Test fun authRoundTrip() {
        val decoded = WireCodec.decode(WireCodec.encode(WireMessage.Auth(byteArrayOf(9, 8, 7)))) as WireMessage.Auth
        assertArrayEquals(byteArrayOf(9, 8, 7), decoded.signature)
    }

    @Test fun pingPongRoundTrip() {
        assertEquals(WireMessage.Ping(7, 123_456_789L), WireCodec.decode(WireCodec.encode(WireMessage.Ping(7, 123_456_789L))))
        assertEquals(WireMessage.Pong(-1, Long.MAX_VALUE), WireCodec.decode(WireCodec.encode(WireMessage.Pong(-1, Long.MAX_VALUE))))
    }

    @Test fun pingFrameIsSmall() = assertEquals(14, WireCodec.encode(WireMessage.Ping(1, 1)).size)

    @Test fun rejectsUnsupportedVersion() {
        val bytes = WireCodec.encode(WireMessage.Ping(1, 1)).also { it[0] = 2 }
        assertThrows(WireException::class.java) { WireCodec.decode(bytes) }
    }

    @Test fun rejectsTruncated() {
        val bytes = WireCodec.encode(WireMessage.Ping(1, 1))
        assertThrows(WireException::class.java) { WireCodec.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(WireException::class.java) { WireCodec.decode(ByteArray(0)) }
    }

    @Test fun rejectsTrailingBytes() {
        val bytes = WireCodec.encode(WireMessage.Ping(1, 1)) + 0
        assertThrows(WireException::class.java) { WireCodec.decode(bytes) }
    }

    @Test fun rejectsUnknownType() {
        assertThrows(WireException::class.java) { WireCodec.decode(byteArrayOf(1, 99)) }
    }

    @Test fun rejectsBadNonceAndOversizedFields() {
        val shortNonce = WireCodec.encode(WireMessage.Hello("a", byteArrayOf(1), ByteArray(4)))
        assertThrows(WireException::class.java) { WireCodec.decode(shortNonce) }
        val hugeKey = WireCodec.encode(WireMessage.Hello("a", ByteArray(1000), nonce))
        assertThrows(WireException::class.java) { WireCodec.decode(hugeKey) }
    }
}
