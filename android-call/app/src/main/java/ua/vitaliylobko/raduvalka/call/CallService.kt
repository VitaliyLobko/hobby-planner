package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import ua.vitaliylobko.raduvalka.call.CallSession.Phase

/** Тримає розмову живою, коли екран погас або відкрито інший застосунок; у шторці — «Завершить» і мікрофон. */
class CallService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 26) notes.createNotificationChannel(NotificationChannel("call", "Звонок", NotificationManager.IMPORTANCE_LOW))
        val n = note(this)
        val screen = intent?.getBooleanExtra("screen", false) == true
        if (Build.VERSION.SDK_INT >= 30) {
            val cam = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                (if (cam) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                (if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0))
        } else startForeground(1, n)
        on = true
        last = ""
        // Знімати екран Android дозволяє лише після того, як служба про це оголосила
        if (screen) CallSession.current?.screenReady()
        return START_NOT_STICKY
    }

    override fun onDestroy() { on = false; super.onDestroy() }

    // Змахнули із недавніх — кладемо трубку, а не лишаємо мікрофон увімкненим
    override fun onTaskRemoved(i: Intent?) { CallSession.current?.hangup() }

    companion object {
        private var on = false
        private var last = ""

        /** Змінився мікрофон чи стан розмови — перемалювати рядок у шторці. */
        fun refresh(ctx: Context) {
            val c = CallSession.current ?: return
            val key = "${c.phase} ${c.micOn} ${c.status} ${c.hold} ${c.inviteText} ${Api.partner}"
            if (!on || c.phase == Phase.ENDED || key == last) return
            last = key
            ctx.notes.notify(1, note(ctx))
        }

        /** Кнопка розмови поза самим застосунком: у шторці й у мінівіконці. what: hang, mic (NoteButton). */
        fun tap(ctx: Context, what: String): PendingIntent = PendingIntent.getBroadcast(ctx, 0,
            Intent(ctx, NoteButton::class.java).setAction(what).addFlags(Intent.FLAG_RECEIVER_FOREGROUND), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun micIcon(on: Boolean) = if (on) R.drawable.ic_mic else R.drawable.ic_mic_off
        fun micTitle(on: Boolean) = if (on) "Выключить микрофон" else "Включить микрофон"

        private fun note(ctx: Context): Notification {
            val c = CallSession.current
            @Suppress("DEPRECATION")
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, "call") else Notification.Builder(ctx)
            val name = when (Api.partner) { "vin" -> "Он"; "vona" -> "Она"; else -> "Радовалка" }
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            b.setSmallIcon(R.drawable.phone).setContentTitle(name).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentText(c?.hold ?: c?.inviteText ?: c?.status?.takeIf { it.isNotEmpty() } ?: "Идёт звонок")
            if (c != null && c.liveAt != 0L) {
                b.setUsesChronometer(true).setShowWhen(true).setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - c.liveAt))
                b.addAction(button(ctx, "mic", micIcon(c.micOn), micTitle(c.micOn)))
            }
            if (Build.VERSION.SDK_INT >= 31) {
                val who = Person.Builder().setName(name).setIcon(Icon.createWithResource(ctx, R.drawable.emblem)).setImportant(true).build()
                b.setStyle(Notification.CallStyle.forOngoingCall(who, tap(ctx, "hang")))
            } else b.addAction(button(ctx, "hang", R.drawable.ic_hang, "Завершить"))
            return b.build()
        }
        private fun button(ctx: Context, what: String, icon: Int, title: String) =
            Notification.Action.Builder(Icon.createWithResource(ctx, icon), title, tap(ctx, what)).build()
    }
}
