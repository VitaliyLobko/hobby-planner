package ua.vitaliylobko.raduvalka.call

import android.util.Log
import org.webrtc.ExternalAudioProcessingFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/** Смішний голос: та сама обробка, що js/voicefx-worklet.js Радовалки. WebRTC дає мікрофон уже без луни, по 10 мс. */
enum class Voice(val icon: Int, val title: String, val ratio: Double = 1.0, val wobble: Double = 0.0, val ring: Double = 0.0, val bass: Double = 0.0, val gain: Double = 1.0) {
    CHIPMUNK(R.drawable.voice_chipmunk, "Бурундук", ratio = 1.6),
    GIANT(R.drawable.voice_giant, "Великан", ratio = 0.68, bass = 0.78),
    ROBOT(R.drawable.voice_robot, "Робот", ring = 55.0, gain = 1.4),
    ALIEN(R.drawable.voice_alien, "Инопланетянин", ratio = 1.3, wobble = 0.08),
}

class VoiceFx : ExternalAudioProcessingFactory.AudioProcessing {
    @Volatile var voice: Voice? = null
    private var heard: Voice? = null
    private var rate = 48000
    private val buf = DoubleArray(SIZE)
    private var w = 0
    private var d = 1.0
    private var lfo = 0.0
    private var phase = 0.0
    private var low = 0.0

    override fun initialize(sampleRateHz: Int, numChannels: Int) { rate = sampleRateHz }
    override fun reset(newRate: Int) { rate = newRate }

    override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
        val v = voice
        if (v != heard) { heard = v; runCatching { Log.i(TAG, "voice ${v?.title ?: "обычный"}") } }
        val b = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val n = minOf(numFrames, b.capacity())
        // Кільце пишемо й зі звичайним голосом: перемкнули посеред слова — без провалу
        for (i in 0 until n) {
            val x = b.get(i).toDouble()
            buf[w and MASK] = x
            if (v != null) b.put(i, (change(x, v) * v.gain).coerceIn(-32768.0, 32767.0).toFloat())
            w = (w + 1) and 0xFFFFF
        }
    }

    private fun change(x: Double, v: Voice): Double {
        var y = x
        var ratio = v.ratio
        if (v.wobble > 0) { lfo = (lfo + TAU * 5.5 / rate) % TAU; ratio *= 1 + v.wobble * sin(lfo) }
        if (ratio != 1.0) {
            // Два «зерна» по 50 мс читають кільце швидше чи повільніше й плавно змінюють одне одного: висота інша, темп той самий
            val g = rate * 0.05
            d -= ratio - 1
            while (d < 1) d += g
            while (d >= g + 1) d -= g
            val d2 = if (d + g / 2 >= g + 1) d - g / 2 else d + g / 2
            y = read(d) * sin(PI * (d - 1) / g) + read(d2) * sin(PI * (d2 - 1) / g)
        }
        if (v.ring > 0) { phase = (phase + TAU * v.ring / rate) % TAU; y *= sin(phase) }
        // Великан: більше низів (до ~220 Гц)
        if (v.bass > 0) { low += (y - low) * (TAU * 220 / rate); y += low * v.bass }
        return y
    }

    private fun read(delay: Double): Double {
        val pos = w - delay
        val i = floor(pos).toInt()
        val a = buf[i and MASK]
        return a + (buf[(i + 1) and MASK] - a) * (pos - i)
    }

    private companion object { const val SIZE = 8192; const val MASK = SIZE - 1; const val TAU = 2 * PI }
}
