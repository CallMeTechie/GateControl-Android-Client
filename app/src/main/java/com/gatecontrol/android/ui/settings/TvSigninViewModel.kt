package com.gatecontrol.android.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.common.EnrollmentLink
import com.gatecontrol.android.common.TvPairCode
import com.gatecontrol.android.common.TvSigninLink
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.ApiErrors
import com.gatecontrol.android.network.HouseholdSigninApproveRequest
import com.gatecontrol.android.network.TvSessionItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** Why signing in on a TV did not work (texts in [TvSigninScreen]). */
enum class TvSigninError {
    /** Wrong, expired or used code / QR code (the server does not tell them apart). */
    INVALID_CODE,
    LOCKED,

    /** A child the administrator has not allowed to sign in on the TV. */
    CHILD_NOT_ALLOWED,
    NOT_ALLOWED,
    RATE_LIMITED,

    /** The server cannot do this yet (before 1.330.0). */
    NOT_SUPPORTED,
    OTHER_SERVER,
    NOT_A_TV_CODE,
    NOT_SET_UP,
    NETWORK,
}

sealed interface TvSigninResult {
    data class SignedIn(val device: String?) : TvSigninResult
    data class Failed(val error: TvSigninError, val retryAfterS: Long? = null) : TvSigninResult
}

/** Pure rules of the phone's part (unit-tested). */
object TvSigninRules {
    fun errorOf(status: Int, code: String?): TvSigninError = when {
        code == "invalid_code" -> TvSigninError.INVALID_CODE
        code == "locked" -> TvSigninError.LOCKED
        code == "child_not_allowed" -> TvSigninError.CHILD_NOT_ALLOWED
        code == "not_allowed" || code == "user_disabled" || code == "personal_only" -> TvSigninError.NOT_ALLOWED
        status == 429 -> TvSigninError.RATE_LIMITED
        status == 404 -> TvSigninError.NOT_SUPPORTED
        status == 400 -> TvSigninError.INVALID_CODE
        status == 401 || status == 403 -> TvSigninError.NOT_ALLOWED
        else -> TvSigninError.NETWORK
    }

    fun sameServer(link: TvSigninLink, phoneServer: String): Boolean {
        val own = EnrollmentLink.normalizeServerUrl(phoneServer) ?: return false
        return own.equals(link.serverUrl, ignoreCase = true)
    }

    /** Only sign-ins that still run, newest first (the server sends no others; a clock that is off does not matter). */
    fun running(list: List<TvSessionItem>?): List<TvSessionItem> = list.orEmpty().filter { it.id > 0 }.sortedByDescending { it.createdAt ?: 0L }
}

/**
 * „Am TV anmelden“: the QR code of the dialog „Wer bist du?“ on a household TV (scanned, or opened as
 * `gatecontrol://tv-signin` link) or its code → this person is signed in on that TV (server ≥ 1.330.0). Also the
 * person's sign-ins on TVs with „Abmelden“.
 */
