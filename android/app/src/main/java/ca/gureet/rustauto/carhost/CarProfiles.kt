package ca.gureet.rustauto.carhost

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest

/** A car rustauto has been connected to. */
data class CarProfile(
    /** Short name for it in preference keys, made from [identity]. */
    val id: String,
    /** What the car says about itself, serial number included. Never logged. */
    val identity: String,
    /** The user's name for it, or what the car calls itself. */
    val name: String,
    /** The part of each screen the car showed last, in video pixels; 0 before any picture. */
    val screenWidth: Int,
    val screenHeight: Int,
    val driverWidth: Int,
    val driverHeight: Int,
)

/**
 * The cars rustauto has been connected to, so that each can have its own
 * settings ([HostSettings]). They stay in rustauto's private storage.
 */
object CarProfiles {
    private const val PREFS = "cars"
    private const val KEY_IDS = "ids"
    private const val KEY_LAST = "last"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The car of the session, or else the last one there was; null before the first. */
    fun active(context: Context): String? = prefs(context).getString(KEY_LAST, null)

    /**
     * Notes the car that says it's [identity], and makes it the active one.
     * [name] and [model] are what it calls itself. Returns its id.
     */
    fun seen(context: Context, identity: String, name: String, model: String): String {
        val id = idOf(identity)
        val prefs = prefs(context)
        val edit = prefs.edit()
            .putString(KEY_LAST, id)
            .putStringSet(KEY_IDS, ids(prefs) + id)
            .putString("$id.identity", identity)
            .putString("$id.car_name", listOf(name, model).filter { it.isNotBlank() }.distinct().joinToString(" / "))
        edit.apply()
        return id
    }

    fun all(context: Context): List<CarProfile> {
        val prefs = prefs(context)
        return ids(prefs).mapNotNull { get(context, it) }.sortedBy { it.name.lowercase() }
    }

    fun get(context: Context, id: String): CarProfile? {
        val prefs = prefs(context)
        val identity = prefs.getString("$id.identity", null) ?: return null
        val name = prefs.getString("$id.user_name", null)
            ?: prefs.getString("$id.car_name", null).orEmpty()
        return CarProfile(
            id = id,
            identity = identity,
            name = name,
            screenWidth = prefs.getInt("$id.width", 0),
            screenHeight = prefs.getInt("$id.height", 0),
            driverWidth = prefs.getInt("$id.driver_width", 0),
            driverHeight = prefs.getInt("$id.driver_height", 0),
        )
    }

    /** The user's own name for the car; blank goes back to the car's. */
    fun rename(context: Context, id: String, name: String) {
        val edit = prefs(context).edit()
        if (name.isBlank()) edit.remove("$id.user_name") else edit.putString("$id.user_name", name.trim())
        edit.apply()
    }

    fun saveScreen(context: Context, id: String, width: Int, height: Int, driverDisplay: Boolean) {
        val prefix = if (driverDisplay) "$id.driver_" else "$id."
        prefs(context).edit().putInt("${prefix}width", width).putInt("${prefix}height", height).apply()
    }

    /** Forgets the car and its settings. It comes back, with the defaults, when it's next connected. */
    fun forget(context: Context, id: String) {
        HostSettings.useDefaults(context, id)
        val prefs = prefs(context)
        val edit = prefs.edit().putStringSet(KEY_IDS, ids(prefs) - id)
        prefs.all.keys.filter { it.startsWith("$id.") }.forEach { edit.remove(it) }
        if (prefs.getString(KEY_LAST, null) == id) edit.remove(KEY_LAST)
        edit.apply()
    }

    private fun ids(prefs: SharedPreferences): Set<String> = prefs.getStringSet(KEY_IDS, null).orEmpty().toSet()

    /** The first 16 hex digits of [identity]'s SHA-256. */
    fun idOf(identity: String): String = MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray())
        .take(8)
        .joinToString("") { "%02x".format(it) }
}
