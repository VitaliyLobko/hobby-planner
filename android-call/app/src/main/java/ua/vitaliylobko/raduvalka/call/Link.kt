package ua.vitaliylobko.raduvalka.call

/** Чи слабкий зв'язок: одна погана мить не рахується, і напис не блимає туди-сюди. */
class Link {
    private var bad = 0
    var weak = false; private set

    /** loss — частка загублених пакетів звуку, rtt — секунди туди й назад, got — скільки пакетів прийшло за ці дві секунди. */
    fun feed(loss: Double, rtt: Double, got: Long): Boolean {
        bad = if (loss > 0.08 || rtt > 0.6 || got == 0L) minOf(bad + 1, 3) else maxOf(bad - 1, 0)
        if (bad >= 2) weak = true else if (bad == 0) weak = false
        return weak
    }

    companion object {
        const val GOOD = 0
        const val WEAK = 1
        /** Погано саме в цього телефона: до сервера він теж ледве дістає. */
        const val MINE = 2

        fun say(own: Int, peer: Int, peerName: String): String? = when {
            own == MINE -> "слабая связь у тебя"
            peer == MINE -> "слабая связь у $peerName"
            own == WEAK || peer == WEAK -> "слабая связь"
            else -> null
        }
    }
}
