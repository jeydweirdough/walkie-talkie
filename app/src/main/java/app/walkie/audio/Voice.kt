package app.walkie.audio

/** One encoded 20 ms mono voice frame. */
class VoiceFrame(val codec: Int, val payload: ByteArray)

object Codecs {
    const val MULAW = 1
    const val OPUS = 2
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 320
}

/** Microphone capture + speaker playback. Implemented by [AudioEngine] on devices, fakes in tests. */
interface VoiceIo {
    /** Prepare playback (routing, track). Called when a group session becomes active. */
    fun open()
    fun close()

    /** Starts capturing; [onFrame] is called on an audio thread. @return false if the mic is unavailable. */
    fun startCapture(onFrame: (VoiceFrame) -> Unit): Boolean
    fun stopCapture()

    /** Queue a received frame from the current speaker into the jitter buffer. */
    fun play(seq: Int, frame: VoiceFrame)

    /** Speaker changed or stopped: flush the jitter buffer so stale audio never leaks. */
    fun resetPlayback()

    fun stats(): VoiceStats = VoiceStats()
}

data class VoiceStats(
    val encoder: String = "unavailable",
    val framesPlayed: Long = 0,
    val lateOrStale: Long = 0,
    val missing: Long = 0,
    val overflow: Long = 0,
    val bufferedFrames: Int = 0,
    val route: String = "unavailable",
    val effects: String = "unavailable",
)

enum class Cue { TALK_PERMIT, TALK_END, BUSY, INCOMING, JOINED, LOST }

fun interface Feedback {
    fun cue(cue: Cue)
}
