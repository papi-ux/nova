package com.papi.nova.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaWifiFactsTest {
    private val context = mock(Context::class.java)
    private val connectivity = mock(ConnectivityManager::class.java)
    private val network = mock(Network::class.java)
    private val caps = mock(NetworkCapabilities::class.java)
    private val wifi = mock(WifiInfo::class.java)

    private fun activeWifi() {
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)
        `when`(connectivity.activeNetwork).thenReturn(network)
        `when`(connectivity.getNetworkCapabilities(network)).thenReturn(caps)
        `when`(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true)
        if (Build.VERSION.SDK_INT >= 31) `when`(caps.transportInfo).thenReturn(wifi)
        `when`(wifi.rssi).thenReturn(-58)
        `when`(wifi.frequency).thenReturn(5180)
        `when`(wifi.linkSpeed).thenReturn(866)
        if (Build.VERSION.SDK_INT >= 29) {
            `when`(wifi.txLinkSpeedMbps).thenReturn(650)
            `when`(wifi.rxLinkSpeedMbps).thenReturn(780)
        }
        if (Build.VERSION.SDK_INT >= 30) `when`(wifi.wifiStandard).thenReturn(6)
    }

    @Test fun activeWifiReportsFactsWithoutReadingIdentityOrScanning() {
        activeWifi()
        assertEquals(NovaNetworkEvidence.Wifi(-58, 5180, 866, 650, 780, "802.11ax"), NovaWifiFacts.read(context))
        verify(wifi, never()).ssid
        verify(wifi, never()).bssid
        verify(wifi, never()).macAddress
        verify(context, never()).getSystemService(Context.WIFI_SERVICE)
    }

    @Test fun vpnEthernetAndMissingNetworkStayUnknown() {
        activeWifi()
        `when`(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(true)
        assertNull(NovaWifiFacts.read(context))
        `when`(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(false)
        `when`(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false)
        assertNull(NovaWifiFacts.read(context))
        `when`(connectivity.activeNetwork).thenReturn(null)
        assertNull(NovaWifiFacts.read(context))
    }

    @Test fun revokedPermissionAndPlatformFailureDoNotInterruptTheStream() {
        activeWifi()
        `when`(caps.transportInfo).thenThrow(SecurityException("restricted"))
        assertNull(NovaWifiFacts.read(context))
        `when`(connectivity.activeNetwork).thenThrow(IllegalStateException("network changed"))
        assertNull(NovaWifiFacts.read(context))
    }

    @Test @Config(sdk = [28]) fun legacyWifiHasNoFabricatedModernLinkOrStandardValues() {
        activeWifi()
        val manager = mock(WifiManager::class.java)
        `when`(context.getSystemService(Context.WIFI_SERVICE)).thenReturn(manager)
        `when`(manager.connectionInfo).thenReturn(wifi)
        assertEquals(NovaNetworkEvidence.Wifi(-58, 5180, 866, null, null, null), NovaWifiFacts.read(context))
    }

    @Test @Config(sdk = [30]) fun androidElevenUsesWifiManagerEvenWithoutTransportInfo() {
        activeWifi()
        val manager = mock(WifiManager::class.java)
        `when`(context.getSystemService(Context.WIFI_SERVICE)).thenReturn(manager)
        `when`(manager.connectionInfo).thenReturn(wifi)
        assertEquals(NovaNetworkEvidence.Wifi(-58, 5180, 866, 650, 780, "802.11ax"), NovaWifiFacts.read(context))
    }

    @Test @Config(sdk = [23]) fun minimumSupportedTestApiKeepsMissingActiveNetworkUnknown() {
        `when`(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)
        assertNull(NovaWifiFacts.read(context))
        verify(context, never()).getSystemService(Context.WIFI_SERVICE)
    }
}
