package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k)

/** Сервер відповів не 2xx: за кодом вирішуємо, зупинитись (409) чи спробувати ще. */
class HttpError(val code: Int, val error: String? = null) : IOException("HTTP $code${error?.let { " $it" }.orEmpty()}")

/** Від чийого імені запит: зазвичай збережене підключення, а «Місце» — своє, з посилання, що його ввімкнуло. */
class Who(val key: String?, val secret: String?)

/** Той самий сервер, що й у Радовалки: ключ половини приходить із неї й лежить лише на цьому телефоні. */
object Api {
    private lateinit var prefs: SharedPreferences
    /** Лише debug-збірка: локальний сервер для перевірки в емуляторі. */
    var debugBase: String?
        get() = if (BuildConfig.DEBUG) prefs.getString("base", null) else null
        set(v) { prefs.edit().putString("base", v).apply() }

    fun init(ctx: Context) { prefs = ctx.getSharedPreferences("call", Context.MODE_PRIVATE) }
    var key: String?
        get() = prefs.getString("key", null)
        set(v) { prefs.edit().putString("key", v).apply() }
    /** Друга частина посилання: нею телефони шифрують описи дзвінка, на сервер вона не йде. */
    var secret: String?
        get() = prefs.getString("secret", null)
        set(v) { prefs.edit().putString("secret", v).apply() }
    /** «Экономно» у відеорозмові — окремо для мобільного інтернету (там за замовчуванням так) і для Wi-Fi. */
    fun eco(cell: Boolean) = prefs.getBoolean(if (cell) "eco_cell" else "eco_wifi", cell)
    fun eco(cell: Boolean, on: Boolean) { prefs.edit().putBoolean(if (cell) "eco_cell" else "eco_wifi", on).apply() }
    /** Гучність розмови з минулого разу — своя для динаміка й для вуха; -1 — ще не міняли. */
    fun volume(r: Route) = prefs.getInt("volume_${r.name}", -1)
    fun volume(r: Route, v: Int) { prefs.edit().putInt("volume_${r.name}", v).apply() }
    /** На скільки ступенів тихіше за найменшу гучність Android (Sound.SOFT). */
    fun soft(r: Route) = prefs.getInt("soft_${r.name}", 0)
    fun soft(r: Route, v: Int) { prefs.edit().putInt("soft_${r.name}", v).apply() }
    /** Хто на тому кінці: vin / vona — дізнаємось із першого дзвінка. */
    var partner: String?
        get() = prefs.getString("partner", null)
        set(v) { prefs.edit().putString("partner", v).apply() }
    /** Мелодія дзвінка, вибрана в «Звуках» Радовалки: res/raw/ring_<назва>. */
    var ring: String
        get() = prefs.getString("ring", null) ?: "marimba"
        set(v) { prefs.edit().putString("ring", v).apply() }
    /** «Вибрация в беззвучном» (Pierce): дзвінок, «Звоночек» і SOS вібрують і в режимі «Без звука». За замовчуванням вимкнено. */
    var pierce: Boolean
        get() = prefs.getBoolean("pierce", false)
        set(v) { prefs.edit().putBoolean("pierce", v).apply() }
    /** Адреса, на яку сервер шле сповіщення цьому телефону. */
    var push: String?
        get() = prefs.getString("push", null)
        set(v) { prefs.edit().putString("push", v).apply() }

    private val me get() = Who(key, secret)
    private fun base(k: String?) = debugBase ?: if (k.orEmpty().startsWith("test-")) "https://raduvalka-test.vitaliy-lobko.workers.dev"
        else "https://raduvalka.vitaliy-lobko.workers.dev"

    private val plain = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
    private val client = OkHttpClient.Builder().dns(SafeDns).callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun get(path: String, who: Who = me) = send(Request.Builder().url("${base(who.key)}/api/$path"), who)
    suspend fun post(path: String, body: JSONObject, method: String = "POST", who: Who = me): JSONObject {
        for (k in listOf("offer", "answer")) body.str(k)?.let { body.put(k, seal(it, who.secret)) }
        // Місце без секрету не йде зовсім: відкритих координат на сервері бути не може
        body.str("loc")?.let { body.put("loc", seal(it, who.secret ?: throw IOException("місце — лише зашифроване"))) }
        return send(Request.Builder().url("${base(who.key)}/api/$path").method(method, body.toString().toRequestBody("application/json".toMediaType())), who)
    }

