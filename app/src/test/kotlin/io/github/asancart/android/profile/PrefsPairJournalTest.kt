package io.github.asancart.android.profile

import io.github.asancart.android.core.profile.PairJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** T4.22: what the next process learns of a Pair the last one didn't see the end of. */
@RunWith(RobolectricTestRunner::class)
class PrefsPairJournalTest {
    private fun journal() = PrefsPairJournal.of(RuntimeEnvironment.getApplication())

    @Test
    fun entriesAreReadBack() {
        val entries = mapOf(
            "p1" to PairJournal.Entry(lostBefore = false, deviceId = null),
            "p2" to PairJournal.Entry(lostBefore = true, deviceId = "dev-1"),
            "p3" to PairJournal.Entry(lostBefore = false, deviceId = "1"),
            "p4" to PairJournal.LEFTOVER,
        )
        for ((id, e) in entries) journal().put(id, e)
        assertEquals(entries, journal().all())
        entries.keys.forEach { journal().remove(it) }
        assertTrue(journal().all().isEmpty())
    }
}
