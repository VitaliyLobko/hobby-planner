package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.graphics.Outline
import android.graphics.Typeface
import android.transition.Fade
import android.transition.TransitionManager
import android.view.ViewOutlineProvider
import android.widget.ImageView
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
    private lateinit var self: SelfView
    private lateinit var selfBox: DragBox
    private lateinit var ui: FrameLayout
    private lateinit var info: LinearLayout
    private lateinit var avatar: View
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var idle: View
    private lateinit var talk: View
    private lateinit var ring: View
    private lateinit var starters: View
    private lateinit var connect: View
    private lateinit var mic: RoundButton
    private lateinit var loud: RoundButton
    private lateinit var gain: RoundButton
    private lateinit var cam: RoundButton
    private lateinit var voices: View
    private lateinit var pulse: ObjectAnimator
    private var touched = 0L // останній дотик: у відеорозмові кнопки за 6 с ховаються
    private var calm = false
    private var call: CallSession? = null
    private var waking = false // розбудило сповіщення про дзвінок, сам дзвінок ще їде із сервера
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
    private fun toggle() { touched = if (calm) SystemClock.elapsedRealtime() else 0L; draw() }
    private fun touch() { touched = SystemClock.elapsedRealtime() }

    private fun round(icon: Int, text: String, bg: Int = PLAIN, size: Int = 58, onClick: () -> Unit) =
        RoundButton(this, icon, text, bg, size) { touch(); onClick() }
    private fun pill(text: String, onClick: () -> Unit) = label(14f).apply {
        this.text = text
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(20), 0, dp(20), 0)
        background = shape(0x26FFF4FA, dp(22).toFloat())
        setOnClickListener { onClick() }
    }
    private fun label(size: Float) = TextView(this).apply { textSize = size; setTextColor(CREAM); setShadowLayer(6f, 0f, 1f, Color.BLACK) }
    private fun row(vararg b: View) = LinearLayout(this).apply { b.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) } }
    private fun column(vararg rows: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        rows.forEach { addView(it, LinearLayout.LayoutParams(if (it is LinearLayout) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) }) }
        setPadding(dp(10), 0, dp(10), dp(26))
    }
    private val oval = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) = o.setOval(0, 0, v.width, v.height)
    }

    @Suppress("DEPRECATION")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Api.init(this)
        // Відео — на весь екран, під рядком стану й кнопками телефона
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        remote = SurfaceViewRenderer(this).apply {
            init(CallSession.egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        }

        self = SelfView(this)
        selfBox = DragBox(this) { touch() }.apply {
            background = GradientDrawable().apply { setColor(DARK); cornerRadius = dp(18).toFloat() }
            foreground = GradientDrawable().apply { setStroke(dp(2), 0xB3FFF4FA.toInt()); cornerRadius = dp(18).toFloat() }
            clipToOutline = true
            setOnClickListener { toggle() }
            addView(self)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_flip)
                contentDescription = "Повернуть камеру"
                scaleType = ImageView.ScaleType.CENTER
                background = shape(0x8024122B.toInt(), dp(22).toFloat())
                setOnClickListener { touch(); call?.flip() }
            }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(8) })
        }

        // Хто дзвонить: велике коло з хвилею, імʼя, стан; у відеорозмові — лише імʼя й час у кутку
        val wave = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66F7B8D2) } }
        avatar = FrameLayout(this).apply {
            clipChildren = false
            addView(wave, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
            addView(ImageView(context).apply { setImageResource(R.drawable.emblem); outlineProvider = oval; clipToOutline = true },
                FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        }
        pulse = ObjectAnimator.ofPropertyValuesHolder(wave, PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.5f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.5f), PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f))
            .apply { duration = 1600; repeatCount = ValueAnimator.INFINITE }
        title = label(46f).apply { typeface = Typeface.createFromAsset(assets, "hand.ttf") }
        status = label(16f)
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(avatar, LinearLayout.LayoutParams(dp(230), dp(230)))
            addView(title, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        starters = row(round(R.drawable.phone, "Позвонить", GREEN, 76) { dial(true) }, round(R.drawable.ic_cam, "Видеозвонок", GREEN, 76) { dial(false) })
        connect = pill("Вставить ссылку Радовалки") { pasteKey() }
        idle = column(starters, connect)

        mic = round(R.drawable.ic_mic, "Микрофон") { call?.toggleMic() }
        loud = round(R.drawable.ic_loud, "Громко") { call?.toggleLoud() }
        gain = round(R.drawable.ic_gain, "Голос ×1") { call?.louder() }
        cam = round(R.drawable.ic_cam, "Камера") { call?.toggleCam() }
        voices = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            Voice.entries.forEach { v ->
                addView(ImageView(context).apply {
                    tag = v
                    setImageResource(v.icon)
                    contentDescription = v.title
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = shape(PLAIN, dp(24).toFloat())
                    setOnClickListener { touch(); call?.speakAs(v) }
                }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { setMargins(dp(8), 0, dp(8), 0) })
            }
        }
        talk = column(voices, row(mic, loud, gain, cam, round(R.drawable.ic_hang, "Завершить", RED) { call?.hangup() }))
        ring = column(row(round(R.drawable.ic_hang, "Отклонить", RED, 76) { call?.hangup() }, round(R.drawable.phone, "Ответить", GREEN, 76) { answer() }))

        ui = FrameLayout(this).apply {
            fitsSystemWindows = true
            clipChildren = false
            addView(info, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(selfBox, FrameLayout.LayoutParams(dp(108), dp(148), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(12), dp(14), 0) })
            listOf(idle, talk, ring).forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)) }
        }
        setContentView(FrameLayout(this).apply {
            addView(remote, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(ui, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnClickListener { toggle() }
        })

        askPermissions()
        CallSession.current?.let { bind(it) }
        draw()
        // Повернення з «Недавніх» приносить старий намір — вдруге не дзвонимо
        if (b == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) take(intent)
        scope.launch { while (true) { delay(1000); if (call?.phase == Phase.LIVE) draw() } }
        scope.launch { while (true) { if (shown && call == null && Api.key != null) poll(); delay(2000) } }
    }

    private fun askPermissions() {
        val ask = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
        ask.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.let { if (it.isNotEmpty()) requestPermissions(it.toTypedArray(), 1) }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }
    override fun onStart() { super.onStart(); shown = true; Push.sync(this); Update.plan(this) }
    override fun onStop() { super.onStop(); shown = false }
    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) = Push.sync(this)
    override fun onDestroy() {
        signals(null)
        pulse.cancel()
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
            i.getStringExtra("update")?.let { u -> work.launch { delay(4000); Update.install(applicationContext, u) } }
            i.getStringExtra("tap")?.let { t ->
                touch(); draw() // у відеорозмові кнопки могли сховатись
                val found = arrayListOf<View>().also { window.decorView.findViewsWithText(it, t, View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }
                generateSequence(found.first { it.isShown }) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick()
            }
        }
        if (i.hasExtra("ring")) {
            waking = true
            draw()
            scope.launch { repeat(6) { if (call == null) { poll(); delay(1000) } }; waking = false; Push.hushRing(this@MainActivity); draw() }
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
        val save = { Api.key = k; Api.secret = s.ifEmpty { null }; last = "Подключено к Радовалке"; Push.sync(this); draw(); then() }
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
        Api.partner = c.str("by")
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
    private fun begin(c: CallSession) { touch(); Push.hushRing(this); bind(c); c.start(); draw() }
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
        title.text = when (Api.partner) { "vin" -> "Он"; "vona" -> "Она"; else -> if (c == null) "Звонилка" else "Радовалка" }
        status.text = when {
            c == null && !key -> last.ifEmpty { "Нажми на звонок в Радовалке или вставь свою ссылку" }
            c == null -> last.ifEmpty { if (Api.push != null) "Звонки придут, даже если её закрыть" else "Пока открыта, принимает звонки" }
            p == Phase.LIVE && c.status.isEmpty() -> ((SystemClock.elapsedRealtime() - c.liveAt) / 1000).let { "%d:%02d".format(it / 60, it % 60) }
            else -> c.status
        }
        val video = p == Phase.LIVE && c.remoteCam
        val rest = video && SystemClock.elapsedRealtime() - touched > 6000
        if (rest != calm) { calm = rest; TransitionManager.beginDelayedTransition(ui, Fade()) }
        idle.visibility = vis(c == null)
        starters.visibility = vis(key)
        connect.visibility = vis(!key)
        ring.visibility = vis(p == Phase.INCOMING)
        talk.visibility = vis(c != null && p != Phase.INCOMING && !calm)
        voices.visibility = vis(p == Phase.LIVE)
        remote.visibility = vis(video)
        selfBox.visibility = vis(c?.camOn == true)
        info.visibility = vis(!calm)
        if (avatar.visibility != vis(!video) || info.tag == null) {
            info.tag = true
            avatar.visibility = vis(!video)
            title.textSize = if (video) 32f else 46f
            info.gravity = if (video) Gravity.START else Gravity.CENTER_HORIZONTAL
            info.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, if (video) Gravity.TOP or Gravity.START else Gravity.CENTER)
                .apply { if (video) setMargins(dp(20), dp(12), dp(130), 0) else setMargins(dp(24), 0, dp(24), dp(160)) }
        }
        status.gravity = if (video) Gravity.START else Gravity.CENTER
        val waiting = c != null && p != Phase.LIVE
        if (waiting != pulse.isStarted) { if (waiting) pulse.start() else pulse.end() }
        val seeing = c != null && (c.camOn || c.remoteCam)
        if (c != null) {
            mic.set(if (c.micOn) R.drawable.ic_mic else R.drawable.ic_mic_off, "Микрофон", if (c.micOn) PLAIN else OFF)
            loud.set(R.drawable.ic_loud, "Громко", if (c.loud) CREAM else PLAIN)
            gain.set(R.drawable.ic_gain, "Голос ×${c.gain}", if (c.gain > 1) CREAM else PLAIN)
            cam.set(if (c.camOn) R.drawable.ic_cam else R.drawable.ic_cam_off, "Камера", if (c.camOn) PLAIN else OFF)
            Voice.entries.forEach { voices.findViewWithTag<View>(it).run { val on = c.speaker == it; if (isSelected != on) { isSelected = on; background = shape(if (on) CREAM else PLAIN, dp(24).toFloat()) } } }
            self.setMirror(c.front)
        }
        // Кнопки збоку телефона міняють саме гучність розмови
        volumeControlStream = if (c == null || p == Phase.INCOMING) AudioManager.USE_DEFAULT_STREAM_TYPE else c.sound.stream
        if (seeing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Кнопки розмови — й поверх заблокованого екрана
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(c != null || waking); setTurnScreenOn(waking || p == Phase.INCOMING) }
        // Телефон біля вуха — екран гасне, щоб щока не натискала кнопки
        val ear = c != null && p != Phase.INCOMING && !seeing && !c.loud
        near?.let { if (ear && !it.isHeld) it.acquire(4 * 3600_000L) else if (!ear && it.isHeld) it.release() }
        signals(p)
    }

    companion object { var shown = false }

    private fun signals(p: Phase?) {
        if (p == Phase.INCOMING && ringtone == null) {
            ringtone = RingtoneManager.getRingtone(this, Push.melody(this))
                ?.apply { if (Build.VERSION.SDK_INT >= 28) isLooping = true; play() }
            val w = longArrayOf(0, 500, 300, 500, 1200)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(w, 0)) else vibrator.vibrate(w, 0)
        }
        if (p != Phase.INCOMING) { ringtone?.stop(); ringtone = null; vibrator.cancel() }
        if (p == Phase.CALLING && tone == null) tone = runCatching { ToneGenerator(call!!.sound.stream, 60).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
        if (p != Phase.CALLING) { tone?.release(); tone = null }
    }
}
