package io.github.asancart.android.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.asancart.android.core.profile.PairJournal

/**
 * [PairJournal] in its own preferences file: a Profile id, whether a Device may be listed already, and
 * the Device id before this Pair. No code and no credential.
 */
// commit(), not apply(): the entry must be on disk before Pair is sent, as the process can end at any moment.
@SuppressLint("ApplySharedPref")
class PrefsPairJournal(private val prefs: SharedPreferences) : PairJournal {
    override fun all(): Map<String, PairJournal.Entry> = prefs.all.mapNotNull { (id, v) ->
        (v as? String)?.let { id to PairJournal.Entry(lostBefore = it.startsWith("1"), deviceId = it.drop(1).ifEmpty { null }) }
    }.toMap()

    override fun put(profileId: String, entry: PairJournal.Entry) {
        prefs.edit().putString(profileId, (if (entry.lostBefore) "1" else "0") + entry.deviceId.orEmpty()).commit()
    }

    override fun remove(profileId: String) {
        if (prefs.contains(profileId)) prefs.edit().remove(profileId).commit()
    }

    companion object {
        fun of(context: Context) = PrefsPairJournal(context.getSharedPreferences("pairing", Context.MODE_PRIVATE))
    }
}
