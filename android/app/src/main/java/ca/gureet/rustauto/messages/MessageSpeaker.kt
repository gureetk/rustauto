package ca.gureet.rustauto.messages

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import ca.gureet.rustauto.phone.CallCenter
import ca.gureet.rustauto.phone.CallState

/**
 * Reads messages aloud with the phone's text-to-speech. The voice plays
 * like any other phone audio, so in the car it goes over the Bluetooth
 * link the way Vela's navigation voice does; rustauto sends no audio to
 * the head unit. While it speaks it holds transient audio focus, so music
 * apps pause and pick up again afterwards. It never reads over a call, nor
 * when Android refuses it the audio focus: the message then stays unread.
 *
 * [onChange] is told which conversation is being read (null for none) on
 * the main thread, and [onFinished] when one was read to the end.
 *
 * Main thread only.
 */
class MessageSpeaker(
    context: Context,
    private val onChange: (String?) -> Unit,
    private val onFinished: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change ->
            // A call or another voice took over: stop rather than talk over it.
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop()
        }, main)
        .build()

    private var tts: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private var pending: Pair<String, String>? = null
    private var utterances = 0

    /** The conversation being read now, if any. */
    var speaking: String? = null
        private set

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            main.post { onInit(status) }
        }
    }

    /** Whether the phone has a voice to read with (false only once it's known there's none). */
    val available: Boolean get() = !failed

    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            failed = true
            pending = null
            Log.w(TAG, "messages: text-to-speech isn't available on this phone ($status)")
            return
        }
        ready = true
        engine.setAudioAttributes(attributes)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                main.post { finished(utteranceId, completed = true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { finished(utteranceId, completed = false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { finished(utteranceId, completed = false) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { finished(utteranceId, completed = false) }
            }
        })
        Log.i(TAG, "messages: text-to-speech ready")
        pending?.let { (key, text) ->
            pending = null
            speak(key, text)
        }
    }

    /**
     * Reads [text] for conversation [key], cutting off anything being read.
     * Does nothing during a call or without audio focus, so [onFinished]
     * isn't called and the conversation stays unread.
     */
    fun speak(key: String, text: String) {
        if (text.isBlank() || failed) return
        val engine = tts ?: return
        if (callInProgress(CallCenter.current?.state, audio?.mode ?: AudioManager.MODE_NORMAL)) {
            Log.i(TAG, "messages: not reading aloud during a call")
            stop()
            return
        }
        if (!ready) {
            pending = key to text
            speaking = key
            onChange(key)
            return
        }
        if (audio?.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.i(TAG, "messages: not reading aloud, Android refused the audio focus")
            stop()
            return
        }
        utterances++
        val id = "$key#$utterances"
        speaking = key
        onChange(key)
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "messages: text-to-speech refused to speak ($result)")
            finished(id, completed = false)
        } else {
            Log.i(TAG, "messages: reading aloud (${text.length} characters)")
        }
    }

    /** Stops reading. */
    fun stop() {
        pending = null
        if (speaking == null) return
        tts?.stop()
        release()
    }

    private fun finished(utteranceId: String?, completed: Boolean) {
        val key = speaking ?: return
        // An older utterance cut off by a newer one.
        if (utteranceId != null && utteranceId != "$key#$utterances") return
        release()
        if (completed) onFinished(key)
    }

    private fun release() {
        audio?.abandonAudioFocusRequest(focus)
        speaking = null
        onChange(null)
    }

    /** Frees the voice at the end of the session. */
    fun shutdown() {
        pending = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        if (speaking != null) audio?.abandonAudioFocusRequest(focus)
        speaking = null
    }

    internal companion object {
        private const val TAG = "rustauto"

        /**
         * Whether a call is ringing, connecting, connected or on hold: one
         * rustauto knows about ([call]), or one only the phone's [audioMode]
         * shows (an internet call, or without the phone permission).
         */
        fun callInProgress(call: CallState?, audioMode: Int): Boolean =
            call != null || audioMode != AudioManager.MODE_NORMAL
    }
}
