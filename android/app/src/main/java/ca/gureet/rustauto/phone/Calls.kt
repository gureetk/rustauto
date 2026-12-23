package ca.gureet.rustauto.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

/** What the car screen shows about the phone's call. Holds a number but is never logged. */
data class CallInfo(
    val state: CallState,
    /** The other party's number, if Android tells rustauto (see [CallCenter]). */
    val number: String?,
    /** The name the phone's dialer shows, if any; [PhoneBook.nameFor] fills it in otherwise. */
    val name: String?,
    /**
     * When the call connected (`SystemClock.elapsedRealtime()`), or null
     * before it does, or when rustauto can't tell (see [PhoneLine]).
     */
    val connectedAt: Long?,
    val muted: Boolean,
    /** Mute and the in-call keypad need [CarInCallService]; without it only answer and hang up work. */
    val fullControl: Boolean,
) {
    override fun toString(): String = "CallInfo(${state.name.lowercase()}, fullControl=$fullControl)"
}

enum class CallState { RINGING, DIALING, ACTIVE, ON_HOLD }

/**
 * The phone's call, from whichever of two sources rustauto has:
 *
 * - [CarInCallService], when Android binds it: every call's number and state,
 *   answer, hang up, mute and touch tones. Android binds a third-party
 *   in-call service that isn't the default dialer only if the app holds
 *   `MANAGE_ONGOING_CALLS`, a signature|appop permission the user grants
 *   once over adb (see the settings screen).
 * - Otherwise [CallStateWatcher]: ringing, in a call or idle from the
 *   telephony service (the number only with call log access), answer and
 *   hang up through [TelecomManager] with `ANSWER_PHONE_CALLS`.
 *
 * Calls go through the car's Bluetooth either way; this only drives them.
 * Main thread only.
 */
object CallCenter {
    private const val TAG = "rustauto"
    private val listeners = mutableListOf<() -> Unit>()

    internal var service: CarInCallService? = null
        set(value) {
            field = value
            changed()
        }

    /** The telephony service's view of the call, used while [service] isn't bound. */
    internal var fallback: CallInfo? = null
        set(value) {
            if (field == value) return
            field = value
            changed()
        }

    val current: CallInfo? get() = service?.info() ?: fallback

    val serviceBound: Boolean get() = service != null

    /**
     * The number rustauto last dialed and when: the telephony service never
     * gives an outgoing call's number, so the call screen uses this one.
     */
    internal var dialed: Pair<String, Long>? = null

    /** [dialed]'s number if it was dialed in the last [DIALED_MS]. */
    internal fun recentlyDialed(): String? =
        dialed?.takeIf { SystemClock.elapsedRealtime() - it.second < DIALED_MS }?.first

    private const val DIALED_MS = 30_000L

    /**
     * The driver answered the ringing call from the car screen, without the
     * in-call service: [CallStateWatcher] can't see which call is on after a
     * second one rings, so it takes it from here.
     */
    internal var answeredHere = false

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    /** The last call state logged, so each change is logged once. */
    private var loggedState: CallState? = null
    private var loggedControl: Boolean? = null

    internal fun changed() {
        logStateChange(current)
        for (listener in listeners.toList()) listener()
    }

    /**
     * Logs each call state change with the time, so a log can line a call
     * up with the car screen. Never the number or the name.
     */
    private fun logStateChange(call: CallInfo?) {
        val state = call?.state
        val control = call?.fullControl
        if (state == loggedState && control == loggedControl) return
        when {
            call == null -> Log.i(TAG, "phone: call ended")
            else -> Log.i(
                TAG,
                "phone: call ${call.state.name.lowercase().replace('_', ' ')}, " +
                    if (call.fullControl) "full control" else "answer and hang up only",
            )
        }
        loggedState = state
        loggedControl = control
    }

    fun answer(context: Context) {
        service?.let { it.answer(); return }
        withTelecom(context) {
            it.acceptRingingCall()
            answeredHere = true
        }
    }

    fun hangUp(context: Context) {
        service?.let { it.hangUp(); return }
        @Suppress("DEPRECATION")
        withTelecom(context) { it.endCall() }
    }

    fun setMuted(muted: Boolean) {
        service?.setMuted(muted)
    }

    fun tone(digit: Char) {
        service?.tone(digit)
    }

