package com.gatecontrol.android.logbook

import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.launchSignedIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.support.CrashReports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "n Fahrten zeigen" on the all-trips map: the logbook list shows only
 * these trips of [vehicleId] in [month], with [label] ("A ↔ B") as a chip.
 */
data class LogbookListFilter(val vehicleId: Long?, val month: String, val label: String?, val tripIds: Set<Long>)

/**
 * State shared by the logbook screens (list, all-trips map, one trip): the
 * months loaded in this app run, per login and vehicle. Kept in memory
 * only — trips with places and routes are never stored on the device.
 */
@Singleton
class LogbookRepository @Inject constructor(
    private val setupRepository: SetupRepository,
    private val api: LogbookApi,
) : KeepsSignInData {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private val _months = MutableStateFlow<Map<String, LogbookMonth>>(emptyMap())
    /** Loaded months by [key]. */
    val months: StateFlow<Map<String, LogbookMonth>> = _months.asStateFlow()

    /** Vehicle of the last answer: the screens opened without one show it. */
    @Volatile var lastVehicleId: Long? = null
        private set

    private val _listFilter = MutableStateFlow<LogbookListFilter?>(null)
    val listFilter: StateFlow<LogbookListFilter?> = _listFilter.asStateFlow()

    private fun owner(): String = setupRepository.signIn().owner

    fun key(vehicleId: Long?, month: String): String = key(owner(), vehicleId, month)

    private fun key(owner: String, vehicleId: Long?, month: String): String = "$owner|${vehicleId ?: 0}|$month"

    /** The month as loaded before, null when not (yet). */
    fun cached(vehicleId: Long?, month: String?): LogbookMonth? {
        val m = month ?: return null
        return _months.value[key(vehicleId ?: lastVehicleId, m)]
    }

    /** Asks the server; a success is kept under the vehicle and month it answered for. */
    suspend fun load(vehicleId: Long?, month: String?): LogbookResult<LogbookMonth> = signedIn { signIn ->
        val r = api.month(vehicleId, month)
        when (r) {
            is LogbookResult.Ok -> setupRepository.keep(signIn) {
                val m = r.value
                lastVehicleId = m.vehicleId
                _months.update { it + (key(signIn.owner, m.vehicleId, m.month) to m) + (key(signIn.owner, vehicleId, m.month) to m) }
            }
            is LogbookResult.Failed -> {
                // No right (any more) or plugin gone: forget what this run kept.
                if (r.http == 404 || com.gatecontrol.android.network.ServerAnswers.refused(r.http, r.code)) setupRepository.keep(signIn) { clear() }
            }
            else -> Unit
        }
        r
    }

    /** One sign-in for the request and what is kept of it; after a change: as without a network. */
    private suspend fun <T> signedIn(block: suspend (SignIn) -> LogbookResult<T>): LogbookResult<T> =
        setupRepository.withSignIn(changed = { LogbookResult.Offline }, block)

    override suspend fun dropFormer(owner: String) {
        if (_months.value.keys.any { it.substringBefore('|') != owner }) clear()
    }

    override suspend fun signedOut() = clear()

    /**
     * Saves [change] of [tripId]; the saved trip replaces the old one in every loaded month. A note that is not taken is kept
     * ([unsaved]); [base]: the note as it was when this one was typed.
     */
    suspend fun updateTrip(tripId: Long, change: LogbookTripChange, base: String = ""): LogbookResult<LogbookTrip> = signedIn { signIn ->
        val r = api.updateTrip(tripId, change)
        if (change.note != null) setupRepository.keep(signIn) {
            _unsaved.update { all ->
                val former = all[tripId]
                when {
                    r !is LogbookResult.Ok -> all + (tripId to UnsavedNote(change.note, base))
                    // (one typed on top of something else is still the person's to decide)
                    former != null && (former.base == base || former.note == change.note) -> all - tripId
                    else -> all
                }
            }
        }
        if (r is LogbookResult.Ok) setupRepository.keep(signIn) {
            _months.update { all -> all.mapValues { (_, m) -> LogbookLogic.withTrip(m, r.value) } }
        }
        r
    }

    /** What was typed, and the note as it was then: only over that one it goes by itself. */
    data class UnsavedNote(val note: String, val base: String) {
        fun fits(trip: LogbookTrip) = (trip.note ?: "") == base
    }

    private val _unsaved = MutableStateFlow<Map<Long, UnsavedNote>>(emptyMap())

    /** Notes the server did not take, by trip: shown and tried again when the trip is opened (until the app ends, or another sign-in). */
    val unsaved: StateFlow<Map<Long, UnsavedNote>> = _unsaved.asStateFlow()

    fun dropUnsaved(tripId: Long) = _unsaved.update { it - tripId }

    /** For what was typed when its page closes: goes out on its own, only under the sign-in [signIn] it was typed under. */
    fun updateTripLater(signIn: SignIn, tripId: Long, change: LogbookTripChange, base: String) {
        scope.launchSignedIn(setupRepository, signIn) { updateTrip(tripId, change, base) }
    }

    fun signIn(): SignIn = setupRepository.signIn()

    suspend fun export(vehicleId: Long, from: String, to: String, format: String): LogbookResult<LogbookExportFile> =
        api.export(vehicleId, from, to, format)

    /** The list shows only [filter]'s trips (null: all again). */
    fun setListFilter(filter: LogbookListFilter?) {
        _listFilter.value = filter
    }

    fun clear() {
        _months.value = emptyMap()
        _unsaved.value = emptyMap()
        _listFilter.value = null
        lastVehicleId = null
    }
}
