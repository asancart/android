package io.github.asancart.android.log

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CrashReport
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.deviceapi.WireFormat
import org.acra.ReportField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** REQ-OPS-013, REQ-DEV-057: a crash report leaves the phone only for Profiles that opted in. */
class CrashUploaderTest {
    private val sent = mutableListOf<Pair<String, CrashReport>>()

    private fun api(id: String, ok: Boolean = true): DeviceApi = object : DeviceApi by StubDeviceApi() {
        override suspend fun crashReport(report: CrashReport): ApiResult<Unit> {
            sent += id to report
            return if (ok) ApiResult.Ok(Unit) else ApiResult.Unreachable("offline")
        }
    }

    private val crash = CrashUploader.crash("0.1.0", "14", "Pixel", "java.lang.IllegalStateException: card 6037991234565678\n\tat x.y(Z.kt:1)", Instant.parse("2026-11-12T10:00:00Z"))

    @Test
    fun nothingIsSentWithoutAnOptIn() {
        assertEquals(0, CrashUploader { id, _ -> api(id) }.upload(emptyMap(), crash))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun eachOptedInProfileGetsItOnce() {
        assertEquals(2, CrashUploader { id, _ -> api(id) }.upload(mapOf("default" to "https://api.asancart.org", "p2" to "https://pay.example.com"), crash))
        assertEquals(listOf("default", "p2"), sent.map { it.first })
    }

    /** qa-91 S4: an opt-in given for one address, a credential of another. */
    @Test
    fun aTargetNeverGetsACredentialItDidNotIssue() {
        val credentials = InMemoryCredentialStore().apply {
            put("default", "https://api.asancart.org", "dev-1", "dvc_platform")
            put("p2", "https://api.asancart.org", "dev-2", "dvc_platform_too")
        }
        val asked = mutableListOf<Pair<String, String?>>()
        val uploader = CrashUploader.with(credentials) { url, credential -> api(url).also { asked += url to credential } }
        uploader.upload(mapOf("default" to "https://api.asancart.org", "p2" to "https://pay.example.com"), crash)
        assertEquals(listOf("https://api.asancart.org" to "dvc_platform", "https://pay.example.com" to null), asked)
    }

    @Test
    fun allFailedKeepsTheReportForLater() {
        assertNull(CrashUploader { id, _ -> api(id, ok = false) }.upload(mapOf("default" to "https://api.asancart.org"), crash))
    }

    @Test
    fun theTraceIsRedactedAndAtMost64Kilobytes() {
        assertFalse(crash.stackTrace.contains("6037991234565678"))
        assertTrue(crash.stackTrace.contains("6037********5678"))
        val big = CrashUploader.crash("0.1.0", "14", null, "x\n".repeat(100_000), Instant.EPOCH)
        assertTrue(big.stackTrace.toByteArray().size <= CrashUploader.MAX_TRACE_BYTES)
    }

    // T4.33: ACRA answers "" for a field it didn't collect (never null) and "N/A" for one it couldn't read.
    private val defaults = CrashDefaults("0.1.0", "14", "Pixel 8")
    private val now = Instant.parse("2026-12-03T12:00:00Z")

    private fun collected(vararg fields: Pair<ReportField, String>): (ReportField) -> String = { f -> fields.toMap()[f] ?: "" }

    @Test
    fun emptyFieldsTakeTheFallbacksAndNoRequiredFieldIsEmpty() {
        val c = CrashUploader.crashOf(collected(), defaults, now)
        assertEquals("0.1.0", c.appVersion)
        assertEquals("14", c.androidVersion)
        assertEquals("Pixel 8", c.deviceModel)
        assertEquals(CrashUploader.NO_TRACE, c.stackTrace)
        assertEquals(now, c.happenedAt)
    }

    @Test
    fun notAvailableBlankAndRefusedValuesAreMissing() {
        val c = CrashUploader.crashOf(
            collected(
                ReportField.APP_VERSION_NAME to "N/A",
                ReportField.ANDROID_VERSION to " \u200C ",
                ReportField.PHONE_MODEL to "Pixel\u202E 8",
                ReportField.STACK_TRACE to " \n\t-- ",
                ReportField.USER_CRASH_DATE to "yesterday",
            ),
            defaults, now,
        )
        assertEquals("0.1.0", c.appVersion)
        assertEquals("14", c.androidVersion)
        assertEquals("Pixel 8", c.deviceModel)
        assertEquals(CrashUploader.NO_TRACE, c.stackTrace)
        assertEquals(now, c.happenedAt)
    }

    @Test
    fun withNoFallbackEitherARequiredFieldIsStillNotEmpty() {
        val c = CrashUploader.crashOf(collected(), CrashDefaults("", "N/A", ""), now)
        assertEquals(CrashUploader.UNKNOWN, c.appVersion)
        assertEquals(CrashUploader.UNKNOWN, c.androidVersion)
        assertNull(c.deviceModel)
        val body = WireFormat.crashReportRequest(c)
        assertFalse(body, body.contains("\"\""))
    }

    @Test
    fun collectedValuesWinAndAcraTimesParse() {
        val c = CrashUploader.crashOf(
            collected(
                ReportField.APP_VERSION_NAME to "0.2.0",
                ReportField.ANDROID_VERSION to "7.0",
                ReportField.PHONE_MODEL to "  sdk_gphone64_x86_64 ",
                ReportField.STACK_TRACE to "java.lang.IllegalStateException: card 6037991234565678\n\tat x.y(Z.kt:1)",
                ReportField.USER_CRASH_DATE to "2026-12-03T15:30:00.250+03:30",
            ),
            defaults, now,
        )
        assertEquals("0.2.0", c.appVersion)
        assertEquals("7.0", c.androidVersion)
        assertEquals("sdk_gphone64_x86_64", c.deviceModel)
        assertTrue(c.stackTrace.startsWith("java.lang.IllegalStateException: card 6037********5678"))
        assertEquals(Instant.parse("2026-12-03T12:00:00.250Z"), c.happenedAt)
        // A JVM's SimpleDateFormat writes the offset without a colon; Android's with one, or Z.
        assertEquals(Instant.parse("2026-12-03T12:00:00.250Z"), CrashUploader.crashDate("2026-12-03T15:30:00.250+0330"))
        assertEquals(Instant.parse("2026-12-03T12:00:00.250Z"), CrashUploader.crashDate("2026-12-03T12:00:00.250Z"))
    }

    @Test
    fun singleLineValuesAreCutTo100CodePoints() {
        val model = "\uD83D\uDCF1" + "m".repeat(150)
        val cut = CrashUploader.singleLine(model)!!
        assertEquals(CrashUploader.MAX_FIELD, cut.codePointCount(0, cut.length))
        assertTrue(cut.startsWith("\uD83D\uDCF1m"))
        assertEquals("\u200Cمدل\u200C".trim('\u200C'), CrashUploader.singleLine("\u200Cمدل\u200C"))
        assertNull(CrashUploader.singleLine("a\nb"))
        assertNull(CrashUploader.singleLine("a\uD800b"))
        assertNull(CrashUploader.singleLine("a\uFEFFb"))
        assertEquals("a\u200Db", CrashUploader.singleLine("a\u200Db"))
        assertNull(CrashUploader.singleLine("-".repeat(100) + "a"))
    }
}
