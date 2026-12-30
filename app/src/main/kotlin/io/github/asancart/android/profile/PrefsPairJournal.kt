package io.github.asancart.android.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.asancart.android.core.profile.Leftover
import io.github.asancart.android.core.profile.PairJournal
import org.json.JSONObject

/**
 * [PairJournal] in its own preferences file: Profile and Device ids and the address of the service. No
 * code and no credential. An entry that can't be read is none.
 */
// commit(), not apply(): the entry must be on disk before Pair is sent, as the process can end at any moment.
@SuppressLint("ApplySharedPref")
class PrefsPairJournal(private val prefs: SharedPreferences) : PairJournal {
    override fun all(): Map<String, PairJournal.Entry> = prefs.all.mapNotNull { (key, v) ->
        runCatching { key to read(JSONObject(v as String)) }.getOrNull()
    }.toMap()

    override fun put(key: String, entry: PairJournal.Entry): Boolean = prefs.edit().putString(key, write(entry).toString()).commit()

    override fun remove(key: String) {
        if (prefs.contains(key)) prefs.edit().remove(key).commit()
    }

    private fun write(e: PairJournal.Entry) = JSONObject().put("service", e.service).apply {
        e.left?.let { put("left", JSONObject().put("service", it.service).put("device_id", it.deviceId).put("answer_lost", it.answerLost).put("replaced", it.replaced)) }
        e.running?.let { put("running", JSONObject().put("device_id", it.deviceId).put("credential_lost", it.credentialLost)) }
    }

    private fun read(o: JSONObject) = PairJournal.Entry(
        service = o.getString("service"),
        left = o.optJSONObject("left")?.let { Leftover(it.getString("service"), it.deviceId(), it.getBoolean("answer_lost"), it.getBoolean("replaced")) },
        running = o.optJSONObject("running")?.let { PairJournal.Running(it.deviceId(), it.getBoolean("credential_lost")) },
    )

    private fun JSONObject.deviceId(): String? = if (has("device_id")) getString("device_id") else null

    companion object {
        const val PREFS = "pairing"

        fun of(context: Context) = PrefsPairJournal(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
