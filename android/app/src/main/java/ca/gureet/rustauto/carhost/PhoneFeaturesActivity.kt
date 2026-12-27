package ca.gureet.rustauto.carhost

import android.Manifest
import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import ca.gureet.rustauto.R
import ca.gureet.rustauto.media.MediaAccess
import ca.gureet.rustauto.media.MediaAppCheck
import ca.gureet.rustauto.media.MediaApps
import ca.gureet.rustauto.messages.MessageSettings
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.theme.AppDetails
import ca.gureet.rustauto.ui.Page

/**
 * The settings that are about the phone rather than one car: messages on the
 * car screen, calls, and music apps.
 */
class PhoneFeaturesActivity : Page() {
    enum class Section { MESSAGES, CALLS, MUSIC }

    private val section: Section by lazy {
        Section.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_SECTION) } ?: Section.MESSAGES
    }

    private var appCheck: MediaAppCheck? = null
    /** What each media app said when last checked, by package. */
    private val checked = mutableMapOf<String, MediaAppCheck.Result>()
    private var checking = false

    override fun onDestroy() {
        appCheck?.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    override fun build(column: LinearLayout) = with(column) {
        when (section) {
            Section.MESSAGES -> messagesPage()
            Section.CALLS -> callsPage()
            Section.MUSIC -> musicPage()
        }
    }

    private fun LinearLayout.notificationAccess() {
        val context = this@PhoneFeaturesActivity
        val granted = MediaAccess.granted(context)
        group(R.string.host_settings_media_heading) {
            action(
                if (granted) null else R.drawable.ic_ra_warning,
                getString(R.string.host_settings_media_button),
                getString(if (granted) R.string.host_settings_media_granted else R.string.host_settings_media_missing),
            ) { openMediaAccess() }
        }
        note(R.string.host_settings_media_hint)
        if (!granted) note(R.string.host_settings_media_restricted)
    }

    private fun LinearLayout.messagesPage() {
        val context = this@PhoneFeaturesActivity
        title(getString(R.string.page_messages))
        note(R.string.host_settings_messages_hint)
        group {
            toggle(getString(R.string.host_settings_messages_banners), checked = MessageSettings.banners(context)) {
                MessageSettings.saveBanners(context, it)
            }
            toggle(getString(R.string.host_settings_messages_text), checked = MessageSettings.showText(context)) {
                MessageSettings.saveShowText(context, it)
            }
            toggle(getString(R.string.host_settings_messages_read), checked = MessageSettings.readOnArrival(context)) {
                MessageSettings.saveReadOnArrival(context, it)
            }
        }
        val muted = MessageSettings.mutedApps(context)
        val apps = MessageSettings.seenApps(context)
            .mapNotNull { pkg -> AppDetails.label(context, pkg)?.let { pkg to it } }
            .sortedBy { it.second.lowercase() }
        if (apps.isEmpty()) {
            note(R.string.host_settings_messages_no_apps)
        } else {
            group(R.string.host_settings_messages_apps) {
                for ((pkg, label) in apps) {
                    toggle(label, checked = pkg !in muted) { on -> MessageSettings.saveAppMuted(context, pkg, !on) }
                }
            }
        }
        val replies = MessageSettings.quickReplies(context)
        group(R.string.host_settings_messages_replies) {
            replies.forEachIndexed { i, reply -> action(null, reply) { editReply(replies, i) } }
            if (replies.size < MessageSettings.MAX_REPLIES) {
                action(null, getString(R.string.host_settings_messages_add)) { editReply(replies, null) }
            }
        }
        note(R.string.host_settings_messages_replies_hint)
        notificationAccess()
    }

    /**
     * Edits quick reply [index] of [replies] in a dialog (or adds one when
     * [index] is null), with a Delete button for an existing reply.
     */
    private fun editReply(replies: List<String>, index: Int?) {
        val field = EditText(this).apply {
            setText(index?.let { replies.getOrNull(it) }.orEmpty())
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(MAX_REPLY_LENGTH))
            setSingleLine()
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(field)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (index == null) R.string.host_settings_messages_add else R.string.host_settings_messages_edit)
            .setView(frame)
            .setPositiveButton(R.string.save) { _, _ ->
                val words = field.text.toString().trim()
                if (words.isEmpty()) return@setPositiveButton
                val next = replies.toMutableList()
                if (index == null) next += words else next[index] = words
                MessageSettings.saveQuickReplies(this, next)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (index != null) {
            builder.setNeutralButton(R.string.host_settings_messages_delete) { _, _ ->
                MessageSettings.saveQuickReplies(this, replies.filterIndexed { i, _ -> i != index })
                refresh()
            }
        }
        builder.show()
    }

    private fun LinearLayout.callsPage() {
        val context = this@PhoneFeaturesActivity
        title(getString(R.string.page_calls))
        note(R.string.host_settings_phone_hint)
        val missing = PHONE_PERMISSIONS.filterKeys { !CallCenter.granted(context, it) }
        group(R.string.section_access) {
            action(
                if (missing.isEmpty()) null else R.drawable.ic_ra_warning,
                getString(R.string.host_settings_phone_button),
                if (missing.isEmpty()) {
                    getString(R.string.host_settings_phone_granted)
                } else {
                    getString(R.string.host_settings_phone_missing, missing.values.joinToString(", "))
                },
            ) {
                if (missing.isNotEmpty()) requestPermissions(missing.keys.toTypedArray(), PHONE_REQUEST)
            }
        }
        note(if (ongoingCallsAllowed()) R.string.host_settings_phone_full_on else R.string.host_settings_phone_full_off)
    }

    /** Whether the user allowed MANAGE_ONGOING_CALLS over adb, so Android binds the in-call service. */
    private fun ongoingCallsAllowed(): Boolean = try {
        getSystemService(AppOpsManager::class.java)
            ?.unsafeCheckOpNoThrow("android:manage_ongoing_calls", applicationInfo.uid, packageName) == AppOpsManager.MODE_ALLOWED
    } catch (e: RuntimeException) {
        false
    }

    private fun LinearLayout.musicPage() {
        val context = this@PhoneFeaturesActivity
        title(getString(R.string.page_music))
        note(R.string.host_settings_apps_hint)
        val apps = MediaApps.find(context)
        group {
            action(
                null,
                getString(R.string.host_settings_apps_button),
                if (checking) getString(R.string.host_settings_apps_checking) else null,
            ) { if (!checking) checkApps() }
        }
        if (apps.isEmpty()) {
            note(R.string.host_settings_apps_none)
        } else {
            group(R.string.host_settings_apps_heading) {
                for (app in apps) {
                    val result = checked[app.packageName]
                    info(null, app.label, result?.let { describe(it) })
                }
            }
        }
        notificationAccess()
    }

    private fun checkApps() {
        appCheck?.cancel()
        checked.clear()
        val apps = MediaApps.find(this)
        if (apps.isEmpty()) return
        checking = true
        refresh()
        val check = MediaAppCheck(this)
        appCheck = check
        check.run(
            apps,
            onResult = { result ->
                checked[result.app.packageName] = result
                refresh()
            },
            onDone = {
                checking = false
                refresh()
            },
        )
    }

    private fun describe(result: MediaAppCheck.Result): String = when (result.outcome) {
        MediaAppCheck.Outcome.WORKS -> {
            val parts = listOfNotNull(
                if (result.tabs > 0) {
                    getString(R.string.host_settings_apps_tabs, result.tabs)
                } else {
                    getString(R.string.host_settings_apps_items, result.items)
                },
                getString(R.string.host_settings_apps_search).takeIf { result.search },
            )
            getString(R.string.host_settings_apps_works, parts.joinToString(", "))
        }
        MediaAppCheck.Outcome.EMPTY -> getString(R.string.host_settings_apps_empty)
        MediaAppCheck.Outcome.REFUSED -> getString(R.string.host_settings_apps_refused)
        MediaAppCheck.Outcome.NO_ANSWER -> getString(R.string.host_settings_apps_no_answer)
    }

    private fun openMediaAccess() {
        try {
            startActivity(MediaAccess.settingsIntent(this))
        } catch (e: ActivityNotFoundException) {
            // Some phones lack the detail screen; fall back to App info.
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
            )
        }
    }

    companion object {
        private const val EXTRA_SECTION = "section"
        private const val PHONE_REQUEST = 41

        /** The phone screen's runtime permissions, with the names Android's settings use for them. */
        private val PHONE_PERMISSIONS = mapOf(
            Manifest.permission.READ_PHONE_STATE to "Phone",
            Manifest.permission.ANSWER_PHONE_CALLS to "Phone (answer calls)",
            Manifest.permission.CALL_PHONE to "Phone (make calls)",
            Manifest.permission.READ_CALL_LOG to "Call logs",
            Manifest.permission.PROCESS_OUTGOING_CALLS to "Call logs (outgoing calls)",
            Manifest.permission.READ_CONTACTS to "Contacts",
        )

        /** Quick replies are short; this keeps one to a line or two on the car screen. */
        private const val MAX_REPLY_LENGTH = 80

        fun intent(context: Context, section: Section): Intent =
            Intent(context, PhoneFeaturesActivity::class.java).putExtra(EXTRA_SECTION, section.name)
    }
}
