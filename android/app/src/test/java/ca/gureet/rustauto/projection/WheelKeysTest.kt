package ca.gureet.rustauto.projection

import android.view.KeyEvent
import ca.gureet.rustauto.phone.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WheelKeysTest {
    private fun press(keys: WheelKeys, code: Int, call: CallState? = null): WheelAction? {
        val action = keys.onKey(code, down = true, call = call)
        keys.onKey(code, down = false, call = call)
        return action
    }

    @Test
    fun mediaKeysDriveTheMusic() {
        val keys = WheelKeys()
        assertEquals(WheelAction.PLAY_PAUSE, press(keys, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(WheelAction.PLAY, press(keys, KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(WheelAction.PAUSE, press(keys, KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals(WheelAction.PAUSE, press(keys, KeyEvent.KEYCODE_MEDIA_STOP))
        assertEquals(WheelAction.NEXT, press(keys, KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(WheelAction.PREVIOUS, press(keys, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(WheelAction.PLAY_PAUSE, press(keys, KeyEvent.KEYCODE_HEADSETHOOK))
    }

    @Test
    fun callKeysFollowTheCall() {
        val keys = WheelKeys()
        assertEquals(WheelAction.ANSWER, press(keys, KeyEvent.KEYCODE_CALL, CallState.RINGING))
        assertEquals(WheelAction.PHONE, press(keys, KeyEvent.KEYCODE_CALL, CallState.ACTIVE))
        assertEquals(WheelAction.PHONE, press(keys, KeyEvent.KEYCODE_CALL))
        assertEquals(WheelAction.HANG_UP, press(keys, KeyEvent.KEYCODE_ENDCALL, CallState.RINGING))
        assertEquals(WheelAction.HANG_UP, press(keys, KeyEvent.KEYCODE_ENDCALL, CallState.ACTIVE))
        assertNull(press(keys, KeyEvent.KEYCODE_ENDCALL))
        assertEquals(WheelAction.ANSWER, press(keys, KeyEvent.KEYCODE_HEADSETHOOK, CallState.RINGING))
        assertEquals(WheelAction.HANG_UP, press(keys, KeyEvent.KEYCODE_HEADSETHOOK, CallState.DIALING))
    }

    @Test
    fun theVoiceKeyOpensTheAssistant() {
        val keys = WheelKeys()
        assertEquals(WheelAction.VOICE, press(keys, KeyEvent.KEYCODE_SEARCH))
        assertEquals(WheelAction.VOICE, press(keys, KeyEvent.KEYCODE_VOICE_ASSIST))
        assertNull(press(keys, KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun aHeldKeyActsOnceUntilItComesUp() {
        val keys = WheelKeys()
        assertEquals(WheelAction.NEXT, keys.onKey(KeyEvent.KEYCODE_MEDIA_NEXT, down = true, call = null))
        // The car repeats it, or marks a long press, while it's held.
        assertNull(keys.onKey(KeyEvent.KEYCODE_MEDIA_NEXT, down = true, call = null))
        assertNull(keys.onKey(KeyEvent.KEYCODE_MEDIA_NEXT, down = false, call = null))
        assertEquals(WheelAction.NEXT, keys.onKey(KeyEvent.KEYCODE_MEDIA_NEXT, down = true, call = null))
        // Another key isn't held up by it.
        assertEquals(WheelAction.PREVIOUS, keys.onKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, down = true, call = null))
        keys.reset()
        assertEquals(WheelAction.NEXT, keys.onKey(KeyEvent.KEYCODE_MEDIA_NEXT, down = true, call = null))
    }
}
