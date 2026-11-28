package ua.vitaliylobko.hobby.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Три вигляди одного віджета — у списку віджетів окремо: Лампа, Табло, Кільце доби. */
class LampWidget : Widget(Widget.Style.LAMP)
class TabloWidget : Widget(Widget.Style.TABLO)
class RingWidget : Widget(Widget.Style.RING)

/**
 * Перша адреса — крупно: стан, коли зміниться, живий відлік (системний Chronometer, без оновлень),
 * черга плашкою, графік на сьогодні; ще одна-дві — рядками з чергою.
 */
abstract class Widget(private val style: Style) : AppWidgetProvider() {

    enum class Style(val layout: Int, val rows: Int) {
        LAMP(R.layout.widget_lamp, 2),
        TABLO(R.layout.widget_tablo, 1),
        RING(R.layout.widget_ring, 1),
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) manager.updateAppWidget(id, views(context, manager, id, style))
        schedule(context)
    }

    // Змінили розмір — графік під нову ширину
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        manager.updateAppWidget(id, views(context, manager, id, style))
    }

    override fun onEnabled(context: Context) {
        schedule(context)
        refreshNow(context)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Store.dropWidgets(context, ids)
    }

    override fun onDisabled(context: Context) {
        if (allIds(context).isEmpty()) WorkManager.getInstance(context).cancelUniqueWork("refresh")
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> refreshNow(context)
            // Настав час зміни стану: перемалювати одразу, графік уже є
            ACTION_TICK -> {
                updateAll(context)
                refreshNow(context)
            }
        }
    }

    companion object {
        const val ACTION_REFRESH = "ua.vitaliylobko.hobby.widget.REFRESH"
        const val ACTION_TICK = "ua.vitaliylobko.hobby.widget.TICK"

        // Відповідь сайту про поточне відключення старша — не віримо: могло вже скінчитись чи початись інше
        private const val HOME_FRESH_MS = 2 * 60 * 60 * 1000L

        private val PROVIDERS = mapOf(
            LampWidget::class.java to Style.LAMP,
            TabloWidget::class.java to Style.TABLO,
            RingWidget::class.java to Style.RING,
        )

        private val ROWS = listOf(
            intArrayOf(R.id.row1, R.id.row1_group, R.id.row1_title, R.id.row1_state, R.id.row1_graph),
            intArrayOf(R.id.row2, R.id.row2_group, R.id.row2_title, R.id.row2_state, R.id.row2_graph),
        )

        /** Раз на 15 хв (частіше Android не дає) — і без мережі: стан перемальовується за вже відомим графіком. */
        fun schedule(c: Context) {
            val work = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("refresh", ExistingPeriodicWorkPolicy.KEEP, work)
        }

        fun refreshNow(c: Context) {
            WorkManager.getInstance(c).enqueueUniqueWork("refresh-now", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<RefreshWorker>().build())
        }

        fun ids(c: Context, cls: Class<*>): IntArray = AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, cls))

        fun allIds(c: Context): IntArray = PROVIDERS.keys.flatMap { ids(c, it).toList() }.toIntArray()

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            for ((cls, style) in PROVIDERS) for (id in ids(c, cls)) m.updateAppWidget(id, views(c, m, id, style))
            alarm(c)
        }

        /** Стан адреси зараз: аварійне з сайту (поки свіже) перекриває графік. */
        class Line(val addr: Store.Addr, val now: Dtek.Now?, val text: String, val today: IntArray?, val tomorrow: IntArray?)

        fun line(c: Context, a: Store.Addr, at: ZonedDateTime): Line {
            val days = Store.fact(c, a.region)?.let { Dtek.days(it, a.group) }.orEmpty()
            val date = at.withZoneSameInstant(Dtek.ZONE).toLocalDate()
            val today = days.firstOrNull { it.date == date }?.slots
            val tomorrow = days.firstOrNull { it.date == date.plusDays(1) }?.slots
            val home = Store.home(c, a.id)?.takeIf { System.currentTimeMillis() - it.second < HOME_FRESH_MS }?.first
            val n = Dtek.outage(home, at) ?: Dtek.now(days, at)
            val text = when {
                n != null -> Dtek.text(n, at)
                days.isEmpty() -> "Графіка ще немає"
                else -> "На сьогодні графіка немає"
            }
            return Line(a, n, text, today, tomorrow)
        }

        /** Будильник на найближчу зміну стану — щоб віджет не чекав 15 хв. Точний, якщо Android дозволяє. */
        private fun alarm(c: Context) {
            if (allIds(c).isEmpty()) return
            val at = ZonedDateTime.now(Dtek.ZONE)
            val next = Store.addrs(c).mapNotNull { line(c, it, at).now?.until }.minOrNull() ?: return
            val am = c.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(
                c, 2, Intent(c, LampWidget::class.java).setAction(ACTION_TICK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val t = next.toInstant().toEpochMilli() + 5_000
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
        }

        private fun stateColor(state: Int) = when (state) {
            Dtek.OFF -> R.color.text
            Dtek.MAYBE -> R.color.maybe_text
            else -> R.color.on_text
        }

        fun views(c: Context, m: AppWidgetManager, id: Int, style: Style): RemoteViews {
            val v = RemoteViews(c.packageName, style.layout)
            val at = ZonedDateTime.now(Dtek.ZONE)
            val addrs = Store.addrsFor(c, id)
            // Ширина віджета в портреті — мінімальна з опцій; мінус відступи макета
            val w = (m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 300) - 32
            v.setViewVisibility(R.id.empty, if (addrs.isEmpty()) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.hero, if (addrs.isEmpty()) View.GONE else View.VISIBLE)
            v.setOnClickPendingIntent(R.id.root, PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            val cls = PROVIDERS.entries.first { it.value == style }.key
            v.setOnClickPendingIntent(R.id.refresh, PendingIntent.getBroadcast(c, 1, Intent(c, cls).setAction(ACTION_REFRESH), PendingIntent.FLAG_IMMUTABLE))
            val at0 = Store.at(c)
            v.setTextViewText(R.id.stamp, Store.error(c) ?: if (at0 > 0) "оновлено ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at0))}" else "")
            if (addrs.isEmpty()) {
                for (r in ROWS) v.setViewVisibility(r[0], View.GONE)
                return v
            }
            hero(c, v, line(c, addrs[0], at), at, style, w)
            ROWS.forEachIndexed { i, (row, group, title, state, graph) ->
                val a = addrs.getOrNull(i + 1)?.takeIf { i < style.rows }
                v.setViewVisibility(row, if (a == null) View.GONE else View.VISIBLE)
                if (a == null) return@forEachIndexed
                val l = line(c, a, at)
                v.setTextViewText(group, Dtek.groupName(a.group))
                v.setTextViewText(title, a.title)
                v.setTextViewText(state, l.text.replace("Світло є", "є").replace("Немає світла", "немає"))
                v.setColorStateList(state, "setTextColor", stateColor(l.now?.state ?: Dtek.ON))
                if (style == Style.RING && l.today != null) {
                    val (light, dark) = Strip.bar(c, l.today, at, w / 2 - 20, hours = false, bg = R.color.row_bg)
                    v.setIcon(graph, "setImageIcon", light, dark)
                }
                v.setViewVisibility(graph, if (style == Style.RING && l.today != null) View.VISIBLE else View.GONE)
                v.setContentDescription(row, "${a.title}, черга ${Dtek.groupName(a.group)}: ${l.text}")
            }
            return v
        }

        private fun hero(c: Context, v: RemoteViews, l: Line, at: ZonedDateTime, style: Style, w: Int) {
            val n = l.now
            val state = n?.state ?: Dtek.ON
            v.setTextViewText(R.id.hero_title, l.addr.title)
            // Табло: «ЧЕРГА» підписом у плитці, тут лише номер
            v.setTextViewText(R.id.hero_group, (if (style == Style.TABLO) "" else "Черга ") + Dtek.groupName(l.addr.group))
            v.setTextViewText(R.id.hero_state, if (n != null) Dtek.head(n) else l.text)
            v.setTextViewText(R.id.hero_next, n?.let { Dtek.next(it, at) } ?: "")
            v.setTextViewText(R.id.hero_left, n?.let { Dtek.left(it) } ?: "")
            v.setImageViewResource(R.id.hero_icon, if (state == Dtek.ON) R.drawable.ic_bulb else R.drawable.ic_bulb_off)
            if (style == Style.LAMP) v.setInt(R.id.hero_tile, "setBackgroundResource", when (state) {
                Dtek.OFF -> R.drawable.tile_off
                Dtek.MAYBE -> R.drawable.tile_maybe
                else -> R.drawable.tile_on
            })
            if (style == Style.TABLO) {
                v.setTextViewText(R.id.hero_state, (if (n != null) Dtek.head(n) else l.text).uppercase())
                v.setInt(R.id.chip, "setBackgroundResource", if (state == Dtek.OFF) R.drawable.chip_off else R.drawable.chip_on)
                val ink = if (state == Dtek.OFF) R.color.chip_off_text else R.color.chip_on_text
                v.setColorStateList(R.id.hero_state, "setTextColor", ink)
                v.setImageViewResource(R.id.hero_icon, if (state == Dtek.OFF) R.drawable.ic_bulb_off_chip else R.drawable.ic_bulb_chip)
            }
            // Відлік — до зміни, лише якщо вона сьогодні-завтра; Chronometer тікає сам
            val left = n?.until?.let { it.toInstant().toEpochMilli() - System.currentTimeMillis() }
            val show = left != null && left in 0..36 * 60 * 60 * 1000L
            v.setViewVisibility(R.id.hero_timer, if (show) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.hero_left, if (show) View.VISIBLE else View.GONE)
            if (show) {
                v.setChronometer(R.id.hero_timer, SystemClock.elapsedRealtime() + left!!, null, true)
                v.setChronometerCountDown(R.id.hero_timer, true)
            }
            val slots = l.today
            v.setViewVisibility(R.id.graph, if (slots == null) View.GONE else View.VISIBLE)
            if (slots != null) {
                val (light, dark) = when (style) {
                    Style.LAMP -> Strip.bar(c, slots, at, w)
                    Style.TABLO -> Strip.blocks(c, slots, at, w)
                    Style.RING -> Strip.ring(c, slots, at, 150)
                }
                v.setIcon(R.id.graph, "setImageIcon", light, dark)
            }
            v.setContentDescription(R.id.hero, "${l.addr.title}, черга ${Dtek.groupName(l.addr.group)}: ${l.text}")
        }
    }
}
