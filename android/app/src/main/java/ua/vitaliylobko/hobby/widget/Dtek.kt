package ua.vitaliylobko.hobby.widget

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Графік ДТЕК: DisconSchedule.fact з сайту (його ж віддає дзеркало outage-data-ua) —
 * data[північ за Києвом, unix][черга GPVx.y][година "1".."24"] = yes|no|maybe|first|second|mfirst|msecond.
 * "1" — 00:00–01:00; first/second — без світла перші/другі 30 хв години.
 */
object Dtek {
    val ZONE: ZoneId = ZoneId.of("Europe/Kyiv")

    /** mirror — файл у github.com/uapowerguardkit/outage-data-ua/data: сайт ДТЕК блокує сервери, GitHub — ні. */
    enum class Region(val id: String, val city: String, val site: String, val mirror: String) {
        OEM("oem", "Одеса", "https://www.dtek-oem.com.ua", "odesa"),
        DNEM("dnem", "Дніпро", "https://www.dtek-dnem.com.ua", "dnipro");

        val mirrorUrl get() = "https://raw.githubusercontent.com/uapowerguardkit/outage-data-ua/main/data/$mirror.json"

        companion object {
            fun of(id: String) = entries.firstOrNull { it.id == id }
        }
    }

    const val ON = 0
    const val MAYBE = 1
    const val OFF = 2

    /** Значення години → дві півгодини. Невідоме — «світло є»: краще не лякати. */
    fun halves(v: String): Pair<Int, Int> = when (v) {
        "no" -> OFF to OFF
        "first" -> OFF to ON
        "second" -> ON to OFF
        "maybe" -> MAYBE to MAYBE
        "mfirst" -> MAYBE to ON
        "msecond" -> ON to MAYBE
        else -> ON to ON
    }

    /** День графіка: 48 півгодин. */
    class Day(val date: LocalDate, val slots: IntArray)

    /** Дні черги з fact, за датою (сьогодні, а як ДТЕК уже дав — і завтра). */
    fun days(fact: JSONObject, group: String): List<Day> {
        val data = fact.optJSONObject("data") ?: return emptyList()
        return data.keys().asSequence().mapNotNull { ts ->
            val g = data.optJSONObject(ts)?.optJSONObject(group) ?: return@mapNotNull null
            val date = Instant.ofEpochSecond(ts.toLongOrNull() ?: return@mapNotNull null).atZone(ZONE).toLocalDate()
            val slots = IntArray(48)
            for (h in 0 until 24) {
                val (a, b) = halves(g.optString("${h + 1}"))
                slots[h * 2] = a
                slots[h * 2 + 1] = b
            }
            Day(date, slots)
        }.sortedBy { it.date }.toList()
    }

    /** Що зараз і до коли (until null — до кінця відомого графіка не зміниться). */
    class Now(val state: Int, val until: ZonedDateTime?)

    fun now(days: List<Day>, at: ZonedDateTime): Now? {
        val t = at.withZoneSameInstant(ZONE)
        val i = days.indexOfFirst { it.date == t.toLocalDate() }
        if (i < 0) return null
        val slot = t.hour * 2 + if (t.minute >= 30) 1 else 0
        val state = days[i].slots[slot]
        var s = slot + 1
        for (d in i until days.size) {
            // Наступний день має йти одразу за цим — дірка в датах означає, що далі графіка немає
            if (d > i && days[d].date != days[d - 1].date.plusDays(1)) break
            while (s < 48) {
                if (days[d].slots[s] != state) {
                    return Now(state, days[d].date.atStartOfDay(ZONE).plusMinutes(s * 30L))
                }
                s++
            }
            s = 0
        }
        return Now(state, null)
    }

    private val HM = DateTimeFormatter.ofPattern("HH:mm")

    /** «Світло є · до 16:30», «Немає світла · до завтра 06:00». */
    fun text(n: Now, at: ZonedDateTime): String {
        val head = when (n.state) {
            OFF -> "Немає світла"
            MAYBE -> "Можливе відключення"
            else -> "Світло є"
        }
        val u = n.until ?: return head
        return "$head · до ${clock(u, at)}"
    }

    /** «16:30» сьогодні, «завтра 06:00» — інший день. */
    private fun clock(u: ZonedDateTime, at: ZonedDateTime): String {
        val z = u.withZoneSameInstant(ZONE)
        val day = if (z.toLocalDate() == at.withZoneSameInstant(ZONE).toLocalDate()) "" else "завтра "
        return day + z.format(HM)
    }

    /**
     * Відповідь getHomeNum для будинку: type "1" — планові роботи, "2" — аварійне; порожній — зараз нічого.
     * Дати — «HH:mm dd.MM.yyyy» за Києвом. Минуло end_date — уже неактуально.
     */
    fun outage(home: JSONObject?, at: ZonedDateTime): String? {
        val type = home?.optString("type").orEmpty()
        if (type.isEmpty()) return null
        val end = runCatching {
            java.time.LocalDateTime.parse(home!!.optString("end_date"), DateTimeFormatter.ofPattern("HH:mm dd.MM.yyyy")).atZone(ZONE)
        }.getOrNull()
        if (end != null && end.isBefore(at)) return null
        val head = if (type == "1") "Планові роботи" else "Аварійне відключення"
        return if (end != null) "$head · до ${clock(end, at)}" else head
    }

    /** "GPV4.2" → "4.2". */
    fun groupName(g: String) = g.removePrefix("GPV")
}
