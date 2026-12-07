package ua.vitaliylobko.raduvalka.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** Значення пораховані WebCrypto (як у js/devices.js): не зійдуться — сервер не прийме доказ звонилки. */
class DeviceTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun proofLikeBrowser() {
        // Секрет 'A' × 43 у base64url — це 32 нульові байти
        assertEquals("e40ce811e80d395024da9e0b89fc6e8f7ac1dc0f4cc742bc46303637c749d5c8", hex(Device.proof(ByteArray(32))))
    }

    @Test fun tokenHashLikeServer() {
        assertEquals("8ac8f1c28d461c784feabdc9cb5390adcb4f4f2285d295ec4abc5d5ef741c674", Device.hex("dev-x"))
    }

    @Test fun pubIsRawP256() {
        repeat(20) {
            val p = Device.newPub()
            assertEquals(65, p.size)
            assertEquals(4.toByte(), p[0])
        }
    }
}
