package app.walkie.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** G.711 μ-law: fallback codec for phones without an Opus encoder (Android 9 and older). */
object MuLaw {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    fun encode(pcm: ShortArray): ByteArray = ByteArray(pcm.size) { encodeSample(pcm[it].toInt()) }

    fun decode(data: ByteArray): ShortArray = ShortArray(data.size) { decodeSample(data[it]) }

    fun encodeSample(sample: Int): Byte {
        val sign = if (sample < 0) 0x80 else 0
        var s = minOf(abs(sample), CLIP) + BIAS
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && s and mask == 0) {
            exponent--
            mask = mask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    fun decodeSample(b: Byte): Short {
        val u = b.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        val magnitude = (((mantissa shl 3) + BIAS) shl exponent) - BIAS
        return (if (sign != 0) -magnitude else magnitude).toShort()
    }
}

/**
 * Bounded jitter buffer for one speaker. Pull one frame per 20 ms tick.
 * Holds back [targetFrames] before starting, drops stale/late frames, and
 * reports gaps (caller plays silence) instead of waiting forever.
 */
class JitterBuffer(private val targetFrames: Int = 3, private val capacity: Int = 25) {
    private val frames = sortedMapOf<Int, VoiceFrame>()
    private var playing = false
    private var next = 0
    private var missingRun = 0

    var lateOrStale = 0L; private set
    var missing = 0L; private set
    var overflow = 0L; private set
    var played = 0L; private set
    var trimmed = 0L; private set

    val size: Int @Synchronized get() = frames.size

    @Synchronized
    fun push(seq: Int, frame: VoiceFrame) {
        if (playing && seq < next) { lateOrStale++; return }
        if (frames.containsKey(seq)) { lateOrStale++; return }
        frames[seq] = frame
        while (frames.size > capacity) {
            frames.remove(frames.firstKey())
            overflow++
        }
    }

    /** @return the frame for this tick, or null for silence. */
    @Synchronized
    fun pop(): VoiceFrame? {
        if (!playing) {
            if (frames.size < targetFrames) return null
            playing = true
            next = frames.firstKey()
            missingRun = 0
        }
        // Skip ahead if the next frame is long gone (e.g. a burst was lost).
        if (frames.isNotEmpty() && frames.firstKey() > next && missingRun >= 2) {
            missing += (frames.firstKey() - next).toLong()
            next = frames.firstKey()
        }
        // Catch up: if a burst arrived (radio stalled then flushed), skip the oldest audio instead of
        // playing everything late. Keeps the delay at the target rather than letting it grow all turn.
        if (frames.size > targetFrames + CATCH_UP_SLACK) {
            while (frames.size > targetFrames) {
                frames.remove(frames.firstKey())
                trimmed++
            }
            next = frames.firstKey()
        }
        val frame = frames.remove(next)
        next++
        if (frame == null) {
            missingRun++
            if (frames.isEmpty() && missingRun >= 5) playing = false // end of talk spurt; re-buffer
            else missing++
            return null
        }
        missingRun = 0
        played++
        return frame
    }

    private companion object {
        const val CATCH_UP_SLACK = 3 // tolerate 60 ms above target before trimming
    }

    @Synchronized
    fun reset() {
        frames.clear()
        playing = false
        missingRun = 0
    }
}

/**
 * Lightweight software clean-up applied after the platform's NoiseSuppressor/AGC/AEC:
 * a ~120 Hz high-pass (rumble, wind, handling noise) and an adaptive noise gate with hangover
 * that attenuates (not mutes) background noise between words.
 */
class VoiceDsp(sampleRate: Int = Codecs.SAMPLE_RATE) {
    private val alpha: Float
    private var prevIn = 0f
    private var prevOut = 0f
    private var noiseFloor = 300f
    private var hangover = 0
    private var gain = 1f

    var gateOpen = false; private set

    init {
        val rc = 1f / (2f * Math.PI.toFloat() * 120f)
        val dt = 1f / sampleRate
        alpha = rc / (rc + dt)
    }

    fun process(pcm: ShortArray) {
        var sum = 0.0
        val tmp = FloatArray(pcm.size)
        for (i in pcm.indices) {
            val x = pcm[i].toFloat()
            val y = alpha * (prevOut + x - prevIn)
            prevIn = x
            prevOut = y
            tmp[i] = y
            sum += y * y
        }
        val rms = sqrt(sum / pcm.size).toFloat()
        // Noise floor follows quiet levels fast, loud levels very slowly.
        noiseFloor = if (rms < noiseFloor) noiseFloor * 0.9f + rms * 0.1f else noiseFloor * 0.999f + rms * 0.001f
        noiseFloor = noiseFloor.coerceIn(50f, 4000f)
        val speech = rms > max(noiseFloor * 2.5f, 400f)
        if (speech) hangover = HANGOVER_FRAMES else if (hangover > 0) hangover--
        gateOpen = hangover > 0
        val targetGain = if (gateOpen) 1f else CLOSED_GAIN
        for (i in pcm.indices) {
            gain += (targetGain - gain) * 0.01f
            pcm[i] = (tmp[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private companion object {
        const val HANGOVER_FRAMES = 12 // 240 ms
        const val CLOSED_GAIN = 0.12f // about -18 dB
    }
}

/** Linear-interpolation resampler for mono PCM (decoder output rate -> playback rate). */
object Resampler {
    fun resample(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        if (fromRate == toRate || input.isEmpty()) return input
        val outLen = (input.size.toLong() * toRate / fromRate).toInt()
        val step = fromRate.toDouble() / toRate
        return ShortArray(outLen) { i ->
            val pos = i * step
            val idx = pos.toInt()
            val frac = pos - idx
            val a = input[minOf(idx, input.size - 1)]
            val b = input[minOf(idx + 1, input.size - 1)]
            (a + (b - a) * frac).toInt().toShort()
        }
    }
}
