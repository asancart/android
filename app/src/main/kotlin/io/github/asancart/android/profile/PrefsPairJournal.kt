package io.github.asancart.android.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.asancart.android.core.profile.Leftover
import io.github.asancart.android.core.profile.PairJournal
import org.json.JSONArray
import org.json.JSONObject

/**
 * [PairJournal] in its own preferences file: Profile and Device ids, Device names and the address of the
 * service. No code and no credential. An entry that can't be read is none.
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
        e.left?.let { put("left", JSONObject().put("service", it.service).put("names", JSONArray(it.names.toList())).put("answer_lost", it.answerLost).put("replaced", it.replaced)) }
        e.running?.let { put("running", JSONObject().put("device_id", it.deviceId).put("credential_lost", it.credentialLost).put("new_name", it.newName).put("old_name", it.oldName)) }
    }

    private fun read(o: JSONObject) = PairJournal.Entry(
        service = o.getString("service"),
        left = o.optJSONObject("left")?.let { Leftover(it.getString("service"), it.nameSet(), it.getBoolean("answer_lost"), it.getBoolean("replaced")) },
        running = o.optJSONObject("running")?.let { PairJournal.Running(it.str("device_id"), it.getBoolean("credential_lost"), it.str("new_name").orEmpty(), it.str("old_name")) },
    )

    private fun JSONObject.str(key: String): String? = if (has(key)) getString(key) else null

    private fun JSONObject.nameSet(): Set<String> = optJSONArray("names")?.let { a -> (0 until a.length()).map(a::getString).toSet() }.orEmpty()

    companion object {
        const val PREFS = "pairing"

        fun of(context: Context) = PrefsPairJournal(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
