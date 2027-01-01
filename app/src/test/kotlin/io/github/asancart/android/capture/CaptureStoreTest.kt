package io.github.asancart.android.capture

import android.content.Context
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class CaptureStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** T4.67. What the files hold is checked on real Android versions: `DeletedTextDeviceTest`. */
    @Test
    fun theDatabaseWipesWhatIsDeletedAndKeepsNoJournal() {
        val store = CaptureStore(context, "wipe.db")
        for (db in listOf(store.writableDatabase, store.readableDatabase)) {
            fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use { c -> c.moveToFirst(); c.getString(0) }
            assertEquals("1", pragma("secure_delete"))
            assertEquals("truncate", pragma("journal_mode"))
        }
        store.insertUnparsed(UnparsedSms("u1", "p1", "700717", "text", Instant.EPOCH, UnparsedReason.NO_TEMPLATE_MATCHED, null, emptyList()))
        store.close()
        assertEquals(listOf("text"), CaptureStore(context, "wipe.db").unparsed().map { it.body })
    }
}
