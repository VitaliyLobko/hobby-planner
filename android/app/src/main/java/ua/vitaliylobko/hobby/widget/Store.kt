package ua.vitaliylobko.hobby.widget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Адреси, останній графік кожного регіону й стан будинків — лише на цьому телефоні. */
object Store {
    /** group — черга з ДТЕК (GPV4.2), її бере графік; city/street/house — для запиту поточного відключення. */
    data class Addr(val id: String, val region: Dtek.Region, val city: String, val street: String, val house: String, val group: String) {
        val title: String
            get() = listOf(street.ifEmpty { city }, house).filter { it.isNotBlank() }.joinToString(" ")

        fun json(): JSONObject = JSONObject().put("id", id).put("region", region.id).put("city", city)
            .put("street", street).put("house", house).put("group", group)
    }

    private fun prefs(c: Context) = c.getSharedPreferences("svitlo", Context.MODE_PRIVATE)

    fun addrs(c: Context): List<Addr> = runCatching {
        val a = JSONArray(prefs(c).getString("addrs", "[]"))
        (0 until a.length()).mapNotNull {
            val o = a.getJSONObject(it)
            val r = Dtek.Region.of(o.optString("region")) ?: return@mapNotNull null
            Addr(o.optString("id"), r, o.optString("city"), o.optString("street"), o.optString("house"), o.optString("group"))
        }
    }.getOrDefault(emptyList())

    private fun saveAddrs(c: Context, list: List<Addr>) {
        prefs(c).edit().putString("addrs", JSONArray().apply { list.forEach { put(it.json()) } }.toString()).apply()
    }

    /** Та сама адреса ще раз — оновлюємо чергу, не дублюємо. */
    fun addAddr(c: Context, a: Addr) {
        val same = { x: Addr -> x.region == a.region && x.city == a.city && x.street == a.street && x.house == a.house }
        saveAddrs(c, addrs(c).filterNot(same) + a)
    }

    /** Головна адреса окремого віджета; null — як у застосунку (перша). */
    fun widgetAddr(c: Context, widgetId: Int): String? = prefs(c).getString("w:$widgetId", null)

    fun setWidgetAddr(c: Context, widgetId: Int, addrId: String) {
        prefs(c).edit().putString("w:$widgetId", addrId).apply()
    }

    fun dropWidgets(c: Context, widgetIds: IntArray) {
        prefs(c).edit().apply { for (id in widgetIds) remove("w:$id") }.apply()
    }

    /** Сусідня адреса по колу (step −1 / +1) у порядку застосунку; збережена зникла — рахуємо від першої. */
    fun nextId(ids: List<String>, cur: String?, step: Int): String? {
        if (ids.isEmpty()) return null
        val i = ids.indexOf(cur).coerceAtLeast(0)
        return ids[Math.floorMod(i + step, ids.size)]
    }

    /** Стрілка на віджеті: головною стає сусідня адреса. */
    fun stepWidgetAddr(c: Context, widgetId: Int, step: Int) {
        val ids = addrs(c).map { it.id }
        nextId(ids, widgetAddr(c, widgetId), step)?.let { setWidgetAddr(c, widgetId, it) }
    }

    /** Адреси для віджета: його головна першою, решта — як у застосунку. */
    fun addrsFor(c: Context, widgetId: Int): List<Addr> {
        val list = addrs(c)
        val main = widgetAddr(c, widgetId) ?: return list
        return list.filter { it.id == main } + list.filter { it.id != main }
    }

    /** Головна адреса — перша: її віджет показує крупно. */
    fun moveFirst(c: Context, id: String) {
        val list = addrs(c)
        saveAddrs(c, list.filter { it.id == id } + list.filter { it.id != id })
    }

    /** Екран застосунку перемальовується сам; слухача Android тримає слабким посиланням — зберегти в полі. */
    fun listen(c: Context, onChange: () -> Unit): android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs(c).registerOnSharedPreferenceChangeListener(l)
        return l
    }

    fun unlisten(c: Context, l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(c).unregisterOnSharedPreferenceChangeListener(l)
    }

    fun removeAddr(c: Context, id: String) {
        saveAddrs(c, addrs(c).filterNot { it.id == id })
        prefs(c).edit().remove("home:$id").apply()
    }

    /** Графік регіону (fact) і ETag дзеркала: не змінився — GitHub відповідає 304 без тіла. */
    fun fact(c: Context, r: Dtek.Region): JSONObject? =
        prefs(c).getString("fact:${r.id}", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun etag(c: Context, r: Dtek.Region): String? = prefs(c).getString("etag:${r.id}", null)

    fun saveFact(c: Context, r: Dtek.Region, fact: String, etag: String?) {
        prefs(c).edit().putString("fact:${r.id}", fact).putString("etag:${r.id}", etag).apply()
    }

    /** Відповідь getHomeNum для будинку (поточне відключення) і коли її взяли. */
    fun home(c: Context, id: String): Pair<JSONObject, Long>? = runCatching {
        val o = JSONObject(prefs(c).getString("home:$id", null) ?: return null)
        o.getJSONObject("home") to o.getLong("at")
    }.getOrNull()

    fun saveHome(c: Context, id: String, home: JSONObject, at: Long) {
        prefs(c).edit().putString("home:$id", JSONObject().put("home", home).put("at", at).toString()).apply()
    }

    /** CSRF-токен сайту регіону — з WebView, де вибирали адресу; живе, поки живуть його куки. */
    fun token(c: Context, r: Dtek.Region): String? = prefs(c).getString("token:${r.id}", null)

    fun saveToken(c: Context, r: Dtek.Region, token: String) {
        prefs(c).edit().putString("token:${r.id}", token).apply()
    }

    /** Попереджати сповіщенням за 15 хв до відключення — для всіх адрес. */
    fun warn(c: Context): Boolean = prefs(c).getBoolean("warn", false)

    fun setWarn(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("warn", on).apply()
    }

    /** До якого відключення (мс) уже попередили — щоб не вдруге. */
    fun warned(c: Context): Long = prefs(c).getLong("warned", 0L)

    fun setWarned(c: Context, until: Long) {
        prefs(c).edit().putLong("warned", until).apply()
    }

    fun at(c: Context): Long = prefs(c).getLong("at", 0L)

    fun error(c: Context): String? = prefs(c).getString("error", null)

    fun setResult(c: Context, error: String?, at: Long?) {
        prefs(c).edit().putString("error", error).apply { if (at != null) putLong("at", at) }.apply()
    }
}