    /** «❤️ Я в порядке» зі сповіщення: разовий токен замість ключа. */
    suspend fun ok(url: String, token: String) = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).post(JSONObject().put("token", token).toString().toRequestBody("text/plain".toMediaType())).build())
            .execute().use { if (!it.isSuccessful) throw IOException("HTTP ${it.code}") }
    }

    /** Файл чи сторінка не з нашого сервера. Закрити — тому, хто викликав. */
    fun download(url: String): ResponseBody {
        val r = client.newBuilder().callTimeout(9, TimeUnit.MINUTES).build().newCall(Request.Builder().url(url).build()).execute()
        if (!r.isSuccessful) { r.close(); throw IOException("HTTP ${r.code}") }
        return r.body!!
    }

    /**
     * again — це вже повтор після реєстрації: вдруге не реєструємось. Токен більше не діє (пристрій відключили) або
     * сервер пускає голий ключ лише до привязки (link-only, крок 4) — стати пристроєм одразу й повторити цей самий запит.
     */
    private suspend fun send(r: Request.Builder, who: Who, token: Boolean = true, again: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        val t = if (token) tokenFor(who.key) else null
        val (code, body) = client.newCall(r.header("authorization", "Bearer ${t ?: who.key}").build()).execute().use { it.code to it.body?.string().orEmpty() }
        val error = runCatching { JSONObject(body).str("error") }.getOrNull()
        if (token && !again && (code == 401 && t != null || code == 403 && t == null && error == "link-only")) {
            if (t != null) dropToken(who.key!!, t)
            runCatching { enrol(who) }.onFailure { Log.w(TAG, "device enrol", it) }
            return@withContext send(r, who, tokenFor(who.key) != null, true)
        }
        // Повтор з мертвим токеном — уже ключем (без привязки сервер міг і не пустити — тоді нехай 403)
        if (code == 401 && t != null) { dropToken(who.key!!, t); return@withContext send(r, who, false, true) }
        if (code !in 200..299) throw HttpError(code, error)
        JSONObject(body).also { o -> openAll(o, who.secret) }
    }

    // ── Свій пристрій пари: токен замість ключа з посилання (Радовалка, кроки 3–5)
    /** Відкритий ключ — один на встановлення: за ним сервер упізнає той самий запис і не плодить нових. */
    private val pub: String
        get() = prefs.getString("dpub", null) ?: Base64.encodeToString(Device.newPub(), B64).also { prefs.edit().putString("dpub", it).apply() }
    private val DEV_TOKEN = Regex("(test-)?dev-[A-Za-z0-9_-]{43}")
    /** Токен — окремий для кожного ключа: тестова пара на тому самому телефоні не витісняє справжню. */
    private fun slot(k: String) = "dtok_" + Device.hex(k).take(16)
    private fun tokenFor(k: String?): String? {
        if (k == null) return null
        // 0.1.26 тримала один токен на все — ним і ходимо, доки не буде нового
        return prefs.getString(slot(k), null) ?: prefs.getString("dtoken", null)?.takeIf { prefs.getString("dtoken_for", null) == k }
    }
    private fun putToken(k: String, t: String) {
        prefs.edit().putString(slot(k), t).remove("dfail").apply()
        if (prefs.getString("dtoken_for", null) == k) prefs.edit().remove("dtoken").remove("dtoken_for").apply()
    }
    private fun dropToken(k: String, t: String) {
        if (prefs.getString(slot(k), null) == t) prefs.edit().remove(slot(k)).apply()
        if (prefs.getString("dtoken", null) == t) prefs.edit().remove("dtoken").remove("dtoken_for").apply()
    }
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val enrolling = Mutex()

    /**
     * Токен, який Радовалка цього телефона зробила Звонилці своїм токеном (крок 5, intent S.tok). Береться лише для
     * того ключа, з яким прийшов, і того самого сервера (test-). Свій старий запис (сама реєструвалась) — прибрати.
     */
    fun adopt(k: String, t: String?) {
        if (t == null || !DEV_TOKEN.matches(t) || k.startsWith("test-") != t.startsWith("test-")) return
        val old = tokenFor(k)
        if (old == t) return
        putToken(k, t)
        Log.i(TAG, "device token from Radovalka")
        if (old != null) bg.launch {
            runCatching {
                val me = client.newCall(Request.Builder().url("${base(k)}/api/devices").header("authorization", "Bearer $old").build()).execute()
                    .use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()).optJSONArray("devices") else null }
                    ?.let { l -> (0 until l.length()).map { l.getJSONObject(it) }.firstOrNull { it.optBoolean("me") }?.str("id") } ?: return@runCatching
                client.newCall(Request.Builder().url("${base(k)}/api/devices/$me").delete().header("authorization", "Bearer $old").build()).execute().close()
                Log.i(TAG, "old device row dropped")
            }.onFailure { Log.w(TAG, "old device row", it) }
        }
    }

    /** Стати своїм пристроєм, якщо є секрет і ще нема токена. Не вийшло — не біда: ходимо ключем, спробуємо при наступному відкритті. */
    fun enrolLater() { bg.launch { runCatching { enrol(me) }.onFailure { Log.w(TAG, "device enrol", it) } } }

    private suspend fun enrol(who: Who): Unit = enrolling.withLock {
        val k = who.key ?: return@withLock
        // Без секрету довести нічого не можна — лишаємось на ключі
        val s = who.secret ?: return@withLock
        if (tokenFor(k) != null) return@withLock
        val mark = Device.hex("$k.$s")
        if (prefs.getString("dfail", null) == mark) return@withLock
        val t = (if (k.startsWith("test-")) "test-" else "") + "dev-" + Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, B64)
        val body = JSONObject().put("pub", pub).put("th", Device.hex(t)).put("have", true)
            .put("proof", Base64.encodeToString(Device.proof(Base64.decode(s, B64)), B64)).put("name", "Android · Звонилка")
        try {
            send(Request.Builder().url("${base(k)}/api/devices").post(body.toString().toRequestBody("application/json".toMediaType())), Who(k, s), false)
            putToken(k, t)
            Log.i(TAG, "device enrolled")
        } catch (e: HttpError) {
            // Лише «секрет не той, що в пари» — не стукати знову, доки посилання те саме. Інше (сервер кроку 5 пускає
            // самому лише смайлами, мережа, вимкнений маршрут) — спробуємо пізніше: токен може дати Радовалка
            if (e.code == 403 && e.error == "proof") prefs.edit().putString("dfail", mark).apply()
            Log.w(TAG, "device enrol http ${e.code}")
        }
    }

    // Той самий формат, що js/seal.js: «e1.» + base64url(iv ‖ AES-GCM)
    private const val B64 = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    private fun aes(mode: Int, iv: ByteArray, s: String) = Cipher.getInstance("AES/GCM/NoPadding")
        .apply { init(mode, SecretKeySpec(Base64.decode(s, B64), "AES"), GCMParameterSpec(128, iv)) }
    private fun seal(text: String, s: String?): String {
        if (s == null) return text
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return "e1." + Base64.encodeToString(iv + aes(Cipher.ENCRYPT_MODE, iv, s).doFinal(text.toByteArray()), B64)
    }
    private fun openAll(o: JSONObject, secret: String?) {
        for (k in o.keys().asSequence().toList()) when (val v = o.get(k)) {
            is JSONObject -> openAll(v, secret)
            is String -> if (v.startsWith("e1.")) secret?.let { s ->
                // Чужий секрет — лишаємо як є, дзвінок скаже «подключи заново»
                runCatching {
                    val raw = Base64.decode(v.drop(3), B64)
                    String(aes(Cipher.DECRYPT_MODE, raw.copyOf(12), s).doFinal(raw, 12, raw.size - 12))
                }.onSuccess { o.put(k, it) }
            }
        }
    }

    /** Деякі роутери підміняють workers.dev на 127.0.0.1 — тоді питаємо адресу в Cloudflare напряму через https. */
    private object SafeDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val sys = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
            if (sys.isNotEmpty() && (!hostname.endsWith(".workers.dev") || sys.none { it.isLoopbackAddress || it.isAnyLocalAddress })) return sys
            val r = Request.Builder().url("https://1.1.1.1/dns-query?name=$hostname&type=A").header("accept", "application/dns-json").build()
            val list = plain.newCall(r).execute().use { JSONObject(it.body!!.string()).optJSONArray("Answer") }
            return (0 until (list?.length() ?: 0)).map { list!!.getJSONObject(it) }.filter { it.optInt("type") == 1 }
                .map { InetAddress.getByName(it.getString("data")) }.ifEmpty { throw UnknownHostException(hostname) }
        }
    }
}
