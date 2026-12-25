package ua.vitaliylobko.raduvalka.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.RemoteViews
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.TimeZone

const val TAG = "Raduvalka"
private const val PINK = 0xFFB24D86.toInt()
// Звичайні сповіщення — однією групою «Радовалка» в шторці; шапка групи — під своїм тегом
private const val GROUP = "radovalka"
private const val SUMMARY = "radovalka-group"
internal val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
internal val Context.notes get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

/** Сповіщення Радовалки: той самий Web Push, що й у браузері, тільки приймає його застосунок. Вигляд — як у sw.js Радовалки. */
class Push : PushService() {
    override fun onCreate() { super.onCreate(); Api.init(this) }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val k = endpoint.pubKeySet ?: return
        work.launch {
            runCatching {
                val r = Api.post("push", JSONObject().put("endpoint", endpoint.url).put("ack", true).put("tz", TimeZone.getDefault().id)
                    .put("keys", JSONObject().put("p256dh", k.pubKey).put("auth", k.auth))
                    // «app» і модель: за ними сервер не дублює сповіщення в Chrome цього ж телефона
                    .put("diag", JSONObject().put("dev", "app ${Build.MODEL}")), "PUT")
                r.str("ring")?.let { Api.ring = it }
                // Вимкнули в «О Радовалке» — сервер мовчить, доки там не ввімкнуть
                Api.push = if (r.optBoolean("off")) null else endpoint.url
            }.onSuccess { Log.i(TAG, "push ready") }.onFailure { Log.w(TAG, "push", it) }
        }
    }
    override fun onUnregistered(instance: String) { Api.push = null }
    override fun onRegistrationFailed(reason: FailedReason, instance: String) { Log.w(TAG, "push failed $reason") }

    override fun onMessage(message: PushMessage, instance: String) {
        val n = runCatching { JSONObject(String(message.content)) }.getOrNull()
        if (!message.decrypted || n == null) return
        n.optJSONArray("clear")?.let { clear(it); return }
        Log.i(TAG, "push got ${n.str("tag")}")
        n.str("ring")?.let { Api.ring = it }
        // Сповіщення заборонені — не підтверджуємо, його покаже Chrome
        val id = n.str("n")?.takeIf { enabled(this) }
        // Довго був без звʼязку чи спав: спершу питаємо, чи не показав уже Chrome
        if (id != null && n.str("go") != "call" && System.currentTimeMillis() - n.optLong("at") > 10_000) {
            work.launch { if (withTimeoutOrNull(5000) { shownByChrome(id) } != true) show(n) }
            return
        }
        if (id != null) work.launch { shownByChrome(id) }
        if (n.str("tag") == "call") hushRing(this)
        if (n.str("go") == "call") ring(n) else show(n)
        // Сповіщення заборонили в налаштуваннях — хай далі приходять через Chrome
        if (!enabled(this)) sync(this)
    }

    /** Каже серверу «отримала». true — Chrome уже показав це сповіщення. */
    private suspend fun shownByChrome(id: String): Boolean {
        repeat(3) {
            runCatching { return Api.post("push-got", JSONObject().put("n", id)).optBoolean("shown") }.onFailure { Log.w(TAG, "push ack", it) }
            delay(1500)
        }
        return false
    }

    /** Чат прочитали на іншому пристрої. Новіше сповіщення з тим самим тегом має інший номер і лишається. */
    private fun clear(ids: JSONArray) {
        val read = (0 until ids.length()).map { ids.optString(it) }.toSet()
        val mine = notes.activeNotifications.filter { it.notification.extras.getString("n") in read }
        mine.forEach { notes.cancel(it.tag, it.id) }
        // Прочитали все з групи — шапка без жодного рядка не лишається
        val gone = mine.map { it.tag }.toSet()
        if (notes.activeNotifications.none { it.notification.group == GROUP && it.tag != SUMMARY && it.tag !in gone }) notes.cancel(SUMMARY, 0)
        Log.i(TAG, "push clear ${mine.size}")
    }

    private fun show(n: JSONObject) {
        val tag = n.str("tag") ?: "radovalka"
        // Посеред розмови — як у WhatsApp: у шторку без звуку й вібрації, а в розмову тихий сигнал. SOS і «Звоночек» — як завжди
        val talk = CallSession.current?.takeIf { it.phase == CallSession.Phase.LIVE }
        val loud = n.optBoolean("urgent") || n.optBoolean("buzz") || Regex("^(sos|test)").containsMatchIn(tag)
        val hush = talk != null && !loud
        if (hush && !n.optBoolean("silent")) { talk?.sound?.chime(); Log.i(TAG, "push quiet in call $tag") }
        val channel = when {
            n.optBoolean("silent") || hush -> "quiet"
            n.optBoolean("urgent") -> "urgent"
            n.optBoolean("buzz") -> "buzz"
            Regex("^(duel|same|hot|gwish)").containsMatchIn(tag) -> "game"
            else -> "letters"
        }
        val b = builder(this, channel).setSmallIcon(R.drawable.ic_note).setContentTitle(n.str("title") ?: "Радовалка")
            .setContentText(n.str("body")).setStyle(Notification.BigTextStyle().bigText(n.str("body")))
            .setAutoCancel(true).setContentIntent(open(n.str("go") ?: "letter"))
        // «Как ты?»: «❤️ Я в порядке» прямо зі сповіщення
        val ok = n.optJSONObject("ok")
        val title = n.optJSONArray("actions")?.optJSONObject(0)?.str("title")
        if (ok != null && title != null) b.addAction(button(title, "ok", ok))
        b.extras.putString("n", n.str("n"))
        // Срочне, «Звоночек», SOS, «Как ты?» і місце — окремо, щоб не загубились у групі
        val alone = n.optBoolean("urgent") || n.optBoolean("buzz") || Regex("^(sos|safe|checkin|place|ask|test)").containsMatchIn(tag)
        if (!alone) b.setGroup(GROUP)
        notes.notify(tag, 0, b.build())
        // «Звоночек» і SOS у режимі «Без звука» — вібрацією, як будильник (якщо ввімкнено «Вибрация в беззвучном»)
        if (channel == "buzz" || (channel == "urgent" && tag.startsWith("sos"))) Pierce.buzz(this, VIBRO.getValue(channel))
        if (!alone) summary(tag, n.str("title") ?: "Радовалка")
    }

    /** Шапка групи: сама не звучить (звучать рядки), розгортається списком заголовків. Щойно показане ще може не бути в activeNotifications — додаємо його самі. */
    private fun summary(tag: String, title: String) {
        val rest = notes.activeNotifications.filter { it.notification.group == GROUP && it.tag != SUMMARY && it.tag != tag }.sortedByDescending { it.postTime }
        val lines = listOf<CharSequence>(title) + rest.mapNotNull { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) }
        val style = Notification.InboxStyle()
        lines.take(6).forEach { style.addLine(it) }
        if (lines.size > 6) style.setSummaryText("ещё ${lines.size - 6}")
        // Android 8+: шапка в каналі листів (щоб група лишалась серед звучних), але сама мовчить; на 7 — у тихому
        val b = builder(this, if (Build.VERSION.SDK_INT >= 26) "letters" else "quiet").setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Радовалка").setContentText(lines.first()).setStyle(style).setNumber(lines.size)
            .setGroup(GROUP).setGroupSummary(true).setAutoCancel(true).setContentIntent(open("letter"))
        if (Build.VERSION.SDK_INT >= 26) b.setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
        notes.notify(SUMMARY, 0, b.build())
    }

    private fun ring(n: JSONObject) {
        if (MainActivity.shown || CallSession.current != null) return // відкрита звонилка задзвонить сама
        val id = n.optLong("id")
        fun go(code: Int, f: Intent.() -> Unit) = PendingIntent.getActivity(this, code,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ring", true).apply(f), FLAGS)
        val full = go(1) {}
        val answer = go(2) { putExtra("key", listOfNotNull(Api.key, Api.secret).joinToString(".")).putExtra("call", "answer").putExtra("id", "$id") }
        val no = button("Отклонить", "decline", JSONObject().put("id", id).put("reason", "decline")).actionIntent
        val name = n.str("body").orEmpty().substringBefore(' ') // «Он звонит тебе…» / «Она звонит тебе…»
        val card = RemoteViews(packageName, R.layout.ring).apply {
            setImageViewBitmap(R.id.name, written(name))
            setContentDescription(R.id.name, name)
            setTextViewText(R.id.what, if (n.str("title").orEmpty().contains("Видео")) "Видеозвонок 💕" else "Звонит тебе 💕")
            setOnClickPendingIntent(R.id.no, no)
            setOnClickPendingIntent(R.id.yes, answer)
        }
        // Посеред звичайної розмови мелодія грала б просто у вухо — лише картка й вібрація
        val busy = Sound.gsm(this)
        val b = builder(this, if (busy) "wait" else "ring").setSmallIcon(R.drawable.phone).setContentTitle(n.str("title")).setContentText(n.str("body"))
            .setCategory(Notification.CATEGORY_CALL).setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true)
            .setContentIntent(full).setFullScreenIntent(full, true)
        if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(55_000)
        b.setStyle(Notification.DecoratedCustomViewStyle()).setCustomContentView(card).setCustomHeadsUpContentView(card)
        notes.notify("ring", 0, b.build().apply { if (!busy) flags = flags or Notification.FLAG_INSISTENT })
        // «Без звука» і ввімкнено «Вибрация в беззвучном» — вібруємо самі, поки дзвонить
        if (!busy) Pierce.buzz(this, Pierce.RING, 0)
        // Відповіли на іншому пристрої або передумали — замовкаємо
        work.launch {
            repeat(18) {
                delay(3000)
                val r = runCatching { Api.get("call") }.getOrNull() ?: return@repeat
                val c = r.optJSONObject("call")
                if (c?.optString("state") != "ring" || c.optLong("id") != id) { hushRing(this@Push); return@launch }
            }
            // Дзвінок сам скінчився (картка зникає за 55 с) — і вібрація з ним
            Pierce.stop(this@Push)
        }
    }

    private fun written(text: String): Bitmap {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.createFromAsset(assets, "hand.ttf"); textSize = 100f; color = CREAM }
        val m = p.fontMetrics
        return Bitmap.createBitmap(p.measureText(text).toInt() + 12, (m.descent - m.ascent).toInt(), Bitmap.Config.ARGB_8888)
            .also { Canvas(it).drawText(text, 4f, -m.ascent, p) }
    }

    private fun button(title: String, what: String, body: JSONObject) = Notification.Action.Builder(null, title,
        PendingIntent.getBroadcast(this, 0, Intent(this, NoteButton::class.java).setAction(what).putExtra("body", body.toString()), FLAGS)).build()

    /** Встановлена Радовалка (Chrome робить із неї застосунок), інакше сам Chrome: ключ лежить у ньому. */
    private fun open(go: String): PendingIntent = PendingIntent.getActivity(this, go.hashCode(), radovalka(this, go), FLAGS)

    companion object {
        /** Радовалка на потрібному місці (?go=…): встановлена (Chrome робить із неї застосунок), інакше сам Chrome. */
        fun radovalka(ctx: Context, go: String): Intent {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://vitaliylobko.github.io/raduvalka/?go=${Uri.encode(go)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val all = ctx.packageManager.queryIntentActivities(i, PackageManager.MATCH_ALL).map { it.activityInfo }
            (all.firstOrNull { it.packageName.startsWith("org.chromium.webapk") } ?: all.firstOrNull { it.packageName == "com.android.chrome" })
                ?.let { i.setClassName(it.packageName, it.name) }
            return i
        }

        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        private val NAMES = mapOf("letters" to "Письма и всё остальное", "game" to "Игры", "buzz" to "Звоночек", "urgent" to "Срочное", "quiet" to "Без звука", "ring" to "Звонки", "wait" to "Звонок во время разговора")
        private val VIBRO = mapOf("letters" to longArrayOf(0, 220, 120, 480), "game" to longArrayOf(0, 180, 90, 180, 90, 420),
            "buzz" to longArrayOf(0, 180, 100, 380, 550, 180, 100, 380, 550, 180, 100, 380, 550, 180, 100, 380),
            "urgent" to longArrayOf(0, 500, 200, 500, 200, 900), "ring" to longArrayOf(0, 500, 300, 500, 1200), "wait" to longArrayOf(0, 300, 200, 300))

        fun builder(ctx: Context, channel: String): Notification.Builder {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 26) return Notification.Builder(ctx).apply {
                setColor(PINK)
                if (channel == "quiet") return@apply
                setPriority(Notification.PRIORITY_MAX)
                setVibrate(VIBRO[channel])
                if (channel != "wait") setSound(if (channel == "ring") melody(ctx) else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            }
            // Звук каналу після створення не змінити — на кожну мелодію свій канал
            val id = if (channel == "ring") "ring-${Api.ring}" else channel
            if (channel == "ring") ctx.notes.notificationChannels.filter { it.id.startsWith("ring") && it.id != id }.forEach { ctx.notes.deleteNotificationChannel(it.id) }
            ctx.notes.createNotificationChannel(NotificationChannel(id, NAMES[channel], if (channel == "quiet") NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH).apply {
                VIBRO[channel]?.let { vibrationPattern = it; enableVibration(true) }
                if (channel == "wait") setSound(null, null)
                if (channel == "ring") setSound(melody(ctx),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            })
            return Notification.Builder(ctx, id).setColor(PINK)
        }

        /** За назвою, а не номером: номер ресурсу міняється з оновленням, а канал памʼятає адресу. Нової мелодії ще нема — дзвінок телефона. */
        fun melody(ctx: Context): Uri = "ring_${Api.ring}".let {
            if (ctx.resources.getIdentifier(it, "raw", ctx.packageName) == 0) RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            else Uri.parse("android.resource://${ctx.packageName}/raw/$it")
        }

        fun hushRing(ctx: Context) { hushCard(ctx); Pierce.stop(ctx) }
        /** Лише картка «звонит»: вібрацію далі веде відкрита звонилка (signals) — сама й зупинить. */
        fun hushCard(ctx: Context) = ctx.notes.cancel("ring", 0)
        fun enabled(ctx: Context) = ctx.notes.areNotificationsEnabled()

        /** Щоразу, як відкрили звонилку: підписати цей телефон або, якщо сповіщення заборонені, відписати. */
        fun sync(ctx: Context) {
            val app = ctx.applicationContext
            if (Api.key == null) return
            Api.enrolLater()
            work.launch {
                runCatching {
                    if (enabled(app)) {
                        val vapid = Api.get("push-key").str("key") ?: return@launch
                        UnifiedPush.saveDistributor(app, app.packageName)
                        UnifiedPush.register(app, vapid = vapid)
                    } else Api.push?.let { Api.post("push", JSONObject().put("endpoint", it), "DELETE"); Api.push = null }
                }.onFailure { Log.w(TAG, "push sync", it) }
            }
        }
    }
}

/** Кнопки сповіщень, які не відкривають застосунок: «Отклонить» і «Я в порядке». */
class NoteButton : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        // Кнопки розмови в шторці й мінівіконці (CallService.tap)
        if (i.action == "hang") { CallSession.current?.hangup(); return }
        if (i.action == "mic") { CallSession.current?.toggleMic(); return }
        Api.init(ctx)
        val body = JSONObject(i.getStringExtra("body") ?: return)
        val decline = i.action == "decline"
        if (decline) Push.hushRing(ctx)
        val wait = goAsync()
        work.launch {
            val ok = runCatching { if (decline) Api.post("call/end", body) else Api.ok(body.getString("url"), body.getString("token")) }.isSuccess
            if (!decline) { if (ok) ctx.notes.cancel("ask", 0) else Toast.makeText(ctx, "Нет связи — открой Радовалку и нажми «Я в порядке»", Toast.LENGTH_LONG).show() }
            wait.finish()
        }
    }
}
