package com.sovereignvoice.granna.learn

import android.content.Context
import android.util.Log
import com.sovereignvoice.granna.match.TextNormalizer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers how Granna actually says each name.
 *
 * A speech recognizer's mistakes on a particular speaker are consistent. If
 * "Marjorie" comes back as "large story" once, it will come back as "large
 * story" most times. Nothing in a phonetic algorithm can bridge that gap cold —
 * but it only has to be corrected once.
 *
 * Every time she confirms a call, whatever the recognizer heard is filed
 * against that contact. Over a week or two the app converges on her voice
 * rather than expecting her voice to converge on the app.
 *
 * Also tracks our own call counts, because the platform's TIMES_CONTACTED
 * column stopped being maintained in Android 10 and now reports nothing useful.
 */
class AliasStore(context: Context) {

    private companion object {
        const val TAG = "AliasStore"
        const val PREFS = "granna_learned"
        const val KEY_ALIASES = "aliases"
        const val KEY_CALL_COUNTS = "call_counts"
        const val KEY_LAST_CALLED = "last_called"

        /** Per contact. Old entries are evicted first. */
        const val MAX_ALIASES_PER_CONTACT = 12

        /** Too short to be a name; would match far too much. */
        const val MIN_ALIAS_LENGTH = 3
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ── Aliases ──────────────────────────────────────────────────────────────

    fun aliasesFor(contactId: Long): List<String> =
        readAliases()[contactId].orEmpty()

    fun allAliases(): Map<Long, List<String>> = readAliases()

    /**
     * Files [spoken] as meaning [contactId].
     *
     * Rejects anything that is pure filler, too short, or already known — an
     * alias list full of "call" would poison every future match.
     */
    fun learn(contactId: Long, spoken: String) {
        val normalized = TextNormalizer.normalize(spoken)
        val phrase = normalized.content
        if (phrase.length < MIN_ALIAS_LENGTH) return
        if (normalized.isBlank) return

        val all = readAliases().toMutableMap()
        val existing = all[contactId].orEmpty().toMutableList()
        if (existing.any { it.equals(phrase, ignoreCase = true) }) return

        existing.add(phrase)
        while (existing.size > MAX_ALIASES_PER_CONTACT) existing.removeAt(0)
        all[contactId] = existing

        writeAliases(all)
        Log.i(TAG, "Learned \"$phrase\" -> contact $contactId")
    }

    /**
     * Learns several hypotheses at once.
     *
     * [limit] caps how many are taken. The default of three is right for a
     * single spoken turn, where the recogniser's alternatives are variations on
     * one utterance and letting them all in would crowd out earlier learning.
     * A restore from backup passes a higher limit, since those entries were
     * each earned separately.
     */
    fun learnAll(contactId: Long, spokenVariants: Collection<String>, limit: Int = 3) {
        spokenVariants
            .map { TextNormalizer.normalize(it).content }
            .filter { it.length >= MIN_ALIAS_LENGTH }
            .distinct()
            .take(limit.coerceAtLeast(1))
            .forEach { learn(contactId, it) }
    }

    fun forget(contactId: Long) {
        val all = readAliases().toMutableMap()
        all.remove(contactId)
        writeAliases(all)
    }

    fun forgetAll() {
        prefs.edit().remove(KEY_ALIASES).apply()
    }

    // ── Call history ─────────────────────────────────────────────────────────

    fun recordCall(contactId: Long) {
        val counts = readLongMap(KEY_CALL_COUNTS).toMutableMap()
        counts[contactId] = (counts[contactId] ?: 0L) + 1L
        writeLongMap(KEY_CALL_COUNTS, counts)

        val last = readLongMap(KEY_LAST_CALLED).toMutableMap()
        last[contactId] = System.currentTimeMillis()
        writeLongMap(KEY_LAST_CALLED, last)
    }

    fun callCounts(): Map<Long, Long> = readLongMap(KEY_CALL_COUNTS)

    fun lastCalled(): Map<Long, Long> = readLongMap(KEY_LAST_CALLED)

    /**
     * Folds a restored call count into the current one, keeping whichever is
     * larger rather than adding them — re-importing the same backup twice
     * should not invent call history that never happened.
     */
    fun mergeCallCount(contactId: Long, count: Long, lastCalledAt: Long) {
        val counts = readLongMap(KEY_CALL_COUNTS).toMutableMap()
        counts[contactId] = maxOf(counts[contactId] ?: 0L, count)
        writeLongMap(KEY_CALL_COUNTS, counts)

        if (lastCalledAt > 0) {
            val last = readLongMap(KEY_LAST_CALLED).toMutableMap()
            last[contactId] = maxOf(last[contactId] ?: 0L, lastCalledAt)
            writeLongMap(KEY_LAST_CALLED, last)
        }
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    private fun readAliases(): Map<Long, List<String>> {
        val raw = prefs.getString(KEY_ALIASES, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            buildMap {
                for (key in obj.keys()) {
                    val id = key.toLongOrNull() ?: continue
                    val arr = obj.optJSONArray(key) ?: continue
                    val list = (0 until arr.length()).mapNotNull { arr.optString(it, null) }
                    if (list.isNotEmpty()) put(id, list)
                }
            }
        } catch (e: Exception) {
            // A corrupt store must never stop her making a call.
            Log.e(TAG, "Could not read aliases; starting fresh", e)
            emptyMap()
        }
    }

    private fun writeAliases(map: Map<Long, List<String>>) {
        try {
            val obj = JSONObject()
            for ((id, list) in map) obj.put(id.toString(), JSONArray(list))
            prefs.edit().putString(KEY_ALIASES, obj.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Could not save aliases", e)
        }
    }

    private fun readLongMap(key: String): Map<Long, Long> {
        val raw = prefs.getString(key, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            buildMap {
                for (k in obj.keys()) {
                    val id = k.toLongOrNull() ?: continue
                    put(id, obj.optLong(k, 0L))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not read $key", e)
            emptyMap()
        }
    }

    private fun writeLongMap(key: String, map: Map<Long, Long>) {
        try {
            val obj = JSONObject()
            for ((id, v) in map) obj.put(id.toString(), v)
            prefs.edit().putString(key, obj.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Could not save $key", e)
        }
    }
}
