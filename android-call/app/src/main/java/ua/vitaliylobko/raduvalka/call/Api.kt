package ua.vitaliylobko.raduvalka.call

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k)

/** Той самий сервер, що й у Радовалки: ключ половини приходить із неї й лежить лише на цьому телефоні. */
object Api {
    private lateinit var prefs: SharedPreferences
    /** Лише debug-збірка: локальний сервер для перевірки в емуляторі. */
    var debugBase: String? = null

    fun init(ctx: Context) { prefs = ctx.getSharedPreferences("call", Context.MODE_PRIVATE) }
    var key: String?
        get() = prefs.getString("key", null)
        set(v) { prefs.edit().putString("key", v).apply() }
    /** 1 — «як телефонна розмова», 2 — «як музика» (див. Sound). */
    var sound: Int
        get() = prefs.getInt("sound", 1)
        set(v) { prefs.edit().putInt("sound", v).apply() }

    private val base: String
        get() = debugBase ?: if (key.orEmpty().startsWith("test-")) "https://raduvalka-test.vitaliy-lobko.workers.dev"
        else "https://raduvalka.vitaliy-lobko.workers.dev"

    private val plain = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
    private val client = OkHttpClient.Builder().dns(SafeDns).callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun get(path: String) = send(Request.Builder().url("$base/api/$path"))
    suspend fun post(path: String, body: JSONObject) =
        send(Request.Builder().url("$base/api/$path").post(body.toString().toRequestBody("application/json".toMediaType())))

    private suspend fun send(r: Request.Builder): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(r.header("authorization", "Bearer $key").build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            JSONObject(it.body!!.string())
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
