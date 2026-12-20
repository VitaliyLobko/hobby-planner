package ua.vitaliylobko.raduvalka.call

import org.junit.Assert.assertEquals
import org.junit.Test
import ua.vitaliylobko.raduvalka.call.Route.BT
import ua.vitaliylobko.raduvalka.call.Route.EAR
import ua.vitaliylobko.raduvalka.call.Route.SPEAKER
import ua.vitaliylobko.raduvalka.call.Route.WIRED

/** Навушників в емуляторі нема — правило вибору виходу перевіряємо тут. */
class RouteTest {
    private val bare = setOf(EAR, SPEAKER)

    @Test fun withoutHeadset() {
        assertEquals(SPEAKER, Route.pick(bare, null, true))
        assertEquals(EAR, Route.pick(bare, null, false))
        assertEquals(SPEAKER, Route.pick(setOf(SPEAKER), null, false))
    }

    @Test fun headsetWinsEvenWithVideo() {
        assertEquals(WIRED, Route.pick(bare + WIRED, null, true))
        assertEquals(BT, Route.pick(bare + WIRED + BT, null, true))
    }

    @Test fun ownChoiceStaysWhileItIsThere() {
        assertEquals(SPEAKER, Route.pick(bare + BT, SPEAKER, false))
        assertEquals(WIRED, Route.pick(bare + WIRED + BT, WIRED, true))
        assertEquals(EAR, Route.pick(bare, BT, false))
    }
}
