package com.sovereignvoice.granna.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CallLog
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.sovereignvoice.granna.learn.AliasStore
import com.sovereignvoice.granna.match.MatchTarget
import com.sovereignvoice.granna.match.PhoneNumber
import kotlin.math.ln
import kotlin.math.min

/**
 * Loads contacts into the flat, matchable form the recogniser path needs.
 *
 * Improvements over the original single-query version:
 *  - one entry per person rather than one per phone row, so a contact synced
 *    from three accounts no longer competes with itself
 *  - structured given/family names, nicknames and organisations, not just the
 *    display name
 *  - a familiarity prior built from her actual call history, so among several
 *    plausible matches the person she rings every week wins
 */
class ContactRepository(private val context: Context) {

    private companion object {
        const val TAG = "ContactRepository"
        /** Compare numbers by their last N digits, ignoring country/area prefixes. */
        const val NUMBER_TAIL = 7
    }

    private val aliasStore = AliasStore(context)

    @Volatile
    private var cache: List<MatchTarget>? = null

    /** Cached view. Call [refresh] after the contact list may have changed. */
    fun contacts(): List<MatchTarget> = cache ?: load().also { cache = it }

    fun refresh(): List<MatchTarget> = load().also { cache = it }

    fun findById(id: Long): MatchTarget? = contacts().firstOrNull { it.id == id }

    /** Contacts ordered by how often she calls them — used by scanning mode. */
    fun byFamiliarity(): List<MatchTarget> =
        contacts().sortedWith(
            compareByDescending<MatchTarget> { it.prior }.thenBy { it.displayName }
        )

    // ── Loading ──────────────────────────────────────────────────────────────

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun load(): List<MatchTarget> {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
            Log.w(TAG, "READ_CONTACTS not granted; no contacts available")
            return emptyList()
        }

