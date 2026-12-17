package ca.gureet.rustauto.messages

import android.content.Context
import android.content.SharedPreferences

/**
 * The phone settings for messages on the car screen, in shared
 * preferences: whether banners show, whether they show the message's words,
 * whether new messages are read aloud as they come, which messaging apps are
 * left out, the quick replies, and the messaging apps seen so far (package
 * names only, so the settings screen can list them). No message is stored.
 */
object MessageSettings {
    private const val PREFS = "message_settings"
    private const val KEY_BANNERS = "banners"
    private const val KEY_TEXT = "show_text"
    private const val KEY_READ_ON_ARRIVAL = "read_on_arrival"
    private const val KEY_MUTED = "muted_apps"
    private const val KEY_SEEN = "seen_apps"
    private const val KEY_REPLIES = "quick_replies"

    /** The most quick replies the settings keep. */
    const val MAX_REPLIES = 6

    val DEFAULT_REPLIES = listOf(
        "On my way",
        "Driving, I'll reply when I can",
        "Running about 10 minutes late",
        "I'll call you when I stop",
    )

    /** Known apps, read once per process, so each notification doesn't touch the disk. */
    private var seenCache: Set<String>? = null

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** A banner on the car screen for each new message. On by default. */
    fun banners(context: Context): Boolean = prefs(context).getBoolean(KEY_BANNERS, true)

    fun saveBanners(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_BANNERS, on).apply()

    /** The message's words in the banner; off shows only who it's from. On by default. */
    fun showText(context: Context): Boolean = prefs(context).getBoolean(KEY_TEXT, true)

    fun saveShowText(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_TEXT, on).apply()

    /** Read each new message aloud as it comes. Off by default. */
    fun readOnArrival(context: Context): Boolean = prefs(context).getBoolean(KEY_READ_ON_ARRIVAL, false)

    fun saveReadOnArrival(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean(KEY_READ_ON_ARRIVAL, on).apply()

    /** Apps the driver turned off; every other messaging app shows. */
    fun mutedApps(context: Context): Set<String> = prefs(context).getStringSet(KEY_MUTED, null)?.toSet().orEmpty()

    fun saveAppMuted(context: Context, packageName: String, muted: Boolean) {
        val next = mutedApps(context).let { if (muted) it + packageName else it - packageName }
        prefs(context).edit().putStringSet(KEY_MUTED, next).apply()
    }

    /** Messaging apps seen posting a message, for the settings screen. */
    fun seenApps(context: Context): Set<String> =
        seenCache ?: (prefs(context).getStringSet(KEY_SEEN, null)?.toSet().orEmpty()).also { seenCache = it }

    /** Remembers [packageName] as a messaging app. Cheap when it's already known. */
    fun rememberApp(context: Context, packageName: String) {
        val seen = seenApps(context)
        if (packageName in seen) return
        val next = seen + packageName
        seenCache = next
        prefs(context).edit().putStringSet(KEY_SEEN, next).apply()
    }

    /** The driver's quick replies, in order. */
    fun quickReplies(context: Context): List<String> {
        val saved = prefs(context).getString(KEY_REPLIES, null) ?: return DEFAULT_REPLIES
        return decode(saved)
    }

    fun saveQuickReplies(context: Context, replies: List<String>) {
        prefs(context).edit().putString(KEY_REPLIES, encode(replies)).apply()
    }

    /** One reply per line; a reply can't hold a line break. */
    internal fun encode(replies: List<String>): String =
        replies.map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.take(MAX_REPLIES).joinToString("\n")

    internal fun decode(saved: String): List<String> =
        saved.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_REPLIES)
}
