package ua.vitaliylobko.hobby.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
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

/** Віджет «Світло»: до трьох адрес — назва й черга, що зараз і до коли, смужки сьогодні/завтра. */
class Widget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) manager.updateAppWidget(id, views(context, manager, id))
        schedule(context)
    }

    // Змінили розмір — смужки під нову ширину
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        manager.updateAppWidget(id, views(context, manager, id))
    }

    override fun onEnabled(context: Context) {
        schedule(context)
        refreshNow(context)
    }

    override fun onDisabled(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("refresh")
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) refreshNow(context)
    }

    companion object {
        const val ACTION_REFRESH = "ua.vitaliylobko.hobby.widget.REFRESH"

        // Відповідь сайту про поточне відключення старша — не віримо: могло вже скінчитись чи початись інше
        private const val HOME_FRESH_MS = 2 * 60 * 60 * 1000L

        private val ROWS = listOf(
            intArrayOf(R.id.row1, R.id.title1, R.id.state1, R.id.strip1),
            intArrayOf(R.id.row2, R.id.title2, R.id.state2, R.id.strip2),
            intArrayOf(R.id.row3, R.id.title3, R.id.state3, R.id.strip3),
        )

        /** Раз на 15 хв (частіше Android не дає) — і без мережі: стан змінюється щопівгодини за вже відомим графіком. */
        fun schedule(c: Context) {
            val work = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("refresh", ExistingPeriodicWorkPolicy.KEEP, work)
        }

        fun refreshNow(c: Context) {
            WorkManager.getInstance(c).enqueueUniqueWork("refresh-now", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<RefreshWorker>().build())
        }

        fun ids(c: Context): IntArray = AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, Widget::class.java))

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            for (id in ids(c)) m.updateAppWidget(id, views(c, m, id))
        }

        /** Рядок адреси: «Немає світла · до 19:00» і смужки; графіка ще нема — підказка. */
        class Line(val text: String, val state: Int, val days: List<Dtek.Day>)

        fun line(c: Context, a: Store.Addr, now: ZonedDateTime): Line {
            val days = Store.fact(c, a.region)?.let { Dtek.days(it, a.group) }.orEmpty()
            val home = Store.home(c, a.id)?.takeIf { System.currentTimeMillis() - it.second < HOME_FRESH_MS }?.first
            Dtek.outage(home, now)?.let { return Line(it, Dtek.OFF, days) }
            val n = Dtek.now(days, now) ?: return Line(if (days.isEmpty()) "Графіка ще немає" else "На сьогодні графіка немає", Dtek.ON, days)
            return Line(Dtek.text(n, now), n.state, days)
        }

        fun views(c: Context, m: AppWidgetManager, id: Int): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget)
            val now = ZonedDateTime.now(Dtek.ZONE)
            val addrs = Store.addrs(c).take(ROWS.size)
            // Ширина віджета в портреті — мінімальна з опцій; мінус відступи макета
            val w = (m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 250) - 28
            v.setViewVisibility(R.id.empty, if (addrs.isEmpty()) View.VISIBLE else View.GONE)
            ROWS.forEachIndexed { i, (row, title, state, strip) ->
                val a = addrs.getOrNull(i)
                v.setViewVisibility(row, if (a == null) View.GONE else View.VISIBLE)
                if (a == null) return@forEachIndexed
                val l = line(c, a, now)
                v.setTextViewText(title, "${a.title} · ${Dtek.groupName(a.group)}")
                v.setTextViewText(state, l.text)
                v.setColorStateList(state, "setTextColor", when (l.state) {
                    Dtek.OFF -> R.color.off_text
                    Dtek.MAYBE -> R.color.maybe_text
                    else -> R.color.on_text
                })
                val (light, dark) = Strip.icons(c, l.days, now, w)
                v.setIcon(strip, "setImageIcon", light, dark)
                v.setContentDescription(strip, "${a.title}: ${l.text}")
            }
            val at = Store.at(c)
            v.setTextViewText(R.id.stamp, Store.error(c) ?: if (at > 0) "оновлено ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at))}" else "")
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.root, open)
            val refresh = PendingIntent.getBroadcast(
                c, 1, Intent(c, Widget::class.java).setAction(ACTION_REFRESH), PendingIntent.FLAG_IMMUTABLE,
            )
            v.setOnClickPendingIntent(R.id.footer, refresh)
            return v
        }
    }
}