        return try {
            val builders = loadPhoneNumbers()
            if (builders.isEmpty()) return emptyList()

            applyStructuredNames(builders)
            applyNicknames(builders)
            applyOrganizations(builders)

            val callCounts = loadCallFrequency(builders)
            val ownCounts = aliasStore.callCounts()
            val aliases = aliasStore.allAliases()

            // Combine platform call history with calls this app placed itself.
            val combined = buildMap<Long, Double> {
                for ((id, n) in callCounts) put(id, (get(id) ?: 0.0) + n)
                for ((id, n) in ownCounts) put(id, (get(id) ?: 0.0) + n * 2.0)
            }
            val busiest = combined.values.maxOrNull() ?: 0.0

            builders.values.map { b ->
                MatchTarget(
                    id = b.id,
                    displayName = b.displayName,
                    givenName = b.givenName,
                    familyName = b.familyName,
                    nicknames = b.nicknames.toList(),
                    organization = b.organization,
                    numbers = b.numbers.toList(),
                    learnedAliases = aliases[b.id].orEmpty(),
                    prior = familiarity(combined[b.id] ?: 0.0, busiest, b.starred),
                    hasPhoto = b.hasPhoto
                )
            }.sortedBy { it.displayName }
        } catch (e: Exception) {
            // Never let a contacts-provider quirk become a failed call.
            Log.e(TAG, "Failed to load contacts", e)
            emptyList()
        }
    }

    /**
     * Familiarity in 0..1.
     *
     * Log-scaled so the difference between 1 and 5 calls counts for more than
     * the difference between 60 and 100 — she has a handful of people she rings
     * constantly, and they should all sit near the top.
     */
    private fun familiarity(calls: Double, busiest: Double, starred: Boolean): Double {
        val fromCalls = if (busiest <= 0.0 || calls <= 0.0) {
            0.0
        } else {
            min(1.0, ln(1.0 + calls) / ln(1.0 + busiest))
        }
        val fromStar = if (starred) 0.35 else 0.0
        return min(1.0, fromCalls * 0.8 + fromStar)
    }

    // ── Provider queries ─────────────────────────────────────────────────────

    private class Builder(val id: Long) {
        var displayName: String = ""
        var givenName: String = ""
        var familyName: String = ""
        var organization: String = ""
        var starred: Boolean = false
        var hasPhoto: Boolean = false
        val nicknames = linkedSetOf<String>()
        val numbers = mutableListOf<PhoneNumber>()
    }

    private inline fun query(
        uri: android.net.Uri,
        projection: Array<String>,
        selection: String? = null,
        args: Array<String>? = null,
        sortOrder: String? = null,
        block: (Cursor) -> Unit
    ) {
        try {
            context.contentResolver.query(uri, projection, selection, args, sortOrder)?.use(block)
        } catch (e: Exception) {
            Log.e(TAG, "Query failed for $uri", e)
        }
    }

    private fun loadPhoneNumbers(): LinkedHashMap<Long, Builder> {
        val out = LinkedHashMap<Long, Builder>()
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
            ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.PHOTO_URI
        )

        query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols,
            sortOrder = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY + " ASC"
        ) { c ->
            val idIdx = c.getColumnIndex(cols[0])
            val nameIdx = c.getColumnIndex(cols[1])
            val numIdx = c.getColumnIndex(cols[2])
            val typeIdx = c.getColumnIndex(cols[3])
            val labelIdx = c.getColumnIndex(cols[4])
            val primaryIdx = c.getColumnIndex(cols[5])
            val starredIdx = c.getColumnIndex(cols[6])
            val photoIdx = c.getColumnIndex(cols[7])

            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                val name = c.getStringOrNull(nameIdx)?.trim().orEmpty()
                val rawNumber = c.getStringOrNull(numIdx)?.trim().orEmpty()
                val number = sanitizeNumber(rawNumber)
                if (name.isEmpty() || number.isEmpty()) continue

                val b = out.getOrPut(id) { Builder(id) }
                if (b.displayName.isEmpty()) b.displayName = name
                if (starredIdx >= 0 && c.getInt(starredIdx) == 1) b.starred = true
                if (photoIdx >= 0 && !c.getStringOrNull(photoIdx).isNullOrEmpty()) b.hasPhoto = true

                // Several accounts often hold the same number in different formats.
                if (b.numbers.none { sameNumber(it.number, number) }) {
                    b.numbers.add(
                        PhoneNumber(
                            number = number,
                            label = phoneLabel(
                                if (typeIdx >= 0) c.getInt(typeIdx) else 0,
                                c.getStringOrNull(labelIdx)
                            ),
                            isPrimary = primaryIdx >= 0 && c.getInt(primaryIdx) == 1
                        )
                    )
                }
            }
        }
        return out
    }

    private fun applyStructuredNames(builders: Map<Long, Builder>) {
        val cols = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
            ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME
        )
        query(
            ContactsContract.Data.CONTENT_URI, cols,
            selection = "${ContactsContract.Data.MIMETYPE} = ?",
            args = arrayOf(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
        ) { c ->
            val idIdx = c.getColumnIndex(cols[0])
            val givenIdx = c.getColumnIndex(cols[1])
            val familyIdx = c.getColumnIndex(cols[2])
            while (c.moveToNext()) {
                val b = builders[c.getLong(idIdx)] ?: continue
                c.getStringOrNull(givenIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { if (b.givenName.isEmpty()) b.givenName = it }
                c.getStringOrNull(familyIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { if (b.familyName.isEmpty()) b.familyName = it }
            }
        }

        // Fall back to splitting the display name when no structured row exists.
        for (b in builders.values) {
            if (b.givenName.isEmpty() && b.displayName.isNotEmpty()) {
                val parts = b.displayName.split(' ').filter { it.isNotBlank() }
                b.givenName = parts.firstOrNull().orEmpty()
                if (b.familyName.isEmpty() && parts.size > 1) b.familyName = parts.last()
            }
        }
    }

    private fun applyNicknames(builders: Map<Long, Builder>) {
        val cols = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.CommonDataKinds.Nickname.NAME
        )
        query(
            ContactsContract.Data.CONTENT_URI, cols,
            selection = "${ContactsContract.Data.MIMETYPE} = ?",
            args = arrayOf(ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE)
        ) { c ->
            val idIdx = c.getColumnIndex(cols[0])
            val nameIdx = c.getColumnIndex(cols[1])
            while (c.moveToNext()) {
                val b = builders[c.getLong(idIdx)] ?: continue
                c.getStringOrNull(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { b.nicknames.add(it) }
            }
        }
    }

    private fun applyOrganizations(builders: Map<Long, Builder>) {
        val cols = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.CommonDataKinds.Organization.COMPANY
        )
        query(
            ContactsContract.Data.CONTENT_URI, cols,
            selection = "${ContactsContract.Data.MIMETYPE} = ?",
            args = arrayOf(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
        ) { c ->
            val idIdx = c.getColumnIndex(cols[0])
            val companyIdx = c.getColumnIndex(cols[1])
            while (c.moveToNext()) {
                val b = builders[c.getLong(idIdx)] ?: continue
                c.getStringOrNull(companyIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { if (b.organization.isEmpty()) b.organization = it }
            }
        }
    }

    /**
     * Counts recent calls per contact.
     *
     * The obvious source — ContactsContract's TIMES_CONTACTED — was frozen in
     * Android 10 and now returns nothing useful, so we read the call log
     * directly and match on number. Optional: if the permission is refused the
     * app still works, it just loses the tie-breaking signal.
     */
    private fun loadCallFrequency(builders: Map<Long, Builder>): Map<Long, Double> {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) {
            Log.i(TAG, "READ_CALL_LOG not granted; falling back to starred contacts")
            return emptyMap()
        }

        // number tail -> contact id, built from the contacts loaded in this pass
        val numberIndex = mutableMapOf<String, Long>()
        for (b in builders.values) {
            for (n in b.numbers) numberIndex[tail(n.number)] = b.id
        }
        if (numberIndex.isEmpty()) return emptyMap()

        val counts = mutableMapOf<Long, Double>()
        val cols = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE)
        val cutoff = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000

        query(
            CallLog.Calls.CONTENT_URI, cols,
            selection = "${CallLog.Calls.DATE} > ?",
            args = arrayOf(cutoff.toString()),
            sortOrder = "${CallLog.Calls.DATE} DESC LIMIT 500"
        ) { c ->
            val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
            val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
            while (c.moveToNext()) {
                val number = c.getStringOrNull(numIdx) ?: continue
                val id = numberIndex[tail(sanitizeNumber(number))] ?: continue
                // Someone she rings is a stronger signal than someone who rings her.
                val weight = if (typeIdx >= 0 && c.getInt(typeIdx) == CallLog.Calls.OUTGOING_TYPE) 1.5 else 1.0
                counts[id] = (counts[id] ?: 0.0) + weight
            }
        }
        return counts
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun Cursor.getStringOrNull(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null

    private fun sanitizeNumber(raw: String): String {
        // Keep digits, a leading +, and pause/wait characters used by extensions.
        val kept = raw.filterIndexed { i, ch ->
            ch.isDigit() || (ch == '+' && i == 0) || ch == ',' || ch == ';' || ch == '#' || ch == '*'
        }
        return kept.trim()
    }

    private fun tail(number: String): String {
        val digits = number.filter { it.isDigit() }
        return if (digits.length <= NUMBER_TAIL) digits else digits.takeLast(NUMBER_TAIL)
    }

    private fun sameNumber(a: String, b: String): Boolean = tail(a) == tail(b) && tail(a).isNotEmpty()

    private fun phoneLabel(type: Int, custom: String?): String = when (type) {
        ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "mobile"
        ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "home"
        ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "work"
        ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> "main"
        ContactsContract.CommonDataKinds.Phone.TYPE_OTHER -> ""
        ContactsContract.CommonDataKinds.Phone.TYPE_CUSTOM -> custom?.lowercase().orEmpty()
        else -> ""
    }
}
