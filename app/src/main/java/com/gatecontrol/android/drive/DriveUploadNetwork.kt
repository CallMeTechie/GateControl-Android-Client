package com.gatecontrol.android.drive

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Hochladen nur im WLAN" (Drive 1.11): whether an upload may go now — any network, or with the setting only an
 * unmetered one (WLAN, Ethernet). [allowed] changes with the network and the setting; the uploads wait while it is false.
 */
@Singleton
class DriveUploadNetwork @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: DriveSettings,
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val _unmetered = MutableStateFlow(true)
    private val _allowed = MutableStateFlow(true)
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    private val _better = MutableStateFlow(0)
    /** Counts each time the network is back, or the present one costs no data any more (WLAN after mobile data). */
    val better: StateFlow<Int> = _better.asStateFlow()
    @Volatile private var gone = false

    init {
        runCatching {
            gone = cm?.activeNetwork == null
            cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.let(::take)
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val before = _unmetered.value
                    take(caps)
                    if (gone || (!before && _unmetered.value)) _better.update { it + 1 }
                    gone = false
                }

                override fun onLost(network: Network) {
                    gone = true
                }
            })
        }.onFailure { Timber.w("Drive: network not watched (%s)", it.javaClass.simpleName) }
        update()
    }

    private fun take(caps: NetworkCapabilities) {
        _unmetered.value = free(caps)
        update()
    }

    /** After a change of the setting (the screen calls it) or the network. */
    fun update() {
        // offline the uploads go on as before (they fail and say so); only "metered with WLAN only" makes them wait
        _allowed.value = DriveSettingsLogic.uploadAllowed(settings.current.wifiOnly, connected = true, unmetered = _unmetered.value)
    }

    /** The network now is unmetered (WLAN, Ethernet): the offline copies may load with "nur im WLAN". */
    fun unmetered(): Boolean = unmeteredNow()

    /** There is a network (whether Drive answers over it or not). */
    fun online(): Boolean = runCatching { cm?.activeNetwork != null }.getOrDefault(!gone)

    /**
     * As Android says it this moment: [take] only hears of a change while the app runs, and one that was frozen at home and
     * wakes up on the way would otherwise begin over mobile data.
     */
    private fun unmeteredNow(): Boolean =
        runCatching { cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.let(::free) }.getOrNull() ?: _unmetered.value

    private fun free(caps: NetworkCapabilities) = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)

    /** Uploads must wait for WLAN now. */
    fun waitsForWifi(): Boolean = !DriveSettingsLogic.uploadAllowed(settings.current.wifiOnly, connected = true, unmetered = unmeteredNow())
}
