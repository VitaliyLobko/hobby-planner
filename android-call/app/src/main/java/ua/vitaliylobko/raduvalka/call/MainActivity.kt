package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import ua.vitaliylobko.raduvalka.call.CallSession.Phase

class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var remote: SurfaceViewRenderer
    private lateinit var self: SurfaceViewRenderer
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var idle: View
    private lateinit var talk: View
    private lateinit var ring: View
    private lateinit var starters: View
    private lateinit var connect: Button
    private lateinit var soundBtn: Button
    private lateinit var mic: Button
    private lateinit var loud: Button
    private lateinit var gain: Button
    private lateinit var cam: Button
    private lateinit var flip: Button
    private var call: CallSession? = null
    private var shown = false
    private var last = "" // чим закінчився минулий дзвінок
    private var seenId = 0L
    private var ringtone: Ringtone? = null
    private var tone: ToneGenerator? = null
    private val near by lazy {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "raduvalka:call").apply { setReferenceCounted(false) } else null
    }
    @Suppress("DEPRECATION")
    private val vibrator by lazy { getSystemService(Context.VIBRATOR_SERVICE) as Vibrator }
    private var answerId = 0L // цей дзвінок уже прийняли в Радовалці
    private var goBack = false // прийшли з Радовалки — після дзвінка назад до неї

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun vis(b: Boolean) = if (b) View.VISIBLE else View.GONE

    private fun button(text: String, bg: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        minHeight = dp(52)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener { onClick() }
        paint(this, bg)
    }
    private fun paint(b: Button, bg: String) {
        b.background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Color.parseColor(bg)) }
        b.setTextColor(Color.parseColor(if (bg == ON) "#24122B" else "#FFF4FA"))
    }
    private fun row(vararg b: View) = LinearLayout(this).apply {
        b.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
    }
    private fun column(vararg rows: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(20))
        rows.forEach { addView(it) }
    }
    private fun label(size: Float) = TextView(this).apply { textSize = size; setTextColor(Color.parseColor("#FFF4FA")); setShadowLayer(6f, 0f, 1f, Color.BLACK) }
    private fun screen() = SurfaceViewRenderer(this).apply {
        init(CallSession.egl.eglBaseContext, null)
        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Api.init(this)
        remote = screen()
        self = screen().apply { setZOrderMediaOverlay(true) }
        title = label(30f)
        status = label(17f)

        starters = row(button("📞 Позвонить", GREEN) { dial(true) }, button("📹 Видео", GREEN) { dial(false) })
        soundBtn = button("", PLAIN) { Api.sound = 3 - Api.sound; draw() }
        connect = button("Вставить ссылку Радовалки", PLAIN) { pasteKey() }
        idle = column(starters, row(soundBtn), row(connect))

        loud = button("Громко", PLAIN) { call?.toggleLoud() }
        gain = button("", PLAIN) { call?.louder() }
        mic = button("Микрофон", PLAIN) { call?.toggleMic() }
        cam = button("Камера", PLAIN) { call?.toggleCam() }
        flip = button("Повернуть", PLAIN) { call?.flip() }
        talk = column(row(loud, gain), row(mic, cam, flip), row(button("Завершить", RED) { call?.hangup() }))
        ring = column(row(button("Отклонить", RED) { call?.hangup() }, button("Ответить", GREEN) { answer() }))

        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(remote, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(self, FrameLayout.LayoutParams(dp(105), dp(140), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(16), dp(16), 0) })
            addView(column(title, status), FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(4), dp(16), dp(125), 0) })
            listOf(idle, talk, ring).forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)) }
        })

        askPermissions()
        CallSession.current?.let { bind(it) }
        draw()
        // Повернення з «Недавніх» приносить старий намір — вдруге не дзвонимо
        if (b == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) take(intent)
        scope.launch { while (true) { delay(1000); if (call?.phase == Phase.LIVE) draw() } }
        // ponytail: вхідні ловить лише відкрита звонилка; закриту розбудить Firebase, коли проба вдасться
        scope.launch { while (true) { if (shown && call == null && Api.key != null) poll(); delay(2000) } }
    }

    private fun askPermissions() {
        val ask = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
        ask.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.let { if (it.isNotEmpty()) requestPermissions(it.toTypedArray(), 1) }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }
    override fun onStart() { super.onStart(); shown = true }
    override fun onStop() { super.onStop(); shown = false }
    override fun onDestroy() {
        signals(null)
        near?.let { if (it.isHeld) it.release() }
        call?.let { it.onChange = null; it.remote.target = null; it.self.target = null }
        remote.release()
        self.release()
        scope.cancel()
        super.onDestroy()
    }

    /** Радовалка передала ключ, а разом — чи подзвонити, чи відповісти (js/call.js, openDialer). */
    private fun take(i: Intent) {
        if (BuildConfig.DEBUG) {
            i.getStringExtra("api")?.let { Api.debugBase = it }
            i.getStringExtra("tap")?.let { t ->
                val found = arrayListOf<View>().also { window.decorView.findViewsWithText(it, t, View.FIND_VIEWS_WITH_TEXT) }
                found.first { it is Button && it.isShown }.performClick()
            }
        }
        // Дзвонити й відповідати без дотику може лише той, хто знає наш ключ, а не будь-яка сторінка
        offerKey(i.getStringExtra("key") ?: return) {
            val what = i.getStringExtra("call") ?: return@offerKey
            goBack = true
            if (what != "answer") dial(what == "voice")
            else {
                answerId = i.getStringExtra("id")?.toLongOrNull() ?: 0L
                if (call?.phase == Phase.INCOMING && seenId == answerId) answer() else scope.launch { poll() }
            }
        }
    }
    private fun offerKey(link: String, then: () -> Unit = {}) {
        val (k, s) = Regex("([A-Za-z0-9_-]{20,})(?:\\.([A-Za-z0-9_-]{43}))?").matchEntire(link)?.destructured ?: return
        val save = { Api.key = k; Api.secret = s.ifEmpty { null }; last = "Подключено к Радовалке"; draw(); then() }
        if (k == Api.key && s == Api.secret.orEmpty()) then()
        else if (Api.key == null || k == Api.key && Api.secret == null) save()
        // Інший ключ поверх наявного — лише з дозволу: посилання могла відкрити й чужа сторінка
        else AlertDialog.Builder(this).setMessage("Подключить Звонилку к другой ссылке Радовалки?")
            .setPositiveButton("Подключить") { _, _ -> save() }.setNegativeButton("Нет", null).show()
    }
    private fun pasteKey() {
        val t = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        offerKey(t.trim().substringAfter('#', ""))
        if (Api.key == null) { last = "Скопируй свою ссылку Радовалки и нажми ещё раз"; draw() }
    }

    private suspend fun poll() {
        val c = runCatching { Api.get("call").optJSONObject("call") }.getOrNull() ?: return
        // offer сервер дає лише тому, кому дзвонять
        if (call != null || c.optString("state") != "ring" || c.str("offer") == null || c.optLong("id") == seenId) return
        seenId = c.optLong("id")
        begin(CallSession(this, c.optBoolean("audio"), c))
        if (seenId == answerId) answer()
    }

    private fun allowed(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        askPermissions()
        last = "Разреши микрофон и нажми ещё раз"
        draw()
        return false
    }
    private fun dial(voice: Boolean) { if (call == null && Api.key != null && allowed()) begin(CallSession(this, voice, null)) }
    private fun answer() { if (allowed()) call?.answer() }
    private fun begin(c: CallSession) { bind(c); c.start(); draw() }
    private fun bind(c: CallSession) {
        call = c
        c.onChange = { draw() }
        c.remote.target = remote
        c.self.target = self
    }

    private fun leave() {
        if (!goBack) return
        goBack = false
        scope.launch { delay(2500); if (call == null) moveTaskToBack(true) }
    }

    private fun draw() {
        call?.takeIf { it.phase == Phase.ENDED }?.let { last = it.status; it.onChange = null; call = null; remote.clearImage(); self.clearImage(); leave() }
        val c = call
        val p = c?.phase
        val key = Api.key != null
        title.text = if (c == null) "Звонилка" else "Радовалка"
        status.text = when {
            c == null && !key -> last.ifEmpty { "Открой её кнопкой из Радовалки или вставь свою ссылку" }
            c == null -> last.ifEmpty { "Пока открыта — принимает звонки" }
            p == Phase.LIVE && c.status.isEmpty() -> ((SystemClock.elapsedRealtime() - c.liveAt) / 1000).let { "%d:%02d".format(it / 60, it % 60) }
            else -> c.status
        }
        idle.visibility = vis(c == null)
        starters.visibility = vis(key)
        connect.visibility = vis(!key)
        soundBtn.visibility = vis(key)
        soundBtn.text = "Вариант звука: ${Api.sound}"
        ring.visibility = vis(p == Phase.INCOMING)
        talk.visibility = vis(c != null && p != Phase.INCOMING)
        remote.visibility = vis(p == Phase.LIVE && c.remoteCam)
        self.visibility = vis(c?.camOn == true)
        val seeing = c != null && (c.camOn || c.remoteCam)
        if (c != null) {
            paint(mic, if (c.micOn) PLAIN else RED)
            mic.text = if (c.micOn) "Микрофон" else "Микрофон выкл."
            paint(loud, if (c.loud) ON else PLAIN)
            loud.visibility = vis(c.sound.stream == AudioManager.STREAM_VOICE_CALL)
            gain.text = "Голос ×${c.gain}"
            paint(gain, if (c.gain > 1) ON else PLAIN)
            paint(cam, if (c.camOn) ON else PLAIN)
            flip.visibility = vis(c.camOn)
            self.setMirror(c.front)
        }
        // Кнопки збоку телефона міняють саме гучність розмови
        volumeControlStream = if (c == null || p == Phase.INCOMING) AudioManager.USE_DEFAULT_STREAM_TYPE else c.sound.stream
        if (seeing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Кнопки розмови — й поверх заблокованого екрана
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(c != null)
        // Телефон біля вуха — екран гасне, щоб щока не натискала кнопки
        val ear = c != null && p != Phase.INCOMING && !seeing && !c.loud
        near?.let { if (ear && !it.isHeld) it.acquire(4 * 3600_000L) else if (!ear && it.isHeld) it.release() }
        signals(p)
    }

    private fun signals(p: Phase?) {
        if (p == Phase.INCOMING && ringtone == null) {
            ringtone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                ?.apply { if (Build.VERSION.SDK_INT >= 28) isLooping = true; play() }
            val w = longArrayOf(0, 500, 300, 500, 1200)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(w, 0)) else vibrator.vibrate(w, 0)
        }
        if (p != Phase.INCOMING) { ringtone?.stop(); ringtone = null; vibrator.cancel() }
        if (p == Phase.CALLING && tone == null) tone = runCatching { ToneGenerator(call!!.sound.stream, 60).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
        if (p != Phase.CALLING) { tone?.release(); tone = null }
    }

    private companion object {
        const val PLAIN = "#5A3A5E"
        const val ON = "#FFF4FA"
        const val GREEN = "#2E8B57"
        const val RED = "#D9364F"
    }
}
