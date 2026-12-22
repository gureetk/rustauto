package ca.gureet.rustauto.projection

import android.view.KeyEvent
import ca.gureet.rustauto.phone.CallState

/** What a steering wheel key does. */
enum class WheelAction {
    PLAY_PAUSE,
    PLAY,
    PAUSE,
    NEXT,
    PREVIOUS,
    /** Answers the ringing call. */
    ANSWER,
    /** Ends the call, or declines it while it rings. */
    HANG_UP,
    /** Opens the phone screen, or closes it when nothing's on. */
    PHONE,
    /** Opens the phone's voice assistant. */
    VOICE,
}

/**
 * Turns the car's steering wheel keys (Android key codes, bound by the Rust
 * session) into [WheelAction]s, as Android Auto does:
 *
 * - Play/pause, play, pause, stop, next and previous drive the music app
 *   playing. A headset button plays and pauses, or answers and hangs up
 *   during a call.
 * - Call answers a ringing call, else opens the phone screen. End call
 *   hangs up or declines; with no call it does nothing.
 * - The voice key (Search, which most head units send, or Voice assist)
 *   opens the assistant.
 *
 * Each press acts once, on the way down: a key the car repeats while held,
 * or marks as a long press, doesn't act again until it comes up.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
class WheelKeys {
    private val held = HashSet<Int>()

    /**
     * Key [code] went [down] or up, with the phone's call in [call] (null
     * without one). Returns what to do, or null for nothing.
     */
    fun onKey(code: Int, down: Boolean, call: CallState?): WheelAction? {
        if (!down) {
            held -= code
            return null
        }
        // Repeats while it's held: the first press already acted.
        if (!held.add(code)) return null
        return action(code, call)
    }

    /** The car's keys all came up, as when the session restarts. */
    fun reset() {
        held.clear()
    }

    private fun action(code: Int, call: CallState?): WheelAction? = when (code) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> WheelAction.PLAY_PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY -> WheelAction.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> WheelAction.PAUSE
        KeyEvent.KEYCODE_MEDIA_NEXT -> WheelAction.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> WheelAction.PREVIOUS
        KeyEvent.KEYCODE_HEADSETHOOK -> when (call) {
            null -> WheelAction.PLAY_PAUSE
            CallState.RINGING -> WheelAction.ANSWER
            else -> WheelAction.HANG_UP
        }
        KeyEvent.KEYCODE_CALL -> if (call == CallState.RINGING) WheelAction.ANSWER else WheelAction.PHONE
        KeyEvent.KEYCODE_ENDCALL -> if (call != null) WheelAction.HANG_UP else null
        KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST -> WheelAction.VOICE
        else -> null
    }
}
