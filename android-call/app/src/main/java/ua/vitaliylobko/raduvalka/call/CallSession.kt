package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.ExternalAudioProcessingFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnection.PeerConnectionState
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

/** Куди показувати відео: екран може зникнути й зʼявитись, а доріжка лишається. */
class Screen : VideoSink {
    @Volatile var target: VideoSink? = null
    /** Ширина до висоти кадру: з нею мінівіконце нічого не обрізає. */
    @Volatile var ratio = 9f / 16; private set
    override fun onFrame(f: VideoFrame) { ratio = f.rotatedWidth.toFloat() / f.rotatedHeight; target?.onFrame(f) }
}

/** Один дзвінок. Обмін — той самий, що в Радовалки (js/call.js): опис зʼєднання разом з адресами, через сервер. */
class CallSession(ctx: Context, private val voice: Boolean, private val ring: JSONObject?) {
    enum class Phase { INCOMING, CALLING, CONNECTING, LIVE, ENDED }

    companion object {
        var current: CallSession? = null
        val egl: EglBase by lazy { EglBase.create() }
        private var ready = false
        private val fx = VoiceFx()
        // Одна на весь застосунок: у самій WebRTC вона спільна, destroy() зламав би наступний дзвінок
        private val processing by lazy { ExternalAudioProcessingFactory().apply { setCapturePostProcessing(fx) } }
        private const val TAG = "Raduvalka"
        // Живе довше за дзвінок: «поклав трубку» має доїхати до сервера й після кінця
        private val after = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    private val app = ctx.applicationContext
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main)
    private val caller = ring == null
    private var id = ring?.optLong("id") ?: 0L
    val sound = Sound(app, !voice).also { it.onChange = { hear(); changed() } }

