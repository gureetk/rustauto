package ca.gureet.rustauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Logs what the phone says about its USB port and its charging, whenever
 * either changes and when a session ends.
 *
 * When the connection to the car drops, rustauto itself only sees that
 * reading or writing failed. Whether the phone also stopped charging helps
 * tell a cable or hub that let go from a connection that was restarted with
 * the cable still in.
 *
 * Android waits about a second before it announces that USB is gone, and may
 * say nothing about a shorter drop. Call everything here from the main thread.
 */
object UsbStateLog {
    private const val TAG = "rustauto"

    /** `UsbManager.ACTION_USB_STATE` and its extras, which aren't in the SDK. */
    private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    private var usb: UsbState? = null
    private var charging: ChargingState? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_STATE -> onUsb(readUsb(intent))
                Intent.ACTION_BATTERY_CHANGED -> onCharging(readCharging(context, intent))
                Intent.ACTION_POWER_CONNECTED -> Log.i(TAG, "power connected")
                Intent.ACTION_POWER_DISCONNECTED -> Log.i(TAG, "power disconnected")
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> Log.i(TAG, "USB accessory detached")
            }
        }
    }

    /** Starts logging, once per process. Never throws: a log isn't worth a crash. */
    fun start(context: Context) {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_STATE)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        try {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (err: RuntimeException) {
            Log.w(TAG, "Could not follow the USB state", err)
        }
    }

    /** Logs both as they are now, because of [why]. */
    fun logNow(context: Context, why: String) {
        try {
            // Neither broadcast needs a receiver: Android keeps the last one.
            val usbNow = last(context, ACTION_USB_STATE)?.let(::readUsb)
            val chargingNow = last(context, Intent.ACTION_BATTERY_CHANGED)?.let { readCharging(context, it) }
            Log.i(TAG, "$why: USB ${usbNow ?: "unknown"}; ${chargingNow ?: "charging unknown"}")
        } catch (err: RuntimeException) {
            Log.w(TAG, "Could not read the USB state", err)
        }
    }

    private fun last(context: Context, action: String): Intent? =
        ContextCompat.registerReceiver(context, null, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)

    private fun onUsb(now: UsbState) {
        if (now == usb) return
        usb = now
        Log.i(TAG, "USB state: $now")
    }

    private fun onCharging(now: ChargingState) {
        val changed = !now.sameSupply(charging)
        charging = now
        if (changed) Log.i(TAG, "charging state: $now")
    }

    private fun readUsb(intent: Intent) = UsbState(
        connected = intent.getBooleanExtra("connected", false),
        configured = intent.getBooleanExtra("configured", false),
        accessory = intent.getBooleanExtra("accessory", false),
    )

    private fun readCharging(context: Context, intent: Intent) = ChargingState(
        plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
        status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0),
        level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
        millivolts = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1),
        tenthsCelsius = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1),
        microamps = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE,
    )
}

/** The phone's side of the USB cable. */
data class UsbState(
    /** There's a computer or a car at the other end, straight or through a hub. */
    val connected: Boolean,
    /** It has set the phone up, so data can flow. */
    val configured: Boolean,
    /** The phone is in the mode Android Auto uses. */
    val accessory: Boolean,
) {
    override fun toString(): String = when {
        !connected -> "disconnected"
        else -> "connected, ${if (configured) "configured" else "not configured"}, " +
            if (accessory) "accessory mode" else "not accessory mode"
    }
}

/** What feeds the phone and how the battery is doing, in `BatteryManager`'s numbers. */
data class ChargingState(
    val plugged: Int,
    val status: Int,
    /** Percent, on every phone rustauto supports. */
    val level: Int,
    val millivolts: Int,
    val tenthsCelsius: Int,
    /** Into the battery, or on some phones out of it. `Int.MIN_VALUE` if the phone doesn't say. */
    val microamps: Int,
) {
    /** Whether only the readings differ from [other], which they do all the time. */
    fun sameSupply(other: ChargingState?): Boolean =
        other != null && plugged == other.plugged && status == other.status

    override fun toString(): String {
        val from = when (plugged) {
            0 -> "not plugged in"
            BatteryManager.BATTERY_PLUGGED_AC -> "plugged into a charger"
            BatteryManager.BATTERY_PLUGGED_USB -> "plugged into USB power"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "on a wireless charger"
            else -> "plugged into source $plugged"
        }
        val doing = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not charging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            else -> "status $status"
        }
        val current = if (microamps == Int.MIN_VALUE) "" else ", current ${microamps / 1000} mA"
        return "$from, $doing, battery $level percent, $millivolts mV, ${tenthsCelsius / 10} degrees$current"
    }
}
