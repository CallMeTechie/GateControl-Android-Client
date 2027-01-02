package com.gatecontrol.android.ui.dnsprotect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.R
import com.gatecontrol.android.data.LicenseRepository
import com.gatecontrol.android.dnsprotect.DnsDuration
import com.gatecontrol.android.dnsprotect.DnsFailure
import com.gatecontrol.android.dnsprotect.DnsHome
import com.gatecontrol.android.dnsprotect.DnsLogic
import com.gatecontrol.android.dnsprotect.DnsPage
import com.gatecontrol.android.dnsprotect.DnsPageChanged
import com.gatecontrol.android.dnsprotect.DnsPageGrant
import com.gatecontrol.android.dnsprotect.DnsPeople
import com.gatecontrol.android.dnsprotect.DnsRepository
import com.gatecontrol.android.dnsprotect.DnsResult
import com.gatecontrol.android.dnsprotect.DnsSnapshot
import com.gatecontrol.android.dnsprotect.DnsTarget
import com.gatecontrol.android.di.NowMillis
import com.gatecontrol.android.service.TunnelConnector
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the screen says besides the state. */
sealed interface DnsNotice {
    /** No answer: the last known state stays. */
    data object Offline : DnsNotice
    /** The plugin or the filter service does not answer right now. */
    data object Busy : DnsNotice
    /** The server refused a change; [text] its ready sentence (null: a general one). */
    data class Refused(val text: String?) : DnsNotice
}

data class DnsUiState(
    /** `permissions.vpnDns.state` — enough for the start tile before the first status. */
    val coarse: String? = null,
    val snapshot: DnsSnapshot? = null,
    /** A first answer or refusal is in. */
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    /** A change is on its way. */
    val working: Boolean = false,
    /** The plugin says there is no DNS protection (any more). */
    val gone: Boolean = false,
    val notice: DnsNotice? = null,
    val pollMs: Long = DnsLogic.POLL_MS,
    /** "Für andere unterbrechen": the people; null until loaded. */
    val people: DnsPeople? = null,
    val peopleLoading: Boolean = false,
    val peopleFailed: Boolean = false,
    /** What was last blocked on this phone; null: not asked, or no answer. Only while the page is open. */
    val recent: List<DnsPage>? = null,
    /** The address a person is looking at ("Wie lange?", "Warum?"). */
    val page: DnsPageOpen? = null,
    /** An address is typed in, for this phone or a child's device. */
    val entry: DnsPageEntry? = null,
    val said: DnsSaid? = null,
    /** A page was opened just now: reload it. */
    val fresh: Boolean = false,
    /** Why the gateway could not tell which phone this is. */
    val problem: String? = null,
)

/** [peerId] and [label]: a child's device; null: this phone. [note]: it is not blocked at all. */
data class DnsPageOpen(val page: DnsPage, val peerId: Int? = null, val label: String? = null, val note: Boolean = false)

data class DnsPageEntry(val peerId: Int? = null, val label: String? = null)

/** What a page's change came to: [res], or the server's sentence. */
data class DnsSaid(val res: Int? = null, val text: String? = null, val error: Boolean = false)

/**
 * "DNS-Schutz": the state of the server's DNS filter for this device,
 * suspending it for a while and switching it back on; for administrators
 * and parents also for others. Shared by the start tile and the screen in
 * the Netzwerk tab (activity scope). There are no live events: the screen
 * asks while it is visible.
 */
