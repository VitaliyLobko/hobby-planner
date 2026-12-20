package ua.vitaliylobko.raduvalka.call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
    private val cell = onCellular(app)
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

    private fun changed() { CallService.refresh(app); onChange?.invoke() }
    private fun set(p: Phase, s: String) { phase = p; status = s; Log.i(TAG, "phase $p $s"); changed() }

    fun start() {
        current = this
        Log.i(TAG, "phase $phase $status")
        if (caller) scope.launch { guard("Не получилось начать звонок") { call() } } else watch()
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
        open()
        val p = pc!!
        wire(p.createDataChannel("ctl", DataChannel.Init()))
        p.addTransceiver(audio!!)
        // Відео-«слот» є завжди: камеру можна ввімкнути посеред розмови без нового обміну
        if (video != null) p.addTransceiver(video!!) else p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        val offer = describe { p.createOffer(it, MediaConstraints()) }
        // Не в scope: якщо покласти трубку саме зараз, відповідь потрібна, щоб скасувати дзвінок на сервері
        val r = after.launchForResult { Api.post("call", JSONObject().put("offer", offer).put("audio", voice)) }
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
            remoteDesc(ring!!.getString("offer"))
            p.transceivers.forEach { t ->
                t.sender.setTrack(if (t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) audio else video, false)
                t.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
            }
            val ans = describe { p.createAnswer(it, MediaConstraints()) }
            val r = Api.post("call/answer", JSONObject().put("id", id).put("answer", ans))
            if (r.optBoolean("late")) finish(null, "Звонок уже закончился") else connectLimit()
        } }
    }

    private fun connectLimit() = scope.launch { delay(25_000); if (liveAt == 0L) finish("fail", "Не получилось соединиться") }

    private suspend fun open() {
        Intent(app, CallService::class.java).let { if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(it) else app.startService(it) }
        if (!ready) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
            ready = true
        }
        sound.start()
        val adm = sound.module()
        val f = PeerConnectionFactory.builder().setAudioDeviceModule(adm).setAudioProcessingFactory(processing)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        factory = f
        trash += { adm.release() }
        trash += { f.dispose() }
        val src = f.createAudioSource(MediaConstraints())
        trash += { src.dispose() }
        audio = f.createAudioTrack("a", src).also { it.setEnabled(micOn && !held) }
        if (!voice) startCam()

        val ice = runCatching { Api.get("call/ice").getJSONArray("iceServers") }.getOrNull()
        if (phase == Phase.ENDED) throw CancellationException() // поклали трубку, поки питали
        val servers = (0 until (ice?.length() ?: 0)).map { ice!!.getJSONObject(it) }.map { s ->
            val u = s.get("urls")
            val urls = if (u is JSONArray) (0 until u.length()).map { u.getString(it) } else listOf(u.toString())
            if (urls.any { it.startsWith("turn") }) relay = true
            PeerConnection.IceServer.builder(urls).setUsername(s.str("username").orEmpty()).setPassword(s.str("credential").orEmpty()).createIceServer()
        }.ifEmpty { listOf(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()) }
        pc = f.createPeerConnection(PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }, events) ?: error("нет соединения")
    }

    // Події WebRTC приходять з його потоку — обробляємо на головному
    private val events = object : PeerConnection.Observer {
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceCandidate(c: IceCandidate) {
            val g = gathered
            if (" typ relay" in c.sdp) scope.launch { delay(600); g.complete(Unit) }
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
            if (liveAt == 0L) {
                liveAt = SystemClock.elapsedRealtime()
                sound.turn() // запуск звуку міг скинути вибір динаміка
                scope.launch { while (true) { delay(20_000); runCatching { Api.post("call/beat", JSONObject().put("id", id)) } } }
            }
            set(Phase.LIVE, "")
        } else if (s == PeerConnectionState.FAILED && liveAt == 0L) finish("fail", "Не получилось соединиться")
        else if ((s == PeerConnectionState.DISCONNECTED || s == PeerConnectionState.FAILED) && liveAt != 0L && down == null) {
            set(Phase.LIVE, "Связь прерывается…")
            down = scope.launch {
                val from = SystemClock.elapsedRealtime()
                delay(2500)
                while (SystemClock.elapsedRealtime() - from < 40_000) { if (caller) runCatching { restart() }; delay(10_000) }
                finish("lost", "Связь оборвалась")
            }
        }
    }

    /** Інша мережа посеред розмови: новий обмін починає той, хто дзвонив. */
    private suspend fun restart() {
        val p = pc ?: return
        n += 1
        if (p.signalingState() != PeerConnection.SignalingState.STABLE) sdp { p.setLocalDescription(it, SessionDescription(SessionDescription.Type.ROLLBACK, "")) }
        p.restartIce()
        val offer = describe { p.createOffer(it, MediaConstraints()) }
        Api.post("call/restart", JSONObject().put("id", id).put("n", n).put("offer", offer))
    }

    private fun watch() = scope.launch {
        while (phase != Phase.ENDED) {
            delay(if (liveAt == 0L) 1000 else if (down != null) 2000 else 4000)
            val r = runCatching { Api.get("call") }.getOrNull() ?: continue
            if (phase == Phase.ENDED) return@launch
            val c = r.optJSONObject("call")
            if (c == null || c.optLong("id") != id || c.optString("state") == "end") {
                finish(null, if (c?.str("reason") == "decline" && caller) "Не может ответить" else "Звонок завершён")
                return@launch
            }
            if (phase == Phase.INCOMING && c.optString("state") == "live") { finish(null, "Ответили на другом устройстве"); return@launch }
            try {
                val ans = c.str("answer")
                if (caller && !answered && ans != null) {
                    answered = true
                    set(Phase.CONNECTING, "Соединяем…")
                    connectLimit()
                    guard("Не получилось соединиться") { remoteDesc(ans) }
                }
                c.optJSONObject("reanswer")?.takeIf { caller && it.optInt("n") == n && applied != n }?.let { applied = n; remoteDesc(it.getString("sdp")) }
                c.optJSONObject("reoffer")?.takeIf { !caller && liveAt != 0L && it.optInt("n") > handled }?.let {
                    handled = it.optInt("n")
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
        val s = sdp(create)!!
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
            override fun onStateChange() { scope.launch { tellCam(); tellEco(); tellHold(); quality() } }
            override fun onMessage(b: DataChannel.Buffer) {
                val a = ByteArray(b.data.remaining()).also { b.data.get(it) }
                val m = runCatching { JSONObject(String(a)) }.getOrNull() ?: return
                scope.launch {
                    if (m.has("bye")) finish(null, "Звонок завершён")
                    else if (m.has("cam")) { remoteCam = m.optBoolean("cam"); changed() }
                    if (m.has("hold")) { peerHeld = m.optBoolean("hold"); changed() }
                    if (m.has("eco")) { peerEco = m.optBoolean("eco"); quality(); changed() }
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
    private fun tellCam() = tell(JSONObject().put("cam", camOn && !held).apply { if (video == null) put("none", true) })
    private fun tellHold() = tell(JSONObject().put("hold", held))
    private fun tellEco() = tell(JSONObject().put("eco", eco))

    fun toggleEco() {
        eco = !eco
        Api.eco(cell, eco)
        tellEco()
        quality()
        changed()
    }
    private fun capture() = if (low) Triple(ECO_W, ECO_H, ECO_FPS) else Triple(W, H, FPS)
    /** Стеля якості для мого відео: розмір кадру з камери й найбільша швидкість відправки. */
    private fun quality() {
        if (camOn && !held) capture().let { (w, h, fps) -> runCatching { capturer?.changeCaptureFormat(w, h, fps) } }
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
        val cap = e.createCapturer(name, null) ?: return false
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
    /** Камера з іншого боку: у Samsung їх більше двох, і «наступна» могла б виявитись ширококутною тієї ж сторони. */
    fun flip() {
        val cams = Camera2Enumerator(app)
        val other = cams.deviceNames.firstOrNull { cams.isFrontFacing(it) != front } ?: return
        capturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(f: Boolean) { scope.launch { front = f; changed() } }
            override fun onCameraSwitchError(e: String?) {}
        }, other)
    }
    fun toggleMic() { micOn = !micOn; audio?.setEnabled(micOn && !held); changed() }
    private fun hear() { remoteAudio?.setVolume(if (hushed || held) 0.0 else sound.gain) }
    /** Відповіли на звичайний дзвінок — мовчимо й не знімаємо; поклали там — розмова триває, як була. */
    private fun hold(on: Boolean) {
        if (on == held) return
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

    private fun finish(reason: String?, text: String) {
        if (phase == Phase.ENDED) return
        if (reason != null) { tell(JSONObject().put("bye", 1)); tellEnd(reason) }
        remote.target = null
        self.target = null
        fx.voice = null
        current = null
        sound.detach()
        set(Phase.ENDED, text)
        app.stopService(Intent(app, CallService::class.java))
        job.cancel()
        // «Поклав трубку» має встигнути вийти каналом
        Handler(app.mainLooper).postDelayed({
            runCatching { capturer?.stopCapture(); capturer?.dispose() }
            runCatching { pc?.dispose() }
            runCatching { helper?.dispose() }
            trash.asReversed().forEach { runCatching(it) }
            if (factory != null && CallSession.current == null) sound.stop()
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

/** Мобільний інтернет без Wi-Fi — тоді «Экономно» з першої секунди. */
private fun onCellular(ctx: Context): Boolean = runCatching {
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val nc = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
    nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}.getOrDefault(false)
