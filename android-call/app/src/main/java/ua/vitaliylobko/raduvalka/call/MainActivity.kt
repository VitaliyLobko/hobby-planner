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
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ClipboardManager
import android.content.Context
import android.annotation.SuppressLint
import android.net.Uri
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var quality: TextView
    private lateinit var qualityBox: View
    private lateinit var idle: View
    private lateinit var talk: View
    private lateinit var ring: View
    private lateinit var starters: View
    private lateinit var connect: View
    private lateinit var mic: RoundButton
    private lateinit var loud: RoundButton
    private lateinit var cam: RoundButton
    private lateinit var voice: RoundButton
    private lateinit var voices: LinearLayout
    private var voicesOpen = false
    private lateinit var routes: LinearLayout
    private var routesOpen = false
    private lateinit var pipFace: View
    private var pip = false // мінівіконце поверх інших застосунків
    private var pipKey = ""
    private lateinit var talkRow: View
    private lateinit var screenText: TextView
    private lateinit var inviteBar: TextView
    private var asking = false // питаємо Android про показ екрана — не час для мінівіконця
    private var fit = false // екран другого — увесь, без обрізаних країв
    private lateinit var pulse: ObjectAnimator
    private var touched = 0L // останній дотик: у відеорозмові кнопки за 6 с ховаються
    private var calm = false
    private var call: CallSession? = null
    private var swapped = false // як у WhatsApp: я на весь екран, другий — у віконці
    private var waking = false // розбудило сповіщення про дзвінок, сам дзвінок ще їде із сервера
    private var last = "" // чим закінчився минулий дзвінок
    private var seenId = 0L
    private var ringtone: Ringtone? = null
    private var tone: ToneGenerator? = null
    private var quietRing = false // на вхідному натиснули гучність — мелодія й вібрація замовкли
    private val near by lazy {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "raduvalka:call").apply { setReferenceCounted(false) } else null
    }
    @Suppress("DEPRECATION")
    private val vibrator by lazy { getSystemService(Context.VIBRATOR_SERVICE) as Vibrator }
    private var answerId = 0L // цей дзвінок уже прийняли в Радовалці
    private var goBack = false // прийшли з Радовалки — після дзвінка назад до неї
    private lateinit var placeStop: View
    private lateinit var awake: View
    private lateinit var pierceBtn: TextView
    private var placeAsk: Intent? = null // «Место» з Радовалки чекає дозволу на місце
    private var placeSeen = 0L
    private var stormy = false // у другого гроза «⛈️ Злюсь»: дзвінок не пройде

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun vis(b: Boolean) = if (b) View.VISIBLE else View.GONE
    private fun toggle() { voicesOpen = false; routesOpen = false; touched = if (calm) SystemClock.elapsedRealtime() else 0L; draw() }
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
    private fun menu() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(6), dp(6), dp(6), dp(6))
        background = GradientDrawable().apply { setColor(0xE624122B.toInt()); cornerRadius = dp(22).toFloat() }
    }
    private fun LinearLayout.item(what: Any, icon: Int, text: String, onClick: () -> Unit): TextView {
        val name = label(15f).apply { this.text = text }
        addView(LinearLayout(context).apply {
            tag = what
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(10), 0, dp(20), 0)
            background = shape(Color.TRANSPARENT, dp(18).toFloat())
            addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(dp(32), dp(32)))
            addView(name, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12) })
            setOnClickListener { touch(); onClick(); draw() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return name
    }
    private fun LinearLayout.mark(chosen: Any) {
        for (i in 0 until childCount) getChildAt(i).run {
            val on = tag == chosen
            if (isSelected != on) { isSelected = on; background = shape(if (on) 0x40FFF4FA else Color.TRANSPARENT, dp(18).toFloat()) }
        }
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
            setOnClickListener { if (canSwap()) { swapped = !swapped; touch(); draw() } else toggle() }
            addView(self)
            val flip = ImageView(context).apply {
                setImageResource(R.drawable.ic_flip)
                contentDescription = "Повернуть камеру"
                scaleType = ImageView.ScaleType.CENTER
                background = shape(0x8024122B.toInt(), dp(20).toFloat())
                setOnClickListener { touch(); call?.flip() }
            }
            // «Повернуть» — у правому верхньому куті віконця
            addView(flip, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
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
        // Якість у відеорозмові — значок поруч із часом: HD — до 720p, ЭКО — до 480p в обидва боки.
        // Сам значок малий, тапати можна з запасом довкола
        quality = label(12f).apply {
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(26)
            setPadding(dp(8), 0, dp(8), 0)
            setShadowLayer(0f, 0f, 0f, 0)
        }
        qualityBox = FrameLayout(this).apply {
            setPadding(dp(6), dp(9), dp(9), dp(9))
            addView(quality, FrameLayout.LayoutParams(WRAP_CONTENT, dp(26)))
            setOnClickListener {
                touch()
                val c = call ?: return@setOnClickListener
                c.toggleEco()
                val text = when {
                    c.eco -> "Экономно: до 480p, меньше трафика"
                    c.peerEco -> "Экономно — включил" + (if (Api.partner == "vin") "" else "а") + (if (Api.partner == "vin") " он" else " она")
                    else -> "Авто: до 720p"
                }
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
            }
        }
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(avatar, LinearLayout.LayoutParams(dp(230), dp(230)))
            addView(title, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                addView(qualityBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        starters = row(round(R.drawable.phone, "Позвонить", GREEN, 76) { dial(true) }, round(R.drawable.ic_cam, "Видеозвонок", GREEN, 76) { dial(false) })
        connect = pill("Вставить ссылку Радовалки") { pasteKey() }
        placeStop = pill("Перестать делиться местом") { startService(Intent(this, PlaceService::class.java).setAction(PlaceService.STOP)) }
        awake = pill("Не засыпать: звонки дойдут, даже когда телефон спит") { askAwake() }
        // «Вибрация в беззвучном»: у «Без звука» її дзвінок, «Звоночек» і SOS вібрують, як будильник (Pierce)
        pierceBtn = pill("") {
            touch()
            Api.pierce = !Api.pierce
            val who = if (Api.partner == "vin") "его" else "её"
            Toast.makeText(this, if (Api.pierce) "Включено: в «Без звука» $who звонок, звоночек и SOS будут вибрировать" else "Выключено: в «Без звука» — тишина", Toast.LENGTH_LONG).show()
            draw()
        }
        idle = column(starters, connect, placeStop, awake, pierceBtn)

        mic = round(R.drawable.ic_mic, "Микрофон") { call?.toggleMic() }
        loud = round(R.drawable.ic_loud, "Громко") {
            val c = call ?: return@round
            if (heads(c)) { voicesOpen = false; routesOpen = !routesOpen; draw() } else c.sound.speaker(c.route != Route.SPEAKER)
        }
        cam = round(R.drawable.ic_cam, "Камера") { call?.toggleCam() }
        voice = round(R.drawable.ic_more, "Ещё") { routesOpen = false; voicesOpen = !voicesOpen; draw() }
        // «Ещё»: показати екран і смішні голоси — списком над кнопкою
        voices = menu().apply {
            screenText = item(SCREEN_ITEM, R.drawable.ic_screen, SHOW) { voicesOpen = false; screen() }
            item(GAME_ITEM, R.drawable.ic_game, "Играть вместе") { voicesOpen = false; play("games:call") }
            (listOf<Voice?>(null) + Voice.entries).forEach { v ->
                item(v ?: PLAIN_VOICE, v?.icon ?: R.drawable.ic_mic, v?.title ?: "Обычный голос") { voicesOpen = false; call?.speakAs(v) }
            }
        }
        // Куди звук, коли є навушники: у них, на гучний динамік чи до вуха
        routes = menu().apply { Route.entries.forEach { r -> item(r, r.icon, r.title) { routesOpen = false; call?.sound?.choose(r) } } }
        talkRow = row(mic, loud, voice, cam, round(R.drawable.ic_hang, "Завершить", RED) { call?.hangup() })
        // Другий обрав гру — «Зовёт играть: …», тап відкриває ту саму гру
        inviteBar = pill("") { call?.let { c -> c.invite?.optString("go")?.let { play(it) }; c.dropInvite() } }.apply {
            background = shape(0xD9468C5A.toInt(), dp(22).toFloat())
        }
        talk = column(inviteBar, routes, voices, talkRow)
        // Список — по ширині пунктів, по центру над «Голос» (вона посередині ряду)
        listOf(voices, routes).forEach { it.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) } }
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
            // У мінівіконці без відео другого — емблема, а не порожнє вікно
            pipFace = ImageView(context).apply { setImageResource(R.drawable.emblem); visibility = View.GONE }
            addView(pipFace, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
            setOnClickListener { toggle() }
        })

        // Прийшли поділитися місцем — питаємо лише про місце, мікрофон і камеру — коли дійде до дзвінка
        if (!intent.hasExtra("place")) askPermissions()
        CallSession.current?.let { bind(it) }
        draw()
        // Повернення з «Недавніх» приносить старий намір — вдруге не дзвонимо
        if (b == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) take(intent)
        scope.launch { while (true) { delay(1000); if (call?.phase == Phase.LIVE) draw() } }
        scope.launch {
            while (true) {
                if (shown && call == null && Api.key != null) poll()
                // Місце зупинили (тут, у Радовалці, строк) — прибрати кнопку
                if (placeSeen != PlaceService.running) { placeSeen = PlaceService.running; draw() }
                delay(2000)
            }
        }
    }

    private fun askPermissions() {
        val ask = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
        ask.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.let { if (it.isNotEmpty()) requestPermissions(it.toTypedArray(), 1) }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }
    override fun onStart() { super.onStart(); shown = true; call?.wake(); Push.sync(this); Update.plan(this); draw() }

    /** Android може приспати Звонилку заради батареї — тоді дзвінок у сні доходить пізніше. */
    private fun sleepy() = !(getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
    @SuppressLint("BatteryLife") // застосунок для дзвінків: саме для нього цей запит і є
    private fun askAwake() {
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }
    override fun onStop() { super.onStop(); shown = false }

    // ── Мінівіконце: згорнули відеорозмову — другий лишається в куті екрана
    private fun canPip() = Build.VERSION.SDK_INT >= 26 && !asking && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
        call?.let { it.phase == Phase.LIVE && it.remoteCam } == true
    private fun pipParams(c: CallSession): PictureInPictureParams = PictureInPictureParams.Builder()
        // Android приймає від 1:2,39 до 2,39:1
        .setAspectRatio(Rational((c.remote.ratio.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000))
        .setActions(listOf(
            RemoteAction(Icon.createWithResource(this, CallService.micIcon(c.micOn)), "Микрофон", CallService.micTitle(c.micOn), CallService.tap(this, "mic")),
            RemoteAction(Icon.createWithResource(this, R.drawable.ic_hang), "Завершить", "Завершить звонок", CallService.tap(this, "hang"))))
        // З Android 12 віконце відкриває сама система — і жестом «додому» теж
        .apply { if (Build.VERSION.SDK_INT >= 31) { setAutoEnterEnabled(canPip()); setSeamlessResizeEnabled(false) } }
        .build()
    private fun shrink(): Boolean = canPip() && runCatching { enterPictureInPictureMode(pipParams(call!!)) }.getOrDefault(false)
    override fun onUserLeaveHint() { super.onUserLeaveHint(); if (Build.VERSION.SDK_INT < 31) shrink() }

    /** Гра посеред розмови: розмова — у мінівіконце (є відео другого), під нею — Радовалка на іграх чи на тій самій грі. */
    private fun play(go: String) {
        Log.i(TAG, "play $go")
        shrink()
        if (runCatching { startActivity(Push.radovalka(this, go)) }.isFailure) Toast.makeText(this, "Радовалка не открылась", Toast.LENGTH_SHORT).show()
    }

    // ── Показати екран: Android щоразу питає дозволу
    @Suppress("DEPRECATION")
    private fun screen() {
        val c = call ?: return
        if (c.sharing) { c.unshare(); return }
        if (c.phase != Phase.LIVE || c.held) return
        asking = true
        draw()
        val ask = (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent()
        if (runCatching { startActivityForResult(ask, SCREEN) }.isFailure) asking = false
    }
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN) return
        asking = false
        if (result == RESULT_OK && data != null) call?.share(data)
        draw()
    }

    // ── Поворот: відео можна дивитись і впоперек
    private fun wide() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    override fun onConfigurationChanged(cfg: Configuration) {
        super.onConfigurationChanged(cfg)
        if (pip) return
        selfBox.translationX = 0f
        selfBox.translationY = 0f
        selfBox.layoutParams = selfBox.layoutParams.apply { width = dp(if (wide()) 148 else 108); height = dp(if (wide()) 108 else 148) }
        Log.i(TAG, "wide ${wide()}")
        draw()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (shrink()) return
        if (call?.phase == Phase.LIVE) moveTaskToBack(true) else super.onBackPressed()
    }
    override fun onPictureInPictureModeChanged(on: Boolean, cfg: Configuration) {
        super.onPictureInPictureModeChanged(on, cfg)
        Log.i(TAG, "pip $on")
        pip = on
        touch()
        draw()
        if (!on) listOf(1500L, 4000L).forEach { window.decorView.postDelayed(::refocus, it) }
    }

    // Android 12: меню мінівіконця іноді забирає фокус уже після розгортання й зникає разом із ним —
    // фокуса ні в кого, кнопки (гучність, «Назад») — у нікуди й ANR. Перемкнути «не фокусне» туди й назад:
    // система заново роздає фокус і віддає його Звонилці
    private fun refocus() {
        if (isFinishing || isInPictureInPictureMode || hasWindowFocus()) return
        Log.i(TAG, "refocus")
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window.decorView.postDelayed({ window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) }, 150)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) {
        Push.sync(this)
        if (placeAsk == null) return
        // Порожня відповідь — Android ще чекає на попередній запит; його відповідь і продовжить
        if (c == PLACE && r.isNotEmpty() && r.none { it == PackageManager.PERMISSION_GRANTED }) {
            placeAsk = null
            last = "Без доступа к месту Звонилка его не пошлёт"
            draw(); leave()
        } else if (c != PLACE || r.isNotEmpty()) sharePlace()
    }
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
            i.getStringExtra("note")?.let { CallService.tap(this, it).send() } // кнопка зі шторки чи мінівіконця
            i.getStringExtra("tap")?.let { t ->
                touch(); draw() // у відеорозмові кнопки могли сховатись
                val found = arrayListOf<View>().also { window.decorView.findViewsWithText(it, t, View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }
                generateSequence(found.first { it.isShown }) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick()
            }
        }
        if (i.hasExtra("place")) { place(i); return }
        if (i.hasExtra("ring")) {
            waking = true
            draw()
            scope.launch { repeat(6) { if (call == null) { poll(); delay(1000) } }; waking = false; Push.hushCard(this@MainActivity); draw() }
        }
        // Дзвонити й відповідати без дотику може лише той, хто знає наш ключ, а не будь-яка сторінка
        offerKey(i.getStringExtra("key") ?: return, i.getStringExtra("tok")) {
            val what = i.getStringExtra("call") ?: return@offerKey
            goBack = true
            if (what != "answer") dial(what == "voice")
            else {
                answerId = i.getStringExtra("id")?.toLongOrNull() ?: 0L
                if (call?.phase == Phase.INCOMING && seenId == answerId) answer() else scope.launch { poll() }
            }
        }
    }
    /** tok — токен, який Радовалка цього телефона зробила Звонилці (крок 5): береться лише разом із цим ключем. */
    private fun offerKey(link: String, tok: String? = null, then: () -> Unit = {}) {
        val (k, s) = Regex("([A-Za-z0-9_-]{20,})(?:\\.([A-Za-z0-9_-]{43}))?").matchEntire(link)?.destructured ?: return
        val save = { Api.key = k; Api.secret = s.ifEmpty { null }; Api.adopt(k, tok); last = "Подключено к Радовалке"; Push.sync(this); draw(); then() }
        if (k == Api.key && s == Api.secret.orEmpty()) { Api.adopt(k, tok); then() }
        else if (Api.key == null || k == Api.key && Api.secret == null) save()
        // Інший ключ поверх наявного — лише з дозволу: посилання могла відкрити й чужа сторінка
        else AlertDialog.Builder(this).setMessage("Подключить Звонилку к другой ссылке Радовалки?")
            .setPositiveButton("Подключить") { _, _ -> save() }.setNegativeButton("Нет", null).show()
    }
    /**
     * «Место» з Радовалки (js/place.js): ключ і секрет ідуть службі, збережене підключення не міняємо —
     * тестова пара на тому самому телефоні не переводить дзвінки на тестовий сервер.
     */
    private fun place(i: Intent) {
        val started = i.getStringExtra("place")?.toLongOrNull() ?: return
        val until = i.getStringExtra("until")?.toLongOrNull() ?: return
        val (k, s) = Regex("([A-Za-z0-9_-]{20,})\\.([A-Za-z0-9_-]{43})").matchEntire(i.getStringExtra("key").orEmpty())?.destructured ?: return
        val tok = i.getStringExtra("tok")
        if (Api.key == null) { Api.key = k; Api.secret = s; Api.adopt(k, tok); Push.sync(this) }
        val go = {
            Api.adopt(k, tok)
            placeAsk = Intent(this, PlaceService::class.java).putExtra("key", k).putExtra("secret", s)
                .putExtra("started", started).putExtra("until", until)
            goBack = true
            sharePlace()
        }
        if (k == Api.key) go()
        else AlertDialog.Builder(this).setMessage("Делиться местом по другой ссылке Радовалки?")
            .setPositiveButton("Делиться") { _, _ -> go() }.setNegativeButton("Нет", null).show()
    }
    private fun sharePlace() {
        val want = placeAsk ?: return
        val loc = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (loc.none { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) { requestPermissions(loc, PLACE); return }
        placeAsk = null
        // Службу з місцем Android дозволяє почати лише з видимого вікна й з дозволом — інакше Радовалка шле сама
        val ok = runCatching { if (Build.VERSION.SDK_INT >= 26) startForegroundService(want) else startService(want) }
        if (ok.isFailure) { Log.w(TAG, "place", ok.exceptionOrNull()); last = "Не получилось включить место" }
        draw()
        // Одразу назад: місце могли ввімкнути з «Нужна помощь» — там пишеться голосове
        if (goBack) { goBack = false; scope.launch { delay(300); if (call == null) moveTaskToBack(true) } }
    }

    private fun pasteKey() {
        val t = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        offerKey(t.trim().substringAfter('#', ""))
        if (Api.key == null) { last = "Скопируй свою ссылку Радовалки и нажми ещё раз"; draw() }
    }

    private suspend fun poll() {
        val r = runCatching { Api.get("call") }.getOrNull() ?: return
        val was = stormy
        stormy = r.optLong("storm") > 0
        if (stormy != was) { if (!stormy && last == STORM) last = ""; draw() }
        val c = r.optJSONObject("call") ?: return
        // offer (або wait — ще їде) сервер дає лише тому, кому дзвонять
        if (call != null || c.optString("state") != "ring" || c.str("offer") == null && !c.optBoolean("wait") || c.optLong("id") == seenId) return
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
    private fun dial(voice: Boolean) {
        // Гроза — не дзвонимо зовсім; якщо прапорець застарів, сервер однаково відповість грозою
        if (stormy && call == null) { last = STORM; Toast.makeText(this, STORM, Toast.LENGTH_SHORT).show(); draw(); return }
        if (call == null && gsm()) return
        if (call == null && Api.key != null && allowed()) begin(CallSession(this, voice, null))
    }
    private fun answer() { if (!gsm() && allowed()) call?.answer() }
    private fun gsm(): Boolean = Sound.gsm(this).also { if (it) Toast.makeText(this, "Сначала закончи обычный звонок", Toast.LENGTH_SHORT).show() }
    private fun heads(c: CallSession) = c.sound.have.any { it.headset }
    private fun begin(c: CallSession) { touch(); Push.hushRing(this); bind(c); c.start(); draw() }
    private fun canSwap() = call?.let { !pip && it.phase == Phase.LIVE && it.remoteCam && it.camOn } == true
    private fun bind(c: CallSession) {
        call = c
        swapped = false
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
        call?.takeIf { it.phase == Phase.ENDED }?.let {
            last = it.status; it.onChange = null; call = null; remote.clearImage(); self.clearImage()
            // Порожнє мінівіконце не лишаємо
            if (pip) { goBack = false; finish() } else leave()
        }
        val c = call
        val p = c?.phase
        val key = Api.key != null
        title.text = when (Api.partner) { "vin" -> "Он"; "vona" -> "Она"; else -> if (c == null) "Звонилка" else "Радовалка" }
        status.text = when {
            c == null && PlaceService.running != 0L -> "Делюсь местом до ${PlaceService.hhmm(PlaceService.until)}"
            c == null && key && stormy -> STORM
            c == null && !key -> last.ifEmpty { "Нажми на звонок в Радовалке или вставь свою ссылку" }
            c == null -> last.ifEmpty { if (Api.push != null) "Звонки придут, даже если её закрыть" else "Пока открыта, принимает звонки" }
            p == Phase.LIVE && c.status.isEmpty() && c.hold != null -> c.hold
            p == Phase.LIVE && c.status.isEmpty() && c.weak != null -> c.weak
            p == Phase.LIVE && c.status.isEmpty() -> ((SystemClock.elapsedRealtime() - c.liveAt) / 1000)
                .let { "%d:%02d".format(it / 60, it % 60) + if (c.hushed) " · звук выключен" else if (c.sharing) " · показываешь экран" else "" }
            else -> c.status
        }
        val video = p == Phase.LIVE && c.remoteVideo
        // Крутиться лише відеорозмова, і то якщо в телефоні дозволений поворот
        val turn = if (video) ActivityInfo.SCREEN_ORIENTATION_USER else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (!pip && requestedOrientation != turn) requestedOrientation = turn
        if (p != Phase.LIVE) voicesOpen = false
        if (c == null || !heads(c)) routesOpen = false
        // На паузі підпис «Ждёт: …» не ховаємо, а слабкий звʼязок видно й без кнопок
        val rest = video && c?.hold == null && c?.invite == null && !voicesOpen && !routesOpen && SystemClock.elapsedRealtime() - touched > 6000
        if (rest != calm) { calm = rest; TransitionManager.beginDelayedTransition(ui, Fade()) }
        idle.visibility = vis(c == null)
        starters.visibility = vis(key)
        starters.alpha = if (stormy) 0.4f else 1f
        connect.visibility = vis(!key)
        placeStop.visibility = vis(c == null && PlaceService.running != 0L)
        awake.visibility = vis(c == null && key && sleepy())
        // Видно лише тоді, коли є сенс: телефон у «Без звука» або вже ввімкнено
        pierceBtn.visibility = vis(c == null && key && (Api.pierce || Pierce.silent(this)))
        if (pierceBtn.visibility == View.VISIBLE) {
            val who = if (Api.partner == "vin") "его" else "её"
            pierceBtn.text = if (Api.pierce) "📳 В «Без звука» $who звонки вибрируют · выключить" else "🔕 В «Без звука» $who звонки молчат · включить вибрацию"
        }
        ring.visibility = vis(p == Phase.INCOMING)
        talk.visibility = vis(c != null && p != Phase.INCOMING && !calm)
        voice.visibility = vis(p == Phase.LIVE)
        voices.visibility = vis(voicesOpen)
        val invited = if (p == Phase.LIVE) c?.inviteText else null
        inviteBar.visibility = vis(invited != null)
        if (invited != null && inviteBar.text != "$invited · Играть") inviteBar.text = "$invited · Играть"
        routes.visibility = vis(routesOpen)
        talkRow.visibility = vis(!(wide() && (voicesOpen || routesOpen))) // упоперек список і кнопки разом не влазять
        ui.visibility = vis(!pip)
        pipFace.visibility = vis(pip && !video)
        remote.visibility = vis(video)
        selfBox.visibility = vis(c?.camOn == true && !c.held && !c.sharing)
        info.visibility = vis(!calm || c?.weak != null)
        if (avatar.visibility != vis(!video) || info.tag == null) {
            info.tag = true
            avatar.visibility = vis(!video)
            title.textSize = if (video) 32f else 46f
            info.gravity = if (video) Gravity.START else Gravity.CENTER_HORIZONTAL
            info.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, if (video) Gravity.TOP or Gravity.START else Gravity.CENTER)
                .apply { if (video) setMargins(dp(20), dp(12), dp(130), 0) else setMargins(dp(24), 0, dp(24), dp(160)) }
        }
        status.setTextColor(if (p == Phase.LIVE && c.weak != null) AMBER else CREAM)
        status.gravity = if (video) Gravity.START else Gravity.CENTER
        val waiting = c != null && p != Phase.LIVE
        if (waiting != pulse.isStarted) { if (waiting) pulse.start() else pulse.end() }
        val seeing = c != null && (c.camOn || c.remoteCam)
        qualityBox.visibility = vis(p == Phase.LIVE && seeing && c?.hold == null)
        val eco = c != null && (c.eco || c.peerEco)
        if (quality.text.isEmpty() || quality.isSelected != eco) {
            quality.isSelected = eco
            quality.text = if (eco) "ЭКО" else "HD"
            quality.contentDescription = if (eco) "Качество: экономно" else "Качество: авто"
            quality.background = shape(if (eco) 0xBF468C5A.toInt() else 0x8C24122B.toInt(), dp(13).toFloat())
        }
        if (c != null) {
            mic.set(if (c.micOn) R.drawable.ic_mic else R.drawable.ic_mic_off, "Микрофон", if (c.micOn) PLAIN else OFF)
            // Є навушники — кнопка показує, куди йде звук, і відкриває вибір; нема — просто «Громко»
            val heads = heads(c)
            loud.set(if (heads) c.route.icon else R.drawable.ic_loud, if (heads) c.route.title else "Громко", if (c.route == Route.EAR) PLAIN else CREAM)
            routes.mark(c.route)
            for (i in 0 until routes.childCount) routes.getChildAt(i).run { visibility = vis(tag in c.sound.have) }
            cam.set(if (c.camOn) R.drawable.ic_cam else R.drawable.ic_cam_off, "Камера", if (c.camOn) PLAIN else OFF)
            voice.set(R.drawable.ic_more, "Ещё", if (c.speaker != null || c.sharing) CREAM else PLAIN)
            screenText.text = if (c.sharing) HIDE else SHOW
            voices.mark(c.speaker ?: PLAIN_VOICE)
            // Віконце й великий екран міняються місцями, кожне дзеркалить лише мене з фронтальної
            val swap = swapped && canSwap()
            swapped = swap
            if (c.remote.target !== (if (swap) self else remote)) {
                c.remote.target = if (swap) self else remote
                c.self.target = if (swap) remote else self
                remote.clearImage(); self.clearImage()
            }
            val whole = c.peerScreen && !swap
            if (whole != fit) {
                fit = whole
                remote.setScalingType(if (whole) RendererCommon.ScalingType.SCALE_ASPECT_FIT else RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                val size = if (whole) WRAP_CONTENT else MATCH_PARENT
                remote.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            }
            self.setMirror(!swap && c.front)
            remote.setMirror(swap && c.front)
        }
        // Мінівіконце знає розмір кадру й мікрофон наперед: з Android 12 воно відкривається саме
        if (Build.VERSION.SDK_INT >= 26) {
            val now = if (c == null) "" else "${canPip()} ${c.micOn} ${(c.remote.ratio * 20).toInt()}"
            if (now != pipKey) {
                pipKey = now
                if (c != null) runCatching { setPictureInPictureParams(pipParams(c)) }
                else if (Build.VERSION.SDK_INT >= 31) runCatching { setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(false).build()) }
            }
        }
        // Кнопки збоку телефона міняють саме гучність розмови
        volumeControlStream = if (c == null || p == Phase.INCOMING) AudioManager.USE_DEFAULT_STREAM_TYPE else c.sound.stream
        if (seeing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Кнопки розмови — й поверх заблокованого екрана
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(c != null || waking); setTurnScreenOn(waking || p == Phase.INCOMING) }
        // Телефон біля вуха — екран гасне, щоб щока не натискала кнопки
        val ear = c != null && p != Phase.INCOMING && !seeing && !c.held && c.route == Route.EAR
        near?.let { if (ear && !it.isHeld) it.acquire(4 * 3600_000L) else if (!ear && it.isHeld) it.release() }
        signals(p)
    }

    // Бічні кнопки в розмові — завжди гучність розмови (на гучному Android інколи віддавав їх іншому звуку)
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val c = call
        if (!volumeKey(code) || c == null) return super.onKeyDown(code, e)
        // Як у звичайній звонилці: на вхідному кнопка гучності глушить мелодію
        if (c.phase == Phase.INCOMING) { quietRing = true; signals(c.phase); return true }
        if (c.phase != Phase.LIVE) return super.onKeyDown(code, e)
        touch()
        val was = c.hushed
        val soft = c.sound.soft
        // Тиша — лише окремим натисканням і коли екран видно: не утриманням і не біля вуха
        c.volume(code == KeyEvent.KEYCODE_VOLUME_UP, e.repeatCount == 0 && near?.isHeld != true)
        if (c.sound.soft != soft && c.sound.soft > 0) Toast.makeText(this, "Ещё тише: ${c.sound.soft} из ${Sound.SOFT.lastIndex}", Toast.LENGTH_SHORT).show()
        if (c.hushed != was) Toast.makeText(this, if (c.hushed) "Звук выключен — кнопкой вверх вернуть" else "Звук включён", Toast.LENGTH_SHORT).show()
        return true
    }
    override fun onKeyUp(code: Int, e: KeyEvent) =
        if (volumeKey(code) && (call?.phase == Phase.LIVE || call?.phase == Phase.INCOMING)) true else super.onKeyUp(code, e)
    private fun volumeKey(code: Int) = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN

    companion object {
        var shown = false
        private const val PLAIN_VOICE = "plain"
        private const val STORM = "⛈️ Идёт гроза"
        private const val PLACE = 2 // запит дозволу на місце
        private const val SCREEN = 3
        private const val SCREEN_ITEM = "screen"
        private const val GAME_ITEM = "game"
        private const val SHOW = "Показать экран"
        private const val HIDE = "Убрать экран"
        private const val AMBER = 0xFFFFD27A.toInt()
    }

    private fun signals(p: Phase?) {
        if (p == Phase.INCOMING && ringtone == null && !quietRing && !Sound.gsm(this)) {
            ringtone = RingtoneManager.getRingtone(this, Push.melody(this))
                ?.apply { if (Build.VERSION.SDK_INT >= 28) isLooping = true; play() }
            val w = Pierce.RING
            // «Без звука» і «Вибрация в беззвучном» — як будильник; інакше — звичайна вібрація (у «Без звука» Android її глушить)
            @Suppress("DEPRECATION")
            if (!Pierce.buzz(this, w, 0)) { if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(w, 0)) else vibrator.vibrate(w, 0) }
        }
        if (p != Phase.INCOMING || quietRing) { ringtone?.stop(); ringtone = null; vibrator.cancel() }
        if (p != Phase.INCOMING) quietRing = false
        if (p == Phase.CALLING && tone == null) tone = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 60).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
        if (p != Phase.CALLING) { tone?.release(); tone = null }
    }
}
