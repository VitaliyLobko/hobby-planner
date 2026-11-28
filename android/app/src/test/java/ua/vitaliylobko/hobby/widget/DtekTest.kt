package ua.vitaliylobko.hobby.widget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

class DtekTest {
    private val today = LocalDate.of(2026, 11, 28)
    private fun midnight(d: LocalDate) = d.atStartOfDay(Dtek.ZONE).toEpochSecond()
    private fun at(h: Int, m: Int, d: LocalDate = today) = ZonedDateTime.of(d.atTime(h, m), Dtek.ZONE)

    /** Година 7 (06:00–07:00) — немає, 8 — «second» (07:30–08:00 немає), решта — є. */
    private fun hours(vararg off: Pair<Int, String>): JSONObject {
        val g = JSONObject()
        for (h in 1..24) g.put("$h", "yes")
        for ((h, v) in off) g.put("$h", v)
        return g
    }

    private val fact = JSONObject().put("data", JSONObject()
        .put("${midnight(today)}", JSONObject().put("GPV4.2", hours(7 to "no", 8 to "second", 24 to "first")))
        .put("${midnight(today.plusDays(1))}", JSONObject().put("GPV4.2", hours(1 to "no", 2 to "no"))))

    @Test
    fun halvesAndDays() {
        val days = Dtek.days(fact, "GPV4.2")
        assertEquals(listOf(today, today.plusDays(1)), days.map { it.date })
        assertEquals(Dtek.OFF, days[0].slots[12])
        assertEquals(Dtek.ON, days[0].slots[14])
        assertEquals(Dtek.OFF, days[0].slots[15])
        assertEquals(emptyList<Dtek.Day>(), Dtek.days(fact, "GPV1.1"))
    }

    @Test
    fun nowAndUntil() {
        val days = Dtek.days(fact, "GPV4.2")
        assertEquals("Світло є · до 06:00", Dtek.text(Dtek.now(days, at(3, 0))!!, at(3, 0)))
        assertEquals("Немає світла · до 07:00", Dtek.text(Dtek.now(days, at(6, 10))!!, at(6, 10)))
        assertEquals("Світло є · до 07:30", Dtek.text(Dtek.now(days, at(7, 5))!!, at(7, 5)))
        // 23:00–23:30 немає, далі через північ: 23:30 є → 00:00 завтра немає до 02:00
        assertEquals("Немає світла · до 23:30", Dtek.text(Dtek.now(days, at(23, 10))!!, at(23, 10)))
        assertEquals("Світло є · до завтра 00:00", Dtek.text(Dtek.now(days, at(23, 40))!!, at(23, 40)))
        val night = at(0, 30, today.plusDays(1))
        assertEquals("Немає світла · до 02:00", Dtek.text(Dtek.now(days, night)!!, night))
        assertNull(Dtek.now(days, at(12, 0, today.plusDays(5))))
    }

    @Test
    fun nextAndLeft() {
        val days = Dtek.days(fact, "GPV4.2")
        val off = Dtek.now(days, at(6, 10))!!
        assertEquals("увімкнуть о 07:00", Dtek.next(off, at(6, 10)))
        assertEquals("до світла", Dtek.left(off))
        val on = Dtek.now(days, at(23, 40))!!
        assertEquals("вимкнуть завтра о 00:00", Dtek.next(on, at(23, 40)))
        assertEquals("до відключення", Dtek.left(on))
    }

    @Test
    fun outage() {
        val home = JSONObject().put("type", "2").put("end_date", "19:00 28.11.2026")
        assertEquals("Аварійне відключення · до 19:00", Dtek.text(Dtek.outage(home, at(15, 0))!!, at(15, 0)))
        assertNull(Dtek.outage(home, at(20, 0)))
        assertNull(Dtek.outage(JSONObject().put("type", ""), at(15, 0)))
    }
}
