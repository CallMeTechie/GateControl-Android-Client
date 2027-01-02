package com.gatecontrol.android.ui.vault

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.R
import com.gatecontrol.android.vault.Entry
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VEmergencyList
import com.gatecontrol.android.vault.VPerson
import com.gatecontrol.android.vault.VResult
import com.gatecontrol.android.vault.VWifiShares
import com.gatecontrol.android.vault.VaultBiometric
import com.gatecontrol.android.vault.VaultCrypto
import com.gatecontrol.android.vault.VaultImport
import com.gatecontrol.android.vault.VaultRepository
import com.gatecontrol.android.vault.VaultSession
import com.gatecontrol.android.vault.VaultWifiScanner
import com.gatecontrol.android.vault.VaultStore
import com.gatecontrol.android.vault.VaultTags
import com.gatecontrol.android.vault.VaultView
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Where the Vault tab stands. */
enum class VaultStatus { LOADING, UNAVAILABLE, NOT_SET_UP, LOCKED, UNLOCKED }

/** Shared by every Vault screen: the repository's state and its actions, results as callbacks. */
@HiltViewModel
class VaultViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val repository: VaultRepository,
    private val session: VaultSession,
    private val store: VaultStore,
    val biometric: VaultBiometric,
    val wifiScanner: VaultWifiScanner,
) : ViewModel() {

    private val checked = MutableStateFlow(false)
    private val unreachable = MutableStateFlow(false)

    private val _asked = MutableStateFlow<Asked?>(null)
    private val _recovery = MutableStateFlow<VaultRepository.Recovery?>(null)

    init {
        repository.ensureLoaded()
        session.watchLifecycle()
        // nothing of a question stays once it is locked
        viewModelScope.launch { session.unlocked.collect { if (!it) _asked.value = null } }
    }

    val state = repository.state
    val entries: StateFlow<List<Entry>> = repository.entries
    val vaults: StateFlow<List<VaultView>> = repository.vaults
    val sync = repository.sync
    val notices = repository.notices
    val unreadable = repository.unreadable
    val unlocked = repository.unlocked

    val status: StateFlow<VaultStatus> = combine(repository.state, repository.unlocked, checked, unreachable) { s, open, done, offline ->
        when {
            open && s.account != null -> VaultStatus.UNLOCKED
            s.account != null -> VaultStatus.LOCKED
            s.known -> VaultStatus.NOT_SET_UP
            offline -> VaultStatus.UNAVAILABLE
            !done -> VaultStatus.LOADING
            else -> VaultStatus.UNAVAILABLE
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, VaultStatus.LOADING)

    /** Asks the server whether Vault is set up (the copy answers while offline). */
    fun check() {
        viewModelScope.launch {
            unreachable.value = false
            val r = repository.refreshAccount()
            unreachable.value = r !is VResult.Ok && !repository.state.value.known
            checked.value = true
        }
    }

    fun syncNow() = repository.syncNow()
    fun lock() = repository.lock()
    fun clearNotices() = repository.clearNotices()
    fun owner(): String = store.owner()
    fun myUserId(): Int? = repository.myUserId()
    fun mySafetyNumber(): String? = session.keys()?.publicKey?.let { VaultCrypto.safetyNumber(it) }

    var autoLockMinutes: Int
        get() = session.autoLockMinutes
        set(v) {
            session.autoLockMinutes = v
        }
    val clipboardSeconds get() = session.clipboardSeconds

    /** A failure as one line for the screen. */
    fun message(r: VResult<*>): String? = when (r) {
        is VResult.Ok -> null
        VResult.Offline -> context.getString(R.string.vault_error_offline)
        VResult.NotConfigured -> context.getString(R.string.vault_error_offline)
        is VResult.Failed -> when (r.code) {
            "last_manager" -> context.getString(R.string.vault_last_manager)
            "rekeying" -> context.getString(R.string.vault_rekey_needed)
            VaultRepository.KEY_CHECK -> context.getString(R.string.vault_key_first)
            VaultRepository.ON_HOLD -> context.getString(R.string.vault_key_on_hold)
            VaultRepository.NO_ACCOUNT, "exists" -> context.getString(R.string.vault_gone_refused)
            else -> context.getString(R.string.vault_error_generic, r.code)
        }
    }

    /** A failed Wi-Fi share call as one line: its own codes first (plugin 1.4.0). */
    fun shareMessage(r: VResult<*>): String? = when ((r as? VResult.Failed)?.code) {
        "no_wall" -> context.getString(R.string.vault_wifi_share_err_no_wall)
        "unavailable" -> context.getString(R.string.vault_wifi_share_err_unavailable)
        "rate_limited" -> context.getString(R.string.vault_wifi_share_err_rate_limited)
        "limit" -> context.getString(R.string.vault_wifi_share_err_limit)
        "conflict" -> context.getString(R.string.vault_wifi_share_err_trashed)
        "forbidden" -> context.getString(R.string.vault_wifi_share_err_forbidden)
        else -> message(r)
    }

    fun text(id: Int): String = context.getString(id)

    // ─── setup and unlock ──────────────────────────────────────────

    fun setup(password: String, done: (VResult<String>) -> Unit) {
        viewModelScope.launch { done(repository.setup(password, context.getString(R.string.vault_personal))) }
    }

    fun unlock(password: String, done: (VaultRepository.Unlock) -> Unit) {
        viewModelScope.launch { done(repository.unlock(password)) }
    }

    fun unlockWithRecovery(text: String, done: (VaultRepository.Unlock) -> Unit) {
        viewModelScope.launch { done(repository.unlockWithRecovery(text)) }
    }

    /** The new recovery key on the screen, not in force yet ([finishRecovery]). */
    val recovery: StateFlow<VaultRepository.Recovery?> = _recovery.asStateFlow()

    init {
        // signed in as somebody else: the key of the former account is not shown any more
        viewModelScope.launch { repository.holder.collect { h -> if (_recovery.value?.owner.let { it != null && it != h }) discardRecovery() } }
    }

    fun prepareRecovery(newPassword: String, done: (VResult<*>) -> Unit) {
        viewModelScope.launch {
            val r = repository.prepareRecovery(newPassword)
            if (r is VResult.Ok) _recovery.value = r.value.takeIf { it.owner == repository.holder.value }
            done(r)
        }
    }

    fun finishRecovery(done: (VResult<Unit>) -> Unit) {
        val r = _recovery.value ?: return
        viewModelScope.launch {
            // (carried through: what was sent may hold already)
            val a = withContext(NonCancellable) { repository.commit(r) }
            if (a is VResult.Ok) _recovery.value = null
            done(a)
        }
    }

    fun discardRecovery() {
        _recovery.value = null
    }

    fun changePassword(newPassword: String, done: (VResult<String>) -> Unit) {
        viewModelScope.launch { done(repository.changePassword(newPassword)) }
    }

    fun biometricEnabled(): Boolean = biometric.enabled(owner())

    /** Shows the fingerprint prompt; [done] true when unlocked. */
    fun unlockWithFinger(activity: Context, done: (VaultBiometric.Outcome) -> Unit) {
        biometric.unlock(
            activity, owner(),
            context.getString(R.string.vault_bio_prompt_title), context.getString(R.string.vault_bio_prompt_negative),
        ) { outcome ->
            if (outcome is VaultBiometric.Outcome.Ok) {
                val r = repository.unlockWithUserKey(outcome.userKey)
                outcome.userKey.fill(0)
                done(if (r == VaultRepository.Unlock.Ok) outcome else VaultBiometric.Outcome.Failed)
            } else {
                done(outcome)
            }
        }
    }

    fun setBiometric(activity: Context, on: Boolean, done: (Boolean) -> Unit) {
        if (!on) {
            biometric.disable()
            return done(false)
        }
        val keys = session.keys() ?: return done(false)
        biometric.enable(
            activity, owner(), keys.userKey,
            context.getString(R.string.vault_bio_title), context.getString(R.string.vault_cancel),
        ) { ok -> done(ok) }
    }

    /** "Kopie entfernen", confirmed: of the whole account ([vaultId] null) or of one vault the server does not list. */
    val stuck = repository.stuck

    fun dropStuck(ids: Set<String>) { viewModelScope.launch { repository.dropStuck(ids) } }

    fun dropCopy(vaultId: String? = null) {
        viewModelScope.launch {
            if (vaultId != null) {
                repository.dropMissing(vaultId)
            } else if (repository.dropCopy()) {
                biometric.disable()
                check()
            }
        }
    }

    fun deleteAccount(done: (VResult<Unit>) -> Unit) {
        viewModelScope.launch {
            val r = repository.deleteAccount()
            if (r is VResult.Ok) biometric.disable()
            done(r)
        }
    }

    // ─── entries ───────────────────────────────────────────────────

    fun save(id: String?, vaultId: String, data: EntryData, done: (VaultRepository.Save) -> Unit) {
        viewModelScope.launch { done(repository.save(id, vaultId, data)) }
    }

    /** A save that met an entry changed meanwhile: the person decides ([VaultChangedDialog], shown by [VaultLockGate]). */
    class Asked(val base: Entry, val vaultId: String, val data: EntryData, val changed: VaultRepository.Save.Changed, val done: (VaultRepository.Save) -> Unit)

    val asked: StateFlow<Asked?> = _asked.asStateFlow()

    /**
     * Saves what was made from [base], the entry as the form or button read it. [done] gets [VaultRepository.Save.Changed] when
     * the person is asked first (nothing is saved yet), and once more when they decided to save.
     */
    fun saveOnTop(base: Entry, vaultId: String, data: EntryData, done: (VaultRepository.Save) -> Unit) = saveOnTop(base, vaultId, data, null, null, done)

    private fun saveOnTop(base: Entry, vaultId: String, data: EntryData, keep: VaultRepository.Keep?, seen: Entry?, done: (VaultRepository.Save) -> Unit) {
        viewModelScope.launch {
            val r = repository.saveOnTop(base, vaultId, data, keep, seen)
            if (r is VaultRepository.Save.Changed) _asked.value = Asked(base, vaultId, data, r, done)
            if (r is VaultRepository.Save.Ok) {
                when {
                    keep == VaultRepository.Keep.COPY -> say(context.getString(R.string.vault_changed_copied, vaults.value.firstOrNull { it.id == vaultId }?.name.orEmpty()))
                    r.kept.isNotEmpty() -> say(context.getString(R.string.vault_changed_merged, r.kept.joinToString(", ") { vaultPartLabel(context, it) }))
                }
            }
            done(r)
        }
    }

    private fun say(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()

    /** The person decided ([keep]), or goes on with the form (null). */
    fun decide(keep: VaultRepository.Keep?) {
        val a = _asked.value ?: return
        _asked.value = null
        if (keep != null) saveOnTop(a.base, a.vaultId, a.data, keep, a.changed.now, a.done)
    }

    fun changedBy(now: Entry): String = vaultChangedBy(context, now, vaults.value, repository.myUserId())

    fun toggleFavorite(e: Entry) = saveOnTop(e, e.vaultId, e.data.copy(fav = !e.data.fav)) { }

    /**
     * Plugin 1.8.0: one backup code of entry [id] marked used today ([used] false: open again) — on the entry's newest
     * version. Only for a vault with write access (the screens never offer it otherwise; the repository refuses too).
     */
    fun setBackupUsed(id: String, key: String, used: Boolean, done: (VaultRepository.Save) -> Unit = {}) {
        val e = repository.entry(id) ?: return
        val d = com.gatecontrol.android.vault.VaultBackupCodes.setUsed(e.data, key, if (used) com.gatecontrol.android.vault.VaultBackupCodes.today() else null) ?: return
        saveOnTop(e, e.vaultId, d, done)
    }

    fun trash(id: String, done: (VResult<Unit>) -> Unit) = viewModelScope.launch { done(repository.trash(id)) }
    fun restore(id: String, done: (VResult<Unit>) -> Unit) = viewModelScope.launch { done(repository.restore(id)) }
    fun purge(id: String, done: (VResult<Unit>) -> Unit) = viewModelScope.launch { done(repository.purge(id)) }

    fun history(id: String, done: (VResult<List<VaultRepository.Version>>) -> Unit) = viewModelScope.launch { done(repository.history(id)) }

    fun import(vaultId: String, list: List<EntryData>, done: (Int) -> Unit) = viewModelScope.launch { done(repository.saveMany(vaultId, list)) }

    fun parseImport(text: String): VaultImport.Outcome = VaultImport.parse(text)

    // ─── tags (plugin 1.7.0) ───────────────────────────────────────

    /** The list's tag filter: one tag or „Ohne Tag“, kept while unlocked. */
    val tagFilter: StateFlow<VaultTags.Filter> = repository.tagFilter

    fun setTagFilter(filter: VaultTags.Filter) = repository.setTagFilter(filter)

    /** „Tags verwalten“: saves the changes of a plan; [done] with how many were queued. */
    fun retag(changes: List<Pair<Entry, EntryData>>, from: String, to: String?, done: (Int) -> Unit) =
        viewModelScope.launch { done(repository.retag(changes, from, to)) }

    // ─── Wi-Fi shares (plugin 1.4.0) ───────────────────────────────

    fun wifiShares(id: String, done: (VResult<VWifiShares>) -> Unit) = viewModelScope.launch { done(repository.wifiShares(id)) }
    fun shareWifi(id: String, target: String, duration: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.shareWifi(id, target, duration)) }
    fun endWifiShare(id: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.endWifiShare(id)) }

    // ─── vaults and members ────────────────────────────────────────

    fun createVault(name: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.createVault(name)) }
    fun renameVault(id: String, name: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.renameVault(id, name)) }
    /** A question about a vault's keys ([VaultView.check]), and the person's answer to what was shown. */
    fun keyQuestion(id: String) = repository.question(id)
    fun answerKey(id: String, q: VaultRepository.Question, deny: Boolean = false, done: (Boolean) -> Unit) = viewModelScope.launch { done(repository.answer(id, q, deny)) }

    fun deleteVault(id: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.deleteVault(id)) }
    fun people(done: (VResult<List<VPerson>>) -> Unit) = viewModelScope.launch { done(repository.people()) }
    fun addMember(vaultId: String, p: VPerson, role: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.addMember(vaultId, p, role)) }
    fun setRole(vaultId: String, userId: Int, role: String, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.setRole(vaultId, userId, role)) }
    fun removeMember(vaultId: String, userId: Int, done: (VResult<*>) -> Unit) = viewModelScope.launch { done(repository.removeMember(vaultId, userId)) }

    // ─── emergency access ──────────────────────────────────────────

    private val _emergency = MutableStateFlow<VEmergencyList?>(null)
    val emergency: StateFlow<VEmergencyList?> = _emergency.asStateFlow()

    fun loadEmergency(done: (VResult<*>) -> Unit = {}) = viewModelScope.launch {
        val r = repository.emergency()
        if (r is VResult.Ok) _emergency.value = r.value
        done(r)
    }

    fun addTrusted(p: VPerson, hours: Int, done: (VResult<*>) -> Unit) = viewModelScope.launch {
        val r = repository.addTrusted(p, hours)
        loadEmergency()
        done(r)
    }

    fun removeTrusted(id: String, done: (VResult<*>) -> Unit) = viewModelScope.launch {
        val r = repository.removeTrusted(id)
        loadEmergency()
        done(r)
    }

    fun emergencyStep(id: String, step: String, done: (VResult<*>) -> Unit) = viewModelScope.launch {
        val r = repository.emergencyStep(id, step)
        loadEmergency()
        done(r)
    }

    private val _emergencyView = MutableStateFlow<VResult<VaultRepository.EmergencyView>?>(null)
    val emergencyView: StateFlow<VResult<VaultRepository.EmergencyView>?> = _emergencyView.asStateFlow()

    fun openEmergency(id: String) = viewModelScope.launch {
        _emergencyView.value = null
        _emergencyView.value = repository.openEmergency(id)
    }

    override fun onCleared() {
        discardRecovery()
        // what a trusted person read stays in memory only while its screen is open
        _emergencyView.value = null
    }
}
