package com.gatecontrol.android.vault

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The unlocked state: the account keys and the vault keys, in memory only. Locks itself when the app has been in the
 * background longer than the chosen time (default 5 minutes; "immediately" locks on leaving) and on [lock]. Locking
 * zeroes every key.
 */
@Singleton
class VaultSession @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val lockTask = Runnable { lock() }

    @Volatile private var keys: VaultCrypto.Keys? = null
    /** Sealed key → key (null: not ours); opened once per unlock. */
    private val opened = HashMap<String, ByteArray?>()

    /** While unlocked: the keys this app knows. */
    private var trust = VaultTrust()
    /** The record of the known keys is there, but not readable now: nothing is learned or written until it is. */
    private var hold = false
    private val dir = File(context.filesDir, "vault")

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    /** Minutes in the background before locking; 0 = when leaving the app. */
    var autoLockMinutes: Int
        get() = prefs.getInt(KEY_AUTO_LOCK, DEFAULT_AUTO_LOCK)
        set(v) = prefs.edit { putInt(KEY_AUTO_LOCK, v.coerceIn(0, 24 * 60)) }

    /** Seconds before a copied secret leaves the clipboard. */
    val clipboardSeconds: Int get() = prefs.getInt(KEY_CLIPBOARD, 30)

    private var observing = false

    /** Starts watching the app's foreground state (once, from the main thread). */
    fun watchLifecycle() {
        if (observing) return
        observing = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = handler.removeCallbacks(lockTask)

            override fun onStop(owner: LifecycleOwner) {
                if (keys == null) return
                val minutes = autoLockMinutes
                if (minutes <= 0) lock() else handler.postDelayed(lockTask, minutes * 60_000L)
            }
        })
    }

    /**
     * Keeps a copy of [k]: what the caller does with theirs (overwriting it) does not touch the keys here. [s]: the copy on this
     * device, for the record of the known keys → the copy as it goes on ([settled]).
     */
    @Synchronized
    fun open(k: VaultCrypto.Keys, s: VaultState = VaultState()): VaultState {
        val own = VaultCrypto.Keys(k.userKey.copyOf(), k.publicKey, k.secretKey.copyOf())
        wipe()
        keys = own
        val now = settled(load(own, s))
        _unlocked.value = true
        return now
    }

    /** The account keys, a copy of one's own: locking overwrites the keys here, never those somebody is working with. */
    @Synchronized
    fun keys(): VaultCrypto.Keys? = keys?.let { VaultCrypto.Keys(it.userKey.copyOf(), it.publicKey, it.secretKey.copyOf()) }

    val open: Boolean get() = keys != null

    @Synchronized
    fun lock() {
        handler.removeCallbacks(lockTask)
        wipe()
        _unlocked.value = false
    }

    private fun wipe() {
        keys?.wipe()
        keys = null
        opened.values.forEach { it?.fill(0) }
        opened.clear()
        trust.wipe()
        trust = VaultTrust()
        hold = false
    }

    private fun unseal(sealed: String?): ByteArray? {
        val k = keys ?: return null
        if (sealed.isNullOrEmpty()) return null
        return opened.getOrPut(sealed) { runCatching { VaultCrypto.openSealed(sealed, k.publicKey, k.secretKey) }.getOrNull()?.takeIf(VaultCrypto::usable) }
    }

    // ── known keys ──
    //
    // Everything is readable with whatever key opens it. Written is only with a key this app knows: made here, there when the
    // vault came to this device, handed on by a holder of the key before ([VaultCrypto.follows]), or confirmed by a person
    // ([confirm]). The personal vault keeps the key and the kind it has.

    private fun file(k: VaultCrypto.Keys) = File(dir, VaultTrust.fileName(k.publicKey))

    private fun load(k: VaultCrypto.Keys, s: VaultState): VaultState {
        val f = file(k)
        val text = try {
            if (f.exists()) f.readText() else null
        } catch (e: IOException) {
            Timber.w("Vault: known keys not readable now (%s), reading only", e.javaClass.simpleName)
            hold = true
            return s
        }
        VaultTrust.open(text.orEmpty(), k.userKey)?.let {
            trust = it
            return s.noted()
        }
        // damaged, or gone although there was one: nothing is taken for known, a person is asked
        val lost = text != null || s.hadKeys
        if (lost) Timber.w("Vault: known keys damaged or gone, asked again")
        if (lost) s.vaults.forEach { learn(it, doubt = true) } else s.before.orEmpty().forEach { learn(it, s.items.values) }
        save()
        return s.noted()
    }

    /** The record of the known keys could not be read at the unlock: nothing can be written until it is ([again]). */
    val onHold: Boolean @Synchronized get() = keys != null && hold

    /** Tries to read the record once more → the copy as it goes on. */
    @Synchronized
    fun again(s: VaultState): VaultState {
        val k = keys ?: return s
        if (!hold) return s
        hold = false
        return settled(load(k, s))
    }

    private fun VaultState.noted() = if (hadKeys && before == null) this else copy(hadKeys = true, before = null)

    /** Written at once: before anything is encrypted with a new key. False: it could not be. */
    private fun save(): Boolean {
        val k = keys ?: return false
        if (hold) return false
        return try {
            dir.mkdirs()
            val tmp = File(dir, file(k).name + ".tmp")
            FileOutputStream(tmp).use {
                it.write(trust.seal(k.userKey).toByteArray())
                it.fd.sync()
            }
            if (!tmp.renameTo(file(k))) throw IOException("rename")
            true
        } catch (e: IOException) {
            Timber.w("Vault: known keys not written (%s)", e.javaClass.simpleName)
            false
        }
    }

    /**
     * A vault this app sees for the first time: its key of now is remembered, to write with unless the entries here say
     * otherwise (none of them opens with it) or [doubt]. True: something was added.
     */
    private fun learn(v: VVault, items: Collection<VItem> = emptyList(), doubt: Boolean = false): Boolean {
        if (hold || trust.knows(v.id)) return false
        val key = unseal(v.sealedKey) ?: return false
        val mine = items.filter { it.vaultId == v.id && it.blob != null }
        val fits = mine.isEmpty() || mine.any { i -> runCatching { VaultCrypto.decryptItemJson(key, v.id, i.id, i.rev, i.blob!!) }.isSuccess }
        trust.add(v.id, v.keyRev, key, if (fits && !doubt) VaultTrust.WRITE else VaultTrust.READ)
        if (fits && !doubt) trust.setTop(v.id, key)
        if (v.personal && trust.personal == null) {
            trust.personal = v.id
            trust.me = v.ownerId.takeIf { it > 0 }
        }
        return true
    }

    /** A key handed on by a holder of the one that counts ([VaultTrust.top]) is remembered; one that only follows an earlier one is not. */
    private fun proven(id: String, rev: Int, sealed: String?): Boolean {
        val key = unseal(sealed) ?: return false
        if (trust.keysOf(id).any { it.rev == rev && VaultTrust.same(it.key, key) }) return false
        return followsTop(id, rev, sealed, key) && trust.add(id, rev, key)
    }

    private fun followsTop(id: String, rev: Int, sealed: String?, key: ByteArray): Boolean {
        val k = keys ?: return false
        val top = trust.top(id)?.takeIf { it.writes && it.rev == rev - 1 } ?: return false
        return sealed != null && VaultCrypto.follows(sealed, key, k.publicKey, top.key, id, rev)
    }

    /** The key the server names as the vault's now becomes the one that counts: the first one, or one that came after that. */
    private fun advance(v: VVault): Boolean {
        val cur = unseal(v.sealedKey) ?: return false
        if (!trust.usable(v.id, v.keyRev, cur)) return false
        // (one that no longer counts, or is not known any more: the key of now takes its place)
        val top = trust.top(v.id)?.takeIf { it.writes }
        if (top != null) {
            if (VaultTrust.same(top.key, cur) || v.keyRev <= top.rev) return false
            if (!followsTop(v.id, v.keyRev, v.sealedKey, cur) && !trust.confirmed(v.id, v.keyRev, cur)) return false
        }
        trust.setTop(v.id, cur)
        return true
    }

    /** The copy with every vault as this app knows it; new vaults and keys that follow a known one are remembered. */
    @Synchronized
    fun settled(s: VaultState): VaultState {
        if (keys == null || hold) return s
        var dirty = false
        // the personal vault first: another one that calls itself personal is then a shared one
        for (v in s.vaults) if (v.personal && trust.personal == null && !trust.knows(v.id)) dirty = learn(v, s.items.values) || dirty
        val vaults = s.vaults.map { v ->
            if (v.id == trust.personal) {
                val rev = trust.latest(v.id)?.rev ?: v.keyRev
                if (trust.me == null && v.ownerId > 0) {
                    trust.me = v.ownerId
                    dirty = true
                }
                val me = trust.me ?: v.ownerId
                v.copy(kind = "personal", role = "manage", ownerId = me, keyRev = rev, pending = null, needsRekey = false, members = v.members.filter { it.userId == me })
            } else {
                val x = if (v.personal) v.copy(kind = "shared") else v
                dirty = learn(x, s.items.values) || dirty
                dirty = trust.name(x.id, listOfNotNull(unseal(x.sealedKey), unseal(x.pending?.sealedKey))) || dirty
                dirty = proven(x.id, x.keyRev, x.sealedKey) || dirty
                dirty = advance(x) || dirty
                x.pending?.let { p -> dirty = proven(x.id, p.keyRev, p.sealedKey) || dirty }
                x
            }
        }
        if (dirty) save()
        return s.copy(vaults = vaults).noted()
    }

    class Key(val rev: Int, val key: ByteArray)

    /** The keys to read with, by generation: those remembered first, and what the server hands out now. Copies. */
    @Synchronized
    fun keysOf(vault: VVault): Map<Int, List<ByteArray>> {
        if (keys == null) return emptyMap()
        val m = LinkedHashMap<Int, ArrayList<ByteArray>>()
        fun put(rev: Int, key: ByteArray?) {
            val l = m.getOrPut(rev) { ArrayList() }
            if (key != null && l.none { VaultTrust.same(it, key) }) l += key.copyOf()
        }
        trust.keysOf(vault.id).asReversed().forEach { put(it.rev, it.key) }
        // the personal vault has the one key its owner made: nothing else is ever used for it
        if (vault.personal && m.isNotEmpty()) return m
        put(vault.keyRev, unseal(vault.sealedKey))
        vault.pending?.let { put(it.keyRev, unseal(it.sealedKey)) }
        return m.filterValues { it.isNotEmpty() }
    }

    /** Of [keysOf] those whose entries may be encrypted anew with another key. */
    @Synchronized
    fun sourcesOf(vault: VVault): Map<Int, List<ByteArray>> =
        keysOf(vault).mapValues { (rev, l) -> l.filter { trust.source(vault.id, rev, it) } }

    /** The server names a key of the vault again that counted before the one that counts here. */
    private fun earlier(v: VVault): ByteArray? {
        if (v.personal) return null
        val cur = unseal(v.sealedKey) ?: return null
        val top = trust.top(v.id) ?: return null
        return cur.takeIf { !VaultTrust.same(it, top.key) && trust.source(v.id, v.keyRev, it) }
    }

    private fun asked(v: VVault): ByteArray? = earlier(v) ?: unseal(if (v.pending != null) v.pending.sealedKey else v.sealedKey)

    /** The key a save must use now; null while this app does not know it (a person is asked: [check]). */
    @Synchronized
    fun writeKey(v: VVault): Key? {
        if (keys == null || hold) return null
        if (v.personal) return trust.latest(v.id)?.let { Key(it.rev, it.key.copyOf()) }
        if (earlier(v) != null) return null
        val key = asked(v) ?: return null
        val rev = v.wantedKeyRev
        if (!trust.usable(v.id, rev, key)) return null
        val ok = if (v.pending != null) trust.confirmed(v.id, rev, key) || followsTop(v.id, rev, v.pending.sealedKey, key) else trust.top(v.id)?.let { VaultTrust.same(it.key, key) } == true
        return if (ok) Key(rev, key.copyOf()) else null
    }

    /** The newest key known here: what waits is encrypted with it until [writeKey] is known. */
    @Synchronized
    fun latestKey(v: VVault): Key? = ((if (v.personal) null else trust.top(v.id)?.takeIf { it.writes }) ?: trust.latest(v.id))?.let { Key(it.rev, it.key.copyOf()) }

    /** The vault has a key a person has to look at: one this app cannot place, or an earlier one. */
    @Synchronized
    fun check(v: VVault): VaultCheck? = when {
        keys == null || hold || asked(v) == null -> null
        earlier(v) != null -> VaultCheck.EARLIER
        writeKey(v) == null -> VaultCheck.KEY
        else -> null
    }

    @Synchronized
    fun denied(v: VVault): Boolean = check(v) != null && asked(v)?.let { trust.isDenied(v.id, it) } == true

    /** Which key is asked about ([confirm]); nothing of the key itself. */
    @Synchronized
    fun askedCode(v: VVault): String? = if (check(v) != null) asked(v)?.let(VaultTrust::codeOf) else null

    /** An entry as the key asked about ([askedCode]), and no other one, opens it; null when it does not. */
    @Synchronized
    fun openAsked(v: VVault, id: String, rev: Int, blob: String): EntryData? =
        asked(v)?.let { key -> runCatching { EntryData.fromJson(VaultCrypto.decryptItemJson(key, v.id, id, rev, blob)) }.getOrNull() }

    /** A person said who made the key that was shown as [code] — or, [deny], that nobody did. False: it is another one by now. */
    @Synchronized
    fun confirm(v: VVault, code: String, deny: Boolean = false): Boolean {
        if (askedCode(v) != code) return false
        val key = asked(v) ?: return false
        val back = earlier(v) != null
        when {
            deny -> trust.deny(v.id, key)
            else -> trust.confirm(v.id, if (back) v.keyRev else v.wantedKeyRev, key)
        }
        // (a change under way: its key counts once it is through)
        if (!deny && (back || v.pending == null)) trust.setTop(v.id, key)
        return save()
    }

    /** May the change to the new key of [v] go on here: it follows the present one, or a person confirmed it. */
    @Synchronized
    fun mayGoOn(v: VVault): Key? {
        val k = keys ?: return null
        val p = v.pending ?: return null
        val cur = unseal(v.sealedKey) ?: return null
        val w = writeKey(v) ?: return null
        if (!trust.source(v.id, v.keyRev, cur)) return null
        return w.takeIf { trust.confirmed(v.id, w.rev, w.key) || VaultCrypto.follows(p.sealedKey.orEmpty(), w.key, k.publicKey, cur, v.id, w.rev) }
    }

    /** Remembers a key made here, before it is sent; false when that is not possible now. */
    @Synchronized
    fun remember(vaultId: String, rev: Int, key: ByteArray, personalOf: Int? = null): Boolean {
        if (keys == null || hold || !VaultCrypto.usable(key)) return false
        trust.add(vaultId, rev, key)
        if (personalOf != null) {
            trust.personal = vaultId
            trust.me = personalOf.takeIf { it > 0 }
        }
        return save()
    }

    /** … for a change of an existing vault: the server may never answer. */
    @Synchronized
    fun rememberTried(vaultId: String, rev: Int, key: ByteArray): Boolean {
        if (keys == null || hold || !VaultCrypto.usable(key)) return false
        trust.tryKey(vaultId, rev, key)
        return save()
    }

    /** … and the server refused it. */
    @Synchronized
    fun forget(vaultId: String, rev: Int, key: ByteArray) {
        if (keys == null) return
        trust.remove(vaultId, rev, key)
        save()
    }

    /** The public key of a member a person here compared for this vault. */
    @Synchronized
    fun comparedKey(vaultId: String, userId: Int): String? = trust.personOf(vaultId, userId)

    @Synchronized
    fun compared(vaultId: String, userId: Int, publicKey: String) {
        if (keys == null) return
        trust.setPerson(vaultId, userId, publicKey)
        save()
    }

    /** The account was deleted: the record goes as well. */
    @Synchronized
    fun dropRecord() {
        keys?.let { file(it).delete() }
    }

    companion object {
        private const val KEY_AUTO_LOCK = "auto_lock_minutes"
        private const val KEY_CLIPBOARD = "clipboard_seconds"
        const val DEFAULT_AUTO_LOCK = 5
        val AUTO_LOCK_CHOICES = listOf(0, 1, 5, 15, 60)
    }
}
