package com.gatecontrol.android.tv.household

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.common.TvSigninLink
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.ApiErrors
import com.gatecontrol.android.network.HouseholdPerson
import com.gatecontrol.android.network.HouseholdSessionAnswer
import com.gatecontrol.android.network.HouseholdSigninPinRequest
import com.gatecontrol.android.network.HouseholdSigninPollRequest
import com.gatecontrol.android.network.HouseholdSigninStartResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.Response
import timber.log.Timber
import javax.inject.Inject

/** The left half of „Wer bist du?“: the QR code and the code for the phone. */
sealed interface TvSigninQr {
    data object Loading : TvSigninQr

    /** [code] „ABCD-EFGH“, [link] the QR code's content, valid until [expiresAt] (wall clock ms). */
    data class Code(val id: String, val secret: String, val code: String, val link: String, val expiresAt: Long, val intervalMs: Long) : TvSigninQr

    data class Failed(val error: TvSigninError) : TvSigninQr
}

enum class TvSigninError { NOT_SUPPORTED, RATE_LIMITED, NETWORK }

/** Why a person could not sign in (texts in the dialog). */
sealed interface TvSigninProblem {
    data class WrongPin(val attemptsLeft: Int?) : TvSigninProblem
    data class Locked(val minutes: Int) : TvSigninProblem
    data object NoPin : TvSigninProblem
    data object ChildNotAllowed : TvSigninProblem
    data object NotAllowed : TvSigninProblem
    data object Network : TvSigninProblem
}

/** A tile of „Person wählen und PIN eingeben“. */
data class TvPersonTile(val person: TvPerson, val locked: Boolean)

data class TvSigninUi(
    val qr: TvSigninQr = TvSigninQr.Loading,
    /** null: still loading. */
    val people: List<TvPersonTile>? = null,
    val chosen: Long? = null,
    val busy: Boolean = false,
    val problem: TvSigninProblem? = null,
    /** Signed in: the dialog closes. */
    val done: TvPerson? = null,
)

/** One step of the phone's way, from the answer of `signin/poll`. */
sealed interface TvPollStep {
    data class Pending(val intervalMs: Long?) : TvPollStep
    data class Approved(val answer: HouseholdSessionAnswer) : TvPollStep

    /** Expired or used: a new code. */
    data object Again : TvPollStep
    data class Refused(val problem: TvSigninProblem) : TvPollStep
    data object SlowDown : TvPollStep
    data object Unreachable : TvPollStep
}

/** How the server's answers of the sign-in become steps of the dialog. Pure, unit-tested. */
object TvSigninAnswers {
    private val ID_RE = Regex("^[A-Za-z0-9_-]{22}$")
    private val SECRET_RE = Regex("^[A-Za-z0-9_-]{43}$")
    const val TTL_MS = 5 * 60_000L
    private const val MIN_INTERVAL_MS = 2_000L
    private const val MAX_INTERVAL_MS = 15_000L

    fun start(status: Int, body: HouseholdSigninStartResponse?, server: String, now: Long): TvSigninQr {
        if (status !in 200..299) {
            return TvSigninQr.Failed(
                when (status) {
                    404 -> TvSigninError.NOT_SUPPORTED
                    429 -> TvSigninError.RATE_LIMITED
                    else -> TvSigninError.NETWORK
                },
            )
        }
        val id = body?.signinId?.takeIf { ID_RE.matches(it) } ?: return TvSigninQr.Failed(TvSigninError.NETWORK)
        val secret = body.pollSecret?.takeIf { SECRET_RE.matches(it) } ?: return TvSigninQr.Failed(TvSigninError.NETWORK)
        val code = body.code?.takeIf { it.isNotBlank() } ?: return TvSigninQr.Failed(TvSigninError.NETWORK)
        // the QR code holds the server's link only when it points to this sign-in on this TV's server
        val parsed = TvSigninLink.parse(body.link)
        val link = if (parsed != null && parsed.signinId == id && parsed.serverUrl.equals(server.trimEnd('/'), ignoreCase = true)) {
            body.link!!
        } else {
            TvSigninLink.build(server.trimEnd('/'), id)
        }
        val end = body.expiresAt?.takeIf { it > now && it - now <= TTL_MS + 60_000L } ?: (now + TTL_MS)
        val interval = ((body.interval ?: 3) * 1000L).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        return TvSigninQr.Code(id, secret, code, link, end, interval)
    }

    fun poll(status: Int, body: HouseholdSessionAnswer?, errorBody: String?): TvPollStep {
        if (status in 200..299) {
            return when (body?.status) {
                "pending" -> TvPollStep.Pending(body.interval?.let { it * 1000L })
                "approved" -> if (body.session.isNullOrBlank() || body.user == null) TvPollStep.Again else TvPollStep.Approved(body)
                else -> TvPollStep.Again
            }
        }
        return when (val e = ApiErrors.code(errorBody)) {
            "invalid_or_expired" -> TvPollStep.Again
            "slow_down" -> TvPollStep.SlowDown
            "child_not_allowed", "not_allowed", "user_disabled" -> TvPollStep.Refused(refusal(e))
            else -> when (status) {
                429 -> TvPollStep.SlowDown
                400, 404 -> TvPollStep.Again
                else -> TvPollStep.Unreachable
            }
        }
    }

    /** `signin/pin` failed: why. */
    fun pinProblem(status: Int, errorBody: String?): TvSigninProblem = when (val e = ApiErrors.code(errorBody)) {
        "wrong_pin" -> TvSigninProblem.WrongPin(ApiErrors.number(errorBody, "attemptsLeft")?.toInt())
        "locked" -> TvSigninProblem.Locked((((ApiErrors.number(errorBody, "retryAfter") ?: 900L) + 59) / 60).toInt().coerceAtLeast(1))
        "no_pin" -> TvSigninProblem.NoPin
        "child_not_allowed", "not_allowed", "user_disabled" -> refusal(e)
        else -> if (status == 429) TvSigninProblem.Locked(15) else TvSigninProblem.Network
    }

