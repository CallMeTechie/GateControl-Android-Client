package com.gatecontrol.android.vault

import android.content.Context
import androidx.core.content.edit
import android.os.Build
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.data.SignInChangedException
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.R
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.dataOwner
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.support.CrashReports
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Vault on this device: the encrypted copy ([VaultStore]), the keys while unlocked ([VaultSession]) and the server
 * ([VaultApi]). Works offline — saves wait in the outbox and go out with the next sync; a conflict keeps both
 * versions. The decrypted entries exist only in memory and only while unlocked.
 */
@Singleton
class VaultRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: VaultApi,
    private val store: VaultStore,
    private val session: VaultSession,
) : KeepsSignInData, HoldsUnsent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    /** One change of the state (and one network write sequence) at a time. */
    private val mutex = Mutex()

    private val _state = MutableStateFlow(VaultState())
    val state: StateFlow<VaultState> = _state.asStateFlow()

    sealed class Sync {
        data object Idle : Sync()
        data object Running : Sync()
        data object Done : Sync()
        data object Offline : Sync()
        data class Error(val code: String) : Sync()
    }

    private val _sync = MutableStateFlow<Sync>(Sync.Idle)
    val sync: StateFlow<Sync> = _sync.asStateFlow()

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    /** Every entry not purged (trash included), decrypted — only while unlocked. */
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _vaults = MutableStateFlow<List<VaultView>>(emptyList())
    val vaults: StateFlow<List<VaultView>> = _vaults.asStateFlow()

    /** Entries that could not be decrypted (wrong key, damaged): counted, never shown as garbage. */
    private val _unreadable = MutableStateFlow(0)
    val unreadable: StateFlow<Int> = _unreadable.asStateFlow()
    /** Waiting changes none of the keys there were opens ([waiting]). */
    private val unopened = java.util.concurrent.ConcurrentHashMap<String, Pair<VaultJson.SaveItem, List<Int>>>()
    private val _stuck = MutableStateFlow<Set<String>>(emptySet())
    /** Entries whose waiting change no key of their vault opens: it is not sent, and stays until the person gives it up ([dropStuck]). */
    val stuck: StateFlow<Set<String>> = _stuck.asStateFlow()

    /** Short notices for the screen (a conflict copy was made, a save was refused, …). */
    private val _notices = MutableStateFlow<List<String>>(emptyList())
    val notices: StateFlow<List<String>> = _notices.asStateFlow()

    /** Guards what is decrypted: unlocking, locking and a sync change it from different threads. */
    private val view = Any()
    private val loading = Any()

    /** Decrypted entries by id with the blob they came from (only redone when the blob changes). */
    private val decrypted = HashMap<String, Pair<String, EntryData>>()

    @Volatile private var loadedOwner: String? = null

    val unlocked: StateFlow<Boolean> get() = session.unlocked

    /**
     * The list's tag filter (plugin 1.7.0: one tag or „Ohne Tag“): kept on this device while Vault is unlocked — the
     * detail's tag chips set it too — and gone with the lock.
     */
    private val _tagFilter = MutableStateFlow(VaultTags.Filter())
    val tagFilter: StateFlow<VaultTags.Filter> = _tagFilter.asStateFlow()

    fun setTagFilter(filter: VaultTags.Filter) {
        _tagFilter.value = filter
    }

    /** A save of „Tags verwalten“ in the outbox: renamed [from] → [to] (null: removed); [retried] after one conflict. */
    private data class Retag(val from: String, val to: String?, val retried: Boolean = false)

    /** Saves of „Tags verwalten“ by entry id: a conflict changes the newer version once more instead of a copy. */
    private val retagging = HashMap<String, Retag>()

    init {
        scope.launch {
            session.unlocked.collect {
                if (!it) {
                    _tagFilter.value = VaultTags.Filter()
                    // locked by itself (the app in the background): nothing decrypted stays
                    forgetDecrypted()
                }
            }
        }
    }

    /** Loads this login's copy (once per login; again after another server or token). */
    fun ensureLoaded() {
        // Android cannot read the sign-in for a moment: nothing has changed
        val owner = store.setupRepository.dataOwner() ?: return
        if (owner == loadedOwner) return
        // one at a time: nobody takes the copy for loaded before it is
        synchronized(loading) {
            if (owner == loadedOwner) return
            session.lock()
            val copy = store.load(owner)
            synchronized(view) {
                decrypted.clear()
                _state.value = copy
                loadedOwner = owner
            }
            _recoveryOpen.value = marks.getString(owner, null)
            _holder.value = owner
            rebuild()
        }
    }

    override suspend fun dropFormer(owner: String) {
        ensureLoaded()
        _holder.value = owner
    }

    private val _holder = MutableStateFlow<String?>(null)

    /** Whose sign-in it is: what a page shows of an account goes when this becomes another ([Recovery]). */
    val holder: StateFlow<String?> = _holder.asStateFlow()

    /** [block] under one sign-in and with its copy loaded; not at all, or to no effect, when that changes ([NOT_THERE]). */
    private suspend fun <T> signedIn(block: suspend (SignIn) -> VResult<T>): VResult<T> =
        store.setupRepository.withSignIn(changed = { NOT_THERE }) { s ->
            ensureLoaded()
            if (loadedOwner == s.owner) block(s) else NOT_THERE
        }

    /** Stores an answer that belongs to [s]. */
    private suspend fun keepState(s: SignIn, change: (VaultState) -> VaultState) = mutex.withLock {
        store.setupRepository.keep(s) {
            if (loadedOwner != s.owner) throw SignInChangedException()
            setState(change(_state.value))
        }
    }

    /** Signed out by the server: locked. Its copy is encrypted and holds what is unsent, so it stays. */
    override suspend fun signedOut() = session.lock()

    override suspend fun unsent(): Int {
        ensureLoaded()
        return _state.value.outbox.size
    }

    private fun setState(new: VaultState) = synchronized(view) {
        // (while unlocked: with what this app knows of the vaults' keys)
        val s = session.settled(new)
        _state.value = s
        loadedOwner?.let { store.save(s, it) }
        Unit
    }

    fun notice(text: String) {
        _notices.value = (_notices.value + text).takeLast(5)
    }

    fun clearNotices() {
        _notices.value = emptyList()
    }

    /** This person's GateControl user id: the owner of the personal vault. */
    fun myUserId(): Int? = _state.value.vaults.firstOrNull { it.personal }?.ownerId

    private val deviceName: String get() = Build.MODEL?.take(80) ?: "Android"

    // ─── account ────────────────────────────────────────────────────

    /** GET account: is Vault set up here? Offline: what the copy knows. */
    suspend fun refreshAccount(): VResult<VaultCrypto.Account?> {
        return store.setupRepository.withSignIn(changed = { VResult.Offline }) { s ->
            ensureLoaded()
            val sent = sentMark().takeIf { !committing }
            val r = api.account()
            if (r is VResult.Ok) {
                keepState(s) { it.withAccount(r.value) }
                if (_state.value.gone == null) r.value?.let { settleRecovery(sent, it) }
                rebuild()
            }
            r
        }
    }

    /**
     * Setup: keys, the personal vault, POST account. Returns the recovery key to show (once) or the failure. The
     * person is unlocked afterwards.
     */
    suspend fun setup(password: String, personalName: String): VResult<String> = signedIn { s ->
        // a copy of an account is here: a new one on the server would only take its place
        if (_state.value.account != null) return@signedIn VResult.Failed("exists", 0)
        val setup = try {
            withContext(Dispatchers.Default) { VaultCrypto.createAccount(password, personalName) }
        } catch (e: VaultCrypto.VaultCryptoException) {
            return@signedIn VResult.Failed(e.code, 0)
        }
        try {
            val r = api.createAccount(setup.body)
            if (r !is VResult.Ok) return@signedIn r.notOk()
            keepState(s) { VaultState(account = r.value, known = true) }
            session.open(setup.keys, _state.value)
            session.remember(setup.body.personal.id, 1, setup.personalKey, personalOf = 0)
        } finally {
            setup.keys.wipe()
            setup.personalKey.fill(0)
        }
        syncNow()
        VResult.Ok(setup.recoveryKey)
    }

    sealed class Unlock {
        data object Ok : Unlock()
        data object Wrong : Unlock()
        data object NoAccount : Unlock()
    }

    /** [proven]: by password or recovery key. A fingerprint says nothing about which of them hold. */
    private fun opened(keys: VaultCrypto.Keys, proven: Boolean): Unlock {
        askable = false
        synchronized(view) { setState(session.open(keys, _state.value)) }
        keys.wipe()
        // (sent without an answer: only the server knows — [settleRecovery]; the copy here still opens with the old ones)
        if (proven && recoveryOpen.value == RECOVERY_OPEN) say(null)
        rebuild()
        syncNow()
        return Unlock.Ok
    }

    /** The master password → unlocked (works offline with the copy). Argon2id runs off the main thread. */
    suspend fun unlock(password: String): Unlock {
        ensureLoaded()
        val account = _state.value.account ?: return Unlock.NoAccount
        val keys = withContext(Dispatchers.Default) {
            try {
                VaultCrypto.unlock(account, password)
            } catch (e: VaultCrypto.VaultCryptoException) {
                null
            }
        } ?: return Unlock.Wrong
        return opened(keys, proven = true)
    }

    /** The user key from the fingerprint (VaultBiometric). */
    fun unlockWithUserKey(userKey: ByteArray): Unlock {
        ensureLoaded()
        val account = _state.value.account ?: return Unlock.NoAccount
        val keys = try {
            VaultCrypto.keysFrom(account.publicKey, account.privateKeyEnc, userKey)
        } catch (e: VaultCrypto.VaultCryptoException) {
            return Unlock.Wrong
        }
        return opened(keys, proven = false)
    }

    /** The recovery key → unlocked; the caller then sets a new password with [prepareRecovery]. */
    suspend fun unlockWithRecovery(recoveryText: String): Unlock {
        ensureLoaded()
        val account = _state.value.account ?: return Unlock.NoAccount
        val keys = withContext(Dispatchers.Default) {
            try {
                VaultCrypto.unlockWithRecovery(account, recoveryText)
            } catch (e: VaultCrypto.VaultCryptoException) {
                null
            }
        } ?: return Unlock.Wrong
        return opened(keys, proven = true)
    }

    /**
     * After a recovery: a new password and a new recovery key, worked out and opened again once — but not sent. The old ones
     * hold until [commit], after the person kept the new key. No key is kept for that, only what is sealed: it can be finished
     * after it locked, too.
     */
    class Recovery internal constructor(
        val recoveryKey: String,
        internal val update: VaultCrypto.AccountUpdate,
        /** The account and the sign-in it was made for. */
        internal val made: VaultCrypto.Account,
        internal val signIn: SignIn,
    ) {
        val owner: String get() = signIn.owner
    }

    suspend fun prepareRecovery(newPassword: String): VResult<Recovery> = signedIn { s ->
        val keys = session.keys() ?: return@signedIn VResult.Failed("locked", 0)
        try {
            if (_state.value.gone != null) return@signedIn NOT_THERE
            val account = _state.value.account ?: return@signedIn VResult.Failed("no_account", 0)
            val (update, text) = try {
                withContext(Dispatchers.Default) { VaultCrypto.recover(account, keys, newPassword) }
            } catch (e: VaultCrypto.VaultCryptoException) {
                Timber.w("Vault: account not changed (%s)", e.code)
                return@signedIn VResult.Failed(e.code, 0)
            }
            when {
                sentMark() == null -> say(RECOVERY_OPEN)
                // one sent before may still arrive: nothing is said of the old ones
                _recoveryOpen.value == null -> say(RECOVERY_NOT)
            }
            VResult.Ok(Recovery(text, update, account, s))
        } finally {
            keys.wipe()
        }
    }

    /** „Fertig“: from now on the new password and the new recovery key hold. May be tried again with the same [r]. */
    suspend fun commit(r: Recovery): VResult<Unit> {
        committing = true
        try {
            return withContext(r.signIn.asContext()) { signedIn { s -> send(r, s) } }
        } finally {
            committing = false
        }
    }

    private suspend fun send(r: Recovery, s: SignIn): VResult<Unit> {
        repeat(3) {
            val now = when (val a = serverAccount(r.made, s)) {
                is VResult.Ok -> a.value
                else -> return a.notOk()
            }
            // sent before, only the answer was lost
            if (now.userKeyPw == r.update.userKeyPw && now.userKeyRk == r.update.userKeyRk) {
                settled()
                return VResult.Ok(Unit)
            }
            val update = r.update.copy(rev = now.rev, publicKey = r.made.publicKey)
            markSent(update)
            when (val a = api.updateAccount(update)) {
                is VResult.Ok -> {
                    if (!take(a.value, r.made, s)) return NOT_THERE
                    settled()
                    return VResult.Ok(Unit)
                }
                // another device changed it at this very moment: once more on top of that, if it is still this account
                is VResult.Failed -> if (a.code != "conflict") {
                    // (the server says it did not take it; after a fault of its own, as without an answer, that is open)
                    if (a.http in 400..499) settleRecovery(now)
                    return a
                } else if (it == 2) {
                    settleRecovery(now)
                    return VResult.Failed("conflict", 409)
                }
                else -> return a.notOk()
            }
        }
        return VResult.Failed("conflict", 409)
    }

    /** The account as the server has it now, when it is still [made]. Asked before every change of its keys. */
    private suspend fun serverAccount(made: VaultCrypto.Account, s: SignIn): VResult<VaultCrypto.Account> {
        if (_state.value.gone != null || _state.value.account?.sameKeys(made) != true) return NOT_THERE
        return when (val a = api.account()) {
            is VResult.Ok -> a.value.let { now -> if (take(now, made, s) && now != null) VResult.Ok(now) else NOT_THERE }
            else -> a.notOk()
        }
    }

    /** The server's answer into the copy, when it is the account [made]; another one is only noticed. */
    private suspend fun take(now: VaultCrypto.Account?, made: VaultCrypto.Account, s: SignIn): Boolean {
        val same = now?.sameKeys(made) == true
        if (same || now?.publicKey != made.publicKey) keepState(s) { it.withAccount(now) }
        return same
    }

    private fun VaultCrypto.Account.sameKeys(other: VaultCrypto.Account) = publicKey == other.publicKey && privateKeyEnc == other.privateKeyEnc

    // ── what is known of a new password and recovery key ──

    private val marks = context.getSharedPreferences("vault_recovery", Context.MODE_PRIVATE)
    private val _recoveryOpen = MutableStateFlow<String?>(null)

    /** A new password and recovery key were shown and not (or perhaps) set — said on the lock screen; never the key itself. */
    val recoveryOpen: StateFlow<String?> = _recoveryOpen.asStateFlow()

    @Volatile private var committing = false

    /** To know what was sent again in the account of the server: a hash of the user key sealed for the recovery key. */
    private fun mark(userKeyRk: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(userKeyRk.toByteArray()).joinToString("") { "%02x".format(it) }

    /** What is said; [seen]: what the person has read ("OK") and is not said again. */
    private fun say(how: String?, seen: String? = null) {
        val owner = loadedOwner ?: return
        marks.edit {
            if (how == null) remove(owner) else putString(owner, how)
            if (seen == null) remove("$owner:seen") else putString("$owner:seen", seen)
        }
        _recoveryOpen.value = how
    }

    /** Written before it goes out, and at once: also when the app ends during it, it is known that something was sent. */
    private fun markSent(update: VaultCrypto.AccountUpdate) {
        val owner = loadedOwner ?: return
        val hash = mark(update.userKeyRk ?: return)
        // begun anew after a lost answer: the earlier one may hold as well
        val all = sent(sentMark()).filterNot { it.first == hash } + (hash to update.rev)
        marks.edit(commit = true) {
            putString("$owner:sent", all.joinToString(",") { "${it.first}:${it.second}" })
            putString(owner, RECOVERY_SENT)
            remove("$owner:seen")
        }
        _recoveryOpen.value = RECOVERY_SENT
    }

    /** What was sent and may hold, or still arrive: hash and the revision it was for, the last one at the end. */
    private fun sentMark(): String? = loadedOwner?.let { marks.getString("$it:sent", null) }

    private fun sent(marks: String?): List<Pair<String, Int>> =
        marks.orEmpty().split(',').mapNotNull { m -> m.substringAfter(':', "").toIntOrNull()?.let { m.substringBefore(':') to it } }

    /** None of them can arrive any more. (A backup brought back can have an earlier revision: then they still can.) */
    private fun passed(all: List<Pair<String, Int>>, account: VaultCrypto.Account) = all.all { account.rev > it.second }

    private fun forgetSent() {
        val owner = loadedOwner ?: return
        marks.edit { remove("$owner:sent") }
    }

    private fun settled() {
        forgetSent()
        say(null)
    }

    /** The account as the server has it, asked for when [sent] was open. */
    private fun settleRecovery(sent: String?, account: VaultCrypto.Account) {
        if (sent != null && !committing && sent == sentMark()) settleRecovery(account)
    }

    /**
     * Only what is certain is said, and anew with every account the server sends: what was sent can arrive late. It can no
     * longer once the revision it was for has passed; until then it is not forgotten.
     */
    private fun settleRecovery(account: VaultCrypto.Account) {
        val owner = loadedOwner ?: return
        val all = sent(sentMark()).ifEmpty { return }
        val holds = mark(account.userKeyRk)
        val seen = marks.getString("$owner:seen", null)
        if (all.last().first == holds) {
            val told = _recoveryOpen.value ?: seen
            settled()
            // it was said before that they do not hold
            if (told == RECOVERY_NOT || told == RECOVERY_UNSURE) say(RECOVERY_NOW)
            return
        }
        val how = if (all.any { it.first == holds }) RECOVERY_UNSURE else RECOVERY_NOT
        if (seen != how) say(how)
        // (an earlier one that holds is not forgotten before the person has read it)
        if (how == RECOVERY_NOT && passed(all, account)) forgetSent()
    }

    /** „OK“ on the lock screen (not while it is open whether it arrived). What may still arrive is not forgotten. */
    fun recoverySeen() {
        val how = _recoveryOpen.value ?: return
        if (how == RECOVERY_SENT) return
        val account = _state.value.account
        if (account != null && passed(sent(sentMark()), account)) forgetSent()
        say(null, seen = how.takeIf { sentMark() != null })
    }

    /** A new master password (the user key stays — nothing else changes). */
    suspend fun changePassword(newPassword: String): VResult<String> = updateAccount { account, keys ->
        VaultCrypto.changePassword(account, keys, newPassword) to ""
    }

    private suspend fun updateAccount(make: (VaultCrypto.Account, VaultCrypto.Keys) -> Pair<VaultCrypto.AccountUpdate, String>): VResult<String> = signedIn { s ->
        // our own copy: locking meanwhile does not touch it, what was begun is carried through
        val keys = session.keys() ?: return@signedIn VResult.Failed("locked", 0)
        try {
            change(s, keys, make)
        } finally {
            keys.wipe()
        }
    }

    private suspend fun change(s: SignIn, keys: VaultCrypto.Keys, make: (VaultCrypto.Account, VaultCrypto.Keys) -> Pair<VaultCrypto.AccountUpdate, String>): VResult<String> {
        if (_state.value.gone != null) return NOT_THERE
        val made = _state.value.account ?: return VResult.Failed("no_account", 0)
        repeat(2) {
            // as the server has it now (another device may have changed it), and still this account
            val account = when (val a = serverAccount(made, s)) {
                is VResult.Ok -> a.value
                else -> return a.notOk()
            }
            val (update, extra) = try {
                withContext(Dispatchers.Default) { make(account, keys) }
            } catch (e: VaultCrypto.VaultCryptoException) {
                // it would not open again: nothing is sent, all stays as it was
                Timber.w("Vault: account not changed (%s)", e.code)
                return VResult.Failed(e.code, 0)
            }
            when (val r = api.updateAccount(update.copy(publicKey = made.publicKey))) {
                is VResult.Ok -> {
                    if (!take(r.value, made, s)) return NOT_THERE
                    settleRecovery(r.value)
                    return VResult.Ok(extra)
                }
                is VResult.Failed -> if (r.code != "conflict") return r
                else -> return r.notOk()
            }
        }
        return VResult.Failed("conflict", 409)
    }

    /** Deletes the account and everything only this person had (needs the server). */
    suspend fun deleteAccount(): VResult<Unit> {
        if (_state.value.gone != null) return NOT_THERE
        val r = api.deleteAccount()
        if (r is VResult.Ok) mutex.withLock { forgetCopy() }
        return r
    }

    private fun forgetCopy() {
        session.dropRecord()
        session.lock()
        synchronized(view) { decrypted.clear() }
        store.clear()
        setState(VaultState(known = true))
        rebuild()
    }

    /** "Kopie entfernen", after the person confirmed it: the copy of an account the server does not know goes from this device. */
    suspend fun dropCopy(): Boolean = mutex.withLock {
        if (_state.value.gone == null) return false
        forgetCopy()
        true
    }

    /** The same for one vault the server does not list any more. */
    suspend fun dropMissing(vaultId: String): Boolean = mutex.withLock {
        if (_state.value.vault(vaultId)?.missing != true) return false
        setState(_state.value.without(vaultId))
        rebuild()
        true
    }

    fun lock() {
        session.lock()
        forgetDecrypted()
    }

    private fun forgetDecrypted() = synchronized(view) {
        if (session.open) return@synchronized
        decrypted.clear()
        rebuild()
    }

    // ─── decrypted view ─────────────────────────────────────────────

    private fun decryptBlob(vault: VVault, id: String, rev: Int, keyRev: Int, blob: String): EntryData? {
        for (key in session.keysOf(vault)[keyRev].orEmpty()) try {
            return EntryData.fromJson(VaultCrypto.decryptItemJson(key, vault.id, id, rev, blob))
        } catch (e: VaultCrypto.VaultCryptoException) {
            // the next
        }
        return null
    }

    private fun nameOf(v: VVault, keys: List<ByteArray>): String? = keys.firstNotNullOfOrNull { k -> runCatching { VaultCrypto.decryptName(k, v.id, v.nameEnc) }.getOrNull() }

    /** Redoes the decrypted lists from the copy (cheap: unchanged blobs are not decrypted again). */
    private fun rebuild() = synchronized(view) {
        if (!session.open) {
            _entries.value = emptyList()
            _vaults.value = emptyList()
            _unreadable.value = 0
            _stuck.value = emptySet()
            return@synchronized
        }
        val s = _state.value
        val vaultById = s.vaults.associateBy { it.id }
        val views = s.vaults.map { if (s.gone != null) it.copy(missing = true) else it }.mapNotNull { v ->
            val keys = session.keysOf(v)[v.keyRev] ?: return@mapNotNull null
            VaultView(v, nameOf(v, keys) ?: "…", checkOf(v), askable && session.denied(v))
        }
        val pending = s.outbox.associateBy { it.id }
        var unreadable = 0
        val out = ArrayList<Entry>(s.items.size + pending.size)
        val seen = HashSet<String>()
        for (item in s.items.values) {
            if (item.purged) continue
            val vault = vaultById[item.vaultId] ?: continue
            seen += item.id
            val p = pending[item.id]
            val (blob, rev, keyRev, vid) = if (p != null) Quad(p.blob, p.baseRev + 1, p.keyRev, p.vaultId) else Quad(item.blob ?: continue, item.rev, item.keyRev, item.vaultId)
            val v = vaultById[vid] ?: vault
            val data = decrypted[item.id]?.takeIf { it.first == blob }?.second
                ?: (if (p != null) waiting(v, p) else decryptBlob(v, item.id, rev, keyRev, blob))?.also { decrypted[item.id] = blob to it }
            if (data == null) {
                unreadable++
                continue
            }
            out += Entry(item.id, vid, item.rev, item.trashed, item.trashedAt, item.updatedAt, item.updatedBy, item.device, data, pending = p != null)
        }
        for (p in s.outbox) {
            if (p.id in seen) continue
            val v = vaultById[p.vaultId] ?: continue
            val data = decrypted[p.id]?.takeIf { it.first == p.blob }?.second
                ?: waiting(v, p)?.also { decrypted[p.id] = p.blob to it }
                ?: continue
            out += Entry(p.id, p.vaultId, p.baseRev, false, null, null, myUserId(), deviceName, data, pending = true)
        }
        // locked while this was decrypted: nothing of it is shown or kept
        if (!session.open) {
            decrypted.clear()
            _entries.value = emptyList()
            _vaults.value = emptyList()
            _unreadable.value = 0
            _stuck.value = emptySet()
            return@synchronized
        }
        decrypted.keys.retainAll(out.map { it.id }.toSet())
        unopened.keys.retainAll(pending.keys)
        _stuck.value = if (s.gone != null) emptySet() else s.outbox.filter { stuck(it) }.map { it.id }.toSet()
        _vaults.value = views.sortedWith(compareBy({ !it.vault.personal }, { it.name.lowercase() }))
        _entries.value = out.sortedBy { it.data.title.lowercase() }
        _unreadable.value = unreadable
    }

    private data class Quad(val blob: String, val rev: Int, val keyRev: Int, val vaultId: String)

    fun entry(id: String): Entry? = _entries.value.firstOrNull { it.id == id }

    fun vaultView(id: String): VaultView? = _vaults.value.firstOrNull { it.id == id }

    // ─── sync ───────────────────────────────────────────────────────

    private fun stuck(p: VaultJson.SaveItem): Boolean {
        val v = _state.value.vault(p.vaultId)?.takeIf { !it.missing } ?: return false
        // (not while the vault's key is still to be looked at: then it waits for that)
        return session.writeKey(v) != null && decrypted[p.id]?.first != p.blob && waiting(v, p) == null
    }

    /** A waiting change as it is, or null when no key here opens it: that is found out once for each change and the keys there are. */
    private fun waiting(v: VVault, p: VaultJson.SaveItem): EntryData? {
        val keys = session.keysOf(v)[p.keyRev].orEmpty().map { it.contentHashCode() }
        if (unopened[p.id] == p to keys) return null
        return plainOf(v, p).also { if (it == null) unopened[p.id] = p to keys else unopened.remove(p.id) }
    }

    /** „Verwerfen“: the waiting changes of [ids] go, as long as nothing opens them. What the server has stays. */
    suspend fun dropStuck(ids: Set<String>) = mutex.withLock {
        val s = _state.value
        setState(s.copy(outbox = s.outbox.filterNot { it.id in ids && session.open && stuck(it) }))
        rebuild()
    }

    /** Starts a sync in the background (no-op while one runs). */
    fun syncNow() {
        background = scope.launch { sync() }
    }

    /** The sync [syncNow] started last (the tests wait for it). */
    @Volatile internal var background: kotlinx.coroutines.Job? = null
        private set

    /** Sends the outbox, then fetches what changed; afterwards a manager's key changes run. */
    suspend fun sync(): Sync {
        ensureLoaded()
        if (_sync.value == Sync.Running) return Sync.Running
        _sync.value = Sync.Running
        val result = try {
            mutex.withLock {
                // What waits belongs to this sign-in: nothing of it is sent under another.
                store.setupRepository.withSignIn(changed = { Sync.Offline }) { s ->
                    ensureLoaded()
                    if (loadedOwner == s.owner) syncLocked() else Sync.Offline
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Vault: sync failed (%s)", e.javaClass.simpleName)
            Sync.Error("internal")
        }
        _sync.value = result
        if (session.open && !askable) {
            askable = true
            rebuild()
        }
        if (result == Sync.Done && session.open && _state.value.gone == null) runRekeys()
        return result
    }

    private suspend fun syncLocked(): Sync {
        made.clear()
        refusedNow.clear()
        if (session.onHold) {
            synchronized(view) { setState(session.again(_state.value)) }
            rebuild()
        }
        // (whether something sent arrived: a sync names the account only when it changed)
        if (_recoveryOpen.value == RECOVERY_SENT && _state.value.gone == null && !committing) {
            val sent = sentMark()
            val a = api.account()
            if (a is VResult.Ok) {
                setState(_state.value.withAccount(a.value))
                rebuild()
                if (_state.value.gone != null) return Sync.Error(NO_ACCOUNT)
                a.value?.let { settleRecovery(sent, it) }
            }
        }
        if (_state.value.account == null || _state.value.gone != null) {
            val sent = sentMark().takeIf { !committing }
            when (val r = api.account()) {
                is VResult.Ok -> {
                    setState(_state.value.withAccount(r.value))
                    if (_state.value.gone == null) r.value?.let { settleRecovery(sent, it) }
                    rebuild()
                    if (_state.value.gone != null) return Sync.Error(NO_ACCOUNT)
                    if (r.value == null) return Sync.Done
                }
                VResult.Offline -> return Sync.Offline
                is VResult.Failed -> return Sync.Error(r.code)
                VResult.NotConfigured -> return Sync.Error("not_configured")
            }
        }
        keysNow()?.let { return it }
        flushLocked()?.let { return it }
        when (val r = pull(null, _state.value.seq)) {
            null -> Unit
            else -> return r
        }
        // a vault listed since (shared with this person, or there again): all its entries (they are older than our counter);
        // one the server does not know is not asked for
        for (v in _state.value.vaults) if (v.id in _state.value.toFetch && !v.missing) {
            pull(v.id, 0)?.let { return it }
            setState(_state.value.let { it.copy(toFetch = it.toFetch - v.id) })
        }
        rebuild()
        // the outbox again: saves made while we were fetching
        flushLocked()?.let { return it }
        return Sync.Done
    }

    /** Entries the server refused once as unknown: the second time, after a fetch, it counts. */
    private val refusedOnce = HashSet<String>()

    /** The server has no account, or another one: the copy stays, and nothing of it is sent. */
    private fun notThere(s: VaultState): Sync {
        setState(s)
        rebuild()
        return Sync.Error(NO_ACCOUNT)
    }

    /** All pages of GET sync from [since]; null when done, else why not. */
    private suspend fun pull(vault: String?, since: Long): Sync? {
        var from = since
        var guard = 0
        while (guard++ < 200) {
            val sent = sentMark().takeIf { !committing }
            when (val r = api.sync(from, vault)) {
                is VResult.Ok -> {
                    // somebody set up Vault anew for this person: their entries do not come over the copy here
                    r.value.account?.let { a -> _state.value.withAccount(a).takeIf { it.gone != null } }?.let { return notThere(it) }
                    var s = _state.value.merge(r.value, System.currentTimeMillis())
                    if (!r.value.more && vault == null) s = s.copy(seq = r.value.next)
                    setState(s)
                    r.value.account?.let { settleRecovery(sent, it) }
                    if (!r.value.more) return null
                    from = r.value.next
                }
                VResult.Offline -> return Sync.Offline
                is VResult.Failed -> return if (r.code == NO_ACCOUNT) {
                    notThere(_state.value.withAccount(null))
                } else {
                    Sync.Error(r.code)
                }
                VResult.NotConfigured -> return Sync.Error("not_configured")
            }
        }
        return Sync.Error("too_many_pages")
    }

    /**
     * Before something waiting goes out: the vaults' keys as the server has them now. It compares only their generation, and
     * another key can have the same one. (Only the keys: the entries come after the saves, as always.)
     */
    private suspend fun keysNow(): Sync? {
        val s = _state.value
        if (!session.open || s.sendable().isEmpty()) return null
        return when (val r = api.sync(s.seq, null, 1)) {
            is VResult.Ok -> {
                val now = r.value.vaults.associateBy { it.id }
                val vaults = s.vaults.map { v -> now[v.id]?.let { v.copy(keyRev = it.keyRev, sealedKey = it.sealedKey, pending = it.pending, needsRekey = it.needsRekey, nameEnc = it.nameEnc) } ?: v }
                if (vaults != s.vaults) setState(_state.value.copy(vaults = vaults))
                null
            }
            VResult.Offline -> Sync.Offline
            // (what is wrong is said by the fetch that follows)
            else -> null
        }
    }

    /**
     * POST items for the outbox in requests ≤ ~48 KB; null when done (or nothing to do), else why not. Only while
     * unlocked: a conflict copy or a re-encryption needs the keys, a locked sync only fetches.
     */
    private suspend fun flushLocked(): Sync? {
        if (!session.open) return null
        refreshKeys()
        var rounds = 0
        refusedOnce.retainAll(_state.value.outbox.map { it.id }.toSet())
        val held = HashSet<String>()
        while (rounds++ < 20) {
            val batch = ArrayList<VaultJson.SaveItem>()
            var bytes = 0
            for (p in _state.value.sendable()) {
                if (p.id in held || p in refusedNow) continue
                // a person has yet to look at the vault's new key: it waits here
                // (and what could not be encrypted with that key stays here: nobody there could open it)
                val v = _state.value.vault(p.vaultId)
                if (v != null && session.writeKey(v).let { it == null || p.keyRev != it.rev || !opens(it.key, v.id, p.id, p.baseRev + 1, p.blob) }) continue
                val b = VaultJson.saveItemBytes(p)
                if (batch.isNotEmpty() && (bytes + b > BATCH_BYTES || batch.size >= BATCH_ITEMS)) break
                batch += p
                bytes += b
            }
            if (batch.isEmpty()) return null
            when (val r = api.save(batch, deviceName)) {
                // the vault has a newer key we do not know yet: fetch first, the next flush encrypts again
                is VResult.Ok -> {
                    // The server does not know the vault or the entry: perhaps an older state was brought back. The fetch
                    // that follows tells; what was never sent is not given up before.
                    val wait = r.value.filter { !it.ok && (it.code == "not_found" || it.code == "forbidden") && refusedOnce.add(it.id) }
                    wait.forEach { held += it.id }
                    val before = _state.value.outbox.associateBy { it.id }
                    if (applyResults(batch, r.value - wait.toSet())) return null
                    // refused and still waiting: not again in this sync (a newer change of it is)
                    val refused = r.value.filter { !it.ok }.map { it.id }.toSet() - held
                    _state.value.outbox.forEach { if (it.id in refused && before[it.id] == it) refusedNow += it }
                }
                VResult.Offline -> return Sync.Offline
                is VResult.Failed -> return if (r.code == NO_ACCOUNT) notThere(_state.value.withAccount(null)) else Sync.Error(r.code)
                VResult.NotConfigured -> return Sync.Error("not_configured")
            }
        }
        return null
    }

    /** Stores the server's answers to [batch]; true when a save was refused for an old key (fetch, then again). */
    private fun applyResults(batch: List<VaultJson.SaveItem>, results: List<VSaveResult>, rekey: Boolean = false): Boolean {
        var s = _state.value
        var staleKey = false
        var retagFailed = 0
        val byId = results.associateBy { it.id }
        for (sent in batch) {
            val res = byId[sent.id] ?: continue
            val queued = s.outbox.firstOrNull { it.id == sent.id }
            // a newer save of the entry is queued (the person's own during a key change): it goes on top of the new
            // revision — encrypted again, since the revision is part of what the blob is bound to. One made on top of an older
            // revision than was sent stays as it is: it meets the conflict on its own.
            val changedAgain = queued != null && queued.blob != sent.blob
            val items = s.items.toMutableMap()
            var outbox = s.outbox
            val retag = retagging[sent.id]?.takeIf { !rekey }
            if (retag != null && (res.ok || res.code != "stale_key")) retagging.remove(sent.id)
            when {
                res.ok -> {
                    val old = items[sent.id]
                    items[sent.id] = VItem(
                        id = sent.id, vaultId = sent.vaultId, rev = res.rev ?: (sent.baseRev + 1), keyRev = sent.keyRev,
                        blob = sent.blob, state = if (old?.trashed == true) "trash" else "live", trashedAt = old?.trashedAt,
                        updatedAt = old?.updatedAt, updatedBy = myUserId(), device = deviceName, seq = res.seq ?: 0,
                    )
                    val rev = res.rev ?: (sent.baseRev + 1)
                    outbox = if (changedAgain) outbox.map { if (it.id == sent.id && it.baseRev == sent.baseRev) rebase(s.vault(sent.vaultId), it, rev) ?: it else it } else outbox.filter { it.id != sent.id }
                }
                rekey -> {
                    // a key change only re-encrypts: take the newer version (the next round moves it to the new
                    // key) and leave the person's own queued saves alone
                    if (res.code == "conflict" && res.current != null) items[sent.id] = res.current
                }
                retag != null && res.code == "conflict" && res.current != null && !changedAgain -> {
                    // „Tags verwalten“: no copy — the newer version gets the same change and is saved once more
                    items[sent.id] = res.current
                    outbox = outbox.filter { it.id != sent.id }
                    val cur = res.current
                    val v = s.vault(sent.vaultId)
                    val now = if (v != null && cur.blob != null) decryptBlob(v, cur.id, cur.rev, cur.keyRev, cur.blob) else null
                    val again = now?.let { VaultTags.retag(it, retag.from, retag.to) }
                    val save = if (v != null && again != null && !retag.retried) runCatching { encryptSave(v, sent.id, cur.rev, again, was = cur) }.getOrNull() else null
                    when {
                        save != null -> {
                            outbox = outbox + save
                            retagging[sent.id] = retag.copy(retried = true)
                        }
                        // the newer version carries the tag no more: nothing left to do
                        now != null && again == null -> Unit
                        else -> retagFailed++
                    }
                }
                res.code == "conflict" && res.current != null -> {
                    val before = items[sent.id]
                    items[sent.id] = res.current
                    val others = outbox.filter { it.id != sent.id }
                    when (val m = backupMerged(s.vault(sent.vaultId), queued ?: sent, res.current, before)) {
                        // plugin 1.8.0: only backup codes ticked on both sides — merged, saved on top of the newer version
                        is BackupMerge.Save -> outbox = others + m.save
                        BackupMerge.Same -> outbox = others
                        // both versions stay: the server's as the entry, ours as a copy (none possible: ours stays queued)
                        null -> (queued ?: sent).takeIf { it.id !in made }?.let { conflictCopy(s.vault(sent.vaultId), it) }?.let { copy ->
                            outbox = others + copy
                            made += copy.id
                            notice(context.getString(R.string.vault_notice_conflict))
                        }
                    }
                }
                res.code == "stale_key" -> {
                    // the vault got a new key: the save stays queued until a fetch brought it (refreshKeys)
                    staleKey = true
                }
                retag != null -> {
                    outbox = outbox.filter { it.id != sent.id }
                    retagFailed++
                }
                queued != null -> {
                    // what this person wrote is not given up: a copy of its own, else it stays queued, is tried again with
                    // every sync and told once
                    val copy = if (queued.id in made) null else refusedCopy(s, queued, res.code)
                    if (copy != null) {
                        outbox = outbox.filter { it.id != sent.id } + copy
                        made += copy.id
                        // (under the next id, with the title it has: nothing to say)
                        if (res.code == "forbidden" || queued.baseRev > 0) notice(keptText(res.code, queued.vaultId, copy.vaultId))
                    } else if (told.add(queued.id + "|" + queued.blob)) {
                        notice(context.getString(if (res.code == "limit") R.string.vault_notice_limit else R.string.vault_notice_refused))
                    }
                }
            }
            s = s.copy(items = items, outbox = outbox)
        }
        if (retagFailed > 0) notice(context.resources.getQuantityString(R.plurals.vault_tags_failed, retagFailed, retagFailed))
        setState(s)
        rebuild()
        return staleKey
    }

    /** Queued saves still on an older key than their vault wants now: encrypted again with the new one. */
    private fun refreshKeys() {
        val s = _state.value
        var changed = false
        val outbox = s.outbox.map { p ->
            val v = s.vault(p.vaultId)
            val w = v?.let(session::writeKey)
            if (v == null || w == null || (p.keyRev == w.rev && opens(w.key, v.id, p.id, p.baseRev + 1, p.blob))) p else rebase(v, p, p.baseRev)?.also { changed = true } ?: p
        }
        if (changed) setState(s.copy(outbox = outbox))
    }

    private fun plainOf(vault: VVault?, save: VaultJson.SaveItem): EntryData? =
        vault?.let { decryptBlob(it, save.id, save.baseRev + 1, save.keyRev, save.blob) }

    private sealed class BackupMerge {
        data class Save(val save: VaultJson.SaveItem) : BackupMerge()
        /** The newer version already holds every mark: nothing to send. */
        data object Same : BackupMerge()
    }

    /**
     * A conflict that differs only in which backup codes are used (two people ticked codes at once): [save] and the
     * server's newer [current] merged ([VaultBackupCodes.merge], three-way with [before] when the save was made from
     * it), encrypted on top of the newer revision; null: a normal conflict (a copy).
     */
    private fun backupMerged(vault: VVault?, save: VaultJson.SaveItem, current: VItem, before: VItem?): BackupMerge? {
        val v = vault ?: return null
        val mine = plainOf(v, save) ?: return null
        val theirs = current.blob?.let { decryptBlob(v, current.id, current.rev, current.keyRev, it) } ?: return null
        val base = before?.takeIf { it.rev == save.baseRev && it.blob != null }?.let { decryptBlob(v, it.id, it.rev, it.keyRev, it.blob!!) }
        // the same on both sides: an earlier try got through and only its answer was lost, or another device made this copy
        if (VaultKeptId.same(mine, theirs, copies = save.baseRev == 0)) return BackupMerge.Same
        val merged = VaultBackupCodes.merge(mine, theirs, base) ?: return null
        if (merged.toJson() == theirs.toJson()) return BackupMerge.Same
        val again = runCatching { encryptSave(v, save.id, current.rev, merged, was = current) }.getOrNull() ?: return null
        return BackupMerge.Save(again)
    }

    /** Refused saves the person was told of (entry and content), so a later sync does not say it again. */
    private val told = HashSet<String>()

    /** Saves refused in this sync that go on waiting: they are tried again with the next one. */
    private val refusedNow = HashSet<VaultJson.SaveItem>()

    /** Copies made in this sync: refused as well, they wait for the next one — no copy of a copy. */
    private val made = HashSet<String>()

    /** Where the copy of a refused change lies, and why. */
    private fun keptText(code: String?, from: String, into: String): String {
        fun name(id: String) = _vaults.value.firstOrNull { it.id == id }?.name ?: context.getString(R.string.vault_notice_other)
        return when {
            code != "forbidden" -> context.getString(R.string.vault_notice_kept_deleted, name(into))
            from == into -> context.getString(R.string.vault_notice_kept_moved, name(into))
            else -> context.getString(R.string.vault_notice_kept_read_only, name(from), name(into))
        }
    }

    /**
     * A save the server refuses for good → what this person wrote, as an entry of its own: the entry was deleted for good
     * elsewhere (into the same vault), or this person may not write there any more (into the personal vault). Null: it stays queued.
     */
    private fun refusedCopy(s: VaultState, save: VaultJson.SaveItem, code: String?): VaultJson.SaveItem? {
        val v = s.vault(save.vaultId) ?: return null
        val data = plainOf(v, save) ?: return null
        val key = session.keys()?.userKey ?: return null
        // never on the server as far as this phone knows, and its id was deleted for good there (a copy another device made):
        // under the next id, with the title it has
        if (code == "not_found" && save.baseRev == 0) return runCatching { encryptSave(v, VaultKeptId.next(key, save.id), 0, data) }.getOrNull()
        // the same change gives the same id on all devices of this person, also after an interrupted sync: one copy
        val id = VaultKeptId.kept(key, save.id, save.baseRev, data)
        if (code == "not_found") return conflictCopy(v, save, id = id)
        // (into the personal vault on top of a revision: moved there out of a vault this person may only read now)
        if (code != "forbidden" || (v.personal && save.baseRev == 0)) return null
        return conflictCopy(v, save, s.vaults.firstOrNull { it.personal && !it.missing }, id)
    }

    /** What [save] holds as an entry "… (Konflikt)" of [into]; null when it cannot be made. */
    private fun conflictCopy(vault: VVault?, save: VaultJson.SaveItem, into: VVault? = vault, id: String = VaultCrypto.newId()): VaultJson.SaveItem? {
        val data = plainOf(vault, save) ?: return null
        val suffix = context.getString(R.string.vault_conflict_suffix)
        val copy = if (VaultKeptId.withoutSuffix(data.title) != data.title) data else data.copy(title = (data.title + " " + suffix).trim())
        return into?.let { runCatching { encryptSave(it, id, 0, copy) }.getOrNull() }
    }

    /** [save] encrypted again on top of [baseRev] with the key its vault wants now; null when that is not possible. */
    private fun rebase(vault: VVault?, save: VaultJson.SaveItem, baseRev: Int): VaultJson.SaveItem? {
        val v = vault ?: return null
        val data = plainOf(v, save) ?: return null
        return encryptSave(v, save.id, baseRev, data)
    }

    private fun opens(key: ByteArray, vaultId: String, id: String, rev: Int, blob: String) = runCatching { VaultCrypto.decryptItemJson(key, vaultId, id, rev, blob) }.isSuccess

    /** The save of [data] as entry [id] on top of [baseRev] ([was]: the version it is made from), encrypted with the key a save must use now. */
    private fun encryptSave(vault: VVault, id: String, baseRev: Int, data: EntryData, was: VItem? = _state.value.items[id]): VaultJson.SaveItem? {
        // while a person has yet to look at the vault's new key: with the newest known one, and it waits ([flushLocked])
        val w = session.writeKey(vault) ?: session.latestKey(vault) ?: return null
        // an entry that only a key not known here opens is not written anew with another one
        val from = was?.blob?.let { _state.value.vault(was.vaultId) }
        if (from != null && session.sourcesOf(from)[was.keyRev].orEmpty().none { opens(it, was.vaultId, id, was.rev, was.blob!!) }) return null
        val blob = VaultCrypto.encryptItemJson(w.key, vault.id, id, baseRev + 1, data.toJson())
        return VaultJson.SaveItem(id, vault.id, blob, w.rev, baseRev)
    }

    // ─── entries ────────────────────────────────────────────────────

    sealed class Save {
        /** [kept]: parts somebody else changed meanwhile that are in it as well ([VaultEntryMerge]). */
        data class Ok(val id: String, val kept: List<String> = emptyList()) : Save()

        /**
         * Nothing was saved: the entry changed since it was read. [parts] were changed on both sides, [now] is the entry as it
         * is. Null: it is in the trash ([trashed]) or deleted for good. The person decides: save again with [Keep].
         */
        data class Changed(val parts: List<String>, val now: Entry?, val trashed: Boolean = false) : Save()
        data object Locked : Save()
        /** The vault has a new key a person has to look at first ([VaultCheck.KEY]), and this entry cannot wait for it here. */
        data object KeyCheck : Save()
        /** The record of the known keys cannot be read at the moment: nothing can be written. */
        data object OnHold : Save()
        /** The entry is encrypted with a key this app does not know: it can only be read. */
        data object UnknownKey : Save()
        data object ReadOnly : Save()
        data object TooLarge : Save()
    }

    /** What the person decided about a [Save.Changed]: their input over the other, or both, theirs as a copy "(Konflikt)". */
    enum class Keep { MINE, COPY }

    /** Saves what was made from [base], the entry as it was read: nothing that came in meanwhile is replaced unseen. */
    suspend fun saveOnTop(base: Entry, vaultId: String, data: EntryData, keep: Keep? = null, seen: Entry? = null): Save {
        if (keep == Keep.COPY) {
            val suffix = context.getString(R.string.vault_conflict_suffix)
            return save(null, vaultId, if (VaultKeptId.withoutSuffix(data.title) != data.title) data else data.copy(title = (data.title + " " + suffix).trim()))
        }
        return save(base.id, vaultId, data, base, if (keep == Keep.MINE) seen else null)
    }

    /**
     * Saves an entry (new when [id] is null) into [vaultId] — a different vault than before moves it. Goes to the
     * outbox first, so it works offline; the server gets it right away when reachable. [base]: see [saveOnTop]; [seen]: the
     * entry the person was shown and wants replaced by their input.
     */
    suspend fun save(id: String?, vaultId: String, data: EntryData, base: Entry? = null, seen: Entry? = null): Save {
        // a type this version does not know is never written back: its JSON would lose what was not read
        if (!data.known) return Save.ReadOnly
        val r = mutex.withLock {
            if (!session.open) return Save.Locked
            val s = _state.value
            var target = vaultId
            var what = data
            var kept = emptyList<String>()
            if (id != null && base != null) {
                val now = entry(id)
                if (now == null || now.trashed) return Save.Changed(emptyList(), null, trashed = now != null)
                // (by content, not by revision: a new key alone changes nothing)
                if (now.vaultId != base.vaultId || !VaultEntryMerge.same(now.data, base.data)) {
                    val mine = seen != null && seen.vaultId == now.vaultId && VaultEntryMerge.same(seen.data, now.data)
                    val r = VaultEntryMerge.merge(base.data, data, now.data, preferMine = mine)
                    if (r.clashes.isNotEmpty() && !mine) return Save.Changed(r.clashes, now)
                    what = r.data
                    kept = r.kept
                    // moved there meanwhile: it stays there, unless this person moves it
                    if (vaultId == base.vaultId) target = now.vaultId
                }
            }
            val vault = s.vault(target) ?: return Save.ReadOnly
            if (s.gone != null || !vault.canWrite) return Save.ReadOnly
            val entryId = id ?: VaultCrypto.newId()
            val queued = s.outbox.firstOrNull { it.id == entryId }
            val baseRev = queued?.baseRev ?: s.items[entryId]?.rev ?: 0
            val save = try {
                encryptSave(vault, entryId, baseRev, what) ?: return when {
                    !session.open -> Save.Locked
                    session.onHold -> Save.OnHold
                    s.vaults.any { (it.id == target || it.id == s.items[entryId]?.vaultId) && session.check(it) != null } -> Save.KeyCheck
                    else -> Save.UnknownKey
                }
            } catch (e: VaultCrypto.VaultCryptoException) {
                return Save.TooLarge
            }
            retagging.remove(entryId)
            setState(s.queue(save))
            rebuild()
            Save.Ok(entryId, kept)
        }
        syncNow()
        return r
    }

    /** Several new entries at once (import): one outbox, sent in batches. */
    suspend fun saveMany(vaultId: String, list: List<EntryData>): Int {
        val n = mutex.withLock {
            if (!session.open) return 0
            var s = _state.value
            val vault = s.vault(vaultId)?.takeIf { it.canWrite && s.gone == null } ?: return 0
            var count = 0
            for (data in list) {
                if (!data.known) continue
                val save = runCatching { encryptSave(vault, VaultCrypto.newId(), 0, data) }.getOrNull() ?: continue
                s = s.queue(save)
                count++
            }
            setState(s)
            rebuild()
            count
        }
        syncNow()
        return n
    }

    /**
     * „Tags verwalten“ (plugin 1.7.0): the changes of a [VaultTags.plan] — the trash included — saved on top of their
     * revisions as one outbox (sent in batches; works offline). A conflict changes the newer version once more; what
     * still fails is reported as a notice. Returns how many saves were queued.
     */
    suspend fun retag(changes: List<Pair<Entry, EntryData>>, from: String, to: String?): Int {
        val n = mutex.withLock {
            if (!session.open) return 0
            var s = _state.value
            var count = 0
            for ((e, _) in changes) {
                val vault = s.vault(e.vaultId)?.takeIf { it.canWrite && s.gone == null } ?: continue
                // what is here now, not what the list showed: a change that waits, else the newest version
                val queued = s.outbox.firstOrNull { it.id == e.id }
                val item = s.items[e.id]
                val now = if (queued != null) plainOf(vault, queued) else item?.blob?.let { decryptBlob(vault, item.id, item.rev, item.keyRev, it) }
                val renamed = now?.let { VaultTags.retag(it, from, to) } ?: continue
                val save = runCatching { encryptSave(vault, e.id, queued?.baseRev ?: item?.rev ?: return@runCatching null, renamed) }.getOrNull() ?: continue
                s = s.queue(save)
                // together with a change of one's own it is that change: nothing of it is given up for the tag
                if (queued == null) retagging[e.id] = Retag(from, to) else retagging.remove(e.id)
                count++
            }
            setState(s)
            rebuild()
            count
        }
        syncNow()
        return n
    }

    private suspend fun online(call: suspend () -> VResult<VItem>): VResult<Unit> {
        if (_state.value.gone != null) return NOT_THERE
        val r = call()
        if (r is VResult.Ok) mutex.withLock {
            val s = _state.value
            setState(s.copy(items = s.items + (r.value.id to r.value)))
            rebuild()
        }
        return r.unit()
    }

    suspend fun trash(id: String) = online { api.trash(id) }
    suspend fun restore(id: String) = online { api.restore(id) }

    /** Deleted for good, also from the trash (needs the server). */
    suspend fun purge(id: String): VResult<Unit> {
        val vault = _state.value.items[id]?.vaultId ?: _state.value.outbox.firstOrNull { it.id == id }?.vaultId
        // not there is no answer to a vault that is missing there: the entry here may be the last one
        if (_state.value.gone != null || vault?.let { _state.value.vault(it)?.missing } == true) return NOT_THERE
        val r = api.purge(id)
        if (r is VResult.Ok || (r is VResult.Failed && r.code == "not_found")) mutex.withLock {
            val s = _state.value
            setState(s.copy(items = s.items - id, outbox = s.outbox.filter { it.id != id }))
            rebuild()
        }
        return r.unit()
    }

    data class Version(val rev: Int, val updatedAt: String?, val device: String?, val data: EntryData)

    /** The earlier versions an entry still has (≤ 10), decrypted. */
    suspend fun history(id: String): VResult<List<Version>> {
        val item = _state.value.items[id] ?: return VResult.Failed("not_found", 0)
        val vault = _state.value.vault(item.vaultId) ?: return VResult.Failed("not_found", 0)
        return when (val r = api.history(id)) {
            is VResult.Ok -> VResult.Ok(r.value.mapNotNull { h -> decryptBlob(vault, id, h.rev, h.keyRev, h.blob)?.let { Version(h.rev, h.updatedAt, h.device, it) } })
            else -> r.notOk()
        }
    }

    // ─── vaults and members ─────────────────────────────────────────

    private suspend fun applyVault(r: VResult<VVault>): VResult<VVault> {
        if (r is VResult.Ok) mutex.withLock {
            val s = _state.value
            // (an answer from before a key change that came late: a sync brings the vault as it is now)
            if (s.vault(r.value.id)?.let { it.keyRev > r.value.keyRev } == true) return@withLock syncNow()
            setState(s.copy(vaults = s.vaults.filter { it.id != r.value.id } + r.value))
            rebuild()
        }
        return r
    }

    /** A new shared vault ("Familie", "Team"); the creator manages it. */
    suspend fun createVault(name: String): VResult<VVault> {
        val keys = session.keys() ?: return VResult.Failed("locked", 0)
        if (_state.value.gone != null) return NOT_THERE
        val id = VaultCrypto.newId()
        val key = VaultCrypto.newVaultKey()
        try {
            // known before the server answers (a refused one is never seen again)
            if (!session.remember(id, 1, key)) return VResult.Failed(if (session.onHold) ON_HOLD else "locked", 0)
            return applyVault(api.createVault(id, VaultCrypto.encryptName(key, id, name.trim()), VaultCrypto.sealKey(key, keys.publicKey)))
        } finally {
            key.fill(0)
            keys.wipe()
        }
    }

    /** The vault's key of now, when this app knows it. */
    private fun knownKey(v: VVault): ByteArray? = if (v.pending != null) null else session.writeKey(v)?.key

    private fun notKnown(v: VVault): VResult.Failed = VResult.Failed(
        when {
            session.onHold -> ON_HOLD
            v.pending != null -> "rekeying"
            session.check(v) != null -> KEY_CHECK
            else -> "locked"
        }, 0,
    )

    // ─── a question about a vault's keys ────────────────────────────

    /** A member whose number was never compared here, or ([changed]) has another key than then. */
    data class Member(val userId: Int, val name: String, val safetyNumber: String, val changed: Boolean, internal val publicKey: String)

    @Volatile private var askable = false

    private val asks = java.util.concurrent.ConcurrentHashMap<String, List<Member>>()

    private fun checkOf(v: VVault): VaultCheck? = when {
        // (what lies here may be behind the server: nothing is asked before the first sync since it was opened is through)
        v.missing || !askable -> null
        session.check(v) != null -> session.check(v)
        v.personal || !v.needsRekey || !v.canManage || !asks.containsKey(v.id) -> null
        else -> VaultCheck.MEMBERS
    }

    /** What is asked about vault [id]: [code] names the new key that is shown, [members] whose numbers are to be compared. */
    data class Question(val check: VaultCheck?, val code: String? = null, val denied: Boolean = false, val members: List<Member> = emptyList(), val own: Own? = null)

    /**
     * The personal vault: nobody else can be asked, its entries tell. [total] of them lie here, [titles] are those the key asked
     * about opens, and no other key. Its key never changes, so the right one opens all but damaged ones.
     */
    data class Own(val total: Int, val titles: List<String>) {
        val empty get() = total == 0
        val all get() = titles.size == total
        val none get() = titles.isEmpty() && total > 0
    }

    private fun ownOf(v: VVault): Own? {
        if (!v.personal) return null
        val s = _state.value
        // as they lie here; an entry with a change that waits counts once, and only when both open
        val opened = HashMap<String, EntryData?>()
        for (i in s.items.values) if (i.vaultId == v.id && !i.purged && i.blob != null) opened[i.id] = session.openAsked(v, i.id, i.rev, i.blob)
        for (p in s.outbox) if (p.vaultId == v.id) {
            val d = session.openAsked(v, p.id, p.baseRev + 1, p.blob)
            opened[p.id] = if (p.id in opened && opened[p.id] == null) null else d
        }
        return Own(opened.size, opened.values.mapNotNull { it?.title }.sortedBy { it.lowercase() })
    }

    fun question(id: String): Question {
        val v = _state.value.vault(id) ?: return Question(null)
        return when (val c = checkOf(v)) {
            VaultCheck.KEY, VaultCheck.EARLIER -> Question(c, code = session.askedCode(v), denied = session.denied(v), own = ownOf(v))
            VaultCheck.MEMBERS -> Question(c, members = asks[id].orEmpty())
            null -> Question(null)
        }
    }

    /** The person's answer to exactly the [q] that was shown ([deny]: nobody made the key). False: something else is asked by now. */
    suspend fun answer(id: String, q: Question, deny: Boolean = false): Boolean {
        val done = mutex.withLock {
            val v = _state.value.vault(id) ?: return@withLock false
            when (q.check) {
                VaultCheck.KEY, VaultCheck.EARLIER -> (deny || ownOf(v).let { it == q.own && it?.none != true }) && session.confirm(v, q.code ?: return@withLock false, deny)
                VaultCheck.MEMBERS -> (checkOf(v) == VaultCheck.MEMBERS && asks[id] == q.members).also { same ->
                    if (same) {
                        q.members.forEach { session.compared(id, it.userId, it.publicKey) }
                        asks.remove(id)
                    }
                }
                null -> false
            }.also { rebuild() }
        }
        if (done && !deny) syncNow()
        return done
    }

    suspend fun renameVault(vaultId: String, name: String): VResult<VVault> {
        val v = _state.value.vault(vaultId) ?: return VResult.Failed("not_found", 0)
        val key = knownKey(v) ?: return notKnown(v)
        return applyVault(api.renameVault(vaultId, VaultCrypto.encryptName(key, vaultId, name.trim())))
    }

    suspend fun deleteVault(vaultId: String): VResult<Unit> {
        val r = api.deleteVault(vaultId)
        if (r is VResult.Ok) dropVault(vaultId)
        return r
    }

    private suspend fun dropVault(vaultId: String) = mutex.withLock {
        val s = _state.value
        setState(s.copy(vaults = s.vaults.filter { it.id != vaultId }, items = s.items.filterValues { it.vaultId != vaultId }, outbox = s.outbox.filter { it.vaultId != vaultId }))
        rebuild()
    }

    /** Everyone one could share with; `publicKey` once they set up Vault. */
    suspend fun people(): VResult<List<VPerson>> = api.people()

    /** Adds a person: the vault key sealed to their public key (compare the safety number first). */
    suspend fun addMember(vaultId: String, person: VPerson, role: String): VResult<VVault> {
        val v = _state.value.vault(vaultId) ?: return VResult.Failed("not_found", 0)
        val pk = person.publicKey ?: return VResult.Failed("no_account", 0)
        val key = knownKey(v) ?: return notKnown(v)
        val sealed = try {
            VaultCrypto.sealKey(key, VaultCrypto.unb64(pk))
        } catch (e: VaultCrypto.VaultCryptoException) {
            return VResult.Failed("invalid", 0)
        }
        // the person compared this number: a later key change uses this key only
        session.compared(vaultId, person.id, pk)
        return applyVault(api.addMember(vaultId, person.id, role, sealed))
    }

    suspend fun setRole(vaultId: String, userId: Int, role: String) = applyVault(api.setRole(vaultId, userId, role))

    /** Removes someone (or leaves, with one's own id); the vault then needs a new key — a manager's app does that. */
    suspend fun removeMember(vaultId: String, userId: Int): VResult<Unit> {
        val r = api.removeMember(vaultId, userId)
        if (r is VResult.Ok) {
            val v = r.value
            if (v == null || userId == myUserId()) dropVault(vaultId) else applyVault(VResult.Ok(v))
            syncNow()
        }
        return r.unit()
    }

    // ─── key change (README › Schlüsselwechsel) ─────────────────────

    private suspend fun runRekeys() {
        for (v in _state.value.vaults) {
            if (!v.canManage || v.personal) continue
            if (!v.needsRekey && v.pending == null) continue
            runCatching { mutex.withLock { rekey(v.id) } }.onFailure { Timber.w("Vault: key change failed (%s)", it.javaClass.simpleName) }
        }
    }

    /**
     * Gives a vault a new key: start (sealed to exactly the current members) → every entry encrypted again with it →
     * finish. Resumes an interrupted change (the new key is in `pending`). Runs with [mutex] held.
     */
    private suspend fun rekey(vaultId: String): Boolean {
        val keys = session.keys() ?: return false
        var v = _state.value.vault(vaultId) ?: return false
        if (v.personal) return false
        val newRev: Int
        val newKey: ByteArray
        if (v.pending != null) {
            // going on with a change: only with a key that a holder of the present one made, or that a person confirmed
            val w = session.mayGoOn(v) ?: return false
            newRev = w.rev
            newKey = w.key
        } else {
            val cur = session.writeKey(v)?.key ?: return false
            val people = (api.people() as? VResult.Ok)?.value ?: return false
            val pks = people.associate { it.id to it.publicKey }
            val me = myUserId() ?: return false
            // the new key goes only to members whose key a person here compared
            val ask = ArrayList<Member>()
            for (m in v.members) {
                if (m.userId == me) continue
                val pk = pks[m.userId] ?: return false
                val known = session.comparedKey(vaultId, m.userId)
                if (known != pk) ask += Member(m.userId, m.name, runCatching { VaultCrypto.safetyNumber(VaultCrypto.unb64(pk)) }.getOrNull() ?: return false, known != null, pk)
            }
            if (ask.isNotEmpty()) {
                asks[vaultId] = ask
                rebuild()
                return false
            }
            asks.remove(vaultId)
            newKey = VaultCrypto.newVaultKey()
            newRev = v.keyRev + 1
            val sealed = HashMap<Int, String>()
            for (m in v.members) sealed[m.userId] = VaultCrypto.sealNext(newKey, if (m.userId == me) keys.publicKey else VaultCrypto.unb64(pks.getValue(m.userId)!!), cur, vaultId, newRev)
            // remembered before it is sent: an interrupted change goes on with it
            if (!session.rememberTried(vaultId, newRev, newKey)) return false
            when (val r = api.rekeyStart(vaultId, newRev, sealed)) {
                is VResult.Ok -> {
                    setState(_state.value.let { s -> s.copy(vaults = s.vaults.map { if (it.id == vaultId) r.value else it }) })
                    v = _state.value.vault(vaultId)?.takeIf { it.pending?.keyRev == newRev } ?: return false
                    if (session.writeKey(v)?.key?.contentEquals(newKey) != true) return false
                }
                else -> {
                    if (r is VResult.Failed && r.http > 0) session.forget(vaultId, newRev, newKey)
                    return false
                }
            }
        }
        // every entry not yet on the new key, as the copy knows it (synced just before)
        for (round in 0 until 10) {
            val left = _state.value.items.values.filter { it.vaultId == vaultId && !it.purged && it.keyRev != newRev }
            if (left.isEmpty()) break
            if (!session.open) return false
            val oldKeys = session.sourcesOf(v)
            var batch = ArrayList<VaultJson.SaveItem>()
            var bytes = 0
            suspend fun send() {
                if (batch.isEmpty()) return
                val r = api.save(batch, deviceName)
                if (r is VResult.Ok) applyResults(batch, r.value, rekey = true)
                batch = ArrayList()
                bytes = 0
            }
            for (item in left) {
                val json = oldKeys[item.keyRev].orEmpty().firstNotNullOfOrNull { key ->
                    runCatching { VaultCrypto.decryptItemJson(key, vaultId, item.id, item.rev, item.blob ?: return@runCatching null) }.getOrNull()
                } ?: continue
                val blob = VaultCrypto.encryptItemJson(newKey, vaultId, item.id, item.rev + 1, json)
                val save = VaultJson.SaveItem(item.id, vaultId, blob, newRev, item.rev)
                if (batch.isNotEmpty() && (bytes + VaultJson.saveItemBytes(save) > BATCH_BYTES || batch.size >= BATCH_ITEMS)) send()
                batch += save
                bytes += VaultJson.saveItemBytes(save)
            }
            send()
            // conflicts brought newer versions: fetch and go again
            pull(null, _state.value.seq)
        }
        v = _state.value.vault(vaultId)?.takeIf { it.pending?.keyRev == newRev } ?: return false
        val name = nameOf(v, session.keysOf(v)[v.keyRev].orEmpty()) ?: return false
        return when (val r = api.rekeyFinish(vaultId, VaultCrypto.encryptName(newKey, vaultId, name))) {
            is VResult.Ok -> {
                setState(_state.value.let { s -> s.copy(vaults = s.vaults.map { if (it.id == vaultId) r.value else it }) })
                rebuild()
                true
            }
            else -> false
        }
    }

    // ─── Wi-Fi shares (plugin 1.4.0, README "WLAN-Freigaben") ──────

    /** The running shares of a Wi-Fi entry (online). */
    suspend fun wifiShares(entryId: String): VResult<VWifiShares> = when (val r = api.wifiShares(entryId)) {
        is VResult.Ok -> VResult.Ok(r.value.copy(shares = r.value.shares.filter { it.itemId == entryId }))
        else -> r
    }

    /**
     * Shows a Wi-Fi entry on the wall tablet or the portal's start page: this device decrypted the entry and sends a
     * copy of network name, security, password and hidden — nothing else. [duration]: 5m · 1h · 24h · forever, or
     * keep (renew the copy of a running share, same end).
     */
    suspend fun shareWifi(entryId: String, target: String, duration: String): VResult<VWifiShare> {
        if (!session.open) return VResult.Failed("locked", 0)
        val e = entry(entryId) ?: return VResult.Failed("not_found", 0)
        if (e.trashed) return VResult.Failed("conflict", 0)
        if (e.data.type != "wifi" || target !in VaultWifiQr.TARGETS || (duration !in VaultWifiQr.DURATIONS && duration != "keep")) return VResult.Failed("invalid", 0)
        val w = VaultWifiQr.of(e.data) ?: return VResult.Failed("invalid", 0)
        return api.shareWifi(entryId, target, duration, w)
    }

    suspend fun endWifiShare(id: String): VResult<Unit> = api.endWifiShare(id)

    // ─── emergency access (README › Notfallzugriff) ────────────────

    suspend fun emergency(): VResult<VEmergencyList> = api.emergency()

    /** Names [person] as trusted person: the user key sealed to them, released after [waitHours]. */
    suspend fun addTrusted(person: VPerson, waitHours: Int): VResult<VEmergency> {
        val keys = session.keys() ?: return VResult.Failed("locked", 0)
        val pk = person.publicKey ?: return VResult.Failed("no_account", 0)
        val sealed = try {
            VaultCrypto.sealForEmergency(keys, VaultCrypto.unb64(pk))
        } catch (e: VaultCrypto.VaultCryptoException) {
            return VResult.Failed("invalid", 0)
        }
        return api.putEmergency(person.id, waitHours, sealed)
    }

    suspend fun removeTrusted(id: String) = api.deleteEmergency(id)
    suspend fun emergencyStep(id: String, step: String) = api.emergencyStep(id, step)

    /** What a trusted person sees after the release: the grantor's vaults and entries, read-only. */
    data class EmergencyView(val grantorName: String, val vaults: List<VaultView>, val entries: List<Entry>)

    suspend fun openEmergency(id: String): VResult<EmergencyView> {
        val mine = session.keys() ?: return VResult.Failed("locked", 0)
        val access = when (val r = api.emergencyAccess(id)) {
            is VResult.Ok -> r.value
            else -> return r.notOk()
        }
        val grantor = try {
            withContext(Dispatchers.Default) { VaultCrypto.openEmergency(access.sealedKey, access.grantorPublicKey, access.grantorPrivateKeyEnc, mine) }
        } catch (e: VaultCrypto.VaultCryptoException) {
            return VResult.Failed("decrypt", 0)
        }
        try {
            val keysByVault = access.vaults.associate { v ->
                val m = HashMap<Int, ByteArray>()
                runCatching { m[v.keyRev] = VaultCrypto.openSealed(v.sealedKey, grantor.publicKey, grantor.secretKey) }
                v.pending?.sealedKey?.let { p -> runCatching { m[v.pending.keyRev] = VaultCrypto.openSealed(p, grantor.publicKey, grantor.secretKey) } }
                v.id to m
            }
            val views = access.vaults.mapNotNull { v ->
                val k = keysByVault[v.id]?.get(v.keyRev) ?: return@mapNotNull null
                VaultView(v, runCatching { VaultCrypto.decryptName(k, v.id, v.nameEnc) }.getOrDefault("…"))
            }
            val entries = ArrayList<Entry>()
            var since = 0L
            var guard = 0
            while (guard++ < 100) {
                val page = when (val r = api.emergencyItems(id, since)) {
                    is VResult.Ok -> r.value
                    else -> return r.notOk()
                }
                for (i in page.items) {
                    val k = keysByVault[i.vaultId]?.get(i.keyRev) ?: continue
                    val data = runCatching { EntryData.fromJson(VaultCrypto.decryptItemJson(k, i.vaultId, i.id, i.rev, i.blob ?: return@runCatching null)) }.getOrNull() ?: continue
                    entries += Entry(i.id, i.vaultId, i.rev, i.trashed, i.trashedAt, i.updatedAt, i.updatedBy, i.device, data)
                }
                if (!page.more) break
                since = page.next
            }
            keysByVault.values.forEach { m -> m.values.forEach { it.fill(0) } }
            return VResult.Ok(EmergencyView(access.grantorName, views, entries.sortedBy { it.data.title.lowercase() }))
        } finally {
            grantor.wipe()
        }
    }

    companion object {
        /** A change of a vault has to wait: a person looks at its new key first ([question]). */
        const val KEY_CHECK = "key_check"
        /** … and while the record of the known keys cannot be read ([Save.OnHold]). */
        const val ON_HOLD = "on_hold"
        /** [recoveryOpen]: shown, nothing sent: the old ones hold. */
        const val RECOVERY_OPEN = "open"
        /** … sent without an answer: whether the new ones hold is open. */
        const val RECOVERY_SENT = "sent"
        /** … and the server does not have it as of now, or refused it. */
        const val RECOVERY_NOT = "not"
        /** … and it arrived after all, after something else was said. */
        const val RECOVERY_NOW = "now"
        /** … and the server has an earlier one of several sent: which recovery key that is, is open. */
        const val RECOVERY_UNSURE = "unsure"
        const val NO_ACCOUNT = "no_account"
        private val NOT_THERE = VResult.Failed(NO_ACCOUNT, 0)

        /** An app request is ≤ 64 KB: batches stay well below. */
        private const val BATCH_BYTES = 48_000
        private const val BATCH_ITEMS = 100
    }
}
