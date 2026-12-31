package ca.gureet.rustauto.theme

/** How the car screen picks day or night (a setting on the phone). */
enum class ThemeChoice {
    /** Follow the car's light sensor or headlights; the phone's dark theme if the car doesn't say. */
    AUTOMATIC,
    LIGHT,
    DARK,
}

/**
 * The car screen's colours, from the "Native Material 3" design: neutral
 * near-black or off-white widgets over the full-bleed map, with the accent
 * only on the Home and Work chips, Play/Pause and Reply, and the turn card in
 * Vela's green (teal at night).
 * Music always sits on its dimmed album art, so its colours are the same day
 * and night.
 *
 * Colours are ARGB ints. Pure Kotlin, so the layouts' tests can use it.
 */
data class CarTheme(
    val night: Boolean,
    /** Widget cards: the rail, the trip card, the map buttons. */
    val surface: Int,
    /** The 1 px edge around a widget card. */
    val outline: Int,
    /** Rows, the search box, the active rail button, the Read button. */
    val surfaceTonal: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    /** Play/Pause and Reply. */
    val accent: Int,
    val onAccent: Int,
    /** Home and Work chips. */
    val accentChip: Int,
    val onAccentChip: Int,
    /** The turn card and the darker "Then" tab under it, in the colours of Vela's own (`NavOverlays.kt`). */
    val turnCard: Int,
    val turnCardThen: Int,
    val onTurnCard: Int,
    /** End navigation, unread badges. */
    val error: Int,
    val onError: Int,
    /** The widgets' shadow. */
    val keyShadow: Int,
    /** Laid over a pressed button: 8% of [onSurface]. */
    val pressed: Int,
) {
    /** [surface] with nothing showing through, for what fills the screen. */
    val solidSurface: Int get() = surface or (0xFF shl 24)

    companion object {
        val NIGHT = CarTheme(
            night = true,
            surface = 0xF7141416.toInt(),
            outline = 0x0FFFFFFF,
            surfaceTonal = 0xFF2C2C30.toInt(),
            onSurface = 0xFFECECEE.toInt(),
            onSurfaceVariant = 0xFFB4B4BA.toInt(),
            accent = 0xFF7FD4E8.toInt(),
            onAccent = 0xFF00363F.toInt(),
            accentChip = 0xFF00505E.toInt(),
            onAccentChip = 0xFFC2EFFB.toInt(),
            turnCard = 0xFF015F61.toInt(),
            turnCardThen = 0xFF005153.toInt(),
            onTurnCard = 0xFFFFFFFF.toInt(),
            error = 0xFFF2B8B5.toInt(),
            onError = 0xFF410002.toInt(),
            keyShadow = 0x80000000.toInt(),
            pressed = 0x14ECECEE,
        )

        val DAY = CarTheme(
            night = false,
            surface = 0xF7FAF8F5.toInt(),
            outline = 0x0F000000,
            surfaceTonal = 0xFFE9E6E1.toInt(),
            onSurface = 0xFF1A1A1C.toInt(),
            onSurfaceVariant = 0xFF58585E.toInt(),
            accent = 0xFF00677A.toInt(),
            onAccent = 0xFFFFFFFF.toInt(),
            accentChip = 0xFFB9EBF8.toInt(),
            onAccentChip = 0xFF001F27.toInt(),
            turnCard = 0xFF00654F.toInt(),
            turnCardThen = 0xFF005643.toInt(),
            onTurnCard = 0xFFFFFFFF.toInt(),
            error = 0xFFB3261E.toInt(),
            onError = 0xFFFFFFFF.toInt(),
            keyShadow = 0x40000000,
            pressed = 0x141A1A1C,
        )

        /** Laid over the turn card behind the lanes, as on Vela's: black at 22%. */
        const val LANES_SHADE = 0x38000000

        /** Music on its dimmed album art: white text, the night accent on Play/Pause. */
        const val MUSIC_BASE = 0xFF161618.toInt()
        const val MUSIC_DIM = 0x80000000.toInt()
        const val ON_MUSIC = 0xFFFFFFFF.toInt()
        const val ON_MUSIC_VARIANT = 0xC7FFFFFF.toInt()
        const val MUSIC_TRACK = 0x4DFFFFFF
        const val MUSIC_PLAY = 0xFF7FD4E8.toInt()
        const val ON_MUSIC_PLAY = 0xFF00363F.toInt()
        const val MUSIC_PRESSED = 0x24FFFFFF

        /**
         * Night or day for [choice]: [carNight] is what the car last reported
         * (null if it never has), [phoneNight] whether the phone is in its dark theme.
         */
        fun isNight(choice: ThemeChoice, carNight: Boolean?, phoneNight: Boolean): Boolean = when (choice) {
            ThemeChoice.AUTOMATIC -> carNight ?: phoneNight
            ThemeChoice.LIGHT -> false
            ThemeChoice.DARK -> true
        }

        fun of(night: Boolean): CarTheme = if (night) NIGHT else DAY
    }
}
