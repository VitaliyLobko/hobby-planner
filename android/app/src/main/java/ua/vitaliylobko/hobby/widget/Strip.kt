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

/**
 * Графік доби картинкою (RemoteViews не малює діаграм): 48 півгодин — є світло, можливо немає, немає.
 * bar — смужка з рискою «зараз» і годинами (екран застосунку), blocks — 24 години по дві половинки (віджет);
 * без годин — тонка смужка.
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

    private fun colors(c: Context) =
        intArrayOf(c.getColor(R.color.on), c.getColor(R.color.maybe), c.getColor(R.color.off), c.getColor(R.color.outage))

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

    /** Підписи годин на віджеті — кожні 4: 0, 4 … 24. */
    private const val HOURS_STEP = 4

    // Що вже минуло — блідіше (тло картки просвічує)
    private const val PAST_ALPHA = 90

    /**
     * Віджет: 24 години по дві половинки; минуле блідіше; риска з ▲ і часом «09:57» на поточній хвилині;
     * години кожні 4 (та, що під часом, ховається); legend — рядок «є світло / можливо / немає / outage».
     * outage — підпис відключення з сайту в легенді («аварійне», «планові роботи»).
     */
    fun blocks(c: Context, slots: IntArray, now: ZonedDateTime?, wDp: Int, legend: Boolean, outage: String = "аварійне") = pair(c) { t ->
        val d = t.resources.displayMetrics.density
        val lab = label(t)
        val top = 4 * d
        val h = 12 * d
        val mark = 6 * d
        val hoursY = top + h + mark + lab.textSize
        val legendY = hoursY + 5 * d + lab.textSize
        val b = bmp(t, wDp, ((if (legend) legendY else hoursY) / d).toInt() + 4)
        val cv = Canvas(b)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val gap = 2 * d
        val w = (b.width - 23 * gap) / 24f
        val m = minute(now)
        hourBlocks(t, cv, slots, top, h, m)
        fill.alpha = 255
        val ink = t.getColor(R.color.text)
        val nowLab = Paint(lab).apply {
            color = ink
            isFakeBoldText = true
        }
        val nowText = now?.withZoneSameInstant(Dtek.ZONE)?.format(HM).orEmpty()
        var nowX: Float? = null
        if (m != null) {
            val x = (m / 60) * (w + gap) + (m % 60) / 60f * w
            fill.color = t.getColor(R.color.surface)
            cv.drawRoundRect(RectF(x - 2.5f * d, top - 3 * d, x + 2.5f * d, top + h + 2 * d), 2 * d, 2 * d, fill)
            fill.color = ink
            cv.drawRoundRect(RectF(x - 1f * d, top - 3 * d, x + 1f * d, top + h + 2 * d), d, d, fill)
            val tri = android.graphics.Path().apply {
                moveTo(x, top + h + 1 * d)
                lineTo(x + 4 * d, top + h + mark)
                lineTo(x - 4 * d, top + h + mark)
                close()
            }
            cv.drawPath(tri, fill)
            val half = nowLab.measureText(nowText) / 2
            nowX = x.coerceIn(half, b.width - half)
        }
        for (hh in 0..24 step HOURS_STEP) {
            val half = lab.measureText("$hh") / 2
            val x = (hh * (w + gap) - gap / 2).coerceIn(half, b.width - half)
            // Не налазити на «зараз»
            if (nowX != null && kotlin.math.abs(x - nowX) < half + nowLab.measureText(nowText) / 2 + 3 * d) continue
            cv.drawText("$hh", x, hoursY, lab)
        }
        nowX?.let { cv.drawText(nowText, it, hoursY, nowLab) }
        if (legend) drawLegend(t, cv, slots, legendY, d, outage)
        b
    }

    /** Завтра на віджеті — ті самі 24 блоки, тонко й без підписів. */
    fun thinBlocks(c: Context, slots: IntArray, wDp: Int) = pair(c) { t ->
        val d = t.resources.displayMetrics.density
        val b = bmp(t, wDp, 10)
        hourBlocks(t, Canvas(b), slots, 2 * d, 6 * d, null)
        b
    }

    /** 24 години по дві половинки на всю ширину полотна; минуле (до хвилини past) — блідіше. */
    private fun hourBlocks(t: Context, cv: Canvas, slots: IntArray, top: Float, h: Float, past: Int?) {
        val d = t.resources.displayMetrics.density
        val col = colors(t)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val gap = 2 * d
        val w = (cv.width - 23 * gap) / 24f
        val r = minOf(3 * d, h / 2)
        for (i in 0 until 24) {
            val x = i * (w + gap)
            val alpha = if (past != null && (i + 1) * 60 <= past) PAST_ALPHA else 255
            // Дві половинки години: ліва — перші 30 хв
            for (k in 0..1) {
                fill.color = col[slots[i * 2 + k]]
                fill.alpha = alpha
                cv.save()
                cv.clipRect(x + k * w / 2, top, x + (k + 1) * w / 2, top + h)
                cv.drawRoundRect(RectF(x, top, x + w, top + h), r, r, fill)
                cv.restore()
            }
        }
    }

    private val HM = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

    /** Легенда кольорів; «можливо» й відключення — лише коли вони є в графіку. */
    private fun drawLegend(t: Context, cv: Canvas, slots: IntArray, y: Float, d: Float, outage: String) {
        val col = colors(t)
        val text = Paint(label(t)).apply { textAlign = Paint.Align.LEFT }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val items = listOf(Dtek.ON to "є світло", Dtek.MAYBE to "можливо", Dtek.OFF to "немає", Dtek.OUTAGE to outage)
            .filter { (it.first != Dtek.MAYBE && it.first != Dtek.OUTAGE) || it.first in slots }
        var x = 0f
        val sq = 8 * d
        for ((st, s) in items) {
            fill.color = col[st]
            cv.drawRoundRect(RectF(x, y - sq + d, x + sq, y + d), 2 * d, 2 * d, fill)
            x += sq + 4 * d
            cv.drawText(s, x, y, text)
            x += text.measureText(s) + 12 * d
        }
    }
}
