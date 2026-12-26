package ca.gureet.rustauto.carhost

import android.Manifest
import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import ca.gureet.rustauto.R
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PortraitPlayerSize
import ca.gureet.rustauto.media.MediaAccess
import ca.gureet.rustauto.media.MediaAppCheck
import ca.gureet.rustauto.media.MediaApps
import ca.gureet.rustauto.messages.MessageSettings
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.theme.AppDetails
import ca.gureet.rustauto.theme.ThemeChoice

/**
 * Car screen settings: which navigation app rustauto shows (or the test
 * pattern), where the music player goes, messages on the car screen
 * (banners, reading aloud, which apps, quick replies), the notification
 * access the player and messages need, and a check of which media apps let
 * rustauto browse them. Choices apply from the next session, except the
 * message settings and returning after a call, which apply at once. The
 * settings for test drives are in [DebugSettingsActivity].
 */
class HostSettingsActivity : SettingsPage() {
    private lateinit var mediaStatus: TextView
    private lateinit var phoneStatus: TextView
    private var appCheck: MediaAppCheck? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = showPage(R.string.host_settings_title, R.string.host_settings_hint)
        addNavigationSection(content)
        addThemeSection(content)
        addVoiceSection(content)
        addWheelSection(content)
        addFullScreenSection(content)
        addPlayerSection(content)
        addPortraitPlayerSection(content)
        addMessagesSection(content)
        addPhoneSection(content)
        addMediaSection(content)
        addMediaAppsSection(content)
        addRestartSection(content)
    }

    override fun onDestroy() {
        appCheck?.cancel()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Back from the system's notification access screen.
        mediaStatus.setText(
            if (MediaAccess.granted(this)) R.string.host_settings_media_granted else R.string.host_settings_media_missing,
        )
        // Back from the permission dialog.
        refreshPhoneStatus()
    }

    private fun addNavigationSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_nav_heading))
        content.addView(hint(R.string.host_settings_nav_hint))
        val group = RadioGroup(this)
        content.addView(group)

        val current = HostSettings.load(this)
        val apps = CarApps.installed(this)

        fun addOption(choice: VideoSourceChoice, title: String, subtitle: String, enabled: Boolean) {
            group.addView(option("$title\n$subtitle", checked = choice == current, enabled = enabled) {
                HostSettings.save(this, choice)
            })
        }

        if (apps.none { it.isNavigation }) content.addView(hint(R.string.host_settings_no_apps), content.indexOfChild(group))
        for (app in apps) {
            val subtitle = if (app.isNavigation) {
                app.component.packageName
            } else {
                getString(R.string.host_settings_not_navigation, app.component.packageName)
            }
            addOption(VideoSourceChoice.CarApp(app.component, app.label), app.label, subtitle, app.isNavigation)
        }
        if (HostSettings.testPatternOffered(this)) {
            addOption(
                VideoSourceChoice.TestPattern,
                getString(R.string.host_settings_test_pattern),
                getString(R.string.host_settings_test_pattern_hint),
                enabled = true,
            )
        }
    }

    private fun addThemeSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_theme_heading))
        content.addView(hint(R.string.host_settings_theme_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.themeChoice(this)
        val choices = listOf(
            ThemeChoice.AUTOMATIC to R.string.host_settings_theme_automatic,
            ThemeChoice.LIGHT to R.string.host_settings_theme_light,
            ThemeChoice.DARK to R.string.host_settings_theme_dark,
        )
        for ((choice, label) in choices) {
            group.addView(option(getString(label), checked = choice == current, enabled = true) {
                HostSettings.saveThemeChoice(this, choice)
            })
        }
        content.addView(
            opacitySlider(R.string.host_settings_turn_opacity, HostSettings.turnCardOpacity(this)) {
                HostSettings.saveTurnCardOpacity(this, it)
            },
        )
        content.addView(
            opacitySlider(R.string.host_settings_player_opacity, HostSettings.playerOpacity(this)) {
                HostSettings.savePlayerOpacity(this, it)
            },
        )
    }

    private fun addVoiceSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_voice_heading))
        val available = VoiceAssistant.available(this)
        content.addView(hint(if (available) R.string.host_settings_voice_hint else R.string.host_settings_voice_unavailable))
        content.addView(switch(R.string.host_settings_voice_button, available && HostSettings.voiceButton(this)) {
            HostSettings.saveVoiceButton(this, it)
        }.apply { isEnabled = available })
    }

    private fun addWheelSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_wheel_heading))
        content.addView(hint(R.string.host_settings_wheel_hint))
        content.addView(switch(R.string.host_settings_wheel_keys, HostSettings.wheelKeys(this)) {
            HostSettings.saveWheelKeys(this, it)
        })
    }

    private fun addRestartSection(content: LinearLayout) {
        content.addView(heading(R.string.restart_picture))
        content.addView(switch(R.string.host_settings_video_restart_button, HostSettings.restartButton(this)) {
            HostSettings.saveRestartButton(this, it)
        })
    }

    private fun addFullScreenSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_full_screen_heading))
        content.addView(hint(R.string.host_settings_full_screen_hint))
        content.addView(switch(R.string.host_settings_full_screen_apps, HostSettings.fullScreenApps(this)) {
            HostSettings.saveFullScreenApps(this, it)
        })
    }

    private fun addPlayerSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_player_heading))
        content.addView(hint(R.string.host_settings_player_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.playerPosition(this)
        val choices = listOf(
            PlayerPosition.RIGHT to R.string.host_settings_player_right,
            PlayerPosition.LEFT to R.string.host_settings_player_left,
            PlayerPosition.HIDDEN to R.string.host_settings_player_hidden,
        )
        for ((position, label) in choices) {
            group.addView(option(getString(label), checked = position == current, enabled = true) {
                HostSettings.savePlayerPosition(this, position)
            })
        }
    }

    private fun addPortraitPlayerSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_portrait_heading))
        content.addView(hint(R.string.host_settings_portrait_hint))
        val group = RadioGroup(this)
        content.addView(group)
        val current = HostSettings.portraitPlayerSize(this)
        val choices = listOf(
            PortraitPlayerSize.LARGE to R.string.host_settings_portrait_large,
            PortraitPlayerSize.STANDARD to R.string.host_settings_portrait_standard,
            PortraitPlayerSize.COMPACT to R.string.host_settings_portrait_compact,
        )
        for ((size, label) in choices) {
            group.addView(option(getString(label), checked = size == current, enabled = true) {
                HostSettings.savePortraitPlayerSize(this, size)
            })
        }
    }

    private fun addMessagesSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_messages_heading))
        content.addView(hint(R.string.host_settings_messages_hint))
        content.addView(switch(R.string.host_settings_messages_banners, MessageSettings.banners(this)) {
            MessageSettings.saveBanners(this, it)
        })
        content.addView(switch(R.string.host_settings_messages_text, MessageSettings.showText(this)) {
            MessageSettings.saveShowText(this, it)
        })
        content.addView(switch(R.string.host_settings_messages_read, MessageSettings.readOnArrival(this)) {
            MessageSettings.saveReadOnArrival(this, it)
        })

        content.addView(subheading(R.string.host_settings_messages_apps))
        val muted = MessageSettings.mutedApps(this)
        val apps = MessageSettings.seenApps(this)
            .mapNotNull { pkg -> AppDetails.label(this, pkg)?.let { pkg to it } }
            .sortedBy { it.second.lowercase() }
        if (apps.isEmpty()) content.addView(hint(R.string.host_settings_messages_no_apps))
        for ((pkg, label) in apps) {
            content.addView(switch(label, pkg !in muted) { on -> MessageSettings.saveAppMuted(this, pkg, !on) })
        }

        content.addView(subheading(R.string.host_settings_messages_replies))
        content.addView(hint(R.string.host_settings_messages_replies_hint))
        val replies = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(replies)
        val add = Button(this).apply { setText(R.string.host_settings_messages_add) }
        content.addView(add)
        fun refresh() {
            replies.removeAllViews()
            val current = MessageSettings.quickReplies(this)
            current.forEachIndexed { i, reply ->
                replies.addView(TextView(this).apply {
                    text = reply
                    textSize = 16f
                    setPadding(pad / 2, pad * 3 / 4, pad / 2, pad * 3 / 4)
                    isClickable = true
                    isFocusable = true
                    setBackgroundResource(selectableBackground())
                    setOnClickListener { editReply(current, i) { refresh() } }
                })
            }
            add.isEnabled = current.size < MessageSettings.MAX_REPLIES
        }
        add.setOnClickListener { editReply(MessageSettings.quickReplies(this), null) { refresh() } }
        refresh()
    }

    /**
     * Edits quick reply [index] of [replies] in a dialog (or adds one when
     * [index] is null), with a Delete button for an existing reply.
     */
    private fun editReply(replies: List<String>, index: Int?, onSaved: () -> Unit) {
        val field = EditText(this).apply {
            setText(index?.let { replies.getOrNull(it) }.orEmpty())
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(MAX_REPLY_LENGTH))
            setSingleLine()
        }
        val frame = FrameLayout(this).apply {
            setPadding(pad * 3 / 2, pad / 2, pad * 3 / 2, 0)
            addView(field)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (index == null) R.string.host_settings_messages_add else R.string.host_settings_messages_edit)
            .setView(frame)
            .setPositiveButton(R.string.host_settings_messages_save) { _, _ ->
                val words = field.text.toString().trim()
                if (words.isEmpty()) return@setPositiveButton
                val next = replies.toMutableList()
                if (index == null) next += words else next[index] = words
                MessageSettings.saveQuickReplies(this, next)
                onSaved()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (index != null) {
            builder.setNeutralButton(R.string.host_settings_messages_delete) { _, _ ->
                MessageSettings.saveQuickReplies(this, replies.filterIndexed { i, _ -> i != index })
                onSaved()
            }
        }
        builder.show()
    }

    private fun selectableBackground(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    private fun addPhoneSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_phone_heading))
        content.addView(hint(R.string.host_settings_phone_hint))
        phoneStatus = TextView(this).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad / 4, 0, pad / 4)
        }
        content.addView(phoneStatus)
        content.addView(Button(this).apply {
            setText(R.string.host_settings_phone_button)
            setOnClickListener {
                val missing = PHONE_PERMISSIONS.keys.filter { !CallCenter.granted(this@HostSettingsActivity, it) }
                if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), PHONE_REQUEST)
            }
        })
        content.addView(switch(R.string.host_settings_phone_return, HostSettings.returnAfterCall(this)) {
            HostSettings.saveReturnAfterCall(this, it)
        })
    }

    private fun refreshPhoneStatus() {
        val missing = PHONE_PERMISSIONS.filterKeys { !CallCenter.granted(this, it) }.values
        val access = if (missing.isEmpty()) {
            getString(R.string.host_settings_phone_granted)
        } else {
            getString(R.string.host_settings_phone_missing, missing.joinToString(", "))
        }
        val full = getString(if (ongoingCallsAllowed()) R.string.host_settings_phone_full_on else R.string.host_settings_phone_full_off)
        phoneStatus.text = "$access\n$full"
    }

    /** Whether the user allowed MANAGE_ONGOING_CALLS over adb, so Android binds the in-call service. */
    private fun ongoingCallsAllowed(): Boolean = try {
        getSystemService(AppOpsManager::class.java)
            ?.unsafeCheckOpNoThrow("android:manage_ongoing_calls", applicationInfo.uid, packageName) == AppOpsManager.MODE_ALLOWED
    } catch (e: RuntimeException) {
        false
    }

    private fun addMediaSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_media_heading))
        content.addView(hint(R.string.host_settings_media_hint))
        mediaStatus = TextView(this).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad / 4, 0, pad / 4)
        }
        content.addView(mediaStatus)
        content.addView(Button(this).apply {
            setText(R.string.host_settings_media_button)
            setOnClickListener { openMediaAccess() }
        })
        content.addView(hint(R.string.host_settings_media_restricted))
    }

    private fun addMediaAppsSection(content: LinearLayout) {
        content.addView(heading(R.string.host_settings_apps_heading))
        content.addView(hint(R.string.host_settings_apps_hint))
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val button = Button(this).apply { setText(R.string.host_settings_apps_button) }
        content.addView(button)
        content.addView(results)
        button.setOnClickListener {
            appCheck?.cancel()
            results.removeAllViews()
            val apps = MediaApps.find(this)
            if (apps.isEmpty()) {
                results.addView(hint(R.string.host_settings_apps_none))
                return@setOnClickListener
            }
            button.isEnabled = false
            val rows = apps.associate { app ->
                val row = TextView(this).apply {
                    text = "${app.label}\n${getString(R.string.host_settings_apps_checking)}"
                    setPadding(0, pad / 2, 0, pad / 2)
                }
                results.addView(row)
                app.packageName to row
            }
            val check = MediaAppCheck(this)
            appCheck = check
            check.run(
                apps,
                onResult = { result -> rows[result.app.packageName]?.text = "${result.app.label}\n${describe(result)}" },
                onDone = { button.isEnabled = true },
            )
        }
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

    /** A label with the percentage, over a slider in steps of five from the lowest opacity to solid. */
    private fun opacitySlider(res: Int, percent: Int, onChanged: (Int) -> Unit): LinearLayout {
        val min = HostSettings.MIN_OPACITY_PERCENT
        val label = TextView(this).apply { textSize = 16f }
        fun show(value: Int) {
            label.text = getString(res, value)
        }
        show(percent)
        val bar = SeekBar(this).apply {
            max = (HostSettings.MAX_OPACITY_PERCENT - min) / OPACITY_STEP
            progress = (percent - min) / OPACITY_STEP
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    show(min + progress * OPACITY_STEP)
                }

                override fun onStartTrackingTouch(bar: SeekBar) = Unit

                override fun onStopTrackingTouch(bar: SeekBar) {
                    onChanged(min + bar.progress * OPACITY_STEP)
                }
            })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad / 2, pad / 2, 0, pad / 2)
            addView(label)
            addView(bar)
        }
    }

    private companion object {
        const val PHONE_REQUEST = 41

        /** The phone screen's runtime permissions, with the names Android's settings use for them. */
        val PHONE_PERMISSIONS = mapOf(
            Manifest.permission.READ_PHONE_STATE to "Phone",
            Manifest.permission.ANSWER_PHONE_CALLS to "Phone (answer calls)",
            Manifest.permission.CALL_PHONE to "Phone (make calls)",
            Manifest.permission.READ_CALL_LOG to "Call logs",
            Manifest.permission.PROCESS_OUTGOING_CALLS to "Call logs (outgoing calls)",
            Manifest.permission.READ_CONTACTS to "Contacts",
        )

        /** Quick replies are short; this keeps one to a line or two on the car screen. */
        const val MAX_REPLY_LENGTH = 80
        const val OPACITY_STEP = 5
    }
}
