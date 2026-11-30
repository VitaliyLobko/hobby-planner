package ua.vitaliylobko.hobby.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Сповіщення за 15 хв до відключення: будильник ставить Widget.alarm (найближчий Warn.next), спрацьовує — fire.
 * Адреси з тим самим часом — одним сповіщенням.
 */
object Warn {
    private const val CHANNEL = "warn"
    private const val ID = 15

    // Будильник міг спрацювати з запізненням (Android береже батарею) — попереджаємо, поки до відключення не більше 20 хв
    private const val LATE_MS = (Dtek.WARN_MINUTES + 5) * 60_000L

    private val HM = DateTimeFormatter.ofPattern("HH:mm")

    private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java)

    /** Увімкнено в застосунку й не заборонено в Android. */
    fun enabled(c: Context) = Store.warn(c) && manager(c).areNotificationsEnabled()

    /** Найближчий час попередження (мс) серед адрес, ще не минулий; null — найближчим часом відключень немає. */
    fun next(c: Context, at: ZonedDateTime): Long? {
        val now = System.currentTimeMillis()
        return Store.addrs(c).mapNotNull { Dtek.warnAt(Widget.line(c, it, at).now)?.toInstant()?.toEpochMilli() }
            .filter { it > now }.minOrNull()
    }

    fun fire(c: Context) {
        if (!enabled(c)) return
        val at = ZonedDateTime.now(Dtek.ZONE)
        val now = System.currentTimeMillis()
        val warned = Store.warned(c)
        val due = Store.addrs(c).mapNotNull { a ->
            val n = Widget.line(c, a, at).now
            val u = n?.until?.takeIf { Dtek.warnAt(n) != null } ?: return@mapNotNull null
            val ms = u.toInstant().toEpochMilli()
            if (ms - now in 1..LATE_MS && ms > warned) Triple(a, u, ms) else null
        }
        if (due.isEmpty()) return
        val first = due.minOf { it.third }
        val mins = (first - now + 59_999) / 60_000
        val text = due.joinToString("\n") { (a, u, _) ->
            "${a.title} · черга ${Dtek.groupName(a.group)} — о ${u.withZoneSameInstant(Dtek.ZONE).format(HM)}"
        }
        manager(c).createNotificationChannel(
            NotificationChannel(CHANNEL, "Попередження про відключення", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Через $mins хв вимкнуть світло")
            .setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            // Після відключення сповіщення вже ні до чого
            .setTimeoutAfter((due.maxOf { it.third } - now).coerceAtLeast(60_000))
            .build()
        manager(c).notify(ID, note)
        Store.setWarned(c, due.maxOf { it.third })
    }
}
