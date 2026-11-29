package ua.vitaliylobko.hobby.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SwitchTest {
    private val ids = listOf("a", "b", "c")

    @Test
    fun nextIdCycles() {
        assertEquals("b", Store.nextId(ids, "a", 1))
        assertEquals("a", Store.nextId(ids, "c", 1))
        assertEquals("c", Store.nextId(ids, "a", -1))
        // Збереженої немає чи її прибрали — рахуємо від першої
        assertEquals("b", Store.nextId(ids, null, 1))
        assertEquals("c", Store.nextId(ids, "gone", -1))
        assertNull(Store.nextId(emptyList(), "a", 1))
    }

    @Test
    fun tagCode() {
        assertEquals(7, Updates.tagCode("https://github.com/VitaliyLobko/hobby-planner/releases/tag/svitlo-v0.1.7"))
        assertEquals(123, Updates.tagCode("/VitaliyLobko/hobby-planner/releases/tag/svitlo-v0.1.123\r\n"))
        assertNull(Updates.tagCode("https://github.com/VitaliyLobko/hobby-planner/releases"))
        assertNull(Updates.tagCode(null))
    }
}
