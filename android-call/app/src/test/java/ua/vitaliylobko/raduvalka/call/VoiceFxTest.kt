package ua.vitaliylobko.raduvalka.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Чистий тон 300 Гц крізь кожен голос: висота має стати такою, як задумано. */
class VoiceFxTest {
    private fun run(v: Voice?): DoubleArray {
        val fx = VoiceFx().apply { initialize(48000, 1); voice = v }
        val out = DoubleArray(48000)
        for (f in 0 until 100) {
            val b = ByteBuffer.allocateDirect(480 * 4)
            val s = b.order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until 480) s.put(i, (8000 * sin(2 * PI * 300 * (f * 480 + i) / 48000)).toFloat())
            fx.process(3, 480, b)
            for (i in 0 until 480) out[f * 480 + i] = s.get(i).toDouble()
        }
        return out
    }

    private fun power(x: DoubleArray, hz: Int): Double {
        var re = 0.0; var im = 0.0
        for (i in 9600 until x.size) { re += x[i] * cos(2 * PI * hz * i / 48000); im += x[i] * sin(2 * PI * hz * i / 48000) }
        return hypot(re, im)
    }
    private fun pitch(x: DoubleArray) = (60..900 step 5).maxBy { power(x, it) }

    @Test fun plain() = assertEquals(300, pitch(run(null)))
    @Test fun chipmunk() = assertTrue(abs(pitch(run(Voice.CHIPMUNK)) - 480) <= 25)
    @Test fun giant() = assertTrue(abs(pitch(run(Voice.GIANT)) - 204) <= 25)
    @Test fun robot() = assertTrue(pitch(run(Voice.ROBOT)) in listOf(245, 355))
    @Test fun loudEnough() = Voice.entries.forEach { v ->
        val x = run(v)
        val rms = kotlin.math.sqrt(x.drop(9600).sumOf { it * it } / (x.size - 9600))
        assertTrue("$v $rms", rms in 2500.0..12000.0)
    }
}
