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
 * Смужки доби картинкою (RemoteViews не малює діаграм): сьогодні, під нею завтра, якщо ДТЕК уже дав;
 * 48 півгодин — є світло, можливо немає, немає; риска — зараз; знизу години 0 · 6 · 12 · 18 · 24.
 */
object Strip {
    /** Світла й темна: лаунчер сам бере потрібну, коли тема змінюється між оновленнями. */
    fun icons(c: Context, days: List<Dtek.Day>, now: ZonedDateTime, wDp: Int): Pair<Icon, Icon> =
        Icon.createWithBitmap(draw(themed(c, false), days, now, wDp)) to Icon.createWithBitmap(draw(themed(c, true), days, now, wDp))

    fun heightDp(days: Int) = 14 + 12 * days.coerceIn(1, 2)

    private fun themed(c: Context, night: Boolean): Context {
        val conf = Configuration(c.resources.configuration)
        val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        conf.uiMode = (conf.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
        return c.createConfigurationContext(conf)
    }

    private fun draw(c: Context, all: List<Dtek.Day>, now: ZonedDateTime, wDp: Int): Bitmap {
        val dm = c.resources.displayMetrics
        val d = dm.density
        val today = now.withZoneSameInstant(Dtek.ZONE).toLocalDate()
        val days = all.filter { !it.date.isBefore(today) }.take(2)
        val bmp = Bitmap.createBitmap((wDp * d).toInt().coerceAtLeast(1), (heightDp(days.size) * d).toInt(), Bitmap.Config.ARGB_8888)
        if (days.isEmpty()) return bmp
        val cv = Canvas(bmp)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val colors = intArrayOf(c.getColor(R.color.on), c.getColor(R.color.maybe), c.getColor(R.color.off))
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, dm)
            color = c.getColor(R.color.muted)
            textAlign = Paint.Align.CENTER
        }
        val w = bmp.width.toFloat()
        val pad = label.measureText("24") / 2 + d
        val cell = (w - 2 * pad) / 48f
        val barH = 9 * d
        var y = 2 * d
        for ((i, day) in days.withIndex()) {
            var s = 0
            while (s < 48) {
                // Однаковий стан підряд — одним прямокутником, без щілин між півгодинами
                var e = s
                while (e + 1 < 48 && day.slots[e + 1] == day.slots[s]) e++
                fill.color = colors[day.slots[s]]
                // Завтра — блідіше: ще може змінитись
                fill.alpha = if (i == 0) 255 else 150
                cv.drawRoundRect(RectF(pad + s * cell + d / 2, y, pad + (e + 1) * cell - d / 2, y + barH), 2 * d, 2 * d, fill)
                s = e + 1
            }
            if (day.date == today) {
                val t = now.withZoneSameInstant(Dtek.ZONE)
                val x = pad + (t.hour * 60 + t.minute) / 30f * cell
                fill.color = c.getColor(R.color.text)
                fill.alpha = 255
                cv.drawRoundRect(RectF(x - d, y - 2 * d, x + d, y + barH + 2 * d), d, d, fill)
            }
            y += barH + 3 * d
        }
        val base = y + label.textSize
        for (h in 0..24 step 6) cv.drawText("$h", pad + h * 2 * cell, base, label)
        return bmp
    }
}
