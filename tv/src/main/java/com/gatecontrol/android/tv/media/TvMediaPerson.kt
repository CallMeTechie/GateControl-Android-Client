package com.gatecontrol.android.tv.media

import android.content.Context
import android.widget.Toast
import com.gatecontrol.android.media.MediaHub
import com.gatecontrol.android.media.MediaRowsCache
import com.gatecontrol.android.media.MediaSourceKind
import com.gatecontrol.android.media.server.MediaServerSources
import com.gatecontrol.android.network.DeviceSession
import com.gatecontrol.android.tv.R
import com.gatecontrol.android.tv.household.TvHousehold
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What [TvMediaPerson] tells the page „Medien“: [cleared] counts the moments it must forget its rows; [ready] is the
 * last of them whose list is there (the page loads anew once [ready] reaches [cleared]).
 */
data class TvMediaSwitch(val cleared: Int = 0, val ready: Int = 0)

/** The short hint after a person signed in, when the household's Jellyfin user stays (pure). */
object TvMediaPersonHint {
    /** The string of the hint for [personProblem] (`no_mapping`, `no_access`), or null: none. */
    fun of(personProblem: String?): Int? = when (personProblem) {
        "no_mapping" -> R.string.tv_media_person_no_mapping
        "no_access" -> R.string.tv_media_person_no_access
        else -> null
    }
}

/**
 * Medien follows the person signed in on a household TV (decision d, plugin Medien ≥ 1.8.0): signed in, the server's
 * list is the person's (their Jellyfin user: libraries, „Weiterschauen“, progress) and the TV signs in to Jellyfin
 * with a sign-in of its own for them; signed out (also automatically) at once back to the household's. Nothing
 * personal stays: the page forgets its rows at once ([switch] `cleared`), the rows cache goes (also from the disk),
 * the person's Jellyfin access is dropped — after [GRACE_MS], so that the player closed by the sign-out
 * ([com.gatecontrol.android.tv.ui.drive.TvMediaActivity]) still saves where it stopped — and then the list is asked
 * as the household (the plugin deletes the person's sign-in in Jellyfin then). Without a Jellyfin user for the person
 * the household's stays, with a short hint. GateDrop and the shares are not touched.
 *
 * At the start of the app no session exists (it is kept in memory only): a person's access left by a crash goes.
 */
@Singleton
class TvMediaPerson internal constructor(
    private val household: TvHousehold,
    private val servers: MediaServerSources,
    private val rowsCache: MediaRowsCache,
    private val media: MediaHub,
    private val hint: (Int) -> Unit,
    private val scope: CoroutineScope,
    private val graceMs: Long = GRACE_MS,
    private val main: CoroutineDispatcher = Dispatchers.Main,
) {
    @Inject
    constructor(
        household: TvHousehold,
        servers: MediaServerSources,
        rowsCache: MediaRowsCache,
        media: MediaHub,
        @ApplicationContext context: Context,
    ) : this(
        household,
        servers,
        rowsCache,
        media,
        hint = { res -> Toast.makeText(context, res, Toast.LENGTH_LONG).show() },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private val _switch = MutableStateFlow(TvMediaSwitch())
    val switch: StateFlow<TvMediaSwitch> = _switch.asStateFlow()

    private var job: Job? = null

    init {
        // no session at the start: a person's access of before (the process was gone) is not kept
        if (DeviceSession.value == null && household.signedIn.value == null && servers.dropPersonal()) {
            Timber.i("Medien: a person's access left from before removed")
            rowsCache.clear()
            servers.refreshLater()
        }
        scope.launch {
            household.signedIn.map { it?.person?.id }.distinctUntilChanged().drop(1).collect { person -> changed(person) }
        }
    }

    /** The person on the TV changed ([person] null: signed out, back to the household). */
    @Synchronized
    internal fun changed(person: Long?) {
        val gen = _switch.value.cleared + 1
        _switch.value = _switch.value.copy(cleared = gen)
        rowsCache.clear()
        job?.cancel()
        job = scope.launch {
            try {
                // signed out: the player's last progress report still goes with the person's access
                if (person == null) delay(graceMs)
                servers.viewerChanged()
                rowsCache.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Medien: the switch of the person failed (%s)", e.javaClass.simpleName)
            }
            _switch.value = _switch.value.copy(ready = gen)
            if (person != null) {
                val problem = media.store.sources.value.firstOrNull { it.managed && it.kind == MediaSourceKind.JELLYFIN && it.personProblem != null }?.personProblem
                TvMediaPersonHint.of(problem)?.let { res -> withContext(main) { runCatching { hint(res) } } }
            }
        }
    }

    companion object {
        /** How long the player closed by a sign-out has for its last report before the person's access goes. */
        const val GRACE_MS = 2_000L
    }
}
