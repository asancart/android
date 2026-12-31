package io.github.asancart.android.core.profile

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** T4.21: the dashboard's QR code, from the camera's picture to the code Pair sends. */
class PairingQrTest {
    private val platform = ApiTarget.platform("https://api.asancart.org")
    private fun payload(url: String = "https://api.asancart.org", code: String = "K7QM-2XP4", v: String = "1", cards: String = "[]") =
        """{"v":$v,"url":"$url","code":"$code","cards":$cards}"""

    @Test
    fun `the dashboard's payload gives the code`() {
        assertEquals(PairingQr.Code("K7QM-2XP4"), PairingQr.parse(payload(), platform))
        assertEquals(PairingQr.Code("K7QM-2XP4"), PairingQr.parse(payload(url = "https://API.asancart.org:443/"), platform))
    }

    @Test
    fun `another service's code is told apart, both ways`() {
        val custom = ApiTarget.custom(TargetUrl.parse("https://example.com/shop/v1/device", allowHttp = false) as TargetUrl.Valid)
        assertEquals(PairingQr.OtherService("example.com"), PairingQr.parse(payload(url = "https://example.com"), platform))
        assertEquals(PairingQr.OtherService("api.asancart.org"), PairingQr.parse(payload(), custom))
        assertEquals(PairingQr.OtherService("example.com"), PairingQr.parse(payload(url = "https://example.com/other"), custom))
        assertEquals(PairingQr.OtherService("api.asancart.org:8443"), PairingQr.parse(payload(url = "https://api.asancart.org:8443"), platform))
        // Another service's code may have any form (DEC-010).
        assertEquals(PairingQr.Code("abc_123"), PairingQr.parse(payload(url = "https://example.com/shop", code = "abc_123"), custom))
    }

    @Test
    fun `anything else is no pairing code`() {
        for (text in listOf(
            "", "K7QM-2XP4", "https://asancart.org", "[1]", "{", "{}", "1", payload(v = "\"1\""), payload(v = "0"), payload(code = "K7QM"), payload(code = ""), payload(url = "ftp://x"),
            """{"v":1,"code":"K7QM-2XP4"}""", """{"v":1,"url":"https://api.asancart.org","code":12345678}""", "[".repeat(5_000),
        )) assertEquals(PairingQr.NotPairing, PairingQr.parse(text, platform), text.take(60))
        assertEquals(PairingQr.Newer, PairingQr.parse("""{"v":2,"x":1}""", platform))
    }

    @Test
    fun `the code isn't in a log line`() = assertFalse("K7QM" in PairingQr.parse(payload(), platform).toString())

    @Test
    fun `a picture is read however it is turned, with ten Cards in the code`() {
        val cards = (1..10).joinToString(",", "[", "]") { """{"card_id":"01a2b3c4-0000-7000-8000-00000000000$it","card_key":"ck_${it}AbCdEfGh","masked_number":"603799******12$it","bank_id":"melli"}""" }
        val text = payload(cards = cards)
        for (turn in 0..3) assertEquals(text, picture(text, turn).let { QrDecoder().decode(it, STRIDE, W, H) }, "turned $turn times")
        // Without the padding of the last row, as cameras give it.
        assertEquals(text, QrDecoder().decode(picture(text, 0).copyOf(STRIDE * (H - 1) + W), STRIDE, W, H))
    }

    @Test
    fun `a picture without a code gives nothing, and the next one is read`() {
        val decoder = QrDecoder()
        assertNull(decoder.decode(Random(1).nextBytes(STRIDE * H), STRIDE, W, H))
        assertNull(decoder.decode(ByteArray(0), STRIDE, W, H))
        assertNull(decoder.decode(ByteArray(STRIDE * H), STRIDE, W, H))
        assertEquals(payload(), decoder.decode(picture(payload(), 0), STRIDE, W, H))
    }

    /** [text] as a QR code on a grey, noisy picture with padded rows. */
    private fun picture(text: String, turn: Int): ByteArray {
        val size = 900
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        val random = Random(7)
        val out = ByteArray(STRIDE * H) { 120 }
        for (y in 0 until size) for (x in 0 until size) {
            val (a, b) = when (turn) {
                0 -> x to y
                1 -> y to size - 1 - x
                2 -> size - 1 - x to size - 1 - y
                else -> size - 1 - y to x
            }
            out[(y + (H - size) / 2) * STRIDE + x + (W - size) / 2] = ((if (m[a, b]) 60 else 190) + random.nextInt(-20, 20)).toByte()
        }
        return out
    }

    private companion object {
        const val W = 1280
        const val H = 960
        const val STRIDE = 1344
    }
}
