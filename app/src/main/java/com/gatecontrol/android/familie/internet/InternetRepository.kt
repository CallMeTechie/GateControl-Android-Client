package com.gatecontrol.android.familie.internet

import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.familie.FamilieApi
import com.gatecontrol.android.familie.FamilieResult
import com.gatecontrol.android.familie.FamilieStorage
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * „Internet zu Hause“ as the server answered last, shared by the card on
 * the Familie start screen and the page: a change on the page shows on the
 * card at once. Kept in memory only (per login). A server without the
 * function — an older plugin answers 404, a newer one `available: false` —
 * leaves [snapshot] without anything to show; that is not an error.
 */
@Singleton
class InternetRepository @Inject constructor(
    private val api: FamilieApi,
    private val storage: FamilieStorage,
) : KeepsSignInData {
    private val _snapshot = MutableStateFlow<InternetSnapshot?>(null)
    val snapshot: StateFlow<InternetSnapshot?> = _snapshot.asStateFlow()

    @Volatile private var owner: String? = null

    /** `GET internet`. An answer replaces the snapshot; a refusal drops it, no answer (offline) keeps it. */
    suspend fun refresh(nowMs: Long = System.currentTimeMillis()): FamilieResult<InternetSnapshot> = signedIn { signIn ->
        val key = signIn.owner
        if (key != owner) {
            owner = key
            _snapshot.value = null
        }
        when (val r = api.internet()) {
            is FamilieResult.Ok -> InternetSnapshot(r.value, nowMs).let {
                storage.setupRepository.keep(signIn) { _snapshot.value = it }
                FamilieResult.Ok(it)
            }
            is FamilieResult.Failed -> {
                storage.setupRepository.keep(signIn) { _snapshot.value = null }
                if (missing(r)) FamilieResult.Ok(InternetSnapshot(UNAVAILABLE, nowMs)) else r
            }
            FamilieResult.Offline -> FamilieResult.Offline
            FamilieResult.NotConfigured -> FamilieResult.NotConfigured
        }
    }

    suspend fun pause(childId: Int, request: PauseRequest): FamilieResult<InternetChild> = signedIn { changed(api.internetPause(childId, request), it) }

    suspend fun resume(childId: Int): FamilieResult<InternetChild> = signedIn { changed(api.internetResume(childId), it) }

    suspend fun extend(childId: Int, minutes: Int, fromNow: Boolean = false): FamilieResult<InternetChild> =
        signedIn { changed(api.internetExtend(childId, minutes, fromNow), it) }

    /** One sign-in for the request and what is kept of it; after a change of it: as without a network. */
    private suspend fun <T> signedIn(block: suspend (SignIn) -> FamilieResult<T>): FamilieResult<T> =
        storage.setupRepository.withSignIn(changed = { FamilieResult.Offline }, block)

    override suspend fun dropFormer(owner: String) {
        if (this.owner == null || this.owner == owner) return
        this.owner = null
        _snapshot.value = null
    }

    override suspend fun signedOut() {
        _snapshot.value = null
    }

    /** The answer of a change is the child as it is now. */
    private fun changed(r: FamilieResult<InternetChild>, signIn: SignIn): FamilieResult<InternetChild> {
        if (r is FamilieResult.Ok) storage.setupRepository.keep(signIn) { _snapshot.value = _snapshot.value?.with(r.value) }
        return r
    }

    companion object {
        private val UNAVAILABLE = InternetPayload(available = false, manage = false, children = emptyList())

        /** The server has no „Internet zu Hause“: a plugin before 1.18 (unknown path) or one that says so. */
        fun missing(r: FamilieResult.Failed): Boolean = r.http == 404 || r.code == "unavailable"
    }
}