@HiltViewModel
class TvSigninViewModel @Inject constructor(
    private val setupRepository: SetupRepository,
    private val apiClientProvider: ApiClientProvider,
) : ViewModel() {

    data class UiState(
        val code: String = "",
        /** From the TV's QR code: its server and sign-in id. */
        val link: TvSigninLink? = null,
        /** The TV of the QR code (asked from the server before confirming). */
        val device: String? = null,
        val idleMinutes: Int = 15,
        val busy: Boolean = false,
        val result: TvSigninResult? = null,
        val sessions: List<TvSessionItem> = emptyList(),
        val ending: Long? = null,
    ) {
        val canApprove: Boolean
            get() = !busy && result !is TvSigninResult.SignedIn && (link != null || TvPairCode.normalize(code) != null)
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private fun api() = apiClientProvider.getClient(setupRepository.getServerUrl())

    /** A scanned QR code or an opened link. Anything but a TV sign-in link of this phone's server is refused. */
    fun onLink(raw: String?) {
        if (raw.isNullOrBlank()) return
        val link = TvSigninLink.parse(raw)
        val error = when {
            link == null -> TvSigninError.NOT_A_TV_CODE
            !setupRepository.isConfigured() -> TvSigninError.NOT_SET_UP
            !TvSigninRules.sameServer(link, setupRepository.getServerUrl()) -> TvSigninError.OTHER_SERVER
            else -> null
        }
        if (error != null || link == null) {
            _state.update { it.copy(link = null, device = null, result = TvSigninResult.Failed(error ?: TvSigninError.NOT_A_TV_CODE)) }
            return
        }
        _state.update { it.copy(link = link, device = null, result = null) }
        viewModelScope.launch {
            val r = runCatching { api().householdSigninInfo(HouseholdSigninApproveRequest(signinId = link.signinId)) }.getOrNull()
            val body = r?.body()
            if (r != null && r.isSuccessful && body != null) {
                _state.update { it.copy(device = body.device, idleMinutes = ((body.idleS ?: 900L) / 60).toInt().coerceAtLeast(1)) }
            } else if (r != null) {
                val err = ApiErrors.body(r)
                _state.update { it.copy(result = TvSigninResult.Failed(TvSigninRules.errorOf(r.code(), ApiErrors.code(err)), ApiErrors.number(err, "retryAfter"))) }
            }
        }
    }

    fun onCodeChange(raw: String) {
        _state.update { it.copy(code = TvPairCode.cleanInput(raw), result = it.result as? TvSigninResult.SignedIn) }
    }

    /** Not this TV: forget the QR code. */
    fun cancelLink() {
        _state.update { it.copy(link = null, device = null, result = null) }
    }

    fun approve() {
        val s = _state.value
        if (!s.canApprove) return
        if (!setupRepository.isConfigured()) {
            _state.update { it.copy(result = TvSigninResult.Failed(TvSigninError.NOT_SET_UP)) }
            return
        }
        val request = if (s.link != null) HouseholdSigninApproveRequest(signinId = s.link.signinId) else HouseholdSigninApproveRequest(code = TvPairCode.normalize(s.code))
        _state.update { it.copy(busy = true, result = null) }
        viewModelScope.launch {
            val result = try {
                val r = api().householdSigninApprove(request)
                val body = r.body()
                if (r.isSuccessful && body?.ok == true) {
                    TvSigninResult.SignedIn(body.device ?: s.device)
                } else {
                    val err = ApiErrors.body(r)
                    TvSigninResult.Failed(TvSigninRules.errorOf(r.code(), ApiErrors.code(err)), ApiErrors.number(err, "retryAfter"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("TV sign-in: approve failed (%s)", e.javaClass.simpleName)
                TvSigninResult.Failed(TvSigninError.NETWORK)
            }
            _state.update {
                it.copy(busy = false, result = result, code = if (result is TvSigninResult.SignedIn) "" else it.code, link = if (result is TvSigninResult.SignedIn) null else it.link)
            }
            if (result is TvSigninResult.SignedIn) loadSessions()
        }
    }

    /** The person's sign-ins on TVs that still run. */
    fun loadSessions() {
        if (!setupRepository.isConfigured()) return
        viewModelScope.launch {
            val r = runCatching { api().myTvSessions() }.getOrNull()
            if (r != null && r.isSuccessful) _state.update { it.copy(sessions = TvSigninRules.running(r.body()?.sessions)) }
        }
    }

    /** „Am TV abmelden“: the TV forgets the person at once. */
    fun endSession(id: Long) {
        if (_state.value.ending != null) return
        _state.update { it.copy(ending = id) }
        viewModelScope.launch {
            val ok = runCatching { api().endMyTvSession(id) }.getOrNull()?.let { it.isSuccessful || it.code() == 404 } == true
            _state.update { s -> s.copy(ending = null, sessions = if (ok) s.sessions.filterNot { it.id == id } else s.sessions) }
            if (!ok) _state.update { it.copy(result = TvSigninResult.Failed(TvSigninError.NETWORK)) }
        }
    }
}
