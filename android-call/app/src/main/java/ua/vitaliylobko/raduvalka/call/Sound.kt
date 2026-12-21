package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.webrtc.audio.JavaAudioDeviceModule

/** Куди йде звук розмови. */
enum class Route(val icon: Int, val title: String, val headset: Boolean = false) {
    EAR(R.drawable.phone, "К уху"),
    SPEAKER(R.drawable.ic_loud, "Громко"),
    WIRED(R.drawable.ic_head, "Наушники", true),
    BT(R.drawable.ic_bt, "Bluetooth", true);

    companion object {
        /** Вибір людини; не вибирала — навушники, якщо є; без них — гучний динамік чи біля вуха. */
        fun pick(have: Set<Route>, chosen: Route?, loud: Boolean): Route = when {
            chosen != null && chosen in have -> chosen
            BT in have -> BT
            WIRED in have -> WIRED
            loud || EAR !in have -> SPEAKER
            else -> EAR
        }
    }
}

/** Звук розмови: режим телефонної розмови з придушенням луни самого телефона, навушники й динамік вмикаємо самі (сайту в Chrome це недоступно). */
class Sound(private val ctx: Context, private var loud: Boolean) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var on = false
    private var used = false // вхідний, на який не відповіли, звук телефона не чіпав
    private var chosen: Route? = null
    private var sco = false
    var have: Set<Route> = setOf(Route.EAR, Route.SPEAKER); private set
    var route = Route.pick(have, null, loud); private set
    var onChange: (() -> Unit)? = null

    // Розмова через Bluetooth має в Android свою, окрему гучність
    @Suppress("DEPRECATION")
    val stream get() = if (on && am.isBluetoothScoOn) STREAM_SCO else AudioManager.STREAM_VOICE_CALL

    fun module(): JavaAudioDeviceModule = JavaAudioDeviceModule.builder(ctx)
        .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
        .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
        .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .createAudioDeviceModule()

    // Навушники під'єднали — звук одразу в них, від'єднали — назад у телефон. Список для розмови Android
    // оновлює трохи згодом — дивимось двічі
    private val plug = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(d: Array<AudioDeviceInfo>) = look()
        override fun onAudioDevicesRemoved(d: Array<AudioDeviceInfo>) = look()
        private fun look() { refresh(); main.postDelayed({ refresh() }, 800) }
    }

    fun start() {
        on = true
        used = true
        have = devices().keys
        resume()
        am.registerAudioDeviceCallback(plug, main)
    }

    /** Узяти звук собі: на початку й після звичайного дзвінка, який забирав його. */
    @Suppress("DEPRECATION")
    fun resume() {
        if (!on) return
        am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        turn()
    }

    /** Навушників нема — просто гучно чи біля вуха. */
    /** Тихий подвійний сигнал у розмову: прийшло щось із Радовалки. */
    fun chime() {
        runCatching {
            val t = ToneGenerator(stream, 30)
            t.startTone(ToneGenerator.TONE_PROP_BEEP2, 250)
            main.postDelayed({ t.release() }, 800)
        }.onFailure { Log.w(TAG, "chime", it) }
    }
    fun speaker(yes: Boolean) { loud = yes; chosen = null; turn() }
    fun choose(r: Route) { chosen = r; if (!r.headset) loud = r == Route.SPEAKER; turn() }

    private fun refresh() {
        if (!on) return
        val now = devices().keys
        if (now == have) return
        (now - have).firstOrNull { it.headset }?.let { chosen = it }
        have = now
        turn()
    }

    private fun devices(): Map<Route, AudioDeviceInfo> {
        val all = if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val m = linkedMapOf<Route, AudioDeviceInfo>()
        all.forEach { d -> routeOf(d)?.let { if (it !in m) m[it] = d } }
        // До Android 12 дротові навушники самі забирають звук від вуха — вибору там нема
        if (Build.VERSION.SDK_INT < 31 && Route.WIRED in m) m.remove(Route.EAR)
        return m
    }

    private fun routeOf(d: AudioDeviceInfo): Route? = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Route.EAR
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Route.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> Route.WIRED
        // Годинник теж прикидається гарнітурою, а розмова на зап'ясті нікому не потрібна
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID ->
            if (d.productName?.contains("watch", true) == true) null else Route.BT
        else -> null
    }

    /** Увімкнути потрібний вихід. */
    @Suppress("DEPRECATION")
    fun turn() {
        if (!on) return
        route = Route.pick(have, chosen, loud)
        if (Build.VERSION.SDK_INT >= 31) {
            val d = devices()[route]
            if (d != null) am.setCommunicationDevice(d) else am.clearCommunicationDevice()
        } else {
            val bt = route == Route.BT
            if (bt != sco) {
                sco = bt
                if (bt) am.startBluetoothSco() else am.stopBluetoothSco()
                am.isBluetoothScoOn = bt
            }
            am.isSpeakerphoneOn = route == Route.SPEAKER
        }
        Log.i(TAG, "sound $route of $have")
        main.postDelayed({ level() }, 400) // гучність у кожного виходу своя, а перемикається він не миттєво
        onChange?.invoke()
    }

    // ── Гучність: у телефоні — та, на якій розмовляли минулого разу (спершу — найбільша), у навушниках — як в Android
    private val was = mutableMapOf<Route, Int>()
    private fun level() {
        val r = route
        if (!on || r.headset || r in was) return
        was[r] = am.getStreamVolume(stream)
        val max = am.getStreamMaxVolume(stream)
        val want = Api.volume(r)
        runCatching { am.setStreamVolume(stream, if (want < 0) max else want.coerceAtMost(max), 0) }
        Log.i(TAG, "volume $r ${am.getStreamVolume(stream)}/$max soft $soft")
    }

    /** Тихіше, ніж уміє Android: на гучному динаміку його найменша гучність ще завелика. 0 — звичайна. */
    val soft get() = Api.soft(route).coerceIn(0, SOFT.lastIndex)
    val gain get() = SOFT[soft]

    /** Крок гучності розмови з бічних кнопок. false — далі вже тільки тиша. */
    fun step(up: Boolean): Boolean {
        val r = route
        if (up && soft > 0) { Api.soft(r, soft - 1); return true }
        val now = am.getStreamVolume(stream)
        val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(stream) else 1
        val edge = if (up) now >= am.getStreamMaxVolume(stream) else now <= min
        am.adjustStreamVolume(stream, if (edge) AudioManager.ADJUST_SAME else if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        if (edge && !up) {
            if (soft == SOFT.lastIndex) return false
            Api.soft(r, soft + 1)
        }
        if (!r.headset) Api.volume(r, am.getStreamVolume(stream))
        return true
    }

    /** Дзвінок скінчився: навушники й динамік більше не наша справа. */
    fun detach() {
        if (!on) return
        on = false
        am.unregisterAudioDeviceCallback(plug)
        main.removeCallbacksAndMessages(null)
    }

    @Suppress("DEPRECATION")
    fun stop() {
        if (!used) return
        was[route]?.let { runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0) } }
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else {
            am.isSpeakerphoneOn = false
            if (sco) { sco = false; am.isBluetoothScoOn = false; am.stopBluetoothSco() }
        }
        am.mode = AudioManager.MODE_NORMAL
        am.abandonAudioFocus(null)
    }

    companion object {
        private const val STREAM_SCO = 6 // AudioManager.STREAM_BLUETOOTH_SCO, у SDK прихований
        val SOFT = doubleArrayOf(1.0, 0.5, 0.25, 0.12)
        /** Зараз іде звичайна телефонна розмова (дозволу на телефон для цього не треба). */
        fun gsm(ctx: Context) = (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode == AudioManager.MODE_IN_CALL
    }
}
