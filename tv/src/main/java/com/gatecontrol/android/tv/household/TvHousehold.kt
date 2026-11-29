package com.gatecontrol.android.tv.household

import android.os.SystemClock
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.DeviceSession
import com.gatecontrol.android.network.HouseholdPerson
import com.gatecontrol.android.network.HouseholdSignOutRequest
import com.gatecontrol.android.network.PermissionsResponse
import com.gatecontrol.android.tv.chat.TvChats
import com.gatecontrol.android.tv.drive.TvMediaSelection
import com.gatecontrol.android.tv.mail.TvMail
import com.gatecontrol.android.tv.notizen.TvNotizen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** What this TV is for the server: unknown yet (or an older server), a personal device, or a household device. */
sealed interface TvHouseholdMode {
    data object Unknown : TvHouseholdMode
    data object Personal : TvHouseholdMode

    /** A household device called [name]; a person's sign-in ends after [idleMs] without a key, at the latest [maxMs]. */
    data class Household(val name: String?, val idleMs: Long, val maxMs: Long) : TvHouseholdMode
}

/** A person as the TV shows it: name, initials and the key of the favourite colour (never username or mail address). */
data class TvPerson(val id: Long, val name: String, val initials: String, val color: String?)

/** Who is signed in on this TV: since [startedAt] (elapsed realtime), with the phone or the PIN. */
data class TvSignedIn(val person: TvPerson, val via: String, val startedAt: Long, val idleMs: Long, val maxMs: Long)

/** The server's people → the TV's (pure). */
object TvPeople {
    fun of(p: HouseholdPerson?): TvPerson? {
        if (p == null || p.id <= 0) return null
        val name = p.name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val initials = p.initials?.trim()?.takeIf { it.isNotEmpty() }?.take(2) ?: name.take(1).uppercase()
        return TvPerson(p.id, name, initials, p.color)
    }

    /** The mode of `GET /api/v1/client/permissions` (older servers send no `device`: unknown, the TV stays as it was). */
    fun modeOf(r: PermissionsResponse): TvHouseholdMode = when (r.device?.role) {
        "household" -> TvHouseholdMode.Household(
            name = r.device?.name?.takeIf { it.isNotBlank() },
            idleMs = (r.household?.idleS ?: DEFAULT_IDLE_S).coerceIn(60, 4 * 3600) * 1000,
            maxMs = (r.household?.maxS ?: DEFAULT_MAX_S).coerceIn(600, 24 * 3600) * 1000,
        )
        "personal" -> TvHouseholdMode.Personal
        else -> TvHouseholdMode.Unknown
    }

    const val DEFAULT_IDLE_S = 15 * 60L
    const val DEFAULT_MAX_S = 4 * 3600L
}

/**
 * Everything personal the TV keeps in memory or in its cache: gone the moment a person signs out (the view models
 * of the pages reset themselves on [TvHousehold.signedOut]).
 */
@Singleton
class TvSignOutCleaner @Inject constructor(
    private val chats: TvChats,
    private val mail: TvMail,
    private val notes: TvNotizen,
    private val selection: TvMediaSelection,
    private val notices: TvSessionNotices,
) {
    fun clean() {
        runCatching { notices.clear() }
        runCatching { chats.clear() }
        runCatching { mail.clear() }
        runCatching { notes.clear() }
        runCatching { selection.clear() }
    }
}

/**
 * The household mode of GateControl TV (server ≥ 1.330.0): the TV belongs to nobody; a person signs in on purpose
 * (phone QR code or person + portal PIN, [com.gatecontrol.android.tv.household.TvSigninViewModel]) and gets a
 * short-lived session that lives only in memory ([DeviceSession]). The sign-in ends after 15 minutes without a key
 * (warning 60 s before), at standby, screen saver and photo frame, 2 minutes after leaving the app, after 4 hours, with
 * the menu key held, from the person's phone and when the server says so — and then everything personal is cleared.
 */