    var phase = if (caller) Phase.CALLING else Phase.INCOMING; private set
    var status = if (caller) "Звоним…" else if (voice) "Звонок голосом" else "Видеозвонок"; private set
    var onChange: (() -> Unit)? = null
    val remote = Screen()
    val self = Screen()
    var remoteCam = !voice; private set
    var liveAt = 0L; private set
    var micOn = true; private set
    var camOn = false; private set
    var front = true; private set
    // «Экономно»: стеля 480p і швидкості — і в мене, і (проханням через канал) у другого; нижче стелі WebRTC регулює сам.
    // Вибір пам'ятається окремо для мобільного інтернету й Wi-Fi
    private var cell = onCellular(app)
    var eco = Api.eco(cell); private set
    var peerEco = false; private set
    private val low get() = eco || peerEco
    val route get() = sound.route
    /** Йде звичайний телефонний дзвінок: наша розмова чекає, мовчки й без камери. */
    var held = false; private set
    var peerHeld = false; private set
    val hold get() = if (held) "Ждёт: идёт обычный звонок" else if (peerHeld) "Говорит по телефону, подожди" else null
    /** Другого не чути зовсім: бічною кнопкою нижче мінімуму, який дає Android. */
    @Volatile var hushed = false; private set
    val speaker get() = fx.voice

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var audio: AudioTrack? = null
    private var video: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    /** Android не дав камеру (вмикали з фону після показу екрана) або забрав — відкриємо знову, коли Звонилка на екрані. */
    private var camDead = false
    private val camEvents = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(e: String?) { Log.w(TAG, "cam $e"); scope.launch { camDead = true } }
        override fun onCameraDisconnected() { scope.launch { camDead = true } }
        override fun onCameraFreezed(e: String?) {}
        override fun onCameraOpening(name: String?) {}
        override fun onFirstFrameAvailable() { scope.launch { camDead = false } }
        override fun onCameraClosed() {}
    }
    private var helper: SurfaceTextureHelper? = null
    private var remoteAudio: AudioTrack? = null
    private val trash = mutableListOf<() -> Unit>()
    private var gathered = CompletableDeferred<Unit>()
    private var relay = false
    private var answered = false
    private var n = 0
    private var applied = 0
    private var handled = 0
    private var down: Job? = null
    private var offer = ring?.str("offer") // опис того, хто дзвонить: міг ще не доїхати
    private var prep: Deferred<Boolean>? = null
    private var restarting = false
    private var kickAt = 0L
    private var offerAt = 0L // коли пішла остання нова пропозиція
    private var kickSeen = 0L
    private var gameSeen = 0L
    // Слабкий звʼязок: моє відео не шлеться, весь канал — голосу (vpaused); у другого так само (peerVpaused)
    var vpaused = false; private set
    var peerVpaused = false; private set
    private var goodRun = 0
    // Журнал розмови (call/log наприкінці): обриви, переподключення, втрати, мережі
    private var drops = 0
    private var downAt = 0L
    private var downMs = 0L
    private var restarts = 0
    private var lossMax = 0.0
    private var rttMax = 0.0
    private var viaTurn = false
    // Запасний шлях: лише ретранслятор по TCP (спершу порт 443) — як звичайний сайт, коли оператор душить UDP
    private var rtc: PeerConnection.RTCConfiguration? = null
    private var iceRaw = listOf<Triple<List<String>, String, String>>()
    var tcpOnly = false; private set
    private val nets = mutableListOf<String>()
    private var vpauseAt = 0L
    private var vpauseMs = 0L
    private var gameAt = 0L
    private var game: JSONObject? = null
    /** Другий обрав гру посеред розмови: «Зовёт: Четыре в ряд»; живе дві хвилини або до «Играть». */
    val invite get() = game?.takeIf { SystemClock.elapsedRealtime() - gameAt < 120_000 }
    val inviteText get() = invite?.let { "Зовёт играть: " + it.optString("name") }
    fun dropInvite() { game = null; changed() }
    private var ping = 0L // скільки мс ходить запит до сервера; без відповіді — 9999
    private val link = Link()
    private var net = Link.GOOD
    private var peerNet = Link.GOOD
    val weak get(): String? {
        val w = Link.say(net, peerNet, if (Api.partner == "vin") "него" else "неё")
        val paused = vpaused && (camOn || sharing) || peerVpaused && remoteCam
        return if (w != null && paused) "$w · видео на паузе" else w ?: if (paused) "Видео на паузе: слабая связь" else null
    }
    /** Відео другого видно: камера в нього ввімкнена й не стоїть на паузі через слабкий звʼязок. */
    val remoteVideo get() = remoteCam && !peerVpaused
    /** Замість камери йде екран телефона. */
    var sharing = false; private set
    var peerScreen = false; private set
    private var screenAsk: Intent? = null
    private var screenStop: (() -> Unit)? = null

    private fun changed() { CallService.refresh(app); onChange?.invoke() }
    private fun set(p: Phase, s: String) { phase = p; status = s; Log.i(TAG, "phase $p $s"); changed() }

    fun start() {
        current = this
        Log.i(TAG, "phase $phase $status")
        if (caller) scope.launch { guard("Не получилось начать звонок") { call() } } else {
            // Поки дзвонить, телефон уже шукає дорогу до другого — після «Ответить» чекати майже нічого. Мікрофон і камера ще мовчать
            prep = scope.async { runCatching { prepare() }.onFailure { Log.w(TAG, "prepare", it) }.isSuccess }
            watch()
        }
        scope.launch { while (true) { delay(1000); if (phase != Phase.INCOMING) hold(Sound.gsm(app)) } }
        scope.launch {
            delay(55_000)
            if (!answered) finish(if (caller) "timeout" else null, if (caller) "Не отвечает" else "Пропущенный звонок")
        }
    }

    private suspend fun guard(text: String, block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.e(TAG, text, e)
            finish("fail", "$text (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private suspend fun call() {
        val mine = scope.async {
            open()
            val p = pc!!
            wire(p.createDataChannel("ctl", DataChannel.Init()))
            p.addTransceiver(audio!!)
            // Відео-«слот» є завжди: камеру можна ввімкнути посеред розмови без нового обміну
            if (video != null) p.addTransceiver(video!!) else p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            describe { p.createOffer(it, MediaConstraints()) }
        }
        // Дзвонимо одразу, опис з адресами доїде за мить (call/offer): другий дізнається про дзвінок раніше.
        // Не в scope: якщо покласти трубку саме зараз, відповідь потрібна, щоб скасувати дзвінок на сервері
        val r = after.launchForResult { Api.post("call", JSONObject().put("pre", true).put("audio", voice)) }
        if (phase == Phase.ENDED) return
        val c = r.optJSONObject("call")
        // Подзвонили одночасно — екран сам покаже вхідний
        if (r.optJSONObject("incoming") != null) { finish(null, "Вам уже звонят"); return }
        // «⛈️ Злюсь» у Радовалці: сервер не дзвонить
        if (r.optLong("storm") > 0) { finish(null, "⛈️ Идёт гроза"); return }
        if (r.optBoolean("busy") || c == null) { finish(null, "Сейчас не получается, попробуй ещё раз"); return }
        Api.partner = if (c.str("by") == "vin") "vona" else "vin"
        if (!r.optBoolean("reaches")) set(Phase.CALLING, "Звоним… Уведомления у второго выключены")
        watch()
        val body = JSONObject().put("id", id).put("offer", mine.await())
        for (i in 1..3) {
            val sent = runCatching { Api.post("call/offer", JSONObject(body.toString())) }
            if (sent.isSuccess) break
            if (i == 3) throw sent.exceptionOrNull()!! else delay(700)
        }
        Log.i(TAG, "offer sent")
    }

    private suspend fun CoroutineScope.launchForResult(block: suspend () -> JSONObject): JSONObject {
        val d = CompletableDeferred<JSONObject>()
        launch {
            runCatching { block() }.onSuccess { r ->
                r.optJSONObject("call")?.takeIf { r.optJSONObject("incoming") == null && !r.optBoolean("busy") }?.let { id = it.optLong("id") }
                if (phase == Phase.ENDED) tellEnd("cancel")
                d.complete(r)
            }.onFailure { d.completeExceptionally(it) }
        }
        return d.await()
    }

    fun answer() {
        if (phase != Phase.INCOMING) return
        answered = true
        set(Phase.CONNECTING, "Соединяем…")
        scope.launch { guard("Не получилось ответить") {
            open()
            val p = pc!!
            remoteDesc(awaitOffer())
            p.transceivers.forEach { t ->
                t.sender.setTrack(if (t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) audio else video, false)
                t.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
            }
            val ans = describe { p.createAnswer(it, MediaConstraints()) }
            val r = Api.post("call/answer", JSONObject().put("id", id).put("answer", ans))
            if (r.optBoolean("late")) finish(null, "Звонок уже закончился") else connectLimit()
        } }
    }
    private suspend fun awaitOffer(): String {
        repeat(20) {
            offer?.let { return it }
            delay(400)
            val c = runCatching { Api.get("call") }.getOrNull()?.optJSONObject("call") ?: return@repeat
            if (c.optLong("id") != id || c.optString("state") != "ring") { finish(null, "Звонок уже закончился"); throw CancellationException() }
            offer = c.str("offer")
        }
        return offer ?: error("телефон звонящего молчит")
    }

    private fun connectLimit() = scope.launch { delay(25_000); if (liveAt == 0L) finish("fail", "Не получилось соединиться") }

    private suspend fun open() {
        Intent(app, CallService::class.java).let { if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(it) else app.startService(it) }
        sound.start()
        if (prep?.await() != true) prepare()
        val f = factory!!
        val src = f.createAudioSource(MediaConstraints())
        trash += { src.dispose() }
        audio = f.createAudioTrack("a", src).also { it.setEnabled(micOn && !held) }
        if (!voice) startCam()
    }

    /** Усе, що не потребує ні мікрофона, ні камери: рушій, ретранслятор і свої адреси (їх WebRTC збирає наперед). */
    private suspend fun prepare() {
        if (!ready) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
            ready = true
        }
        val adm = sound.module()
        val f = PeerConnectionFactory.builder().setAudioDeviceModule(adm).setAudioProcessingFactory(processing)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        factory = f
        trash += { adm.release() }
        trash += { f.dispose() }
        val ice = runCatching { Api.get("call/ice").getJSONArray("iceServers") }.getOrNull()
        if (phase == Phase.ENDED) throw CancellationException() // поклали трубку, поки питали
        iceRaw = (0 until (ice?.length() ?: 0)).map { ice!!.getJSONObject(it) }.map { s ->
            val u = s.get("urls")
            val urls = if (u is JSONArray) (0 until u.length()).map { u.getString(it) } else listOf(u.toString())
            if (urls.any { it.startsWith("turn") }) relay = true
            Triple(urls, s.str("username").orEmpty(), s.str("credential").orEmpty())
        }
        val servers = iceRaw.map { (urls, u, p) -> PeerConnection.IceServer.builder(urls).setUsername(u).setPassword(p).createIceServer() }
            .ifEmpty { listOf(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()) }
        val c = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            iceCandidatePoolSize = 1
        }
        rtc = c
        pc = f.createPeerConnection(c, events) ?: error("нет соединения")
    }

    // Події WebRTC приходять з його потоку — обробляємо на головному
    private val events = object : PeerConnection.Observer {
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceCandidate(c: IceCandidate) {
            val g = gathered
            if (" typ relay" in c.sdp) scope.launch { delay(300); g.complete(Unit) }
        }
        override fun onConnectionChange(s: PeerConnectionState) { scope.launch { state(s) } }
        override fun onTrack(t: RtpTransceiver) {
            when (val track = t.receiver.track()) {
                is VideoTrack -> track.addSink(remote)
                is AudioTrack -> { remoteAudio = track; hear() }
            }
        }
        override fun onDataChannel(d: DataChannel) { scope.launch { wire(d) } }
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceCandidatesRemoved(c: Array<IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver, s: Array<MediaStream>) {}
    }

    private fun state(s: PeerConnectionState) {
        if (phase == Phase.ENDED) return
        Log.i(TAG, "connection $s")
        if (s == PeerConnectionState.CONNECTED) {
            down?.cancel(); down = null
            if (downAt != 0L) { downMs += SystemClock.elapsedRealtime() - downAt; downAt = 0L }
            if (liveAt == 0L) {
                liveAt = SystemClock.elapsedRealtime()
                sound.turn() // запуск звуку міг скинути вибір динаміка
                scope.launch { while (true) { delay(20_000); runCatching { Api.post("call/beat", JSONObject().put("id", id)) } } }
                scope.launch { while (true) { delay(2000); listen() } }
                follow()
                nets += if (cell) "cell" else "wifi"
            }
            set(Phase.LIVE, "")
        } else if (s == PeerConnectionState.FAILED && liveAt == 0L) finish("fail", "Не получилось соединиться")
        else if ((s == PeerConnectionState.DISCONNECTED || s == PeerConnectionState.FAILED) && liveAt != 0L && down == null) {
            set(Phase.LIVE, "Связь прерывается…")
            drops += 1
            downAt = SystemClock.elapsedRealtime()
            // Спроба за спробою: нова — щойно попередня скінчилась (відповідь прийшла й зʼєднання не ожило, або відповіді нема),
            // а не за годинником — інакше на повільному звʼязку нова перебиває недороблену стару
            down = scope.launch {
                val from = SystemClock.elapsedRealtime()
                delay(800)
                var tries = 0 // скільки разів відповідь дійшла, а звʼязок так і не ожив
                while (SystemClock.elapsedRealtime() - from < 40_000) {
                    if (caller) {
                        if (tries >= 2) goTcp()
                        val sent = runCatching { restart() }.getOrDefault(false)
                        val t = SystemClock.elapsedRealtime()
                        while (sent && applied != n && SystemClock.elapsedRealtime() - t < answerWait()) delay(200)
                        if (sent && applied == n) tries += 1
                        delay(if (!sent) 2000 else if (applied == n) 4000 else 0)
                    } else { nudge(); delay(4000) }
                }
                finish("lost", "Связь оборвалась")
            }
        }
    }

    /** Інша мережа посеред розмови (своя чи в другого): новий обмін починає той, хто дзвонив. */
    private suspend fun restart(): Boolean {
        val p = pc ?: return false
        if (restarting) return false
        restarting = true
        try { reoffer(p) } finally { restarting = false }
        return true
    }
    private suspend fun reoffer(p: PeerConnection) {
        n += 1
        restarts += 1
        offerAt = SystemClock.elapsedRealtime()
        if (p.signalingState() != PeerConnection.SignalingState.STABLE) sdp { p.setLocalDescription(it, SessionDescription(SessionDescription.Type.ROLLBACK, "")) }
        p.restartIce()
        val offer = describe { p.createOffer(it, MediaConstraints()) }
        Api.post("call/restart", JSONObject().put("id", id).put("n", n).put("offer", offer).put("tcp", tcpOnly))
    }

    /** Wi-Fi ↔ мобільний: не чекаємо, поки розмова обірветься, — нову дорогу шукаємо одразу. */
    private fun follow() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var was: Network? = null
            override fun onAvailable(now: Network) {
                val moved = was != null && was != now
                was = now
                if (moved) scope.launch { relink() }
            }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) trash += { cm.unregisterNetworkCallback(cb) }
    }
    private suspend fun relink() {
        Log.i(TAG, "net moved")
        delay(200)
        // «Экономно» — своє для мобільного й для Wi-Fi
        val now = onCellular(app)
        if (now != cell) { cell = now; eco = Api.eco(now); tellEco(); quality(); changed() }
        nets += if (now) "cell" else "wifi"
        if (caller) runCatching { restart() }.onFailure { Log.w(TAG, "restart", it) } else nudge()
    }
    /** Лише ретранслятор по TCP (спершу 443): проходить, коли звичайний шлях звонків задушений. До кінця розмови. */
    private fun goTcp(): Boolean {
        if (tcpOnly) return true
        val p = pc ?: return false
        val c = rtc ?: return false
        val list = iceRaw.mapNotNull { (urls, u, pw) ->
            urls.filter { it.startsWith("turns:") || (it.startsWith("turn:") && "transport=tcp" in it) }
                .sortedBy { if (":443" in it) 0 else 1 }.takeIf { it.isNotEmpty() }
                ?.let { PeerConnection.IceServer.builder(it).setUsername(u).setPassword(pw).createIceServer() }
        }
        if (list.isEmpty()) return false
        c.iceServers = list
        c.iceTransportsType = PeerConnection.IceTransportsType.RELAY
        if (!p.setConfiguration(c)) return false
        tcpOnly = true
        Log.i(TAG, "tcp only")
        return true
    }

    /** Новий обмін починає той, хто дзвонив: сказати йому одразу — каналом, якщо ще живий, і через сервер. */
    private suspend fun nudge() {
        tell(JSONObject().put("kick", true))
        runCatching { Api.post("call/kick", JSONObject().put("id", id)) }.onFailure { Log.w(TAG, "kick", it) }
    }
    /** Скільки чекати відповіді на нову пропозицію: на повільному звʼязку довше. */
    private fun answerWait() = (ping * 3).coerceIn(6000L, 15_000L)

    /** У другого змінилась мережа: нову дорогу шукаємо одразу, не чекаючи обриву. */
    private fun kicked() {
        if (!caller || liveAt == 0L || phase == Phase.ENDED || down != null) return // обірвалось — спроби вже йдуть
        val t = SystemClock.elapsedRealtime()
        if (t - kickAt < 3000) return
        if (applied != n && t - offerAt < answerWait()) return // відповідь на попередню ще в дорозі — не перебивати
        kickAt = t
        Log.i(TAG, "peer net moved")
        scope.launch { runCatching { restart() }.onFailure { Log.w(TAG, "restart", it) } }
    }

    /** Другий погано приймає або в мене самого погана мережа — моє відео на паузу, весь канал голосу; 10 с добре — назад. */
    private fun autoVideo() {
        val bad = peerNet != Link.GOOD || net == Link.MINE
        goodRun = if (bad) 0 else goodRun + 1
        val want = if (bad) true else if (goodRun >= 5) false else vpaused
        if (want == vpaused) return
        vpaused = want
        val t = SystemClock.elapsedRealtime()
        if (want) vpauseAt = t else { vpauseMs += t - vpauseAt; vpauseAt = 0L }
        videoActive()
        tell(JSONObject().put("vpause", vpaused))
        Log.i(TAG, "video pause $vpaused")
        changed()
    }
    private fun videoActive() {
        val s = pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }?.sender ?: return
        runCatching { val p = s.parameters; p.encodings.forEach { it.active = !vpaused }; s.setParameters(p) }
    }

    /** Раз на дві секунди: скільки звуку губиться й чия мережа винна — своя видна з того, як ходять запити до сервера. */
    private var lost0 = 0L
    private var got0 = 0L
    private fun listen() {
        val p = pc ?: return
        p.getStats { r ->
            fun num(m: Map<String, Any>, k: String) = (m[k] as? Number)?.toDouble() ?: 0.0
            val heard = r.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }?.members ?: return@getStats
            val rtt = r.statsMap.values.filter { it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded" }
                .maxOfOrNull { num(it.members, "currentRoundTripTime") } ?: 0.0
            val got = num(heard, "packetsReceived").toLong()
            val lost = num(heard, "packetsLost").toLong()
            // Розмова йде через ретранслятор (TURN): хоч один бік — relay
            val pair = r.statsMap.values.firstOrNull { it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded" }
            val viaRelay = pair != null && listOf("localCandidateId", "remoteCandidateId")
                .any { k -> (pair.members[k] as? String)?.let { r.statsMap[it] }?.members?.get("candidateType") == "relay" }
            scope.launch {
                val g = got - got0
                val l = (lost - lost0).coerceAtLeast(0)
                got0 = got; lost0 = lost
                if (viaRelay) viaTurn = true
                if (g + l >= 20) lossMax = maxOf(lossMax, l.toDouble() / (g + l))
                rttMax = maxOf(rttMax, rtt)
                val bad = link.feed(if (g + l > 0) l.toDouble() / (g + l) else 0.0, rtt, g)
                val now = if (!bad || held || peerHeld) Link.GOOD else if (ping > 1500) Link.MINE else Link.WEAK
                if (now != net) {
                    net = now
                    Log.i(TAG, "link $now loss $l/${g + l} rtt $rtt ping $ping")
                    tellNet()
                    changed()
                }
                autoVideo()
                voiceCap()
            }
        }
    }

    private fun watch() = scope.launch {
        while (phase != Phase.ENDED) {
            delay(if (liveAt == 0L) (if (caller) 500 else 1000) else if (down != null || caller && n != applied) 700 else 4000)
            val t = SystemClock.elapsedRealtime()
            val r = runCatching { Api.get("call") }.getOrNull()
            ping = if (r == null) 9999 else SystemClock.elapsedRealtime() - t
            if (r == null) continue
            if (phase == Phase.ENDED) return@launch
            val c = r.optJSONObject("call")
            if (c == null || c.optLong("id") != id || c.optString("state") == "end") {
                finish(null, if (c?.str("reason") == "decline" && caller) "Не может ответить" else "Звонок завершён")
                return@launch
            }
            if (phase == Phase.INCOMING) c.str("offer")?.let { offer = it }
            if (phase == Phase.INCOMING && c.optString("state") == "live") { finish(null, "Ответили на другом устройстве"); return@launch }
            try {
                val ans = c.str("answer")
                if (caller && !answered && ans != null) {
                    answered = true
                    set(Phase.CONNECTING, "Соединяем…")
                    connectLimit()
                    guard("Не получилось соединиться") { remoteDesc(ans) }
                }
                c.optLong("kick").takeIf { caller && it > kickSeen }?.let { kickSeen = it; kicked() }
                c.optJSONObject("game")?.takeIf { it.optLong("at") > gameSeen }?.let {
                    gameSeen = it.optLong("at"); game = it; gameAt = SystemClock.elapsedRealtime()
                    Log.i(TAG, "invite ${it.optString("key")}")
                    changed()
                }
                c.optJSONObject("reanswer")?.takeIf { caller && it.optInt("n") == n && applied != n }?.let { applied = n; remoteDesc(it.getString("sdp")) }
                c.optJSONObject("reoffer")?.takeIf { !caller && liveAt != 0L && it.optInt("n") > handled }?.let {
                    handled = it.optInt("n")
                    if (it.optBoolean("tcp")) goTcp() // той, хто дзвонив, пішов через 443 — і ми
                    remoteDesc(it.getString("sdp"))
                    val re = describe { o -> pc!!.createAnswer(o, MediaConstraints()) }
                    Api.post("call/reanswer", JSONObject().put("id", id).put("n", handled).put("answer", re))
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.e(TAG, "watch", e) }
        }
    }

    // ── Описи зʼєднання
    private suspend fun sdp(run: (SdpObserver) -> Unit): SessionDescription? {
        if (phase == Phase.ENDED) throw CancellationException() // зʼєднання вже прибирають
        val d = CompletableDeferred<SessionDescription?>()
        run(object : SdpObserver {
            override fun onCreateSuccess(s: SessionDescription) { d.complete(s) }
            override fun onSetSuccess() { d.complete(null) }
            override fun onCreateFailure(e: String?) { d.completeExceptionally(IllegalStateException(e)) }
            override fun onSetFailure(e: String?) { d.completeExceptionally(IllegalStateException(e)) }
        })
        return d.await()
    }
    private suspend fun remoteDesc(json: String) {
        if (json.startsWith("e1.")) error("подключи Звонилку в Радовалке заново")
        val j = JSONObject(json)
        sdp { pc!!.setRemoteDescription(it, SessionDescription(SessionDescription.Type.fromCanonicalForm(j.getString("type")), j.getString("sdp"))) }
    }
    /** Створити опис, зібрати адреси й віддати все разом, як JSON.stringify(localDescription) у браузері. */
    private suspend fun describe(create: (SdpObserver) -> Unit): String {
        val made = sdp(create)!!
        val s = SessionDescription(made.type, slowVoice(made.description))
        gathered = CompletableDeferred()
        sdp { pc!!.setLocalDescription(it, s) }
        withTimeoutOrNull(if (relay) 9000L else 4000L) { gathered.await() }
        if (phase == Phase.ENDED) throw CancellationException()
        val l = pc!!.localDescription
        return JSONObject().put("type", l.type.canonicalForm()).put("sdp", l.description).toString()
    }

    // ── Канал дзвінка: чи є в мене камера, «поклав трубку»
    private fun wire(d: DataChannel) {
        dc = d
        d.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() { scope.launch { tellCam(); tellEco(); tellHold(); tellNet(); tellScreen(); tell(JSONObject().put("vpause", vpaused)); quality() } }
            override fun onMessage(b: DataChannel.Buffer) {
                val a = ByteArray(b.data.remaining()).also { b.data.get(it) }
                val m = runCatching { JSONObject(String(a)) }.getOrNull() ?: return
                scope.launch {
                    if (m.has("bye")) finish(null, "Звонок завершён")
                    else if (m.has("cam")) { remoteCam = m.optBoolean("cam"); changed() }
                    if (m.has("hold")) { peerHeld = m.optBoolean("hold"); changed() }
                    if (m.has("net")) { peerNet = m.optInt("net"); changed() }
                    if (m.has("screen")) { peerScreen = m.optBoolean("screen"); changed() }
                    if (m.has("eco")) { peerEco = m.optBoolean("eco"); quality(); changed() }
                    if (m.optBoolean("kick")) kicked()
                    if (m.has("vpause")) { peerVpaused = m.optBoolean("vpause"); changed() }
                }
            }
        })
        tellCam()
        tellEco()
    }
    private fun tell(m: JSONObject) {
        if (phase == Phase.ENDED) return
        runCatching { dc?.takeIf { it.state() == DataChannel.State.OPEN }?.send(DataChannel.Buffer(ByteBuffer.wrap(m.toString().toByteArray()), false)) }
    }
    private fun tellCam() = tell(JSONObject().put("cam", (camOn || sharing) && !held).apply { if (video == null) put("none", true) })
    private fun tellHold() = tell(JSONObject().put("hold", held))
    private fun tellNet() = tell(JSONObject().put("net", net))
    private fun tellScreen() = tell(JSONObject().put("screen", sharing))
    private fun tellEco() = tell(JSONObject().put("eco", eco))

    fun toggleEco() {
        eco = !eco
        Api.eco(cell, eco)
        tellEco()
        quality()
        changed()
    }
    private fun capture() = if (low) Triple(ECO_W, ECO_H, ECO_FPS) else Triple(W, H, FPS)
    /** Голос на мобільному чи слабкому звʼязку: до 24 кбіт/с — розбірливо, а мережі легше. */
    private var voiceCapped: Boolean? = null
    private fun voiceCap() {
        val cap = cell || net != Link.GOOD || peerNet != Link.GOOD
        if (cap == voiceCapped) return
        val s = pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }?.sender ?: return
        runCatching {
            val p = s.parameters
            p.encodings.forEach { it.maxBitrateBps = if (cap) VOICE_BPS else null }
            s.setParameters(p)
            voiceCapped = cap
            Log.i(TAG, "voice cap $cap")
        }
    }
    /** Мобільний: просимо другого слати голос пакетами по 40 мс — удвічі менше пакетів у перевантажену мережу. */
    private fun slowVoice(sdp: String): String {
        if (!cell || "a=ptime:" in sdp) return sdp
        val i = sdp.indexOf("m=audio")
        if (i < 0) return sdp
        val end = sdp.indexOf("\r\nm=", i).let { if (it < 0) sdp.length else it + 2 }
        return sdp.substring(0, end) + "a=ptime:40\r\n" + sdp.substring(end)
    }

    /** Стеля якості для мого відео: розмір кадру з камери й найбільша швидкість відправки. */
    private fun quality() {
        voiceCap()
        if (camOn && !held && !sharing) capture().let { (w, h, fps) -> runCatching { capturer?.changeCaptureFormat(w, h, fps) } }
        val s = pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }?.sender ?: return
        runCatching {
            val p = s.parameters
            p.encodings.forEach { it.maxBitrateBps = if (low) ECO_BPS else null }
            s.setParameters(p)
        }
    }

    // ── Камера, мікрофон, динамік
    private fun startCam(): Boolean {
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
        val f = factory ?: return false
        val e = Camera2Enumerator(app)
        val name = e.deviceNames.firstOrNull { e.isFrontFacing(it) } ?: e.deviceNames.firstOrNull() ?: return false
        front = e.isFrontFacing(name)
        val cap = e.createCapturer(name, camEvents) ?: return false
        val h = SurfaceTextureHelper.create("cam", egl.eglBaseContext)
        val src = f.createVideoSource(false)
        trash += { src.dispose() }
        cap.initialize(h, app, src.capturerObserver)
        capture().let { (w, h, fps) -> cap.startCapture(w, h, fps) }
        capturer = cap
        helper = h
        video = f.createVideoTrack("v", src).also { it.addSink(self) }
        camOn = true
        return true
    }
    fun toggleCam() {
        if (sharing) { unshare(); return }
        if (held) return // камеру повернемо самі, коли звичайний дзвінок скінчиться
        val v = video
        if (v == null) {
            if (!startCam()) return
            pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }?.sender?.setTrack(video, false)
            quality()
        } else {
            camOn = !camOn
            v.setEnabled(camOn)
            // Вимкнена камера не працює взагалі, а не знімає «в нікуди»
            if (camOn) capture().let { (w, h, fps) -> capturer?.startCapture(w, h, fps) } else capturer?.stopCapture()
        }
        tellCam()
        changed()
    }
    // ── Показати екран
    /** data — дозвіл, який людина щойно дала Android; далі чекаємо на службу (screenReady). */
    fun share(data: Intent) {
        screenAsk = data
        val i = Intent(app, CallService::class.java).putExtra("screen", true)
        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
    }
    fun screenReady() {
        val data = screenAsk ?: return
        screenAsk = null
        val f = factory ?: return
        val sender = videoSender() ?: return
        if (phase != Phase.LIVE || held) return
        val cap = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
            override fun onStop() { scope.launch { unshare() } } // зупинили зі шторки Android
        })
        val h = SurfaceTextureHelper.create("screen", egl.eglBaseContext)
        val src = f.createVideoSource(true)
        cap.initialize(h, app, src.capturerObserver)
        val m = app.resources.displayMetrics
        val k = minOf(1f, SCREEN_MAX / maxOf(m.widthPixels, m.heightPixels))
        val started = runCatching { cap.startCapture((m.widthPixels * k).toInt() and -2, (m.heightPixels * k).toInt() and -2, SCREEN_FPS) }
        val track = f.createVideoTrack("s", src)
        screenStop = {
            runCatching { cap.stopCapture() }
            runCatching { sender.setTrack(video, false) }
            runCatching { cap.dispose(); track.dispose(); src.dispose(); h.dispose() }
        }
        if (started.isFailure) { Log.w(TAG, "screen", started.exceptionOrNull()); screenStop?.invoke(); screenStop = null; return }
        sender.setTrack(track, false)
        sharing = true
        if (camOn) runCatching { capturer?.stopCapture() }
        Log.i(TAG, "screen true")
        quality(); tellCam(); tellScreen(); changed()
    }
    fun unshare() {
        if (!sharing) return
        sharing = false
        screenStop?.invoke()
        screenStop = null
        // Камеру знову вмикає quality() нижче (changeCaptureFormat = stop+start); свій startCapture тут запускав її двічі поспіль
        runCatching { app.startService(Intent(app, CallService::class.java)) } // служба більше не про екран
        Log.i(TAG, "screen false")
        quality(); tellCam(); tellScreen(); changed()
    }
    /** Звонилка знову на екрані: камера, яку Android не дав чи забрав, відкривається наново. */
    fun wake() {
        if (!camDead || !camOn || held || sharing) return
        camDead = false
        Log.i(TAG, "cam wake")
        runCatching { capturer?.stopCapture(); capture().let { (w, h, fps) -> capturer?.startCapture(w, h, fps) } }
    }
    private fun videoSender() = pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }?.sender

    /** Камера з іншого боку: у Samsung їх більше двох, і «наступна» могла б виявитись ширококутною тієї ж сторони. */
    fun flip() {
        val cams = Camera2Enumerator(app)
        val other = cams.deviceNames.firstOrNull { cams.isFrontFacing(it) != front } ?: return
        capturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(f: Boolean) { scope.launch { front = f; changed() } }
            override fun onCameraSwitchError(e: String?) {}
        }, other)
    }
    fun toggleMic() { micOn = !micOn; Log.i(TAG, "mic $micOn"); audio?.setEnabled(micOn && !held); changed() }
    private fun hear() { remoteAudio?.setVolume(if (hushed || held) 0.0 else sound.gain) }
    /** Відповіли на звичайний дзвінок — мовчимо й не знімаємо; поклали там — розмова триває, як була. */
    private fun hold(on: Boolean) {
        if (on == held) return
        if (on) unshare() // чужий дзвінок на екрані другому не показуємо
        held = on
        Log.i(TAG, "hold $on")
        audio?.setEnabled(micOn && !on)
        if (!on) sound.resume()
        hear()
        if (camOn) {
            video?.setEnabled(!on)
            runCatching { if (on) capturer?.stopCapture() else capture().let { (w, h, fps) -> capturer?.startCapture(w, h, fps) } }
        }
        tellCam()
        tellHold()
        changed()
    }
    /** Смішний голос зі списку; null — свій. */
    fun speakAs(v: Voice?) { fx.voice = v; changed() }
    /** Бічні кнопки гучності: нижче мінімуму Android — ще тихіші ступені, далі тиша; угору з тиші — знову чути. */
    fun volume(up: Boolean, mayHush: Boolean) {
        if (hushed) { if (!up) return; hushed = false }
        else if (!sound.step(up) && mayHush) hushed = true
        hear()
        Log.i(TAG, "volume soft ${sound.soft} hushed $hushed")
        changed()
    }

    // ── Кінець
    fun hangup() = finish(if (phase == Phase.INCOMING) "decline" else if (answered) "hangup" else "cancel", "Звонок завершён")

    private fun tellEnd(reason: String) {
        if (id == 0L) return
        val b = JSONObject().put("id", id).put("reason", reason)
        if (liveAt != 0L) b.put("dur", (SystemClock.elapsedRealtime() - liveAt) / 1000)
        after.launch { repeat(3) { if (runCatching { Api.post("call/end", b) }.isSuccess) return@launch; delay(1500) } }
    }

    /** Що було зі звʼязком за розмову — у «⚙️ Техническое» Радовалки, щоб чинити за фактами. */
    private fun tellLog(reason: String) {
        if (liveAt == 0L || id == 0L) return
        val t = SystemClock.elapsedRealtime()
        val down = downMs + if (downAt != 0L) t - downAt else 0L
        val paused = vpauseMs + if (vpauseAt != 0L) t - vpauseAt else 0L
        val b = JSONObject().put("id", id).put("role", if (caller) "caller" else "callee").put("reason", reason)
            .put("dur", (t - liveAt) / 1000).put("drops", drops).put("down", down / 1000).put("restarts", restarts)
            .put("loss", Math.round(lossMax * 100)).put("rtt", Math.round(rttMax * 1000)).put("relay", viaTurn).put("tcp", tcpOnly)
            .put("nets", nets.fold(listOf<String>()) { a, x -> if (a.lastOrNull() == x) a else a + x }.takeLast(8).joinToString(">"))
            .put("vpause", paused / 1000).put("video", !voice).put("app", BuildConfig.VERSION_NAME)
        after.launch { repeat(3) { if (runCatching { Api.post("call/log", b) }.isSuccess) return@launch; delay(3000) } }
    }

    private fun finish(reason: String?, text: String) {
        if (phase == Phase.ENDED) return
        if (reason != null) { tell(JSONObject().put("bye", 1)); tellEnd(reason) }
        tellLog(reason ?: "peer")
        remote.target = null
        self.target = null
        fx.voice = null
        current = null
        sharing = false
        sound.detach()
        set(Phase.ENDED, text)
        app.stopService(Intent(app, CallService::class.java))
        job.cancel()
        // «Поклав трубку» має встигнути вийти каналом
        Handler(app.mainLooper).postDelayed({
            screenStop?.invoke()
            runCatching { capturer?.stopCapture(); capturer?.dispose() }
            runCatching { pc?.dispose() }
            runCatching { helper?.dispose() }
            trash.asReversed().forEach { runCatching(it) }
            if (CallSession.current == null) sound.stop()
        }, 300)
    }
}

// Стеля, як у месенджерів: на доброму звʼязку 720p, на поганому WebRTC сам опускає розмір і кадри
private const val W = 1280
private const val H = 720
private const val FPS = 24
// «Экономно»: 480p, 20 кадрів, до 500 кбіт/с — разом зі звуком ≈ 4 МБ на хвилину
private const val ECO_W = 640
private const val ECO_H = 480
private const val ECO_FPS = 20
private const val ECO_BPS = 500_000
private const val VOICE_BPS = 24_000
private const val SCREEN_MAX = 1280f
private const val SCREEN_FPS = 15

/** Мобільний інтернет без Wi-Fi — тоді «Экономно» з першої секунди. */
private fun onCellular(ctx: Context): Boolean = runCatching {
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val nc = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
    nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}.getOrDefault(false)
