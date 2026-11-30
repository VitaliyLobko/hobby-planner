package ua.vitaliylobko.hobby.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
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

/** Табло — єдиний вигляд; ім'я класу лишається, щоб поставлені віджети не зникли з екрана. */
class TabloWidget : Widget()

/**
 * Головна адреса віджета — крупно: стан чипом, живий відлік (системний Chronometer, без оновлень),
 * черга плиткою, 24 години блоками на сьогодні; стрілки ◀ ▶ перемикають адреси по колу.
 */
abstract class Widget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) manager.updateAppWidget(id, views(context, manager, id))
        schedule(context)
    }

    // Змінили розмір — графік під нову ширину
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        manager.updateAppWidget(id, views(context, manager, id))
    }

    override fun onEnabled(context: Context) {
        schedule(context)
        refreshNow(context)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Store.dropWidgets(context, ids)
    }

    override fun onDisabled(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("refresh")
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> refreshNow(context)
            // Стрілка: графіки всіх адрес уже є (воркер бере для всіх) — лише перемалювати цей віджет
            ACTION_PREV, ACTION_NEXT -> {
                val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
                Store.stepWidgetAddr(context, id, if (intent.action == ACTION_NEXT) 1 else -1)
                val m = AppWidgetManager.getInstance(context)
                m.updateAppWidget(id, views(context, m, id))
            }
            // Настав час зміни стану: перемалювати одразу, графік уже є
            ACTION_TICK -> {
                updateAll(context)
                refreshNow(context)
            }
            // За 15 хв до відключення: сповіщення, а будильник — на наступне
            ACTION_WARN -> {
                Warn.fire(context)
                updateAll(context)
            }
        }
    }

    companion object {
        const val ACTION_REFRESH = "ua.vitaliylobko.hobby.widget.REFRESH"
        const val ACTION_TICK = "ua.vitaliylobko.hobby.widget.TICK"
        const val ACTION_PREV = "ua.vitaliylobko.hobby.widget.PREV"
        const val ACTION_NEXT = "ua.vitaliylobko.hobby.widget.NEXT"
        const val ACTION_WARN = "ua.vitaliylobko.hobby.widget.WARN"

        // Нижче цих висот (dp) рядок не вміщається — ховаємо; що важливіше, те з'являється раніше
        private const val WINDOWS_MIN_H = 160
        private const val TOMORROW_MIN_H = 170
        private const val LEGEND_MIN_H = 185
        // Легенда разом із рядком «завтра» — ще на рядок вище; «завтра графіка ще немає» — лише коли вміщаються обидва
        private const val LEGEND_WITH_TOMORROW_MIN_H = 215

        /** Стрілка свого віджета: data з id — інакше Android вважає інтенти однаковими й усім дає id останнього. */
        private fun arrow(c: Context, id: Int, action: String) = PendingIntent.getBroadcast(
            c, id,
            Intent(c, TabloWidget::class.java).setAction(action).setData(Uri.parse("svitlo://widget/$id/$action"))
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // Відповідь сайту про поточне відключення старша — не віримо: могло вже скінчитись чи початись інше
        private const val HOME_FRESH_MS = 2 * 60 * 60 * 1000L

        /** Раз на 15 хв (частіше Android не дає) — і без мережі: стан перемальовується за вже відомим графіком. */
        fun schedule(c: Context) {
            val work = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("refresh", ExistingPeriodicWorkPolicy.KEEP, work)
        }

        fun refreshNow(c: Context) {
            WorkManager.getInstance(c).enqueueUniqueWork("refresh-now", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<RefreshWorker>().build())
        }

        fun allIds(c: Context): IntArray =
            AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, TabloWidget::class.java))

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            for (id in allIds(c)) m.updateAppWidget(id, views(c, m, id))
            alarm(c)
        }

        /**
         * Стан адреси зараз: аварійне з сайту (поки свіже) перекриває графік.
         * plan — графік черги на сьогодні як є (для «далі світло» з точністю до хвилини), till — кінець відключення
         * (хвилина від сьогоднішньої півночі, 0 — немає); today/tomorrow — для шкали, з відключенням поверх.
         */
        class Line(
            val addr: Store.Addr, val now: Dtek.Now?, val text: String,
            val plan: IntArray?, val till: Int, val today: IntArray?, val tomorrow: IntArray?,
        )

        fun line(c: Context, a: Store.Addr, at: ZonedDateTime): Line {
            val days = Store.fact(c, a.region)?.let { Dtek.days(it, a.group) }.orEmpty()
            val local = at.withZoneSameInstant(Dtek.ZONE)
            val date = local.toLocalDate()
            val plan = days.firstOrNull { it.date == date }?.slots
            val home = Store.home(c, a.id)?.takeIf { System.currentTimeMillis() - it.second < HOME_FRESH_MS }?.first
            val outage = Dtek.outage(home, at)
            val n = outage ?: Dtek.now(days, at)
            val till = Dtek.offUntil(outage, at)
            val today = plan?.let { Dtek.cut(it, local.hour * 60 + local.minute, till) }
            val tomorrow = days.firstOrNull { it.date == date.plusDays(1) }?.slots?.let { Dtek.cut(it, 0, till - 24 * 60) }
            val text = when {
                n != null -> Dtek.text(n, at)
                days.isEmpty() -> "Графіка ще немає"
                else -> "На сьогодні графіка немає"
            }
            return Line(a, n, text, plan, till, today, tomorrow)
        }

        /**
         * Будильники: на найближчу зміну стану — щоб віджет не чекав 15 хв, і на попередження за 15 хв до відключення
         * (коли сповіщення ввімкнені). Точні, якщо Android дозволяє.
         */
        private fun alarm(c: Context) {
            if (allIds(c).isEmpty()) return
            val at = ZonedDateTime.now(Dtek.ZONE)
            val am = c.getSystemService(AlarmManager::class.java)
            val next = Store.addrs(c).mapNotNull { line(c, it, at).now?.until }.minOrNull()
            if (next != null) set(am, next.toInstant().toEpochMilli() + 5_000, broadcast(c, 2, ACTION_TICK))
            val warn = broadcast(c, 3, ACTION_WARN)
            val t = if (Warn.enabled(c)) Warn.next(c, at) else null
            if (t != null) set(am, t, warn) else am.cancel(warn)
        }

        private fun broadcast(c: Context, code: Int, action: String) = PendingIntent.getBroadcast(
            c, code, Intent(c, TabloWidget::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun set(am: AlarmManager, t: Long, pi: PendingIntent) {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
        }

        fun views(c: Context, m: AppWidgetManager, id: Int): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_tablo)
            val at = ZonedDateTime.now(Dtek.ZONE)
            val addrs = Store.addrsFor(c, id)
            // Ширина віджета в портреті — мінімальна з опцій; мінус відступи макета. Висота в портреті — максимальна
            val opts = m.getAppWidgetOptions(id)
            val w = (opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 300) - 26
            val h = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: 200
            v.setViewVisibility(R.id.empty, if (addrs.isEmpty()) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.hero, if (addrs.isEmpty()) View.GONE else View.VISIBLE)
            v.setViewVisibility(R.id.head, if (addrs.isEmpty()) View.GONE else View.VISIBLE)
            v.setOnClickPendingIntent(R.id.root, PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            v.setOnClickPendingIntent(R.id.refresh, PendingIntent.getBroadcast(c, 1, Intent(c, TabloWidget::class.java).setAction(ACTION_REFRESH), PendingIntent.FLAG_IMMUTABLE))
            val at0 = Store.at(c)
            v.setTextViewText(R.id.stamp, Store.error(c) ?: if (at0 > 0) "оновлено ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at0))}" else "")
            if (addrs.isEmpty()) return v
            head(c, v, id, addrs[0])
            hero(c, v, line(c, addrs[0], at), at, w, h)
            return v
        }

        /** Рядок адреси: стрілки й номер «2/3» — лише коли адрес більше однієї. */
        private fun head(c: Context, v: RemoteViews, id: Int, main: Store.Addr) {
            val ids = Store.addrs(c).map { it.id }
            val many = ids.size > 1
            val pos = ids.indexOf(main.id).coerceAtLeast(0)
            v.setTextViewText(R.id.hero_title, main.title)
            val arrows = if (many) View.VISIBLE else View.GONE
            v.setViewVisibility(R.id.prev, arrows)
            v.setViewVisibility(R.id.next, arrows)
            v.setViewVisibility(R.id.count, arrows)
            if (!many) return
            v.setTextViewText(R.id.count, "${pos + 1}/${ids.size}")
            v.setOnClickPendingIntent(R.id.prev, arrow(c, id, ACTION_PREV))
            v.setOnClickPendingIntent(R.id.next, arrow(c, id, ACTION_NEXT))
        }

        private fun hero(c: Context, v: RemoteViews, l: Line, at: ZonedDateTime, w: Int, h: Int) {
            val n = l.now
            val state = n?.state ?: Dtek.ON
            // «ЧЕРГА» — підписом у плитці, тут лише номер
            v.setTextViewText(R.id.hero_group, Dtek.groupName(l.addr.group))
            // «до світла · о 12:25»: головне — коли, жовтим, якщо світло дадуть
            v.setTextViewText(R.id.hero_next, n?.let { Dtek.short(it, at) } ?: "")
            v.setTextViewText(R.id.hero_left, n?.let { "${Dtek.left(it)} ·" } ?: "")
            v.setColorStateList(R.id.hero_next, "setTextColor", if (n?.then == Dtek.ON) R.color.on_text else R.color.text)
            v.setTextViewText(R.id.hero_state, (if (n != null) Dtek.head(n) else l.text).uppercase())
            v.setInt(R.id.chip, "setBackgroundResource", if (state == Dtek.OFF) R.drawable.chip_off else R.drawable.chip_on)
            v.setColorStateList(R.id.hero_state, "setTextColor", if (state == Dtek.OFF) R.color.chip_off_text else R.color.chip_on_text)
            v.setImageViewResource(R.id.hero_icon, if (state == Dtek.OFF) R.drawable.ic_bulb_off_chip else R.drawable.ic_bulb_chip)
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
            val minute = at.withZoneSameInstant(Dtek.ZONE).let { it.hour * 60 + it.minute }
            v.setViewVisibility(R.id.graph, if (slots == null) View.GONE else View.VISIBLE)
            v.setViewVisibility(R.id.hero_windows, if (slots != null && h >= WINDOWS_MIN_H) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.day, if (slots == null) View.GONE else View.VISIBLE)
            val tomorrow = l.tomorrow?.takeIf { h >= TOMORROW_MIN_H }
            // Завтрашнього ДТЕК ще не дав — так і кажемо, а не лишаємо порожньо (коли місця на це й легенду вистачає)
            val none = tomorrow == null && slots != null && h >= LEGEND_WITH_TOMORROW_MIN_H
            v.setViewVisibility(R.id.tomorrow, if (tomorrow != null || none) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.graph_tomorrow, if (tomorrow != null) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.tomorrow_none, if (none) View.VISIBLE else View.GONE)
            if (slots != null) {
                val plan = l.plan ?: slots
                v.setTextViewText(R.id.hero_windows, Dtek.windowsText(plan, minute, l.till))
                v.setTextViewText(R.id.day, Dtek.dayText(plan, minute, l.till))
                val legend = h >= (if (tomorrow != null || none) LEGEND_WITH_TOMORROW_MIN_H else LEGEND_MIN_H)
                val outage = if (n?.head == "Планові роботи") "планові роботи" else "аварійне"
                val (light, dark) = Strip.blocks(c, slots, at, w, legend, outage)
                v.setIcon(R.id.graph, "setImageIcon", light, dark)
            }
            if (tomorrow != null) {
                // Підпис «завтра» — 40 dp зліва
                val (light, dark) = Strip.thinBlocks(c, tomorrow, w - 40)
                v.setIcon(R.id.graph_tomorrow, "setImageIcon", light, dark)
            }
            v.setContentDescription(R.id.hero, "${l.addr.title}, черга ${Dtek.groupName(l.addr.group)}: ${l.text}")
        }
    }
}
