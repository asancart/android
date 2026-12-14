package io.github.asancart.android.log

import android.content.Context
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CrashReport
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import org.acra.ReportField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** T4.35: a stored crash report reaches its targets once, however many ACRA send jobs work on it. */
@RunWith(RobolectricTestRunner::class)
class CrashDeliveryTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("crash-sent-test", Context.MODE_PRIVATE)
    private val sent = SentCrashReports(prefs)
    private val posts = AtomicInteger()

    @Volatile
    private var accept = true

    /** Set to hold every post that long, as a slow target does. */
    @Volatile
    private var holdMs = 0L

    private val uploader = CrashUploader { _, _ ->
        object : DeviceApi by StubDeviceApi() {
            override suspend fun crashReport(report: CrashReport): ApiResult<Unit> {
                posts.incrementAndGet()
                if (holdMs > 0) Thread.sleep(holdMs)
                return if (accept) ApiResult.Ok(Unit) else ApiResult.Unreachable("ConnectException")
            }
        }
    }
    private val now = Instant.parse("2026-12-14T10:00:00Z")
    private val delivery = CrashDelivery(uploader, sent) { now }
    private val optedIn = mapOf("p1" to "https://api.asancart.org")
    private val crash = CrashUploader.crash("0.1.0", "14", "Pixel", "java.lang.IllegalStateException: x\n\tat a.b(C.kt:1)", now)

    @Test
    fun aReportATargetTookIsNotSentAgain() {
        assertTrue(delivery.deliver("r1", optedIn, crash))
        // The same stored file again: a second send job, or the file left behind by a process killed before ACRA deleted it.
        assertTrue(delivery.deliver("r1", optedIn, crash))
        assertTrue(CrashDelivery(uploader, SentCrashReports(prefs)).deliver("r1", optedIn, crash))
        assertEquals(1, posts.get())
        // Another report is sent.
        assertTrue(delivery.deliver("r2", optedIn, crash))
        assertEquals(2, posts.get())
    }

    @Test
    fun aReportNoTargetTookIsKeptAndSentNextTime() {
        accept = false
        assertFalse(delivery.deliver("r1", optedIn, crash))
        assertFalse(sent.contains("r1"))
        accept = true
        assertTrue(delivery.deliver("r1", optedIn, crash))
        assertTrue(sent.contains("r1"))
        assertEquals(2, posts.get())
    }

    @Test
    fun withNoOptInNothingIsSentOrRecorded() {
        assertTrue(delivery.deliver("r1", emptyMap(), crash))
        assertEquals(0, posts.get())
        assertFalse(sent.contains("r1"))
    }

    /** qa-46's API 34 pairs: two send jobs on one stored report at the same moment. */
    @Test
    fun twoSendJobsAtOnceSendItOnce() {
        holdMs = 300
        val start = CyclicBarrier(2)
        val done = CountDownLatch(2)
        val results = BooleanArray(2)
        repeat(2) { i ->
            thread(name = "acra-job-$i") {
                start.await()
                results[i] = CrashDelivery(uploader, SentCrashReports(prefs)) { now }.deliver("r1", optedIn, crash)
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(1, posts.get())
        assertTrue(results.all { it })
    }

    @Test
    fun theKeyIsAcrasReportIdOrTheCrashTimeAndTrace() {
        fun key(vararg f: Pair<ReportField, String>) = CrashDelivery.reportKey { field -> f.toMap()[field] ?: "" }
        assertEquals("3f1c0b7e-0000-4000-8000-000000000001", key(ReportField.REPORT_ID to " 3f1c0b7e-0000-4000-8000-000000000001 "))
        val a = key(ReportField.USER_CRASH_DATE to "2026-12-14T10:00:00.000+03:30", ReportField.STACK_TRACE to "trace a")
        assertEquals(a, key(ReportField.REPORT_ID to "N/A", ReportField.USER_CRASH_DATE to "2026-12-14T10:00:00.000+03:30", ReportField.STACK_TRACE to "trace a"))
        assertNotEquals(a, key(ReportField.USER_CRASH_DATE to "2026-12-14T10:00:00.000+03:30", ReportField.STACK_TRACE to "trace b"))
        assertTrue(a.startsWith("sha256:"))
    }

    @Test
    fun theRecordStaysSmall() {
        sent.add("old", now.minus(SentCrashReports.KEEP).minusSeconds(1))
        for (i in 1..SentCrashReports.MAX_ENTRIES + 5) sent.add("r$i", now.plus(Duration.ofSeconds(i.toLong())))
        assertFalse(sent.contains("old"))
        assertEquals(SentCrashReports.MAX_ENTRIES, prefs.all.size)
        assertFalse(sent.contains("r1"))
        assertTrue(sent.contains("r${SentCrashReports.MAX_ENTRIES + 5}"))
        // Report ids and times only.
        assertTrue(prefs.all.values.all { it is Long })
    }
}