@Singleton
class TvHousehold @Inject constructor(
    private val apiClientProvider: ApiClientProvider,
    private val setupRepository: SetupRepository,
    private val cleaner: TvSignOutCleaner,
) {
    /** Replaceable in tests. */
    internal var clock: () -> Long = SystemClock::elapsedRealtime
    internal var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _mode = MutableStateFlow<TvHouseholdMode>(TvHouseholdMode.Unknown)
    val mode: StateFlow<TvHouseholdMode> = _mode.asStateFlow()

    private val _signedIn = MutableStateFlow<TvSignedIn?>(null)
    val signedIn: StateFlow<TvSignedIn?> = _signedIn.asStateFlow()

    /** „Noch da?“: seconds until the sign-out, null: no warning. */
    private val _warning = MutableStateFlow<Int?>(null)
    val warning: StateFlow<Int?> = _warning.asStateFlow()

    /** Counts the sign-outs: the activity resets the pages and shows „Abgemeldet“. */
    private val _signedOut = MutableStateFlow(0)
    val signedOut: StateFlow<Int> = _signedOut.asStateFlow()

    @Volatile private var lastKeyAt = 0L
    @Volatile private var lastTouchAt = 0L
    @Volatile private var inViewer = false
    @Volatile private var stoppedAt: Long? = null
    private var ticker: Job? = null
    private var awayJob: Job? = null

    private val serverEnded: () -> Unit = { finish(reason = "server", tellServer = false) }

    init {
        DeviceSession.addExpiredListener(serverEnded)
    }

    val isHousehold: Boolean get() = _mode.value is TvHouseholdMode.Household

    /** Ask the server what this TV is (and whether a session is still valid). Older servers: unknown, nothing changes. */
    suspend fun refresh() {
        val server = setupRepository.getServerUrl()
        if (server.isBlank()) return
        val r = try {
            withContext(Dispatchers.IO) { apiClientProvider.getClient(server).getPermissions() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("household: permissions not loaded (%s)", e.javaClass.simpleName)
            return
        }
        val mode = TvPeople.modeOf(r)
        _mode.value = mode
        // no longer a household device (made personal by the administrator): nobody to sign out, but nothing stays
        if (mode !is TvHouseholdMode.Household && _signedIn.value != null) finish(reason = "device", tellServer = false)
        if (mode is TvHouseholdMode.Household && _signedIn.value != null && r.household?.session == null && DeviceSession.value == null) {
            finish(reason = "server", tellServer = false)
        }
    }

    /** The server's answer of a sign-in (QR code approved or PIN right). False: not usable. */
    fun signedIn(session: String?, user: HouseholdPerson?, via: String, idleS: Long?, maxS: Long?): Boolean {
        val person = TvPeople.of(user) ?: return false
        DeviceSession.set(session)
        if (DeviceSession.value == null) return false
        val now = clock()
        val mode = _mode.value as? TvHouseholdMode.Household
        val idle = (idleS ?: 0L).takeIf { it > 0 }?.times(1000) ?: mode?.idleMs ?: TvPeople.DEFAULT_IDLE_S * 1000
        val max = (maxS ?: 0L).takeIf { it > 0 }?.times(1000) ?: mode?.maxMs ?: TvPeople.DEFAULT_MAX_S * 1000
        lastKeyAt = now
        lastTouchAt = now
        stoppedAt = null
        _warning.value = null
        _signedIn.value = TvSignedIn(person, via, now, idle, max)
        startTicker()
        return true
    }

    /** A key of the remote (any input in GateControl). Closes the warning. */
    fun key() {
        lastKeyAt = clock()
        if (_warning.value != null) _warning.value = null
    }

    /** GateControl's own viewer or player is in front (the remote's keys go there; the idle clock stands still). */
    fun inViewer(on: Boolean) {
        inViewer = on
        if (!on) lastKeyAt = clock()
    }

    /** GateControl left for another app or the home screen: signed out after 2 minutes (also while still away). */
    fun stopped() {
        if (_signedIn.value == null) return
        stoppedAt = clock()
        awayJob?.cancel()
        awayJob = scope.launch {
            delay(TvSessionClock.BACKGROUND_MS)
            if (stoppedAt != null) signOut(TvSessionClock.REASON_BACKGROUND)
        }
    }

    /** Back in GateControl. */
    fun started() {
        val away = stoppedAt
        stoppedAt = null
        awayJob?.cancel()
        awayJob = null
        if (_signedIn.value != null && TvSessionClock.backTooLate(away, clock())) signOut(TvSessionClock.REASON_BACKGROUND)
    }

    /** Sign out now: tells the server (best effort), forgets the session, clears everything personal. */
    fun signOut(reason: String) = finish(reason, tellServer = true)

    private fun finish(reason: String, tellServer: Boolean) {
        val was = _signedIn.value
        val session = DeviceSession.value
        DeviceSession.clear()
        if (was == null && session == null) return
        _signedIn.value = null
        _warning.value = null
        ticker?.cancel()
        ticker = null
        awayJob?.cancel()
        awayJob = null
        stoppedAt = null
        cleaner.clean()
        _signedOut.value += 1
        if (tellServer && session != null) {
            scope.launch {
                val server = setupRepository.getServerUrl()
                runCatching {
                    withTimeoutOrNull(5_000) {
                        // the session goes along explicitly: it is no longer the stored one
                        apiClientProvider.getClient(server).householdSignOutWith(session, HouseholdSignOutRequest(reason))
                    }
                }.onFailure { Timber.d("household: sign-out not told (%s)", it.javaClass.simpleName) }
            }
        }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                val s = _signedIn.value ?: break
                val now = clock()
                when (val t = TvSessionClock.tick(now, s.startedAt, lastKeyAt, s.idleMs, s.maxMs, inViewer)) {
                    is TvSessionClock.Tick.End -> {
                        signOut(t.reason)
                        break
                    }
                    is TvSessionClock.Tick.Warn -> _warning.value = t.secondsLeft
                    TvSessionClock.Tick.Active -> if (_warning.value != null) _warning.value = null
                }
                if (TvSessionClock.touchDue(now, lastTouchAt, lastKeyAt, inViewer)) {
                    lastTouchAt = now
                    touchServer()
                }
                delay(TICK_MS)
            }
        }
    }

    /** Tells the server the session is used (a 401 session_expired signs out through [DeviceSession]). */
    private suspend fun touchServer() {
        val server = setupRepository.getServerUrl()
        runCatching { withContext(Dispatchers.IO) { apiClientProvider.getClient(server).householdSession() } }
            .onSuccess { r -> if (r.isSuccessful && r.body()?.session == null && DeviceSession.value != null) finish("server", tellServer = false) }
    }

    private companion object {
        const val TICK_MS = 1_000L
    }
}
