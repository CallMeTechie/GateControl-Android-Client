package com.gatecontrol.android.familie.emergency

import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.familie.FamilieApi
import com.gatecontrol.android.familie.FamilieJson
import com.gatecontrol.android.familie.FamilieResult
import com.gatecontrol.android.familie.FamilieStorage
import com.gatecontrol.android.familie.errorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** What the emergency screen shows. */
data class EmergencyState(
    val card: EmergencyCard? = null,
    /** When [card] came from the server (epoch ms). */
    val savedAtMs: Long? = null,
    /** The last refresh did not reach the server: [card] is the offline copy ("Stand: …"). */
    val stale: Boolean = false,
    /** An encrypted copy is on the phone ("offline gespeichert"). */
    val offlineCopy: Boolean = false,
    val loading: Boolean = false,
    /** Error code of the last refresh. */
    val error: String? = null,
)

/**
 * The emergency card: from the server when reachable, else from the
 * encrypted copy of the last answer ([EmergencyCacheStore]). Every
 * successful `GET emergency` replaces the copy; leaving the family or the
 * module being switched off removes it.
 */
@Singleton
class EmergencyRepository @Inject constructor(
    private val api: FamilieApi,
    private val cache: EmergencyCacheStore,
    private val storage: FamilieStorage,
) : KeepsSignInData {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(EmergencyState())
    val state: StateFlow<EmergencyState> = _state.asStateFlow()

    private val setup get() = storage.setupRepository

    /** Login the state in memory belongs to. */
    @Volatile private var owner: String? = null

    private suspend fun ensureOwner() {
        val key = storage.ownerKey()
        if (owner != key) {
            owner = key
            _state.value = EmergencyState()
        }
    }

    /** The offline copy, when nothing is shown yet. */
    suspend fun loadCached() = mutex.withLock {
        ensureOwner()
        if (_state.value.card != null) return@withLock
        val entry = withContext(Dispatchers.IO) { cache.read() } ?: return@withLock
        _state.update { it.copy(card = FamilieJson.emergency(entry.data), savedAtMs = entry.savedAtMs, stale = true, offlineCopy = true) }
    }

    override suspend fun signedOut() = mutex.withLock {
        withContext(Dispatchers.IO) { cache.clear() }
        _state.value = EmergencyState()
    }

    override suspend fun dropFormer(owner: String) {
        mutex.withLock { ensureOwner() }
        withContext(Dispatchers.IO) { cache.read() }
    }

    suspend fun refresh(): FamilieResult<EmergencyCard> = setup.withSignIn(changed = { FamilieResult.Offline }) { signIn ->
        loadCached()
        _state.update { it.copy(loading = true) }
        val r = api.emergency()
        mutex.withLock { withContext(Dispatchers.IO) { setup.keep(signIn) { take(r, signIn) } } }
        when (r) {
            is FamilieResult.Ok -> FamilieResult.Ok(r.value.card)
            is FamilieResult.Failed -> r
            FamilieResult.Offline -> FamilieResult.Offline
            FamilieResult.NotConfigured -> FamilieResult.NotConfigured
        }
    }

    private fun take(r: FamilieResult<FamilieApi.EmergencyFetch>, signIn: SignIn) {
        when (r) {
            is FamilieResult.Ok -> {
                val now = System.currentTimeMillis()
                val saved = cache.write(signIn.owner, r.value.raw, now)
                _state.value = EmergencyState(card = r.value.card, savedAtMs = now, stale = false, offlineCopy = saved)
            }
            is FamilieResult.Failed -> if (r.code == "not_member" || r.code == "module_off" || r.http == 404) {
                cache.clear()
                _state.value = EmergencyState(error = r.code)
            } else {
                _state.update { it.copy(loading = false, stale = it.card != null, error = r.code) }
            }
            else -> _state.update { it.copy(loading = false, stale = it.card != null, error = r.errorCode()) }
        }
    }

    suspend fun saveMember(userId: Int, draft: EmergencyMemberDraft): FamilieResult<Unit> =
        setup.withSignIn(changed = { FamilieResult.Offline }) {
            api.putEmergencyMember(userId, draft).also { if (it is FamilieResult.Ok) refresh() }
        }

    suspend fun saveContacts(contacts: List<EmergencyContact>): FamilieResult<Unit> =
        setup.withSignIn(changed = { FamilieResult.Offline }) {
            api.putEmergencyContacts(contacts).also { if (it is FamilieResult.Ok) refresh() }
        }
}