    /**
     * Dials [number] through the phone's own dialer and SIM; needs `CALL_PHONE`.
     * An emergency number is still handed to Android, because that opens the
     * phone's dialer with the number filled in.
     */
    fun call(context: Context, number: String): DialResult {
        val emergency = isEmergency(context, number)
        if (!granted(context, Manifest.permission.CALL_PHONE)) {
            Log.w(TAG, "phone: no permission to place calls")
            return if (emergency) DialResult.EMERGENCY else DialResult.NOT_ALLOWED
        }
        val placed = try {
            dialed = number to SystemClock.elapsedRealtime()
            val telecom = context.getSystemService(TelecomManager::class.java)
            telecom?.placeCall(Uri.fromParts("tel", number, null), Bundle())
            Log.i(TAG, "phone: placing a call")
            telecom != null
        } catch (e: RuntimeException) {
            Log.w(TAG, "phone: couldn't place the call (${e.javaClass.simpleName})")
            false
        }
        return when {
            emergency -> DialResult.EMERGENCY
            placed -> DialResult.PLACED
            else -> DialResult.FAILED
        }
    }

    /** Whether Android counts [number] as an emergency number here, by its SIM, network and country. */
    private fun isEmergency(context: Context, number: String): Boolean = try {
        context.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number) == true
    } catch (e: RuntimeException) {
        // The telephony service isn't running, or the device can't make calls.
        Log.w(TAG, "phone: can't check for emergency numbers (${e.javaClass.simpleName})")
        false
    }

    @SuppressLint("MissingPermission")
    private fun withTelecom(context: Context, action: (TelecomManager) -> Unit) {
        if (!granted(context, Manifest.permission.ANSWER_PHONE_CALLS)) {
            Log.w(TAG, "phone: no permission to answer or end calls")
            return
        }
        try {
            context.getSystemService(TelecomManager::class.java)?.let(action)
        } catch (e: RuntimeException) {
            Log.w(TAG, "phone: call action failed (${e.javaClass.simpleName})")
        }
    }

    fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}

/**
 * A non-UI in-call service: Android binds it during calls when rustauto
 * holds `MANAGE_ONGOING_CALLS` (and never shows anything from it on the
 * phone; the phone's own dialer still does that).
 */
class CarInCallService : InCallService() {
    private val calls = mutableListOf<Call>()
    private val connectedAt = mutableMapOf<Call, Long>()

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = update()
        override fun onDetailsChanged(call: Call, details: Call.Details) = update()
    }

    override fun onCreate() {
        super.onCreate()
        CallCenter.service = this
    }

    override fun onDestroy() {
        if (CallCenter.service === this) CallCenter.service = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        calls += call
        call.registerCallback(callback)
        update()
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        calls -= call
        connectedAt.remove(call)
        update()
    }

    @Deprecated("Still delivered on every supported version")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) = update()

    private fun update() {
        for (call in calls) {
            if (stateOf(call) == Call.STATE_ACTIVE && call !in connectedAt) connectedAt[call] = SystemClock.elapsedRealtime()
        }
        CallCenter.changed()
    }

    /** The call the driver cares about: one ringing, else one connecting or connected, else one on hold. */
    private fun primary(): Call? =
        calls.firstOrNull { stateOf(it) == Call.STATE_RINGING }
            ?: calls.firstOrNull { stateOf(it) in LIVE }
            ?: calls.firstOrNull { stateOf(it) == Call.STATE_HOLDING }

    fun info(): CallInfo? {
        val call = primary() ?: return null
        val state = when (stateOf(call)) {
            Call.STATE_RINGING -> CallState.RINGING
            Call.STATE_ACTIVE -> CallState.ACTIVE
            Call.STATE_HOLDING -> CallState.ON_HOLD
            else -> CallState.DIALING
        }
        val details = call.details
        // A SIP calling app may name the caller "user@host" or "Unknown
        // Caller ID"; those aren't names, so the number shows instead.
        val name = CallerNumber.realName(details.callerDisplayName)
            ?: if (Build.VERSION.SDK_INT >= 30) CallerNumber.realName(details.contactDisplayName) else null
        @Suppress("DEPRECATION")
        val muted = callAudioState?.isMuted == true
        return CallInfo(
            state = state,
            number = CallerNumber.of(details.handle?.schemeSpecificPart),
            name = name,
            connectedAt = connectedAt[call],
            muted = muted,
            fullControl = true,
        )
    }

    fun answer() {
        calls.firstOrNull { stateOf(it) == Call.STATE_RINGING }?.answer(0)
    }

    /** Declines a ringing call, otherwise ends the current one. */
    fun hangUp() {
        val ringing = calls.firstOrNull { stateOf(it) == Call.STATE_RINGING }
        if (ringing != null) ringing.reject(false, null) else primary()?.disconnect()
    }

    fun tone(digit: Char) {
        val call = calls.firstOrNull { stateOf(it) == Call.STATE_ACTIVE } ?: return
        call.playDtmfTone(digit)
        call.stopDtmfTone()
    }

    private companion object {
        val LIVE = setOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_NEW, Call.STATE_PULLING_CALL)

        fun stateOf(call: Call): Int =
            if (Build.VERSION.SDK_INT >= 31) call.details.state else @Suppress("DEPRECATION") call.state
    }
}

