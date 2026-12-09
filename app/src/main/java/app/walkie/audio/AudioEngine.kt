package app.walkie.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Real-device voice path: capture -> platform NoiseSuppressor/AGC/AEC -> [VoiceDsp] -> Opus (or μ-law),
 * and network -> [JitterBuffer] -> decoder -> AudioTrack. Nothing is ever written to storage.
 */
class AudioEngine(context: Context) : VoiceIo {
    private val app = context.applicationContext
    private val router = AudioRouter(app)
    private val jitter = JitterBuffer()

    @Volatile private var playThread: Thread? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var encoderName = "not started"
    @Volatile private var effects = "not started"
    private var opusEncoder: OpusEncoder? = null
    private var opusTried = false

    override fun open() {
        if (playThread != null) return
        router.start()
        playThread = Thread(::playLoop, "walkie-play").also { it.start() }
    }

    override fun close() {
        stopCapture()
        playThread?.interrupt()
        playThread = null
        jitter.reset()
        router.stop()
    }

    @SuppressLint("MissingPermission")
    override fun startCapture(onFrame: (VoiceFrame) -> Unit): Boolean {
        if (captureThread != null) return true
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val minBuf = AudioRecord.getMinBufferSize(Codecs.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, Codecs.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, Codecs.FRAME_SAMPLES * 2 * 4))
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            return false
        }
        router.focus(true)
        val thread = Thread({ captureLoop(record, onFrame) }, "walkie-capture")
        captureThread = thread
        thread.start()
        return true
    }

    override fun stopCapture() {
        captureThread?.interrupt()
        captureThread = null
    }

    override fun play(seq: Int, frame: VoiceFrame) = jitter.push(seq, frame)

    override fun resetPlayback() = jitter.reset()

    override fun stats() = VoiceStats(
        encoder = encoderName,
        framesPlayed = jitter.played,
        lateOrStale = jitter.lateOrStale,
        missing = jitter.missing,
        overflow = jitter.overflow + jitter.trimmed,
        bufferedFrames = jitter.size,
        route = router.describe(),
        effects = effects,
    )

    private fun captureLoop(record: AudioRecord, onFrame: (VoiceFrame) -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val session = record.audioSessionId
        val fx = listOfNotNull(
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.also { it.enabled = true } else null,
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.also { it.enabled = true } else null,
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.also { it.enabled = true } else null,
        )
        effects = fx.joinToString { it.javaClass.simpleName }.ifEmpty { "none available (software filter only)" } + " + HPF/gate"
        if (!opusTried) {
            opusTried = true
            opusEncoder = OpusEncoder.createOrNull()
        }
        val opus = opusEncoder
        encoderName = if (opus != null) "Opus 20 kbps" else "μ-law 128 kbps (no Opus encoder on this phone)"
        val dsp = VoiceDsp()
        val pcm = ShortArray(Codecs.FRAME_SAMPLES)
        try {
            record.startRecording()
            while (!Thread.currentThread().isInterrupted) {
                var read = 0
                while (read < pcm.size) {
                    val n = record.read(pcm, read, pcm.size - read)
                    if (n <= 0) throw IllegalStateException("AudioRecord read $n")
                    read += n
                }
                dsp.process(pcm)
                if (opus != null) opus.encode(pcm).forEach { onFrame(VoiceFrame(Codecs.OPUS, it)) }
                else onFrame(VoiceFrame(Codecs.MULAW, MuLaw.encode(pcm)))
            }
        } catch (e: Exception) {
            if (e !is InterruptedException) Log.w(TAG, "capture stopped: ${e.message}")
        } finally {
            runCatching { record.stop() }
            record.release()
            fx.forEach { it.release() }
            router.focus(false)
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(Codecs.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioRouter.voiceAttributes)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(Codecs.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            )
            // Smallest buffer the device allows: the loop keeps it full, so its size IS the playback delay.
            .setBufferSizeInBytes(maxOf(minBuf, Codecs.FRAME_SAMPLES * 2))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val silence = ShortArray(Codecs.FRAME_SAMPLES)
        var decoder: OpusDecoder? = null
        var quietTicks = 0
        try {
            track.play()
            while (!Thread.currentThread().isInterrupted) {
                val frame = jitter.pop()
                val pcm = when (frame?.codec) {
                    null -> silence
                    Codecs.MULAW -> MuLaw.decode(frame.payload)
                    Codecs.OPUS -> {
                        if (decoder == null) decoder = OpusDecoder.createOrNull()
                        decoder?.decode(frame.payload) ?: silence
                    }
                    else -> silence
                }
                if (frame != null) {
                    if (quietTicks > 0) router.focus(true)
                    quietTicks = 0
                } else if (++quietTicks == 25) {
                    router.focus(false)
                }
                // Blocking write paces this loop at real time (one 20 ms frame per tick).
                track.write(pcm, 0, pcm.size)
            }
        } catch (e: Exception) {
            Log.w(TAG, "playback stopped: ${e.message}")
        } finally {
            runCatching { track.stop() }
            track.release()
            decoder?.release()
            router.focus(false)
        }
    }

    private companion object {
        const val TAG = "WT.Audio"
    }
}

