package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Тримає розмову живою, коли екран погас або відкрито інший застосунок. */
class CallService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("call", "Звонок", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "call")
        } else Notification.Builder(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = b.setSmallIcon(R.drawable.phone).setContentTitle("Идёт звонок").setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 30) {
            val cam = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or if (cam) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        } else startForeground(1, n)
        return START_NOT_STICKY
    }

    // Змахнули із недавніх — кладемо трубку, а не лишаємо мікрофон увімкненим
    override fun onTaskRemoved(i: Intent?) { CallSession.current?.hangup() }
}