/**
 * The fallback: the call's state from the telephony service, which needs
 * `READ_PHONE_STATE` (and gives the number only with `READ_CALL_LOG`).
 */
class CallStateWatcher(private val context: Context) {
    /** Whether calls are being watched, so one that starts will be seen; needs `READ_PHONE_STATE`. */
    var listening = false
        private set
    private val line = PhoneLine()

    @Suppress("DEPRECATION")
    private val listener = object : PhoneStateListener(context.mainExecutor) {
        @Deprecated("The replacement doesn't give the number")
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            val given = CallerNumber.of(phoneNumber)
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    // A tap on Answer for an earlier call says nothing about this one.
                    if (CallCenter.fallback?.state != CallState.RINGING) CallCenter.answeredHere = false
                    line.ringing(given)
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    line.offHook(given, CallCenter.recentlyDialed(), CallCenter.answeredHere, SystemClock.elapsedRealtime())
                    CallCenter.answeredHere = false
                }
                else -> {
                    line.idle()
                    CallCenter.answeredHere = false
                }
            }
            show()
        }
    }

    private fun show() {
        CallCenter.fallback = line.shown?.let { call ->
            CallInfo(
                state = if (line.isRinging) CallState.RINGING else CallState.ACTIVE,
                number = call.number,
                name = null,
                connectedAt = call.answeredAt,
                muted = false,
                fullControl = false,
            )
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun start() {
        if (listening || !CallCenter.granted(context, Manifest.permission.READ_PHONE_STATE)) return
        try {
            context.getSystemService(TelephonyManager::class.java)?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            listening = true
        } catch (e: RuntimeException) {
            Log.w("rustauto", "phone: can't watch the call state (${e.javaClass.simpleName})")
        }
        startOutgoing()
    }

    /**
     * The telephony service never gives an outgoing call's number, wherever
     * it was dialed (the car's own dialer over Bluetooth, the phone, a voice
     * assistant). Android still announces each outgoing call with its
     * number to apps allowed `PROCESS_OUTGOING_CALLS` (in the Call logs
     * permission), so the call screen takes it from there.
     */
    private var outgoing: BroadcastReceiver? = null

    private fun startOutgoing() {
        if (outgoing != null || !CallCenter.granted(context, Manifest.permission.PROCESS_OUTGOING_CALLS)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val dialed = CallerNumber.of(intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)) ?: return
                CallCenter.dialed = dialed to SystemClock.elapsedRealtime()
                // Off hook may have come first: fill the number in.
                if (line.fillNumber(dialed)) show()
            }
        }
        try {
            @Suppress("DEPRECATION")
            val filter = IntentFilter(Intent.ACTION_NEW_OUTGOING_CALL)
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            outgoing = receiver
        } catch (e: RuntimeException) {
            Log.w("rustauto", "phone: can't watch outgoing calls (${e.javaClass.simpleName})")
        }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        outgoing?.let {
            try {
                context.unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // Already gone.
            }
        }
        outgoing = null
        if (!listening) return
        context.getSystemService(TelephonyManager::class.java)?.listen(listener, PhoneStateListener.LISTEN_NONE)
        listening = false
        line.idle()
        CallCenter.fallback = null
    }
}
