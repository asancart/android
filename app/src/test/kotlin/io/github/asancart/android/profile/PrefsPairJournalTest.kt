package io.github.asancart.android.profile

import android.content.Context
import io.github.asancart.android.core.profile.Leftover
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
        val url = "https://pay.example.com:8443/shop"
        val entries = mapOf(
            "p1" to PairJournal.Entry(url, running = PairJournal.Running(null, credentialLost = false, "Galaxy")),
            "p2" to PairJournal.Entry(url, Leftover("https://api.example.test", setOf("گوشی صندوق", "SM-A546E K7QM"), answerLost = true), PairJournal.Running("1", credentialLost = true, "Galaxy", oldName = "Old")),
            "p3" to PairJournal.Entry(url, Leftover(url, emptySet(), answerLost = false, replaced = true)),
            "elsewhere:$url" to PairJournal.Entry(url, Leftover(url, setOf("Galaxy"), answerLost = false)),
        )
        for ((id, e) in entries) assertTrue(journal().put(id, e))
        assertEquals(entries, journal().all())
        entries.keys.forEach { journal().remove(it) }
        assertTrue(journal().all().isEmpty())
    }

    @Test
    fun whatCannotBeReadIsNoEntry() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(PrefsPairJournal.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("p1", "1|dev-1").putString("p2", "{}").putInt("p3", 1).commit()
        journal().put("p4", PairJournal.Entry("https://pay.example.com"))
        assertEquals(setOf("p4"), journal().all().keys)
    }
}
