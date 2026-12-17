package ca.gureet.rustauto.projection

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.telephony.TelephonyManager
import ca.gureet.rustauto.dashboard.PhoneStatus

/**
 * Reads the phone's battery and connection for the rail, by polling: the
 * battery's sticky broadcast, the default network's transport and signal
 * (Wi-Fi RSSI from its capabilities, mobile bars from the telephony
 * service). None of it needs a runtime permission.
 */
class PhoneStatusReader(private val context: Context) {
    fun read(): PhoneStatus {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        var network = PhoneStatus.Network.NONE
        var bars = 0
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (caps != null) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    network = PhoneStatus.Network.WIFI
                    bars = wifiBars(if (Build.VERSION.SDK_INT >= 29) caps.signalStrength else NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED)
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    network = PhoneStatus.Network.MOBILE
                }
            }
            if (network != PhoneStatus.Network.WIFI && Build.VERSION.SDK_INT >= 28) {
                val level = context.getSystemService(TelephonyManager::class.java)?.signalStrength?.level ?: 0
                if (level > 0) network = PhoneStatus.Network.MOBILE
                bars = level.coerceIn(0, 4)
            }
        } catch (e: RuntimeException) {
            // A missing service or permission: show no signal rather than fail.
        }
        return PhoneStatus(percent, charging, network, bars)
    }

    private fun wifiBars(rssi: Int): Int = when {
        rssi == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED -> 3
        rssi >= -55 -> 4
        rssi >= -66 -> 3
        rssi >= -77 -> 2
        rssi >= -88 -> 1
        else -> 0
    }
}
