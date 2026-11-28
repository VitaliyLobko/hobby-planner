package ua.vitaliylobko.hobby.widget

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.util.TypedValue
import java.time.ZonedDateTime
import kotlin.math.cos
import kotlin.math.sin

/**
 * Графік доби картинкою (RemoteViews не малює діаграм): 48 півгодин — є світло, можливо немає, немає.
 * bar — смужка з рискою «зараз» і годинами (Лампа, екран застосунку), blocks — 24 години по дві половинки (Табло),
 * ring — циферблат доби з крапкою «зараз» (Кільце), mini — тонка смужка без підписів.
 */
object Strip {
    /** Світла й темна картинки: лаунчер сам бере потрібну, коли тема змінюється між оновленнями. */
    private fun pair(c: Context, draw: (Context) -> Bitmap): Pair<Icon, Icon> =
        Icon.createWithBitmap(draw(scaled(themed(c, false)))) to Icon.createWithBitmap(draw(scaled(themed(c, true))))

    private fun themed(c: Context, night: Boolean): Context {
        val conf = Configuration(c.resources.configuration)
        val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        conf.uiMode = (conf.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
        return c.createConfigurationContext(conf)
    }

    private fun colors(c: Context) = intArrayOf(c.getColor(R.color.on), c.getColor(R.color.maybe), c.getColor(R.color.off))

    private fun label(c: Context) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, c.resources.displayMetrics)
        color = c.getColor(R.color.muted)
        textAlign = Paint.Align.CENTER
    }

    /** Хвилин від півночі за Києвом — для риски «зараз»; null — не сьогоднішній графік. */
    private fun minute(now: ZonedDateTime?) = now?.withZoneSameInstant(Dtek.ZONE)?.let { it.hour * 60 + it.minute }

    /** Однаковий стан підряд — одним шматком: [початок, кінець), стан. */
    private fun runs(slots: IntArray): List<Triple<Int, Int, Int>> {
        val out = mutableListOf<Triple<Int, Int, Int>>()
        var s = 0
        while (s < 48) {
            var e = s
            while (e + 1 < 48 && slots[e + 1] == slots[s]) e++
            out += Triple(s, e + 1, slots[s])
            s = e + 1
        }
        return out
    }

    /**
     * Android передає віджету до ~1 МБ на все оновлення, а картинок дві (світла й темна) на кожен графік:
     * тому щільність не більше 2× і RGB_565 (2 байти на точку) з тлом картки — прозорість тут не потрібна.
     */
    private fun scaled(c: Context): Context {
        val dm = c.resources.displayMetrics
        if (dm.density <= MAX_DENSITY) return c
        val conf = Configuration(c.resources.configuration)
        conf.densityDpi = (MAX_DENSITY * 160).toInt()
        return c.createConfigurationContext(conf)
    }

    private const val MAX_DENSITY = 2f

    private fun bmp(c: Context, wDp: Int, hDp: Int, bg: Int = R.color.surface) = c.resources.displayMetrics.density.let { d ->
        Bitmap.createBitmap((wDp * d).toInt().coerceAtLeast(1), (hDp * d).toInt().coerceAtLeast(1), Bitmap.Config.RGB_565)
            .apply { eraseColor(c.getColor(bg)) }
    }

    /** bg — тло під картинкою: картка (surface) чи рядок адреси (row_bg). */
    fun bar(c: Context, slots: IntArray, now: ZonedDateTime?, wDp: Int, hours: Boolean = true, bg: Int = R.color.surface) = pair(c) { t ->
        val d = t.resources.displayMetrics.density
        val b = bmp(t, wDp, if (hours) 30 else 14, bg)
        val cv = Canvas(b)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val col = colors(t)
        val lab = label(t)
        val pad = lab.measureText("24") / 2
        val cell = (b.width - 2 * pad) / 48f
        val top = 3 * d
        val barH = (if (hours) 12 else 8) * d
        for ((s, e, st) in runs(slots)) {
            fill.color = col[st]
            cv.drawRoundRect(RectF(pad + s * cell + d, top, pad + e * cell - d, top + barH), 3 * d, 3 * d, fill)
        }
        minute(now)?.let { m ->
            val x = pad + m / 30f * cell
            fill.color = t.getColor(bg)
            cv.drawRoundRect(RectF(x - 3 * d, 0f, x + 3 * d, top + barH + 3 * d), 2 * d, 2 * d, fill)
            fill.color = t.getColor(R.color.text)
            cv.drawRoundRect(RectF(x - 1.5f * d, 0f, x + 1.5f * d, top + barH + 3 * d), 2 * d, 2 * d, fill)
        }
        if (hours) for (h in 0..24 step 6) cv.drawText("$h", pad + h * 2 * cell, top + barH + 3 * d + lab.textSize + d, lab)
        b
    }

    fun blocks(c: Context, slots: IntArray, now: ZonedDateTime?, wDp: Int) = pair(c) { t ->
        val d = t.resources.displayMetrics.density
        val b = bmp(t, wDp, 34)
        val cv = Canvas(b)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val col = colors(t)
        val lab = label(t)
        val gap = 2 * d
        val top = 3 * d
        val h = 16 * d
        val w = (b.width - 23 * gap) / 24f
        val cur = minute(now)?.div(60)
        for (i in 0 until 24) {
            val x = i * (w + gap)
            if (i == cur) {
                fill.color = t.getColor(R.color.text)
                cv.drawRoundRect(RectF(x - 2 * d, top - 2 * d, x + w + 2 * d, top + h + 2 * d), 5 * d, 5 * d, fill)
            }
            // Дві половинки години: ліва — перші 30 хв
            cv.save()
            cv.clipRect(x, top, x + w / 2, top + h)
            fill.color = col[slots[i * 2]]
            cv.drawRoundRect(RectF(x, top, x + w, top + h), 3 * d, 3 * d, fill)
            cv.restore()
            cv.save()
            cv.clipRect(x + w / 2, top, x + w, top + h)
            fill.color = col[slots[i * 2 + 1]]
            cv.drawRoundRect(RectF(x, top, x + w, top + h), 3 * d, 3 * d, fill)
            cv.restore()
        }
        for (hh in 0..24 step 6) {
            val x = if (hh == 24) b.width - lab.measureText("24") / 2 else (hh * (w + gap)).coerceAtLeast(lab.measureText("0") / 2)
            cv.drawText("$hh", x, top + h + 4 * d + lab.textSize, lab)
        }
        b
    }

    fun ring(c: Context, slots: IntArray, now: ZonedDateTime?, sizeDp: Int) = pair(c) { t ->
        val d = t.resources.displayMetrics.density
        val b = bmp(t, sizeDp, sizeDp)
        val cv = Canvas(b)
        val col = colors(t)
        val lab = label(t)
        val cx = b.width / 2f
        val stroke = 14 * d
        val r = cx - lab.textSize - stroke / 2 - 2 * d
        val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke }
        val box = RectF(cx - r, cx - r, cx + r, cx + r)
        for ((s, e, st) in runs(slots)) {
            arc.color = col[st]
            // −90°: північ угорі; щілина 0.3 півгодини між шматками
            cv.drawArc(box, s * 7.5f - 90 + 1.1f, (e - s) * 7.5f - 2.2f, false, arc)
        }
        minute(now)?.let { m ->
            val a = Math.toRadians(m / 4.0 - 90)
            val x = (cx + r * cos(a)).toFloat()
            val y = (cx + r * sin(a)).toFloat()
            val dot = Paint(Paint.ANTI_ALIAS_FLAG)
            dot.color = t.getColor(R.color.surface)
            cv.drawCircle(x, y, 10 * d, dot)
            dot.color = t.getColor(R.color.text)
            cv.drawCircle(x, y, 7 * d, dot)
        }
        val base = lab.textSize * 0.35f
        cv.drawText("0", cx, lab.textSize, lab)
        cv.drawText("12", cx, b.height - 2 * d, lab)
        lab.textAlign = Paint.Align.RIGHT
        cv.drawText("6", b.width.toFloat() - d, cx + base, lab)
        lab.textAlign = Paint.Align.LEFT
        cv.drawText("18", d, cx + base, lab)
        b
    }
}
