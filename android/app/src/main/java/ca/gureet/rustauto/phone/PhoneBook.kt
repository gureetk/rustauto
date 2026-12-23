package ca.gureet.rustauto.phone

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executors

data class Contact(val name: String, val number: String, val starred: Boolean)

enum class CallKind { INCOMING, OUTGOING, MISSED }

data class RecentCall(val number: String, val name: String?, val kind: CallKind, val timeMs: Long, val count: Int = 1)

/**
 * Whether [a] and [b] are the same number however they're written, read in
 * [country]. Android 10 and 11 don't have `areSamePhoneNumber`, and calling
 * it there closes the app, so they use the older comparison, which matches
 * on the last digits.
 */
internal fun sameNumber(a: String, b: String, country: String): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        PhoneNumberUtils.areSamePhoneNumber(a, b, country)
    } else {
        @Suppress("DEPRECATION")
        PhoneNumberUtils.compare(a, b)
    }

/**
 * The phone's contacts (`READ_CONTACTS`) and call history (`READ_CALL_LOG`),
 * read on a background thread when the phone screen opens. On GrapheneOS,
 * Contact Scopes limits what the contacts query returns, and that's fine.
 * Names and numbers stay in memory and are never logged.
 */
class PhoneBook(private val context: Context, private val onChanged: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val background = BackgroundLoad(Executors.newSingleThreadExecutor()) { main.post(it) }
    private val names = mutableMapOf<String, String?>()

    /** [contacts] by number. Built in the [background], replaced on the main thread. */
    private var index = NameIndex(emptyList()) { _, _ -> false }

    var contacts: List<Contact> = emptyList()
        private set
    var recents: List<RecentCall> = emptyList()
        private set
    var canReadContacts = false
        private set
    var canReadCallLog = false
        private set

    fun refresh() {
        canReadContacts = CallCenter.granted(context, Manifest.permission.READ_CONTACTS)
        canReadCallLog = CallCenter.granted(context, Manifest.permission.READ_CALL_LOG)
        val readContacts = canReadContacts
        val readLog = canReadCallLog
        background.run({
            val loadedContacts = if (readContacts) safely("contacts") { loadContacts() } else emptyList()
            val loadedRecents = if (readLog) safely("call history") { loadRecents() } else emptyList()
            val country = countryIso()
            val loadedIndex = NameIndex(loadedContacts) { contact, number -> sameNumber(contact, number, country) }
            // Matched here so the list draws without comparing numbers. The
            // ones not found are left to nameFor, which asks the provider.
            val found = loadedRecents.map { it.number }.distinct()
                .mapNotNull { number -> loadedIndex.nameFor(number)?.let { number to it } }
            Loaded(loadedContacts, loadedRecents, loadedIndex, found)
        }) { loaded ->
            contacts = loaded.contacts
            recents = loaded.recents
            index = loaded.index
            names.clear()
            names.putAll(loaded.names)
            onChanged()
        }
    }

    /** What [refresh] read. */
    private class Loaded(
        val contacts: List<Contact>,
        val recents: List<RecentCall>,
        val index: NameIndex,
        /** The names found for [recents], by number. */
        val names: List<Pair<String, String>>,
    )

    /**
     * The contact name for [address], if it's in [contacts]; otherwise the
     * contacts provider's own lookup runs in the background, which matches
     * numbers however they're written (+1 and the area code or not), and
     * [onChanged] fires if it finds one. An address that isn't a plain
     * number is compared with [contacts] in the background too. Main
     * thread; cached per number.
     */
    fun nameFor(address: String?): String? {
        val number = CallerNumber.of(address) ?: return null
        if (number in names) return names[number]
        val index = index
        val quick = index.isQuick(number)
        val found = if (quick) index.nameFor(number) else null
        names[number] = found
        if (found == null && canReadContacts) {
            background.run({
                try {
                    (if (quick) null else index.nameFor(number)) ?: lookUp(number)
                } catch (e: RuntimeException) {
                    null
                }
            }) { looked ->
                if (looked != null) {
                    names[number] = looked
                    onChanged()
                }
            }
        }
        return found
    }

    /** The contacts provider's match for [number] (Contact Scopes on GrapheneOS limits what it sees). Worker thread. */
    private fun lookUp(number: String): String? {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return CallerNumber.realName(c.getString(0))
        }
        return null
    }

    /** The country numbers are read in: the network's or SIM's, else the phone's region setting. Worker thread. */
    private fun countryIso(): String {
        val tm = context.getSystemService(TelephonyManager::class.java)
        val iso = try {
            tm?.networkCountryIso?.takeIf { it.isNotBlank() } ?: tm?.simCountryIso?.takeIf { it.isNotBlank() }
        } catch (e: RuntimeException) {
            null
        }
        return (iso ?: Locale.getDefault().country).uppercase(Locale.ROOT)
    }

    fun stop() {
        background.close()
    }

    private fun <T> safely(what: String, load: () -> List<T>): List<T> = try {
        load()
    } catch (e: RuntimeException) {
        Log.w("rustauto", "phone: couldn't read $what (${e.javaClass.simpleName})")
        emptyList()
    }

    private fun loadContacts(): List<Contact> {
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
        )
        val sort = "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, " +
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC, " +
            "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC"
        val seen = mutableSetOf<Long>()
        val out = mutableListOf<Contact>()
        context.contentResolver.query(phone, projection, null, null, sort)?.use { c ->
            while (c.moveToNext() && out.size < MAX_CONTACTS) {
                val id = c.getLong(0)
                val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                val number = c.getString(2)?.takeIf { it.isNotBlank() } ?: continue
                // One row per contact: its primary number, else the first.
                if (!seen.add(id)) continue
                out += Contact(name, number, starred = c.getInt(3) != 0)
            }
        }
        return out
    }

    private fun loadRecents(): List<RecentCall> {
        val uri = CallLog.Calls.CONTENT_URI.buildUpon()
            .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, RECENTS_READ.toString())
            .build()
        val projection = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE)
        val rows = mutableListOf<RecentCall>()
        context.contentResolver.query(uri, projection, null, null, "${CallLog.Calls.DATE} DESC")?.use { c ->
            while (c.moveToNext()) {
                val number = CallerNumber.of(c.getString(0)) ?: continue
                val kind = when (c.getInt(2)) {
                    CallLog.Calls.OUTGOING_TYPE -> CallKind.OUTGOING
                    CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> CallKind.MISSED
                    else -> CallKind.INCOMING
                }
                rows += RecentCall(number, CallerNumber.realName(c.getString(1)), kind, c.getLong(3))
            }
        }
        return collapse(rows).take(MAX_RECENTS)
    }

    companion object {
        const val MAX_CONTACTS = 2000
        const val MAX_RECENTS = 50
        const val RECENTS_READ = 200

        /** Back-to-back calls with the same number and kind become one row with a count, as dialers show them. */
        fun collapse(rows: List<RecentCall>): List<RecentCall> {
            val out = mutableListOf<RecentCall>()
            for (row in rows) {
                val last = out.lastOrNull()
                if (last != null && last.number == row.number && last.kind == row.kind) {
                    out[out.lastIndex] = last.copy(count = last.count + 1)
                } else {
                    out += row
                }
            }
            return out
        }
    }
}
