package com.papi.nova.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/** Reads no SSID, BSSID, scan results, addresses or location identity. No permission prompt. */
internal object NovaWifiFacts {
    @Suppress("DEPRECATION")
    fun read(context: Context): NovaNetworkEvidence.Wifi? = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = if (Build.VERSION.SDK_INT >= 23) cm?.getNetworkCapabilities(cm.activeNetwork) else null
        // A VPN's underlying Wi-Fi is not proof of the stream route. Report unknown there.
        if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) null else {
            // WifiInfo became a TransportInfo in Android 12; on 10/11 the cast cannot work.
            val info = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? WifiInfo else
                (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
            info?.let {
                val standard = if (Build.VERSION.SDK_INT >= 30) when (it.wifiStandard) {
                    1 -> "legacy"; 4 -> "802.11n"; 5 -> "802.11ac"; 6 -> "802.11ax"
                    7 -> "802.11ad"; 8 -> "802.11be"; else -> null
                } else null
                NovaNetworkEvidence.wifi(it.rssi, it.frequency, it.linkSpeed,
                    if (Build.VERSION.SDK_INT >= 29) it.txLinkSpeedMbps else -1,
                    if (Build.VERSION.SDK_INT >= 29) it.rxLinkSpeedMbps else -1, standard)
            }
        }
    } catch (_: SecurityException) { null } catch (_: RuntimeException) { null }
}
