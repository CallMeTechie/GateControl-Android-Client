package com.gatecontrol.android.tv.household

import com.gatecontrol.android.notify.model.HouseholdNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** A new mail or chat message of the person signed in, as the TV shows it for a few seconds ([key] changes each time). */
data class TvSessionNotice(val key: Long, val kind: HouseholdNotice.Kind, val title: String, val body: String, val person: String)

/** When a household notice may appear (pure, unit-tested). */
object TvSessionNoticeRules {
    /** How long the overlay stays (a bar runs down, like the doorbell's window). */
    const val SHOW_MS = 8_000L

    /** The first 16 hex characters of the SHA-256 of [session] — what the server sends as `sid`. */
    fun sidOf(session: String?): String? {
        if (session.isNullOrEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(session.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Only while somebody is signed in ([person] not null) and the notice was sent for exactly the session this TV
     * holds now: never in the household view, never one meant for a session that already ended.
     */
    fun accept(notice: HouseholdNotice, session: String?, person: TvPerson?): Boolean =
        person != null && sidOf(session) == notice.sid
}

/**
 * The live notices of the person signed in on this household TV (server ≥ 1.331.0, `event: household_notice`): the
 * newest one only, in memory, gone after [TvSessionNoticeRules.SHOW_MS] and at once when the person signs out
 * ([clear] from [TvSignOutCleaner]). Never a system notification — Fire OS would keep it in its list.
 */
@Singleton
class TvSessionNotices @Inject constructor() {
    internal var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _current = MutableStateFlow<TvSessionNotice?>(null)
    val current: StateFlow<TvSessionNotice?> = _current.asStateFlow()

    private var seq = 0L
    private var hideJob: Job? = null

    /** A notice from the push stream: shown when [TvSessionNoticeRules.accept]s it. */
    @Synchronized
    fun show(notice: HouseholdNotice, session: String?, person: TvPerson?) {
        if (!TvSessionNoticeRules.accept(notice, session, person)) return
        seq += 1
        val shown = TvSessionNotice(seq, notice.kind, notice.title, notice.body, person?.name.orEmpty())
        _current.value = shown
        hideJob?.cancel()
        hideJob = scope.launch {
            delay(TvSessionNoticeRules.SHOW_MS)
            hide(shown.key)
        }
    }

    /** The overlay went (time up): only when it is still [key]. */
    @Synchronized
    fun hide(key: Long) {
        if (_current.value?.key == key) _current.value = null
    }

    /** Signed out (or the session ended): nothing stays. */
    @Synchronized
    fun clear() {
        hideJob?.cancel()
        hideJob = null
        _current.value = null
    }
}
