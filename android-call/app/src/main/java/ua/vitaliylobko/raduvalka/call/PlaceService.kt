package ua.vitaliylobko.raduvalka.call

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * «Місце» з Радовалки: шле, де ти, поки не вийде строк або поки не зупинять — тут, у Радовалці чи з іншого телефона.
 * Точка йде лише зашифрованою. Ключ і секрет — свої, з посилання, яке ввімкнуло, збережене підключення не чіпаємо.
 */
class PlaceService : Service(), LocationListener {
    private var who: Who? = null
    private var pending: Location? = null // найсвіжіша точка
    private var last: Location? = null // остання відправлена
    private var sentAt = 0L
    private var checkedAt = 0L
    private var sending = false
    private var ticker: Job? = null
    private val lm by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    private val wake by lazy {
        (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "raduvalka:place")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        Api.init(this)
        if (i?.action == STOP) { stopShare(); return START_NOT_STICKY }
        val s = i?.getLongExtra("started", 0L) ?: 0L
        val k = i?.getStringExtra("key")
        val sec = i?.getStringExtra("secret")
        if (i == null || s == 0L || k == null || sec == null) { if (who == null) stopSelf(); return START_NOT_STICKY }
        if (s == running) return START_NOT_STICKY
        until = i.getLongExtra("until", 0L)
        // Спершу — сповіщення: без нього за кілька секунд Android закриє службу
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(ID, note())
        }
        if (ok.isFailure) { Log.w(TAG, "place fgs", ok.exceptionOrNull()); end(); return START_NOT_STICKY }
        quiet()
        who = Who(k, sec)
        running = s
        last = null
        pending = null
        sentAt = 0L
        listen()
        Log.i(TAG, "place start")
        ticker = work.launch { while (true) { tick(); delay(TICK) } }
        return START_NOT_STICKY
    }

    override fun onDestroy() { quiet(); running = 0L; super.onDestroy() }

    @SuppressLint("MissingPermission")
    private fun listen() {
        // У емуляторі чи на телефоні без мережевого визначення провайдера може не бути
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (p !in lm.allProviders) continue
            // Без відстані: точка щохвилини будить телефон, і з нею — перевірка «чи не зупинили» та «я тут» раз на 3 хв
            runCatching { lm.requestLocationUpdates(p, EVERY, 0f, this, Looper.getMainLooper()) }.onFailure { Log.w(TAG, "place $p", it) }
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
                ?.takeIf { System.currentTimeMillis() - it.time < FRESH }?.let { onLocationChanged(it) }
        }
    }

    private fun quiet() {
        runCatching { lm.removeUpdates(this) }
        ticker?.cancel()
        ticker = null
    }

    override fun onLocationChanged(l: Location) {
        val now = System.currentTimeMillis()
        val p = pending
        // Грубша точка поруч із точнішою (мережа після GPS) — те саме місце, лишаємо точнішу
        if (p == null || l.accuracy <= p.accuracy * 2 || l.distanceTo(p) > l.accuracy || now - p.time > BEAT) pending = l
        val sent = last
        if (sent == null || now - sentAt >= BEAT || now - sentAt >= SOON && (l.distanceTo(sent) >= MOVE || l.accuracy * 2 <= sent.accuracy)) send()
        if (now - checkedAt >= TICK) tick()
    }

    @Deprecated("Android < 11 кличе його сам")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun send() {
        val l = pending ?: return
        val w = who ?: return
        if (sending) return
        sending = true
        val s = running
        wake.acquire(60_000)
        work.launch {
            try {
                val pt = JSONObject().put("lat", round6(l.latitude)).put("lon", round6(l.longitude)).put("acc", l.accuracy.roundToInt())
                Api.post("place", JSONObject().put("loc", pt.toString()).put("by", "dialer").put("started", s), "PUT", w)
                if (s == running) { last = l; sentAt = System.currentTimeMillis() }
                Log.i(TAG, "place sent")
            } catch (e: HttpError) {
                // Зупинили деінде або строк вийшов
                if (e.code == 409 && s == running) { Log.i(TAG, "place stop 409"); end() } else Log.w(TAG, "place http ${e.code}")
            } catch (e: Exception) {
                Log.w(TAG, "place send", e)
            } finally {
                sending = false
                if (wake.isHeld) wake.release()
            }
        }
    }

    /** Раз на хвилину: строк, чи роздача ще та сама (зупинили в Радовалці?), і «я тут», якщо стоїмо на місці. */
    private fun tick() {
        checkedAt = System.currentTimeMillis()
        if (checkedAt >= until) { Log.i(TAG, "place time"); end(); return }
        val w = who ?: return
        val s = running
        work.launch {
            val mine = runCatching { Api.get("place", w) }.getOrElse { return@launch }.optJSONObject("mine")
            if (s != running) return@launch
            if (mine == null || mine.optLong("started") != s) { Log.i(TAG, "place stopped elsewhere"); end(); return@launch }
            mine.optLong("until").takeIf { it > 0 && it != until }?.let { until = it; notes.notify(ID, note()) }
            if (System.currentTimeMillis() - sentAt >= BEAT) send()
        }
    }

    /** Кінець роздачі тут: строк, 409 або зупинили деінде. */
    private fun end() {
        quiet()
        who = null
        running = 0L
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** «Остановить» тут — сервер теж має знати, щоб у неї картка зникла. */
    private fun stopShare() {
        val w = who
        end()
        if (w != null) work.launch {
            runCatching { Api.post("place", JSONObject(), "DELETE", w) }
                .onSuccess { Log.i(TAG, "place stopped by me") }.onFailure { Log.w(TAG, "place delete", it) }
        }
    }

    private fun note(): Notification {
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) {
            notes.createNotificationChannel(NotificationChannel("place", "Место", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "place")
        } else Notification.Builder(this)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 5, Intent(this, PlaceService::class.java).setAction(STOP), flags)
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java), flags)
        val sees = when (Api.partner) { "vin" -> "Он видит"; "vona" -> "Она видит"; else -> "В Радовалке видно" }
        return b.setSmallIcon(R.drawable.ic_pin).setColor(0xFFB24D86.toInt()).setContentTitle("Делюсь местом до ${hhmm(until)}")
            .setContentText("$sees, где ты").setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
    }

    companion object {
        const val STOP = "stop"
        private const val ID = 7
        private const val EVERY = 60_000L // як часто питаємо телефон про місце
        private const val SOON = 30_000L // зсув — не частіше
        private const val MOVE = 25f // метрів
        private const val BEAT = 3 * 60_000L // стоїмо — все одно «я тут», щоб у неї не було «давно без обновлений»
        private const val TICK = 60_000L
        private const val FRESH = 2 * 60_000L
        /** started роздачі, що йде зараз; 0 — не ділимось. */
        var running = 0L
            private set
        var until = 0L
            private set
        fun hhmm(t: Long): String = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(t))
        private fun round6(x: Double) = (x * 1e6).roundToInt() / 1e6
    }
}
