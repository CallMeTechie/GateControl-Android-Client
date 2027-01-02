package com.gatecontrol.android.logbook

import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.support.CrashReports
import com.gatecontrol.android.data.asContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    /** Saves [change] of [tripId] (a note: [saveNote]); the saved trip replaces the old one in every loaded month. */
    suspend fun updateTrip(tripId: Long, change: LogbookTripChange): LogbookResult<LogbookTrip> = signedIn { signIn ->
        val r = api.updateTrip(tripId, change)
        if (r is LogbookResult.Ok) setupRepository.keep(signIn) {
            _months.update { all -> all.mapValues { (_, m) -> LogbookLogic.withTrip(m, r.value) } }
        }
        r
    }

    // ── the note of a trip ──

    /** A note of this person that is not on the server, and the note it was typed over. */
    data class UnsavedNote(val note: String, val base: String)

    /** What is typed into the field. [base]: the note there when the typing began; [from]: the one of [unsaved] the field showed then. */
    data class TypedNote(val tripId: Long, val text: String, val base: String, val from: UnsavedNote?, val signIn: SignIn)

    enum class NoteSaved {
        SAVED,
        /** Nothing to save. */
        SAME,
        /** The note is another one than when the typing began: nothing was sent, the person decides (as with [unsaved]). */
        ASKED,
    }

    private val _unsaved = MutableStateFlow<Map<Long, List<UnsavedNote>>>(emptyMap())

    /** By trip: notes that were not taken, the latest at the end; until the app ends, or another sign-in. */
    val unsaved: StateFlow<Map<Long, List<UnsavedNote>>> = _unsaved.asStateFlow()

    private val _sending = MutableStateFlow<Map<Long, TypedNote>>(emptyMap())

    /** By trip: the note on its way. */
    val sending: StateFlow<Map<Long, TypedNote>> = _sending.asStateFlow()

    /** One note after the other: each is compared with what the one before it left. */
    private val noteLock = Mutex()

    private fun trip(id: Long): LogbookTrip? = _months.value.values.firstNotNullOfOrNull { m -> m.trips.firstOrNull { it.id == id } }

    /** The latest note of trip [id] that was not taken, when the trip still has the one it was typed over. */
    fun again(id: Long): TypedNote? {
        val now = trip(id)?.note.orEmpty()
        val u = _unsaved.value[id].orEmpty().lastOrNull { it.base == now }?.takeIf { _sending.value[id] == null } ?: return null
        return TypedNote(id, u.note, u.base, u, signIn())
    }

    /** To be called before [saveNote]: from here on the field shows it. */
    fun begin(typed: TypedNote) = _sending.update { it + (typed.tripId to typed) }

    /** Saves what was typed, under the sign-in it was typed under — only over the note it was typed over. */
    suspend fun saveNote(typed: TypedNote): LogbookResult<NoteSaved> = try {
        withContext(typed.signIn.asContext()) { noteLock.withLock { signedIn { s -> save(typed, s) } } }
    } finally {
        _sending.update { if (it[typed.tripId] === typed) it - typed.tripId else it }
    }

    private suspend fun save(typed: TypedNote, s: SignIn): LogbookResult<NoteSaved> {
        val id = typed.tripId
        val note = typed.text.trim()
        val now = trip(id)?.let { it.note.orEmpty() } ?: typed.base
        // typed on in a note that was on its way then, and was not taken
        val from = typed.from ?: _unsaved.value[id].orEmpty().lastOrNull { typed.base != now && it.note == typed.base && it.base == now }
        val base = if (from != null && typed.base == from.note) from.base else typed.base
        fun put(kept: UnsavedNote?) = setupRepository.keep(s) {
            _unsaved.update { all ->
                val left = all[id].orEmpty().filter { it != from && it.note != note } + listOfNotNull(kept)
                if (left.isEmpty()) all - id else all + (id to left)
            }
        }
        if (note == now.trim() || note == base.trim()) {
            put(null)
            return LogbookResult.Ok(NoteSaved.SAME)
        }
        if (now != base) {
            put(UnsavedNote(note, base))
            return LogbookResult.Ok(NoteSaved.ASKED)
        }
        return when (val r = updateTrip(id, LogbookTripChange(note = note))) {
            is LogbookResult.Ok -> LogbookResult.Ok(NoteSaved.SAVED).also { put(null) }
            is LogbookResult.Failed -> r.also { put(UnsavedNote(note, base)) }
            else -> LogbookResult.Offline.also { put(UnsavedNote(note, base)) }
        }
    }

    /** [saveNote] on its own, when the page closes. */
    fun saveNoteLater(typed: TypedNote) {
        begin(typed)
        scope.launch { saveNote(typed) }
    }

    fun dropUnsaved(tripId: Long, note: UnsavedNote) = _unsaved.update { all ->
        val left = all[tripId].orEmpty() - note
        if (left.isEmpty()) all - tripId else all + (tripId to left)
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
        _sending.value = emptyMap()
        _listFilter.value = null
        lastVehicleId = null
    }
}
