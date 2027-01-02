package com.gatecontrol.android.dnsprotect

import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.LicenseRepository
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.homecache.HomeCacheLan
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.HomeProof
import com.gatecontrol.android.network.HomeProofSender
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.Response
import timber.log.Timber

/**
 * The app API of the DNS protection's plugin
 * (`/api/v1/client/plugins/<permissions.vpnDns.plugin>/api/…`): the state
 * for this device, suspending and switching back on, and for administrators
 * and parents the people they decide for. The plugin's id always comes from
 * the permissions. [snapshot] is the last status, shared by the start tile
 * and the screen (kept in memory only). Never throws.
 */
@Singleton
class DnsRepository @Inject constructor(
    private val setupRepository: SetupRepository,
    private val apiClientProvider: ApiClientProvider,
    private val licenseRepository: LicenseRepository,
    private val settingsRepository: SettingsRepository,
    private val lan: HomeCacheLan,
) : KeepsSignInData {
    internal var proofs: suspend (HomeProof) -> String = HomeProofSender(lan::homeSockets)::send

    private val _snapshot = MutableStateFlow<DnsSnapshot?>(null)
    val snapshot: StateFlow<DnsSnapshot?> = _snapshot.asStateFlow()

    /** Why the gateway could not tell which phone this is ([HomeProofSender]); null: no reason to say anything. */
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** Counts the sign-ins: an answer to an earlier one's proof says nothing about this one. */
    @Volatile private var round = 0
    private val proving = Mutex()
    private var provenAt: Long? = null

    /**
     * `GET status`. An answer replaces the snapshot; "gone" drops it; no answer keeps it. With the phone's addresses in the
     * home network, so that the server can say what holds there without the VPN; is that not known yet, it is asked after.
     */
    suspend fun refresh(nowMs: Long = System.currentTimeMillis()): DnsResult<DnsSnapshot> {
        val known = lan.localHeaderIfKnown()
        val r = signedIn { status(known, nowMs, it) }
        if (known != null || r !is DnsResult.Ok || r.value.status.pages == null) return r
        val local = lan.localHeader() ?: return r
        return signedIn { status(local, nowMs, it) }.let { if (it is DnsResult.Ok) it else r }
    }

    private suspend fun status(local: String?, nowMs: Long, signIn: SignIn) =
        took(call({ plugin, lang -> if (local == null) pluginGet(plugin, "status", lang) else pluginGetWithLocal(plugin, "status", lang, local) }, DnsJson::status), nowMs, signIn)

    suspend fun pause(duration: DnsDuration, target: DnsTarget = DnsTarget.Own, nowMs: Long = System.currentTimeMillis()): DnsResult<DnsSnapshot> =
        signedIn { took(call(post("pause", DnsJson.pauseBody(duration, target)), DnsJson::changed), nowMs, it) }

    suspend fun resume(target: DnsTarget = DnsTarget.Own, nowMs: Long = System.currentTimeMillis()): DnsResult<DnsSnapshot> =
        signedIn { took(call(post("resume", DnsJson.targetBody(target)), DnsJson::changed), nowMs, it) }

    private fun post(path: String, body: JsonObject): suspend ApiClient.(String, Map<String, String>) -> Response<JsonObject> {
        val local = lan.localHeaderIfKnown()
        return { plugin, lang -> if (local == null) pluginPost(plugin, path, body, lang) else pluginPostWithLocal(plugin, path, body, lang, local) }
    }

    // ── one page for a while ──

    /** What is asked for this phone goes to `pages/home-…` while it is at home without the VPN. */
    private fun own(op: String, peerId: Int? = null) = if (peerId == null && _snapshot.value?.status?.home != null) "pages/home-$op" else "pages/$op"

    /** What was last blocked on this phone. Nothing of it is kept here. */
    suspend fun recentPages(): DnsResult<List<DnsPage>> = signedIn {
        val local = lan.localHeaderIfKnown()
        call({ plugin, lang -> if (local == null) pluginGet(plugin, own("recent"), lang) else pluginGetWithLocal(plugin, own("recent"), lang, local) }, DnsJson::recent)
    }

    suspend fun checkPage(domain: String, peerId: Int? = null): DnsResult<DnsPage> =
        signedIn { call(post(own("check", peerId), DnsJson.pageBody(domain, peerId)), DnsJson::checked) }

    suspend fun allowPage(domain: String, peerId: Int?, wants: String?, danger: Boolean, nowMs: Long): DnsResult<DnsPageChanged> =
        changePage(own("allow", peerId), DnsJson.pageBody(domain, peerId, wants, danger), nowMs)

    suspend fun askPage(domain: String, nowMs: Long): DnsResult<DnsPageChanged> = changePage(own("ask"), DnsJson.pageBody(domain), nowMs)

    suspend fun endPage(grant: DnsPageGrant, nowMs: Long): DnsResult<DnsPageChanged> =
        changePage(if (grant.home) "pages/home-end" else "pages/end", JsonObject().apply { addProperty("id", grant.id) }, nowMs)

    suspend fun answerPage(id: Long, allow: Boolean, wants: String?, nowMs: Long): DnsResult<DnsPageChanged> = changePage("pages/answer", DnsJson.answerBody(id, allow, wants), nowMs)

    /** „Um Zuordnung bitten“, or taken back. */
    suspend fun requestHome(withdraw: Boolean, nowMs: Long): DnsResult<DnsPageChanged> = changePage(if (withdraw) "pages/home-withdraw" else "pages/home-request", JsonObject(), nowMs)

    private suspend fun changePage(path: String, body: JsonObject, nowMs: Long): DnsResult<DnsPageChanged> = signedIn { signIn ->
        when (val r = call(post(path, body), DnsJson::pageChanged)) {
            is DnsResult.Ok -> when (val s = took(DnsResult.Ok(r.value.first), nowMs, signIn)) {
                is DnsResult.Ok -> DnsResult.Ok(DnsPageChanged(s.value, r.value.second))
                is DnsResult.Failed -> s
                DnsResult.Offline -> DnsResult.Offline
                DnsResult.Unavailable -> DnsResult.Unavailable
            }
            is DnsResult.Failed -> r.also { if (DnsLogic.failure(it) == DnsFailure.GONE) setupRepository.keep(signIn) { _snapshot.value = null } }
            DnsResult.Offline -> DnsResult.Offline
            DnsResult.Unavailable -> DnsResult.Unavailable
        }
    }

    /**
     * The server does not know yet which phone this is: the gateway in the home network tells it ([HomeProofSender]). By
     * itself ([byUser] false) at most once a minute. True: proven, the status was asked again.
     */
    suspend fun prove(byUser: Boolean, clockMs: Long, nowMs: Long): Boolean = proving.withLock {
        val mine = round
        if (!byUser && provenAt?.let { clockMs - it < PROVE_MS } == true) return false
        provenAt = clockMs
        val said = signedIn {
            when (val r = call(post("pages/home-prove", JsonObject())) { HomeProof.parse(it) }) {
                is DnsResult.Ok -> DnsResult.Ok(if (mine == round) proofs(r.value) else HomeProofSender.FAILED)
                is DnsResult.Failed -> r
                DnsResult.Offline -> DnsResult.Offline
                DnsResult.Unavailable -> DnsResult.Unavailable
            }
        }
        if (mine != round) return false
        val why = if (said is DnsResult.Ok) said.value else HomeProofSender.FAILED
        _problem.value = why.takeIf { it != HomeProofSender.OK }
        if (why != HomeProofSender.OK) return false
        refresh(nowMs)
        true
    }

    /** `GET people` (only with `status.manage`). */
    suspend fun people(): DnsResult<DnsPeople> = call({ plugin, lang -> pluginGet(plugin, "people", lang) }) { DnsJson.people(it) }

    /**
     * The plugin said the protection is gone: ask the server what holds now
     * (`GET permissions`), so the tab and the tile follow. Without an answer
     * nothing changes.
     */
    suspend fun reloadPermissions() = setupRepository.withSignIn(changed = {}) { loadPermissions(it) }

    private suspend fun loadPermissions(signIn: SignIn) {
        val url = setupRepository.getServerUrl()
        if (url.isBlank()) return
        try {
            val response = withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.getClient(url).getPermissions() } ?: return
            if (!response.ok) return
            val p = response.permissions
            setupRepository.keep(signIn) {
                licenseRepository.updatePermissions(
                    services = p.services,
                    traffic = p.traffic,
                    dns = p.dns,
                    rdp = p.rdp,
                    vpnDns = LicenseRepository.vpnDnsOf(response.vpnDns?.plugin, response.vpnDns?.state),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("DNS-Schutz: permissions not reloaded (%s)", e.javaClass.simpleName)
        }
    }

    /** One sign-in for the request and the status kept of it; after a change of it: as without a network. */
    private suspend fun <T> signedIn(block: suspend (SignIn) -> DnsResult<T>): DnsResult<T> =
        setupRepository.withSignIn(changed = { DnsResult.Offline }, block)

    override suspend fun dropFormer(owner: String) {
        round++
        provenAt = null
        _problem.value = null
        _snapshot.value = null
    }

    /** The answer of a change is the whole new status. */
    private fun took(r: DnsResult<DnsStatus>, nowMs: Long, signIn: SignIn): DnsResult<DnsSnapshot> = when (r) {
        is DnsResult.Ok -> DnsSnapshot(r.value, nowMs).let {
            setupRepository.keep(signIn) { _snapshot.value = it }
            DnsResult.Ok(it)
        }
        is DnsResult.Failed -> {
            if (DnsLogic.failure(r) == DnsFailure.GONE) setupRepository.keep(signIn) { _snapshot.value = null }
            r
        }
        DnsResult.Offline -> DnsResult.Offline
        DnsResult.Unavailable -> {
            setupRepository.keep(signIn) { _snapshot.value = null }
            DnsResult.Unavailable
        }
    }

    private suspend fun <T> call(
        request: suspend ApiClient.(plugin: String, lang: Map<String, String>) -> Response<JsonObject>,
        parse: (JsonObject) -> T?,
    ): DnsResult<T> {
        val url = setupRepository.getServerUrl()
        val plugin = licenseRepository.permissions.value.vpnDns?.plugin
        if (url.isBlank() || plugin == null) return DnsResult.Unavailable
        return try {
            val lang = mapOf("lang" to lang())
            val response = withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.getClient(url).request(plugin, lang) }
                ?: return DnsResult.Offline
            if (response.isSuccessful) {
                val body = response.body() ?: JsonObject()
                if (body.get("ok")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && !it.asBoolean } == true) {
                    return DnsJson.failed(body, response.code())
                }
                parse(body)?.let { DnsResult.Ok(it) } ?: DnsResult.Failed(CODE_INVALID, response.code())
            } else {
                val err = runCatching {
                    response.errorBody()?.use { b -> b.string().takeIf { it.length < 16_384 } }
                        ?.let { JsonParser.parseString(it).takeIf { e -> e.isJsonObject }?.asJsonObject }
                }.getOrNull()
                Timber.d("DNS-Schutz: HTTP %d", response.code())
                DnsJson.failed(err, response.code())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DnsResult.Offline
        } catch (e: Exception) {
            Timber.d("DNS-Schutz: call failed (%s)", e.javaClass.simpleName)
            DnsResult.Failed(CODE_INVALID, 0)
        }
    }

    /** The app's own UI language, so the server's sentences match it. */
    private suspend fun lang(): String =
        runCatching { settingsRepository.getLocale().first() }.getOrNull()?.takeIf { it == "de" || it == "en" } ?: "de"

    companion object {
        const val CODE_INVALID = "invalid_answer"
        private const val TIMEOUT_MS = 15_000L
        const val PROVE_MS = 60_000L
    }
}