/** Routes voice to a Bluetooth headset, then wired headset, else the loudspeaker. Handles audio focus. */
class AudioRouter(private val context: Context) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    @Volatile private var route = "not started"
    private var focusRequest: AudioFocusRequest? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = reroute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = reroute()
    }

    fun start() = handler.post {
        if (active) return@post
        active = true
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.registerAudioDeviceCallback(deviceCallback, handler)
        reroute()
    }

    fun stop() = handler.post {
        if (!active) return@post
        active = false
        am.unregisterAudioDeviceCallback(deviceCallback)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        else {
            @Suppress("DEPRECATION")
            run { am.stopBluetoothSco(); am.isBluetoothScoOn = false; am.isSpeakerphoneOn = false }
        }
        am.mode = AudioManager.MODE_NORMAL
        route = "not started"
    }

    fun describe() = route

    private fun reroute() {
        if (!active) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = am.availableCommunicationDevices
            val preferred = listOf(
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            )
            val device = preferred.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
            if (device != null && am.setCommunicationDevice(device)) route = typeName(device.type)
        } else {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            @Suppress("DEPRECATION")
            when {
                outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } -> {
                    am.isSpeakerphoneOn = false; am.startBluetoothSco(); am.isBluetoothScoOn = true; route = "Bluetooth headset"
                }
                outputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES } -> {
                    am.stopBluetoothSco(); am.isSpeakerphoneOn = false; route = "Wired headset"
                }
                else -> { am.stopBluetoothSco(); am.isSpeakerphoneOn = true; route = "Loudspeaker" }
            }
        }
    }

    /** Duck other apps (music, navigation) while someone is talking. */
    fun focus(on: Boolean) = handler.post {
        if (on && focusRequest == null) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(voiceAttributes).build().also { am.requestAudioFocus(it) }
        } else if (!on) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        }
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headset"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        else -> "Loudspeaker"
    }

    companion object {
        val voiceAttributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

/** Short tones and haptics for PTT events. Toggled from the group screen. */
class CueFeedback(
    context: Context,
    private val cuesOn: () -> Boolean,
    private val vibrateOn: () -> Boolean,
) : Feedback {
    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)
    private val tones: ToneGenerator? = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70) }.getOrNull()

    override fun cue(cue: Cue) {
        if (cuesOn()) {
            val (tone, ms) = when (cue) {
                Cue.TALK_PERMIT -> ToneGenerator.TONE_PROP_BEEP to 80
                Cue.TALK_END -> ToneGenerator.TONE_PROP_ACK to 60
                Cue.BUSY -> ToneGenerator.TONE_PROP_NACK to 200
                Cue.INCOMING -> ToneGenerator.TONE_PROP_BEEP2 to 60
                Cue.JOINED -> ToneGenerator.TONE_PROP_PROMPT to 120
                Cue.LOST -> ToneGenerator.TONE_SUP_ERROR to 250
            }
            runCatching { tones?.startTone(tone, ms) }
        }
        if (vibrateOn() && (cue == Cue.TALK_PERMIT || cue == Cue.BUSY || cue == Cue.LOST)) {
            val ms = if (cue == Cue.TALK_PERMIT) 40L else 150L
            runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
        }
    }
}
