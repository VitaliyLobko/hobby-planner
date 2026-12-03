package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Звук розмови. Варіант 1 — режим телефонної розмови: придушення луни самого телефона, гучний динамік вмикаємо самі
 * (сайту в Chrome цього не дають). Варіант 2 — звук як музика, луну прибирає WebRTC програмно: для телефонів,
 * де режим розмови тихий.
 */
class Sound(private val ctx: Context, private val variant: Int) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val stream = if (variant == 2) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL

    fun module(): JavaAudioDeviceModule {
        val media = variant == 2
        return JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(!media && JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(!media && JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .setAudioSource(if (media) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .createAudioDeviceModule()
    }

    @Suppress("DEPRECATION")
    fun start() {
        am.requestAudioFocus(null, stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        if (variant == 1) am.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    @Suppress("DEPRECATION")
    fun speaker(on: Boolean) {
        if (variant == 2) return
        if (Build.VERSION.SDK_INT >= 31) {
            val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (on && dev != null) am.setCommunicationDevice(dev) else am.clearCommunicationDevice()
        } else am.isSpeakerphoneOn = on
    }

    /** Гучність розмови в Android окрема й часто лишається на середині. */
    fun full() { runCatching { am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0) } }

    @Suppress("DEPRECATION")
    fun stop() {
        if (variant == 1) { speaker(false); am.mode = AudioManager.MODE_NORMAL }
        am.abandonAudioFocus(null)
    }
}
