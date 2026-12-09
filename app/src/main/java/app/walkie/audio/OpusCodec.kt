package app.walkie.audio

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opus encoder via the platform MediaCodec (Android 10+). 16 kHz mono, 20 ms frames, ~20 kbps. */
class OpusEncoder private constructor(private val codec: MediaCodec) {
    private val info = MediaCodec.BufferInfo()
    private var pts = 0L

    /** Encode one 320-sample frame. May return 0..n packets (one per 20 ms in practice). */
    fun encode(pcm: ShortArray): List<ByteArray> {
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val buf = codec.getInputBuffer(inIndex)!!
            buf.clear()
            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
            codec.queueInputBuffer(inIndex, 0, pcm.size * 2, pts, 0)
            pts += Codecs.FRAME_MS * 1000L
        }
        val out = mutableListOf<ByteArray>()
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            if (idx < 0) break
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val b = codec.getOutputBuffer(idx)!!
                b.position(info.offset); b.limit(info.offset + info.size)
                out += ByteArray(info.size).also { b.get(it) }
            }
            codec.releaseOutputBuffer(idx, false)
        }
        return out
    }

    fun release() = runCatching { codec.stop(); codec.release() }

    companion object {
        fun createOrNull(bitrate: Int = 20_000): OpusEncoder? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            return runCatching {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Codecs.SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Codecs.FRAME_SAMPLES * 2)
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                OpusEncoder(codec)
            }.getOrNull()
        }
    }
}

/** Opus decoder via MediaCodec (available on every supported Android version). Output: 16 kHz PCM. */
class OpusDecoder private constructor(private val codec: MediaCodec) {
    private val info = MediaCodec.BufferInfo()
    private var pts = 0L
    private var outRate = 48_000

    fun decode(packet: ByteArray): ShortArray {
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val buf = codec.getInputBuffer(inIndex)!!
            buf.clear(); buf.put(packet)
            codec.queueInputBuffer(inIndex, 0, packet.size, pts, 0)
            pts += Codecs.FRAME_MS * 1000L
        }
        var pcm = ShortArray(0)
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 2_000)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                continue
            }
            if (idx < 0) break
            if (info.size > 0) {
                val b = codec.getOutputBuffer(idx)!!
                b.position(info.offset); b.limit(info.offset + info.size)
                val chunk = ShortArray(info.size / 2)
                b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(chunk)
                pcm += chunk
            }
            codec.releaseOutputBuffer(idx, false)
        }
        return Resampler.resample(pcm, outRate, Codecs.SAMPLE_RATE)
    }

    fun release() = runCatching { codec.stop(); codec.release() }

    companion object {
        private const val PRE_SKIP = 312

        fun createOrNull(): OpusDecoder? = runCatching {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Codecs.SAMPLE_RATE, 1).apply {
                setByteBuffer("csd-0", opusHead())
                setByteBuffer("csd-1", longBuffer(PRE_SKIP * 1_000_000_000L / 48_000))
                setByteBuffer("csd-2", longBuffer(80_000_000L))
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, 0)
            codec.start()
            OpusDecoder(codec)
        }.getOrNull()

        private fun opusHead(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray()); put(1); put(1); putShort(PRE_SKIP.toShort())
            putInt(Codecs.SAMPLE_RATE); putShort(0); put(0)
            flip()
        }

        private fun longBuffer(v: Long): ByteBuffer =
            ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply { putLong(v); flip() }
    }
}
