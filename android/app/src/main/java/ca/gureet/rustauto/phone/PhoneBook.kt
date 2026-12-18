package ca.gureet.rustauto.phone

import android.Manifest
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executors

data class Contact(val name: String, val number: String, val starred: Boolean)

enum class CallKind { INCOMING, OUTGOING, MISSED }

data class RecentCall(val number: String, val name: String?, val kind: CallKind, val timeMs: Long, val count: Int = 1)

/**
 * The phone's contacts (`READ_CONTACTS`) and call history (`READ_CALL_LOG`),
 * read on a background thread when the phone screen opens. On GrapheneOS,
 * Contact Scopes limits what the contacts query returns, and that's fine.
 * Names and numbers stay in memory and are never logged.
 */
class PhoneBook(private val context: Context, private val onChanged: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val names = mutableMapOf<String, String?>()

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
        worker.execute {
            val loadedContacts = if (readContacts) safely("contacts") { loadContacts() } else emptyList()
            val loadedRecents = if (readLog) safely("call history") { loadRecents() } else emptyList()
            main.post {
                contacts = loadedContacts
                recents = loadedRecents
                names.clear()
                onChanged()
            }
        }
    }

    /** The contact name for [number], if it's in [contacts]. Main thread; cached per number. */
    fun nameFor(number: String?): String? {
        if (number.isNullOrBlank()) return null
        return names.getOrPut(number) {
            val country = Locale.getDefault().country
            contacts.firstOrNull { PhoneNumberUtils.areSamePhoneNumber(it.number, number, country) }?.name
        }
    }

    fun stop() {
        worker.shutdownNow()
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
                val number = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                val kind = when (c.getInt(2)) {
                    CallLog.Calls.OUTGOING_TYPE -> CallKind.OUTGOING
                    CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> CallKind.MISSED
                    else -> CallKind.INCOMING
                }
                rows += RecentCall(number, c.getString(1)?.takeIf { it.isNotBlank() }, kind, c.getLong(3))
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
