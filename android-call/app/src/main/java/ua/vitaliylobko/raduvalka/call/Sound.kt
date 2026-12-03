package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import org.webrtc.audio.JavaAudioDeviceModule

/** Звук розмови: режим телефонної розмови з придушенням луни самого телефона, гучний динамік вмикаємо самі (сайту в Chrome цього не дають). */
class Sound(private val ctx: Context) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val stream = AudioManager.STREAM_VOICE_CALL

    fun module(): JavaAudioDeviceModule = JavaAudioDeviceModule.builder(ctx)
        .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
        .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
        .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .createAudioDeviceModule()

    @Suppress("DEPRECATION")
    fun start() {
        am.requestAudioFocus(null, stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    @Suppress("DEPRECATION")
    fun speaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (on && dev != null) am.setCommunicationDevice(dev) else am.clearCommunicationDevice()
        } else am.isSpeakerphoneOn = on
    }

    /** Гучність розмови в Android окрема й часто лишається на середині. */
    fun full() { runCatching { am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0) } }

    @Suppress("DEPRECATION")
    fun stop() {
        speaker(false)
        am.mode = AudioManager.MODE_NORMAL
        am.abandonAudioFocus(null)
    }
}