    private fun refusal(code: String?): TvSigninProblem =
        if (code == "child_not_allowed") TvSigninProblem.ChildNotAllowed else TvSigninProblem.NotAllowed

    fun tiles(people: List<HouseholdPerson>?): List<TvPersonTile> =
        people.orEmpty().mapNotNull { p -> TvPeople.of(p)?.let { TvPersonTile(it, p.locked == true) } }
}

/**
 * „Wer bist du?“ on a household TV: the QR code / code for the phone (polled while the dialog is open, renewed when
 * it expires) and the people with a portal PIN. A sign-in hands the session to [TvHousehold].
 */
@HiltViewModel
class TvSigninViewModel @Inject constructor(
    private val apiClientProvider: ApiClientProvider,
    private val setupRepository: SetupRepository,
    private val household: TvHousehold,
) : ViewModel() {

    private val _ui = MutableStateFlow(TvSigninUi())
    val ui: StateFlow<TvSigninUi> = _ui.asStateFlow()

    private var phoneJob: Job? = null
    private var peopleJob: Job? = null

    /** Replaceable in tests. */
    internal var now: () -> Long = System::currentTimeMillis

    private fun api() = apiClientProvider.getClient(setupRepository.getServerUrl())

    /** The dialog opens: a code for the phone, the people for the PIN. */
    fun open() {
        _ui.value = TvSigninUi()
        phoneJob?.cancel()
        phoneJob = viewModelScope.launch { phoneWay() }
        peopleJob?.cancel()
        peopleJob = viewModelScope.launch { loadPeople() }
    }

    /** The dialog closes (Abbrechen, Zurück, signed in): nothing is polled any more. */
    fun close() {
        phoneJob?.cancel()
        peopleJob?.cancel()
        phoneJob = null
        peopleJob = null
        _ui.value = TvSigninUi()
    }

    fun choose(personId: Long) {
        _ui.update { it.copy(chosen = personId, problem = null) }
    }

    fun submitPin(pin: String) {
        val s = _ui.value
        val id = s.chosen ?: return
        if (s.busy || pin.length !in 4..6 || pin.any { it !in '0'..'9' }) return
        _ui.update { it.copy(busy = true, problem = null) }
        viewModelScope.launch {
            val r: Response<HouseholdSessionAnswer>? = try {
                api().householdSigninPin(HouseholdSigninPinRequest(id, pin))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.d("household: PIN sign-in failed (%s)", e.javaClass.simpleName)
                null
            }
            val body = r?.body()
            if (r != null && r.isSuccessful && body != null && household.signedIn(body.session, body.user, "pin", body.idleS, body.maxS)) {
                done()
            } else {
                val problem = if (r == null) TvSigninProblem.Network else TvSigninAnswers.pinProblem(r.code(), ApiErrors.body(r))
                _ui.update { it.copy(busy = false, problem = problem) }
                if (problem is TvSigninProblem.Locked) loadPeople()
            }
        }
    }

    private fun done() {
        val person = household.signedIn.value?.person
        phoneJob?.cancel()
        peopleJob?.cancel()
        _ui.update { it.copy(busy = false, done = person) }
    }

    private suspend fun loadPeople() {
        val list = runCatching { api().householdPeople() }.getOrNull()?.takeIf { it.isSuccessful }?.body()?.people
        _ui.update { s -> s.copy(people = TvSigninAnswers.tiles(list), chosen = s.chosen ?: TvSigninAnswers.tiles(list).firstOrNull()?.person?.id) }
    }

    private suspend fun phoneWay() {
        while (viewModelScope.isActive) {
            val server = setupRepository.getServerUrl()
            val started = try {
                val r = api().householdSigninStart(emptyMap())
                TvSigninAnswers.start(r.code(), r.body(), server, now())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.d("household: sign-in not started (%s)", e.javaClass.simpleName)
                TvSigninQr.Failed(TvSigninError.NETWORK)
            }
            _ui.update { it.copy(qr = started) }
            if (started !is TvSigninQr.Code) {
                // no code (old server: never; else again after a while)
                if (started is TvSigninQr.Failed && started.error == TvSigninError.NOT_SUPPORTED) return
                delay(RETRY_MS)
                continue
            }
            if (pollUntilDone(started)) return
        }
    }

    /** True: signed in (or refused for good); false: a new code. */
    private suspend fun pollUntilDone(code: TvSigninQr.Code): Boolean {
        var interval = code.intervalMs
        while (now() < code.expiresAt) {
            delay(interval)
            val step = try {
                val r = api().householdSigninPoll(HouseholdSigninPollRequest(code.id, code.secret))
                TvSigninAnswers.poll(r.code(), r.body(), if (r.isSuccessful) null else ApiErrors.body(r))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                TvPollStep.Unreachable
            }
            when (step) {
                is TvPollStep.Pending -> step.intervalMs?.let { interval = it.coerceIn(2_000L, 15_000L) }
                is TvPollStep.Approved -> {
                    val a = step.answer
                    if (household.signedIn(a.session, a.user, "phone", a.idleS, a.maxS)) {
                        done()
                        return true
                    }
                    return false
                }
                TvPollStep.Again -> return false
                is TvPollStep.Refused -> {
                    _ui.update { it.copy(problem = step.problem) }
                    return false
                }
                TvPollStep.SlowDown -> interval = (interval * 2).coerceAtMost(15_000L)
                TvPollStep.Unreachable -> Unit
            }
        }
        return false
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    private companion object {
        const val RETRY_MS = 10_000L
    }
}
