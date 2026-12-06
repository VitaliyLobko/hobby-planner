package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import kotlinx.coroutines.Dispatchers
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
class HttpError(val code: Int) : IOException("HTTP $code")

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
    /** Хто на тому кінці: vin / vona — дізнаємось із першого дзвінка. */
    var partner: String?
        get() = prefs.getString("partner", null)
        set(v) { prefs.edit().putString("partner", v).apply() }
    /** Мелодія дзвінка, вибрана в «Звуках» Радовалки: res/raw/ring_<назва>. */
    var ring: String
        get() = prefs.getString("ring", null) ?: "marimba"
        set(v) { prefs.edit().putString("ring", v).apply() }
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

    private suspend fun send(r: Request.Builder, who: Who): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(r.header("authorization", "Bearer ${who.key}").build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code)
            JSONObject(it.body!!.string()).also { o -> openAll(o, who.secret) }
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
