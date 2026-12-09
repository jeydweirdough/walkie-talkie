package app.walkie.link

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/** Link-layer control messages. Frame: [protocolVersion:u8][type:u8][payload]. */
sealed interface WireMessage {
    class Hello(val nickname: String, val publicKey: ByteArray, val nonce: ByteArray) : WireMessage
    class Auth(val signature: ByteArray) : WireMessage
    data class Ping(val seq: Int, val sentAtMs: Long) : WireMessage
    data class Pong(val seq: Int, val sentAtMs: Long) : WireMessage

    /** Opaque application payload, only accepted after authentication. */
    class App(val payload: ByteArray) : WireMessage
}

class WireException(message: String) : Exception(message)

object WireCodec {
    const val PROTOCOL_VERSION = 1
    const val NONCE_BYTES = 16
    private const val MAX_KEY_BYTES = 256
    private const val MAX_SIG_BYTES = 128
    private const val MAX_NICK_BYTES = 96

    private const val T_HELLO = 1
    private const val T_AUTH = 2
    private const val T_PING = 3
    private const val T_PONG = 4
    private const val T_APP = 5
    const val MAX_APP_BYTES = 30_000

    fun encode(message: WireMessage): ByteArray {
        val bytes = ByteArrayOutputStream(64)
        DataOutputStream(bytes).use { out ->
            out.writeByte(PROTOCOL_VERSION)
            when (message) {
                is WireMessage.Hello -> {
                    out.writeByte(T_HELLO)
                    out.writeBlob(message.nickname.toByteArray(Charsets.UTF_8))
                    out.writeBlob(message.publicKey)
                    out.writeBlob(message.nonce)
                }
                is WireMessage.Auth -> {
                    out.writeByte(T_AUTH)
                    out.writeBlob(message.signature)
                }
                is WireMessage.Ping -> {
                    out.writeByte(T_PING)
                    out.writeInt(message.seq)
                    out.writeLong(message.sentAtMs)
                }
                is WireMessage.Pong -> {
                    out.writeByte(T_PONG)
                    out.writeInt(message.seq)
                    out.writeLong(message.sentAtMs)
                }
                is WireMessage.App -> {
                    require(message.payload.size <= MAX_APP_BYTES) { "app payload too large" }
                    out.writeByte(T_APP)
                    out.writeBlob(message.payload)
                }
            }
        }
        return bytes.toByteArray()
    }

    /** @throws WireException on malformed input or unsupported protocol version. */
    fun decode(bytes: ByteArray): WireMessage {
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val version = input.readUnsignedByte()
                if (version != PROTOCOL_VERSION) throw WireException("unsupported protocol version $version")
                val message = when (val type = input.readUnsignedByte()) {
                    T_HELLO -> WireMessage.Hello(
                        nickname = String(input.readBlob(MAX_NICK_BYTES), Charsets.UTF_8),
                        publicKey = input.readBlob(MAX_KEY_BYTES),
                        nonce = input.readBlob(NONCE_BYTES).also {
                            if (it.size != NONCE_BYTES) throw WireException("bad nonce length")
                        },
                    )
                    T_AUTH -> WireMessage.Auth(input.readBlob(MAX_SIG_BYTES))
                    T_PING -> WireMessage.Ping(input.readInt(), input.readLong())
                    T_PONG -> WireMessage.Pong(input.readInt(), input.readLong())
                    T_APP -> WireMessage.App(input.readBlob(MAX_APP_BYTES))
                    else -> throw WireException("unknown message type $type")
                }
                if (input.available() != 0) throw WireException("trailing bytes")
                return message
            }
        } catch (e: EOFException) {
            throw WireException("truncated frame")
        }
    }

    private fun DataOutputStream.writeBlob(data: ByteArray) {
        require(data.size <= 0xFFFF)
        writeShort(data.size)
        write(data)
    }

    private fun DataInputStream.readBlob(max: Int): ByteArray {
        val size = readUnsignedShort()
        if (size > max) throw WireException("field too large ($size > $max)")
        return ByteArray(size).also { readFully(it) }
    }
}
