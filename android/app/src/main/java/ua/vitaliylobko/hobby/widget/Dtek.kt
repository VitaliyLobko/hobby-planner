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
    /** Лише для шкали: відключення з сайту (аварійне чи планові роботи) поверх графіка. */
    const val OUTAGE = 3

    /** За скільки хвилин до відключення попереджати. */
    const val WARN_MINUTES = 15L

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

    /**
     * Що зараз, до коли й що потім (until null — до кінця відомого графіка не зміниться).
     * head — свій заголовок замість стану: «Аварійне відключення».
     */
    class Now(val state: Int, val until: ZonedDateTime?, val then: Int = ON, val head: String? = null)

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
                    return Now(state, days[d].date.atStartOfDay(ZONE).plusMinutes(s * 30L), days[d].slots[s])
                }
                s++
            }
            s = 0
        }
        return Now(state, null)
    }

    private val HM = DateTimeFormatter.ofPattern("HH:mm")

    /** «Світло є · до 16:30», «Немає світла · до завтра 06:00». */
    fun head(n: Now): String = n.head ?: when (n.state) {
        OFF -> "Немає світла"
        MAYBE -> "Можливе відключення"
        else -> "Світло є"
    }

    fun text(n: Now, at: ZonedDateTime): String {
        val u = n.until ?: return head(n)
        return "${head(n)} · до ${clock(u, at)}"
    }

    /** «увімкнуть о 23:00», «вимкнуть завтра о 06:00»; null — далі графіка немає. */
    fun next(n: Now, at: ZonedDateTime): String? {
        val u = n.until?.withZoneSameInstant(ZONE) ?: return null
        val verb = when (n.then) {
            OFF -> "вимкнуть"
            MAYBE -> "можливе відключення"
            else -> "увімкнуть"
        }
        val day = if (u.toLocalDate() == at.withZoneSameInstant(ZONE).toLocalDate()) "" else " завтра"
        return "$verb$day о ${u.format(HM)}"
    }

    /** «о 12:25», «завтра о 06:00» — коли зміниться, коротко (поруч із «до світла»); null — далі графіка немає. */
    fun short(n: Now, at: ZonedDateTime): String? {
        val u = n.until?.withZoneSameInstant(ZONE) ?: return null
        val day = if (u.toLocalDate() == at.withZoneSameInstant(ZONE).toLocalDate()) "" else "завтра "
        return "${day}о ${u.format(HM)}"
    }

    /** Підпис під відліком. */
    fun left(n: Now): String = when {
        n.state == OFF -> "до світла"
        n.then == OFF -> "до відключення"
        n.then == MAYBE -> "до можливого відключення"
        else -> "до зміни"
    }

    /** Коли попередити: за WARN_MINUTES до того, як світло (чи «можливо») зміниться на «немає»; null — не буде. */
    fun warnAt(n: Now?): ZonedDateTime? {
        if (n == null || n.state == OFF || n.then != OFF) return null
        return n.until?.minusMinutes(WARN_MINUTES)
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
    fun outage(home: JSONObject?, at: ZonedDateTime): Now? {
        val type = home?.optString("type").orEmpty()
        if (type.isEmpty()) return null
        val end = runCatching {
            java.time.LocalDateTime.parse(home!!.optString("end_date"), DateTimeFormatter.ofPattern("HH:mm dd.MM.yyyy")).atZone(ZONE)
        }.getOrNull()
        if (end != null && end.isBefore(at)) return null
        val head = if (type == "1") "Планові роботи" else "Аварійне відключення"
        return Now(OFF, end, ON, head)
    }

    /**
     * До якої хвилини від сьогоднішньої півночі світла не буде через відключення з сайту (завтра — понад 1440);
     * 0 — відключення немає або кінець невідомий: тоді лишається графік.
     */
    fun offUntil(outage: Now?, at: ZonedDateTime): Int {
        if (outage == null || outage.state != OFF) return 0
        val u = outage.until?.withZoneSameInstant(ZONE) ?: return 0
        val days = java.time.temporal.ChronoUnit.DAYS.between(at.withZoneSameInstant(ZONE).toLocalDate(), u.toLocalDate())
        return (days * 24 * 60 + u.hour * 60 + u.minute).toInt().coerceAtLeast(0)
    }

    /** Графік із відключенням поверх: півгодини від from до till, накриті більше ніж наполовину, — OUTAGE. */
    fun cut(slots: IntArray, from: Int, till: Int): IntArray {
        if (till <= from) return slots
        return IntArray(48) { s -> if (s * 30 + 30 > from && s * 30 + 15 < till) OUTAGE else slots[s] }
    }

    /** Хвилина доби → «13:30»; кінець доби — «24:00». */
    private fun hm(min: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", min / 60, min % 60)

    /**
     * Проміжки «світло є» [початок, кінець) у хвилинах, що починаються після from (поточний — не береться).
     * till — кінець відключення: раніше світла не буде, проміжок починається не раніше нього.
     */
    fun windows(slots: IntArray, from: Int, till: Int = 0): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        var s = 0
        while (s < 48) {
            if (slots[s] != ON) { s++; continue }
            var e = s
            while (e < 48 && slots[e] == ON) e++
            val start = maxOf(s * 30, till)
            if (start < e * 30 && start > from) out += start to e * 30
            s = e
        }
        return out
    }

    /** «далі світло 13:30–15:00 · 19:30–21:00»; сьогодні вже не буде — так і пишемо. */
    fun windowsText(slots: IntArray, from: Int, till: Int = 0, max: Int = 2): String {
        val w = windows(slots, from, till)
        if (w.isEmpty()) return "сьогодні світла вже не буде"
        return "далі світло " + w.take(max).joinToString(" · ") { (a, b) -> "${hm(a)}–${hm(b)}" }
    }

    /** Хвилин зі світлом від from до кінця доби (півгодину, що йде, — лише залишок). */
    fun onMinutes(slots: IntArray, from: Int = 0): Int =
        (0 until 48).sumOf { s -> if (slots[s] == ON) (minOf(s * 30 + 30, 24 * 60) - maxOf(s * 30, from)).coerceAtLeast(0) else 0 }

    /** «6 год», «1 год 30 хв», «45 хв». */
    fun duration(min: Int): String {
        val h = min / 60
        val m = min % 60
        return when {
            h == 0 -> "$m хв"
            m == 0 -> "$h год"
            else -> "$h год $m хв"
        }
    }

    /** «сьогодні світла 6 год · ще 3 год 48 хв» (всього — за графіком, «ще» — після відключення till); більше не буде — без «ще». */
    fun dayText(slots: IntArray, from: Int, till: Int = 0): String {
        val all = onMinutes(slots)
        val left = onMinutes(slots, maxOf(from, till))
        return "сьогодні світла ${duration(all)}" + if (left in 1 until all) " · ще ${duration(left)}" else ""
    }

    /** "GPV4.2" → "4.2". */
    fun groupName(g: String) = g.removePrefix("GPV")
}
