package io.github.asancart.android.capture

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.queue.TransferReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

/** T4.67: the text of a deleted SMS isn't in the bytes of the database's files, with the SQLite of the phone. */
@RunWith(AndroidJUnit4::class)
class DeletedTextDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val t0 = Instant.ofEpochSecond(1_800_000_000)
    private val stores = mutableListOf<CaptureStore>()

    @After
    fun tearDown() {
        for (s in stores) {
            val name = s.databaseName
            s.close()
            context.deleteDatabase(name)
        }
    }

    /** [before]: with the settings that SQLite had without [CaptureStore.onConfigure] on Android 7. */
    private fun store(name: String, before: Boolean = false): CaptureStore {
        context.deleteDatabase(name)
        return CaptureStore(context, name).also { s ->
            stores += s
            if (before) for (p in listOf("secure_delete = OFF", "journal_mode = PERSIST")) s.writableDatabase.rawQuery("PRAGMA $p", null).use { it.moveToFirst() }
        }
    }

    /** Some are longer than a page of the database. */
    private fun sms(n: Int, profile: String, reportId: String? = null) = UnparsedSms(
        "u$n", profile, "700717", "marker-$n-" + "واریز ".repeat(if (n % 7 == 0) 1_500 else n % 50) + "-end-$n-", t0.plusSeconds(n.toLong()),
        UnparsedReason.NO_TEMPLATE_MATCHED, null, emptyList(), reportId,
    )

    private fun report(n: Int) = TransferReport("r$n", listOf("k"), 1_000L + n, t0.plusSeconds(n.toLong()), reference = "marker-ref-$n-")

    /** The numbers of the SMS with their start, end or reference in a file of the database. */
    private fun inFiles(s: CaptureStore): Set<Int> {
        val db = context.getDatabasePath(s.databaseName)
        val files = db.parentFile!!.listFiles { f -> f.name.startsWith(db.name) }!!
        assertTrue(db in files)
        return files.flatMap { f -> Regex("(?:marker|end|marker-ref)-(\\d+)-").findAll(String(f.readBytes(), Charsets.ISO_8859_1)).map { it.groupValues[1].toInt() } }.toSet()
    }

    /** What is left afterwards: the SMS of p1 from 100 on. */
    private fun fillAndDelete(s: CaptureStore) {
        for (n in 0 until 200) s.insertUnparsed(sms(n, "p1"))
        for (n in 200 until 260) s.inTransaction { s.insertUnparsed(sms(n, "p2")); s.enqueue("p2", report(n), t0) }
        for (n in 300 until 360) s.inTransaction { s.insertUnparsed(sms(n, "p3", "r$n")); s.enqueue("p3", report(n), t0) }
        assertEquals("the texts are found in the files", (0 until 260).toSet() + (300 until 360), inFiles(s))
        // In no order, so that what stays moves between pages.
        for (n in (0 until 100).sortedBy { it * 37 % 101 }) s.deleteUnparsed("u$n")
        s.deleteProfileData("p2")
        s.settle("p3", (300 until 360).map { report(it) to ReportResult("r$it", ReportResult.Outcome.ACCEPTED) }, t0, "shop")
        // T4.73: the references are kept to send them again, for three days.
        s.pruneSent("p3", t0.plusSeconds(73 * 3600))
        assertEquals((100 until 200).toSet(), s.unparsed().map { it.id.drop(1).toInt() }.toSet())
    }

    @Test
    fun theFilesHoldNoTextOfADeletedSms() {
        val s = store("deleted-text.db")
        fillAndDelete(s)
        assertEquals((100 until 200).toSet(), inFiles(s))
        val before = store("deleted-text-before.db", before = true)
        fillAndDelete(before)
        val left = inFiles(before) - (100 until 200)
        Log.i("AsancartDeleted", "API ${Build.VERSION.SDK_INT}: without the settings ${left.size} of 220 deleted texts are in the files")
        assertTrue("the test finds what stays", left.isNotEmpty())
    }

    /** No limit in time: an emulator's disk says little. The numbers are for the log. */
    @Test
    fun aDepositIsStillWrittenQuickly() {
        val now = store("write-time.db")
        val before = store("write-time-before.db", before = true)
        val ms = mapOf("now" to now, "before" to before).mapValues { mutableListOf<Double>() }
        fun write(s: CaptureStore, n: Int): Double {
            val start = SystemClock.elapsedRealtimeNanos()
            // As CaptureService writes a deposit; then the answer, which deletes its text.
            s.inTransaction {
                s.insertUnparsed(sms(n * 7 + 1, "p1", "r$n"))
                s.enqueue("p1", report(n), t0)
                s.markSeen("f$n", t0, null)
            }
            s.settle("p1", listOf(report(n) to ReportResult("r$n", ReportResult.Outcome.ACCEPTED)), t0)
            return (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        }
        for (n in 0 until 220) for ((name, s) in listOf("now" to now, "before" to before)) write(s, n).let { if (n >= 20) ms.getValue(name) += it }
        for ((name, all) in ms) Log.i("AsancartDeleted", "API ${Build.VERSION.SDK_INT}: a deposit and its answer, $name: median %.1f ms, 95 %% %.1f ms, most %.1f ms".format(java.util.Locale.ROOT, all.sorted()[all.size / 2], all.sorted()[all.size * 95 / 100], all.max()))
        assertEquals(200, now.sent().size)
    }
}
