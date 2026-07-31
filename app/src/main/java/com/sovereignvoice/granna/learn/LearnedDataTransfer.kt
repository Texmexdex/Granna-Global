package com.sovereignvoice.granna.learn

import android.content.Context
import android.net.Uri
import android.util.Log
import com.sovereignvoice.granna.contacts.ContactRepository
import com.sovereignvoice.granna.match.MatchTarget
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Backup and restore for everything the app has learned about her voice.
 *
 * Without this, the learned pronunciations are trapped. They live in the app's
 * private storage, which Android deletes on uninstall and which nothing short
 * of root can reach — so changing signing key, replacing the phone, or a
 * factory reset would mean sitting down and teaching it all over again.
 *
 * **Entries are keyed by phone number, not by contact ID.** Contact IDs are
 * assigned by each device's own contacts database and mean nothing anywhere
 * else, so an ID-keyed backup would restore onto a different phone as garbage.
 * Numbers are matched on their last seven digits, which survives the various
 * ways the same number gets written down.
 *
 * The file is plain readable JSON on purpose: you can open it, see exactly what
 * it thinks she says, and correct it by hand if something is obviously wrong.
 */
class LearnedDataTransfer(private val context: Context) {

    private companion object {
        const val TAG = "LearnedDataTransfer"
        const val FORMAT = "granna-learned"
        const val VERSION = 1
        const val NUMBER_TAIL = 7
    }

    private val aliasStore = AliasStore(context)

    data class ImportResult(
        val contactsMatched: Int,
        val aliasesRestored: Int,
        val contactsNotFound: List<String>
    )

    /** Default filename, dated so successive backups don't overwrite. */
    fun suggestedFileName(): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return "granna-learned-$stamp.json"
    }

    // ── Export ───────────────────────────────────────────────────────────────

    fun exportTo(uri: Uri): Boolean {
        return try {
            val json = buildExport()
            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: return false
            stream.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Export failed", e)
            false
        }
    }

    private fun buildExport(): String {
        val contacts = ContactRepository(context).refresh().associateBy { it.id }
        val aliases = aliasStore.allAliases()
        val counts = aliasStore.callCounts()
        val lastCalled = aliasStore.lastCalled()

        val entries = JSONArray()
        // Include anyone with either learned aliases or a call history worth
        // carrying across; both are things she built up by using it.
        for (id in (aliases.keys + counts.keys).distinct()) {
            val contact = contacts[id]
            val entry = JSONObject().apply {
                put("name", contact?.displayName ?: "")
                put("numbers", JSONArray(contact?.numbers?.map { it.number } ?: emptyList<String>()))
                put("aliases", JSONArray(aliases[id].orEmpty()))
                put("callCount", counts[id] ?: 0L)
                put("lastCalled", lastCalled[id] ?: 0L)
            }
            // A record with no way to identify the person is not restorable.
            if (entry.getJSONArray("numbers").length() == 0 &&
                entry.getString("name").isBlank()
            ) continue
            entries.put(entry)
        }

        return JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("contacts", entries)
        }.toString(2)
    }

    // ── Import ───────────────────────────────────────────────────────────────

    /**
     * Restores from [uri], merging with anything already learned.
     *
     * Merging rather than replacing is deliberate: restoring an older backup
     * should never silently delete pronunciations she has taught it since.
     */
    fun importFrom(uri: Uri): ImportResult? {
        return try {
            readAndApply(uri)
        } catch (e: Exception) {
            Log.e(TAG, "Import failed", e)
            null
        }
    }

    private fun readAndApply(uri: Uri): ImportResult? {
        val text = context.contentResolver.openInputStream(uri)?.use {
            it.readBytes().toString(Charsets.UTF_8)
        } ?: return null

        val root = JSONObject(text)
        if (root.optString("format") != FORMAT) {
            Log.w(TAG, "Not a Granna backup file")
            return null
        }

        val contacts = ContactRepository(context).refresh()
        val byNumber = buildMap<String, MatchTarget> {
            for (c in contacts) for (n in c.numbers) put(tail(n.number), c)
        }
        val byName = contacts.associateBy { it.displayName.trim().lowercase() }

        var matched = 0
        var restored = 0
        val missing = mutableListOf<String>()

        val entries = root.optJSONArray("contacts") ?: JSONArray()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val name = entry.optString("name")

            val target = resolve(entry, byNumber, byName)
            if (target == null) {
                if (name.isNotBlank()) missing.add(name)
                continue
            }
            matched++

            val aliases = entry.optJSONArray("aliases") ?: JSONArray()
            val list = (0 until aliases.length()).mapNotNull { aliases.optString(it, null) }
            aliasStore.learnAll(target.id, list, limit = list.size)
            restored += list.size

            val count = entry.optLong("callCount", 0L)
            if (count > 0) aliasStore.mergeCallCount(target.id, count, entry.optLong("lastCalled", 0L))
        }

        return ImportResult(matched, restored, missing)
    }

    /** Number first, since it survives a rename; display name as a fallback. */
    private fun resolve(
        entry: JSONObject,
        byNumber: Map<String, MatchTarget>,
        byName: Map<String, MatchTarget>
    ): MatchTarget? {
        val numbers = entry.optJSONArray("numbers") ?: JSONArray()
        for (i in 0 until numbers.length()) {
            val n = numbers.optString(i, null) ?: continue
            byNumber[tail(n)]?.let { return it }
        }
        val name = entry.optString("name").trim().lowercase()
        return if (name.isNotEmpty()) byName[name] else null
    }

    private fun tail(number: String): String {
        val digits = number.filter { it.isDigit() }
        return if (digits.length <= NUMBER_TAIL) digits else digits.takeLast(NUMBER_TAIL)
    }
}
