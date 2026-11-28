package ua.vitaliylobko.hobby.widget

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Графік — з дзеркала на GitHub (сайт ДТЕК відбиває запити без браузера); поточне відключення будинку —
 * спроба getHomeNum на сайті з куками й токеном WebView. Не вийшло — лишаємо старе, віджет усе одно перемальовуємо:
 * стан змінюється щопівгодини й без мережі.
 */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val c = applicationContext
        val addrs = Store.addrs(c)
        var err: String? = null
        var ok = false
        for (r in addrs.map { it.region }.distinct()) {
            try {
                mirror(c, r)
                ok = true
            } catch (e: IOException) {
                err = "Немає зв’язку"
            } catch (e: org.json.JSONException) {
                err = "Графік прийшов незрозумілий"
            }
        }
        for (a in addrs) runCatching { home(c, a) }
        Store.setResult(c, err, if (ok) System.currentTimeMillis() else null)
        Widget.updateAll(c)
        Result.success()
    }

    private fun mirror(c: Context, r: Dtek.Region) {
        val conn = URL(r.mirrorUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            Store.etag(c, r)?.let { if (Store.fact(c, r) != null) conn.setRequestProperty("If-None-Match", it) }
            when (val code = conn.responseCode) {
                304 -> Unit
                200 -> {
                    val fact = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getJSONObject("fact")
                    Store.saveFact(c, r, fact.toString(), conn.getHeaderField("ETag"))
                }
                else -> throw IOException("GitHub $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Як форма на сайті: getHomeNum з містом і вулицею, у відповіді — усі будинки вулиці. */
    private fun home(c: Context, a: Store.Addr) {
        val site = a.region.site
        val token = Store.token(c, a.region) ?: return
        val cm = CookieManager.getInstance()
        val cookie = cm.getCookie(site) ?: return
        val body = listOf(
            "method" to "getHomeNum",
            "data[0][name]" to "city", "data[0][value]" to a.city,
            "data[1][name]" to "street", "data[1][value]" to a.street,
        ).joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }.toByteArray()
        val conn = URL("$site/ua/ajax").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            // Той самий браузер, що й у WebView: інакше захист сайту не впізнає куки
            conn.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(c))
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            conn.setRequestProperty("X-CSRF-Token", token)
            conn.setRequestProperty("Referer", "$site/ua/shutdowns")
            conn.setRequestProperty("Origin", site)
            conn.setRequestProperty("Cookie", cookie)
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode != 200) return
            conn.headerFields["Set-Cookie"]?.forEach { cm.setCookie(site, it) }
            val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            if (!j.optBoolean("result")) return
            val data = j.optJSONObject("data") ?: return
            val h = data.optJSONObject(a.house) ?: data.optJSONObject("-") ?: return
            Store.saveHome(c, a.id, h, System.currentTimeMillis())
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
