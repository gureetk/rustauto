package ca.gureet.rustauto.carhost

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * The phone's voice assistant, for the car screen's optional voice button.
 * The default assistant answers [Intent.ACTION_ASSIST]; some phones only
 * have an app for [Intent.ACTION_VOICE_COMMAND]. With neither installed
 * there is nothing to launch, and the button isn't offered.
 */
object VoiceAssistant {
    private const val TAG = "rustauto"

    private fun intent(context: Context): Intent? =
        listOf(Intent.ACTION_ASSIST, Intent.ACTION_VOICE_COMMAND)
            .map { Intent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            .firstOrNull { it.resolveActivity(context.packageManager) != null }

    /** Whether the phone has an assistant to open. */
    fun available(context: Context): Boolean = intent(context) != null

    /** Opens the assistant; does nothing if there isn't one or Android refuses to start it. */
    fun launch(context: Context) {
        val intent = intent(context) ?: return
        try {
            context.startActivity(intent)
        } catch (e: RuntimeException) {
            Log.w(TAG, "voice assistant didn't start", e)
        }
    }
}
