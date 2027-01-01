package io.github.asancart.android.core.profile

import com.google.zxing.Binarizer
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The dashboard's pairing QR code (REQ-APP-023, F-04, dashboard-api.md Devices `qr_payload`):
 * `{ "v": 1, "url", "code", "cards" }`. The Cards come with Pair's answer, so they are not read here.
 */
object PairingQr {
    sealed interface Result

    /** A code for the Profile's own service. [toString] leaves it out: it is a secret until it is used. */
    class Code(val code: String) : Result {
        override fun equals(other: Any?): Boolean = other is Code && other.code == code

        override fun hashCode(): Int = code.hashCode()

        override fun toString(): String = "Code(<redacted>)"
    }

    /** A code of another service, by its host: sent to [ApiTarget] it would only be refused, and be known there. */
    data class OtherService(val host: String) : Result

    /** A pairing code of a later form than this app reads. */
    data object Newer : Result

    /** Some other QR code. */
    data object NotPairing : Result

    fun parse(text: String, target: ApiTarget): Result {
        val o = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: return NotPairing
        val version = (o["v"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull() ?: return NotPairing
        if (version > 1) return Newer
        val url = o["url"].text()?.let { TargetUrl.parse(it, allowHttp = true) } as? TargetUrl.Valid
        val code = o["code"].text()?.let { PairingCode.parse(it, target.kind) } as? PairingCode.Valid
        if (version != 1 || url == null || code == null) return NotPairing
        val own = (TargetUrl.parse(target.baseUrl, allowHttp = true) as? TargetUrl.Valid)?.baseUrl ?: target.baseUrl
        return if (withoutDefaultPort(url.baseUrl) == withoutDefaultPort(own)) Code(code.code) else OtherService(ApiTarget.custom(url).host)
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun withoutDefaultPort(url: String): String = url.replace(Regex("^(https://[^/]*):443(?=/|$)|^(http://[^/]*):80(?=/|$)"), "$1$2")
}

/** Finds a QR code in one camera picture. Not thread-safe: one per camera. ZXing, so no Google Play Services (REQ-APP-041). */
class QrDecoder {
    private val reader = QRCodeReader()

    /**
     * The text of the QR code in a picture of [width] x [height], of which [luma] holds the brightness, one byte a
     * pixel and [rowStride] bytes a row; null when there is none to read. The picture may be turned any way.
     */
    fun decode(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        // The last row may end at the picture's edge, without the rest of its stride.
        val rows = minOf(height, if (rowStride > 0) (luma.size + rowStride - width) / rowStride else 0)
        if (rows <= 0 || width > rowStride) return null
        val data = if (luma.size >= rowStride * rows) luma else luma.copyOf(rowStride * rows)
        val picture = PlanarYUVLuminanceSource(data, rowStride, rows, 0, 0, width, rows, false)
        // The first copes with uneven light, the second with a noisy picture of a code that is close.
        return read(HybridBinarizer(picture)) ?: read(GlobalHistogramBinarizer(picture))
    }

    private fun read(picture: Binarizer): String? = try {
        reader.decode(BinaryBitmap(picture), HINTS).text
    } catch (e: ReaderException) {
        null
    } finally {
        reader.reset()
    }

    private companion object {
        val HINTS = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")
    }
}
