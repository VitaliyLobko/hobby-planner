package ua.vitaliylobko.raduvalka.call

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Звонилка як окремий пристрій пари (той самий крок 3, що й у js/devices.js): свій токен замість ключа з посилання.
 * Тут лише байти — без android.*, щоб юніт-тест звіряв їх із тим, що рахує браузер.
 */
object Device {
    /** Доказ секрету: HKDF-SHA256(секрет, сіль порожня, info 'radovalka-verify-v1'), 32 байти — як proofOf у Радовалці. */
    fun proof(secret: ByteArray): ByteArray {
        // Порожня сіль у HKDF — це 32 нулі (HMAC доповнює ключ нулями), а SecretKeySpec порожнього масиву не бере
        val prk = hmac(ByteArray(32), secret)
        return hmac(prk, "radovalka-verify-v1".toByteArray() + 1.toByte())
    }

    /** Відбиток токена для сервера: sha256 тексту в hex — сам токен на сервер не йде. */
    fun hex(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Новий відкритий ключ P-256 у «сирому» вигляді 0x04 ‖ X ‖ Y (65 байт). Закритий не потрібен: звонилка нікого не підтверджує. */
    fun newPub(): ByteArray {
        val g = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val w = (g.generateKeyPair().public as ECPublicKey).w
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    // BigInteger дає 31–33 байти (без старших нулів чи зі знаковим нулем) — рівно 32
    private fun fixed(n: BigInteger): ByteArray = n.toByteArray().takeLast(32).toByteArray().let { ByteArray(32 - it.size) + it }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
}