@HiltViewModel
class DnsProtectViewModel @Inject constructor(
    private val repository: DnsRepository,
    private val licenseRepository: LicenseRepository,
    private val tunnelConnector: TunnelConnector,
    @NowMillis private val nowMillis: () -> Long,
) : ViewModel() {

    private val _ui = MutableStateFlow(DnsUiState(snapshot = repository.snapshot.value))
    val ui: StateFlow<DnsUiState> = _ui.asStateFlow()

    private var refreshJob: Job? = null

    /** The page is open and in front. */
    private var visible = false
    private var recentJob: Job? = null
    internal var elapsed: () -> Long = android.os.SystemClock::elapsedRealtime

    init {
        viewModelScope.launch {
            repository.snapshot.collect { s ->
                _ui.update { if (s == null) it.copy(snapshot = null, recent = null, page = null, entry = null, said = null, fresh = false) else it.copy(snapshot = s, fresh = it.fresh && s.status.pages?.running?.isNotEmpty() == true) }
                proveIfNeeded()
            }
        }
        viewModelScope.launch { repository.problem.collect { p -> _ui.update { it.copy(problem = p) } } }
        viewModelScope.launch {
            var last: LicenseRepository.VpnDns? = null
            licenseRepository.permissions.collect { p ->
                val dns = p.vpnDns
                _ui.update { it.copy(coarse = dns?.state) }
                // The server (newly) reports a DNS protection: its state for the tile.
                if (dns != null && dns.plugin != last?.plugin) _ui.update { it.copy(gone = false) }
                // … or its filter changed (down, back): what that means for this device.
                if (dns != null && dns != last && !_ui.value.gone) refresh()
                last = dns
            }
        }
    }

    /** `GET status`; [byUser] shows the pull-to-refresh indicator. */
    fun refresh(byUser: Boolean = false) {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            if (byUser) _ui.update { it.copy(refreshing = true) }
            took(repository.refresh(nowMillis()), fromAction = false)
            _ui.update { it.copy(refreshing = false, loaded = true) }
        }
    }

    fun pause(duration: DnsDuration, target: DnsTarget = DnsTarget.Own) = change(target) { repository.pause(duration, target, nowMillis()) }

    fun resume(target: DnsTarget = DnsTarget.Own) = change(target) { repository.resume(target, nowMillis()) }

    /** `GET people` for "Für andere unterbrechen". */
    fun loadPeople() {
        if (_ui.value.peopleLoading) return
        viewModelScope.launch {
            _ui.update { it.copy(peopleLoading = true, peopleFailed = false) }
            when (val r = repository.people()) {
                is DnsResult.Ok -> _ui.update { it.copy(people = r.value, peopleLoading = false) }
                else -> _ui.update { it.copy(peopleLoading = false, peopleFailed = true) }
            }
        }
    }

    // ── one page for a while ──

    /** The page is open and in front: only then the gateway is asked which phone this is, and what was last blocked is fetched. */
    fun visible(on: Boolean) {
        visible = on
        if (on) return proveIfNeeded()
        recentJob?.cancel()
        _ui.update { it.copy(recent = null) }
    }

    private fun proveIfNeeded() {
        if (visible && _ui.value.snapshot?.status?.home?.state == DnsHome.PROVE) viewModelScope.launch { repository.prove(byUser = false, clockMs = elapsed(), nowMs = nowMillis()) }
    }

    fun proveAgain() {
        if (_ui.value.working) return
        _ui.update { it.copy(working = true) }
        viewModelScope.launch {
            repository.prove(byUser = true, clockMs = elapsed(), nowMs = nowMillis())
            _ui.update { it.copy(working = false) }
        }
    }

    fun loadRecent() {
        val p = _ui.value.snapshot?.status?.pages
        if (!visible || p?.mode == null || !p.recent || recentJob?.isActive == true) return
        recentJob = viewModelScope.launch {
            val r = repository.recentPages()
            if (visible) _ui.update { it.copy(recent = (r as? DnsResult.Ok)?.value) }
        }
    }

    fun openPage(page: DnsPage) = _ui.update { it.copy(page = DnsPageOpen(page), said = null) }

    fun enterPage(peerId: Int? = null, label: String? = null) = _ui.update { it.copy(entry = DnsPageEntry(peerId, label), said = null) }

    fun closePage() = _ui.update { if (it.working) it else it.copy(page = null, entry = null, said = null) }

    fun clearSaid() = _ui.update { it.copy(said = null) }

    /** What is the typed address about? Before anything is opened. What then is allowed, is for the device the server answered for. */
    fun checkPage(typed: String) {
        val entry = _ui.value.entry ?: return
        val domain = DnsLogic.hostOf(typed) ?: return
        if (_ui.value.working) return
        _ui.update { it.copy(working = true, said = null) }
        viewModelScope.launch {
            val r = repository.checkPage(domain, entry.peerId)
            _ui.update { ui ->
                val u = ui.copy(working = false)
                when {
                    r !is DnsResult.Ok -> u.copy(said = refused(r))
                    r.value.can == DnsPage.WAIT -> u.copy(said = DnsSaid(R.string.dns_pages_wait, error = true))
                    r.value.can == DnsPage.NO && !r.value.danger -> u.copy(said = DnsSaid(if (r.value.alwaysBlocked) R.string.dns_pages_always_blocked else R.string.dns_notice_refused, error = true))
                    // a child's device: the one of the answer, never another
                    entry.peerId != null && r.value.device?.peerId != entry.peerId -> u.copy(said = DnsSaid(R.string.dns_notice_refused, error = true))
                    else -> u.copy(entry = null, page = DnsPageOpen(r.value, entry.peerId, entry.label, note = !r.value.blocked && !r.value.danger))
                }
            }
        }
    }

    fun allowPage(wants: String?, danger: Boolean) {
        val o = _ui.value.page ?: return
        pageChange(null, fresh = o.peerId == null) { repository.allowPage(o.page.domain, o.peerId, wants, danger, nowMillis()) }
    }

    fun askPage() {
        val o = _ui.value.page ?: return
        pageChange(R.string.dns_pages_sent) { repository.askPage(o.page.domain, nowMillis()) }
    }

    fun endPage(grant: DnsPageGrant) = pageChange(R.string.dns_pages_ended) { repository.endPage(grant, nowMillis()) }

    fun answerPage(id: Long, allow: Boolean, wants: String?) =
        pageChange(if (allow) R.string.dns_pages_allowed_done else R.string.dns_pages_denied_done) { repository.answerPage(id, allow, wants, nowMillis()) }

    fun requestHome(withdraw: Boolean) = pageChange(null) { repository.requestHome(withdraw, nowMillis()) }

    /** The tunnel, as the switch on Start; the screen asked for Android's consent before. */
    fun connectVpn() { tunnelConnector.connectDetached() }

    private fun pageChange(done: Int?, fresh: Boolean = false, call: suspend () -> DnsResult<DnsPageChanged>) {
        if (_ui.value.working) return
        _ui.update { it.copy(working = true, said = null) }
        viewModelScope.launch {
            val r = call()
            if (r is DnsResult.Ok) {
                _ui.update { it.copy(working = false, page = null, entry = null, fresh = fresh && !r.value.stronger, said = (if (r.value.stronger) R.string.dns_pages_stronger else done)?.let { s -> DnsSaid(s) }) }
                loadRecent()
            } else {
                _ui.update { it.copy(working = false, said = refused(r)) }
                // what the server allows may have changed
                if (r is DnsResult.Failed) took(repository.refresh(nowMillis()), fromAction = false, keepNotice = true)
            }
        }
    }

    private fun refused(r: DnsResult<*>): DnsSaid = when {
        r is DnsResult.Failed && r.message != null -> DnsSaid(text = r.message, error = true)
        r is DnsResult.Offline -> DnsSaid(R.string.dns_pages_offline, error = true)
        else -> DnsSaid(R.string.dns_notice_refused, error = true)
    }

    fun dismissNotice() = _ui.update { it.copy(notice = null) }

    private fun change(target: DnsTarget, call: suspend () -> DnsResult<DnsSnapshot>) {
        if (_ui.value.working) return
        _ui.update { it.copy(working = true, notice = null) }
        viewModelScope.launch {
            val r = call()
            took(r, fromAction = true)
            _ui.update { it.copy(working = false) }
            // A change for somebody else: their rows show it. A refusal: what holds now.
            if (target != DnsTarget.Own && _ui.value.people != null) loadPeople()
            if (r is DnsResult.Failed && !_ui.value.gone) took(repository.refresh(nowMillis()), fromAction = false, keepNotice = true)
        }
    }

    private suspend fun took(r: DnsResult<DnsSnapshot>, fromAction: Boolean, keepNotice: Boolean = false) {
        when (r) {
            is DnsResult.Ok -> _ui.update {
                it.copy(
                    gone = false,
                    pollMs = DnsLogic.POLL_MS,
                    // A refusal stays readable until the next change; "offline" ends with an answer.
                    notice = it.notice.takeIf { n -> n is DnsNotice.Refused && (keepNotice || !fromAction) },
                )
            }
            DnsResult.Offline -> if (!keepNotice) _ui.update { it.copy(notice = DnsNotice.Offline) }
            DnsResult.Unavailable -> _ui.update { it.copy(gone = true) }
            is DnsResult.Failed -> when (DnsLogic.failure(r)) {
                DnsFailure.GONE -> {
                    _ui.update { it.copy(gone = true, notice = null) }
                    repository.reloadPermissions()
                }
                DnsFailure.BUSY -> if (!keepNotice) _ui.update { it.copy(notice = DnsNotice.Busy) }
                DnsFailure.RATE -> _ui.update { it.copy(pollMs = DnsLogic.POLL_SLOW_MS) }
                DnsFailure.STALE -> Unit
                DnsFailure.REFUSED -> if (fromAction) _ui.update { it.copy(notice = DnsNotice.Refused(r.message)) }
            }
        }
    }
}
