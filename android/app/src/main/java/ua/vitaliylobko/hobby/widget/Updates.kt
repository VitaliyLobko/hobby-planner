package ua.vitaliylobko.hobby.widget

import java.net.HttpURLConnection
import java.net.URL

/**
 * Нова версія застосунку — з GitHub Releases. Номер збірки (versionCode) = номер запуску Actions,
 * той самий, що в тезі svitlo-v0.1.N: порівнюємо числа, без API й без його ліміту запитів.
 */
object Updates {
    const val APK = "https://github.com/VitaliyLobko/hobby-planner/releases/latest/download/svitlo.apk"
    private const val LATEST = "https://github.com/VitaliyLobko/hobby-planner/releases/latest"

    /** «…/releases/tag/svitlo-v0.1.7» → 7; чужий тег — null. */
    fun tagCode(location: String?): Int? =
        location?.let { Regex("""svitlo-v\d+\.\d+\.(\d+)$""").find(it.trim())?.groupValues?.get(1)?.toIntOrNull() }

    /** Номер останньої збірки: GitHub перенаправляє latest на сторінку тега. Мережа — не з головного потоку. */
    fun latest(): Int? {
        val conn = URL(LATEST).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "HEAD"
            if (conn.responseCode in 300..399) tagCode(conn.getHeaderField("Location")) else null
        } finally {
            conn.disconnect()
        }
    }
}
