package ca.gureet.rustauto.messages

import android.media.AudioManager
import ca.gureet.rustauto.phone.CallState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSpeakerTest {
    @Test
    fun readsWithoutACall() {
        assertFalse(MessageSpeaker.callInProgress(null, AudioManager.MODE_NORMAL))
    }

    @Test
    fun staysQuietDuringACallRustautoKnowsAbout() {
        // A silent phone rings without changing the audio mode.
        for (state in CallState.entries) {
            assertTrue("$state", MessageSpeaker.callInProgress(state, AudioManager.MODE_NORMAL))
        }
    }

    @Test
    fun staysQuietDuringACallOnlyTheAudioModeShows() {
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            assertTrue("mode $mode", MessageSpeaker.callInProgress(null, mode))
        }
    }
}
