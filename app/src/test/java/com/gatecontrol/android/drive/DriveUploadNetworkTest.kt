package com.gatecontrol.android.drive

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** "Hochladen nur im WLAN" after the app was frozen: what counts is the network now, not the last one it heard of. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveUploadNetworkTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    /** The network changes, the app hears nothing of it. */
    private fun network(free: Boolean) {
        val caps = ShadowNetworkCapabilities.newInstance()
        if (free) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) else shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @Test
    fun `frozen in the WLAN, woken up on the way`() {
        val settings = DriveSettings(context)
        settings.update { it.copy(wifiOnly = true) }
        network(free = true)
        val n = DriveUploadNetwork(context, settings)
        assertFalse(n.waitsForWifi())
        assertTrue(n.unmetered())
        network(free = false)
        assertTrue(n.waitsForWifi())
        assertFalse(n.unmetered())
        network(free = true)
        assertFalse(n.waitsForWifi())
    }
}
