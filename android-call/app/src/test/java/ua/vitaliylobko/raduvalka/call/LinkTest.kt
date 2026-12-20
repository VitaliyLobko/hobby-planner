package ua.vitaliylobko.raduvalka.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkTest {
    @Test fun oneBadMomentIsNotWeak() {
        val l = Link()
        assertFalse(l.feed(0.5, 0.1, 100))
        assertFalse(l.feed(0.0, 0.1, 100))
    }

    @Test fun weakStaysUntilItIsReallyBetter() {
        val l = Link()
        l.feed(0.2, 0.1, 100)
        assertTrue(l.feed(0.0, 0.9, 100))
        assertTrue(l.feed(0.0, 0.1, 100))
        assertFalse(l.feed(0.0, 0.1, 100))
        l.feed(0.0, 0.1, 0)
        assertTrue(l.feed(0.0, 0.1, 0))
    }

    @Test fun whoseFault() {
        assertNull(Link.say(Link.GOOD, Link.GOOD, "неё"))
        assertEquals("Слабая связь у тебя", Link.say(Link.MINE, Link.WEAK, "неё"))
        assertEquals("Слабая связь у неё", Link.say(Link.WEAK, Link.MINE, "неё"))
        assertEquals("Слабая связь", Link.say(Link.GOOD, Link.WEAK, "неё"))
    }
}
