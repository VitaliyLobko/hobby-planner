package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * «Вибрация в беззвучном»: її дзвінок, «Звоночек» і SOS вібрують і в режимі «Без звука».
 * Android у цьому режимі глушить вібрацію сповіщень і мелодій, але не будильника — тож вібруємо самі, як будильник.
 * Лише коли ввімкнено в Звонилці й телефон справді «Без звука»: у «Вибрации» система вібрує сама, подвійно не треба.
 */
object Pierce {
    val RING = longArrayOf(0, 500, 300, 500, 1200)

    @Suppress("DEPRECATION")
    private fun vibrator(ctx: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    fun silent(ctx: Context) = (ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode == AudioManager.RINGER_MODE_SILENT

    /** repeat — з якого місця узору повторювати (-1 — один раз). true — вібрацію взяли на себе. */
    @Suppress("DEPRECATION")
    fun buzz(ctx: Context, pattern: LongArray, repeat: Int = -1): Boolean {
        if (!Api.pierce || !silent(ctx)) return false
        val v = vibrator(ctx)?.takeIf { it.hasVibrator() } ?: return false
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= 33 ->
                    v.vibrate(VibrationEffect.createWaveform(pattern, repeat), VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
                Build.VERSION.SDK_INT >= 26 ->
                    v.vibrate(VibrationEffect.createWaveform(pattern, repeat), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                else ->
                    v.vibrate(pattern, repeat, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
            }
            Log.i(TAG, "pierce buzz")
            true
        }.getOrElse { Log.w(TAG, "pierce", it); false }
    }

    fun stop(ctx: Context) { runCatching { vibrator(ctx)?.cancel() } }
}
