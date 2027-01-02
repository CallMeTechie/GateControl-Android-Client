package com.gatecontrol.android.drive.vault

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.gatecontrol.android.drive.DNode
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveJson
import com.gatecontrol.android.drive.DriveLogic
import com.gatecontrol.android.drive.DriveOfflineStore
import com.gatecontrol.android.drive.DFolder
import com.gatecontrol.android.drive.notOk
import com.gatecontrol.android.drive.vault.DriveVaultCrypto.DriveVaultException
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import com.gatecontrol.android.vault.VaultCheck
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The vault folders of Drive 1.9 on this phone: the vault keys (TK) — only in memory, unwrapped with the device key
 * ([DriveVaultDeviceKey]) or the recovery key —, the device's approval, and every encrypted step: names, uploads
 * (streamed in 1 MiB chunks into a ciphertext file, then the usual upload), downloads (decrypted into the app cache,
 * [wipeOpened] removes them after use). A `409 stale_key` loads the keys again and tries once more.
 */
@Singleton
class DriveVaultSession @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: DriveApi,
    private val deviceKey: DriveVaultDeviceKey,
    private val vaultNames: DriveVaultNames,
    /** "Tresor-Dateien offline": the ciphertext copies and what unlocking needs without a connection (wrapped keys). */
    private val offline: DriveOfflineStore,
    /** "Nur auf diesem Gerät" (Drive 1.32): the folders kept only here and their own keys LK. */
    private val local: DriveVaultLocalStore,
) {
    /** vault id → key version → TK. Never written anywhere. */
    private val keys = VaultKeyRing<String>()
    /** vault id → its current key version (from the server). */
    private val current = ConcurrentHashMap<String, Int>()
    /** nameCipher → name, for the names already decrypted. */
    private val names = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 2_000
    }

    /** Which keys of the vaults this phone knows: only with those anything new is encrypted. */
    internal var known = AesGcmCipher { AesGcmCipher.keystoreKey(KNOWN_ALIAS) }.let { c ->
        KnownVaultKeys(File(File(context.noBackupFilesDir, "drive-vault"), "known.bin"), DriveVaultCrypto.PREFIX_DRIVE, c::encrypt, c::decrypt)
    }

    /** vault id → key version → the wrap this device's key came in, as the server named them last, and when that was. */
    private val wraps = ConcurrentHashMap<String, Map<Int, String>>()
    private val askedAt = ConcurrentHashMap<String, Long>()
    internal var clock: () -> Long = android.os.SystemClock::elapsedRealtime

    init {
        // decrypted copies of an earlier version of the app (before Drive 1.22 there were some) and ciphertexts go
        runCatching { openDir().deleteRecursively() }
        runCatching { upDir().deleteRecursively() }
        wipeViewed()
        DriveVaultShares.clear()
    }

    fun deviceId(): String = deviceKey.deviceId()

    fun safetyNumber(): String = deviceKey.safetyNumber()

    fun deviceName(): String = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifEmpty { "Android" }

    private fun deviceBody() = DriveJson.deviceBody(DriveVaultCrypto.b64u(deviceKey.publicKey()), deviceName(), PLATFORM)

    fun unlocked(vaultId: String): Boolean = keys.has(vaultId)

    fun keyVersion(vaultId: String): Int? = current[vaultId] ?: keys.newest(vaultId)

    /** [tk] wrapped for this device; opened again and compared, as far as the device key can be used just now. */
    private fun wrapForMe(tk: ByteArray, mine: ByteArray, vaultId: String, v: Int): String {
        val wrap = DriveVaultCrypto.wrapKey(tk, mine, vaultId, v)
        // (it may want the person's confirmation once more: then the wrap goes as it is, made from our own copy)
        val pair = runCatching { deviceKey.keyPair() }.getOrNull()?.takeIf { it.publicKey.contentEquals(mine) } ?: return wrap
        try {
            DriveVaultCrypto.checkWrap(wrap, tk, pair, vaultId, v)
        } finally {
            pair.wipe()
        }
        return wrap
    }

    private fun tk(vaultId: String, version: Int): ByteArray? = keys.get(vaultId, version)

    // ─── which key may be written with ──────────────────────────────

    /** A key of the vault to encrypt with, and the wrap it came in (null: not known yet). */
    class WriteKey internal constructor(val version: Int, val tk: ByteArray, internal val wrap: String? = null)

    /** The vault's present key, when this phone knows it; else why not: `locked`, [CODE_KEY_CHECK], [CODE_KEY_HOLD]. */
    fun writeKey(vaultId: String): DResult<WriteKey> {
        val v = keyVersion(vaultId) ?: return DResult.Failed(CODE_LOCKED, 0)
        // (read before the key: keys that come in meanwhile never stand beside a key of before)
        val wrap = wraps[vaultId]?.get(v)
        val tk = tk(vaultId, v) ?: return DResult.Failed(CODE_LOCKED, 0)
        return when {
            known.writable(vaultId, v, tk) -> DResult.Ok(WriteKey(v, tk, wrap))
            known.onHold -> DResult.Failed(CODE_KEY_HOLD, 0)
            // opened without a connection, its keys never seen from the server
            !known.learned(vaultId) -> DResult.Offline
            else -> DResult.Failed(CODE_KEY_CHECK, 0)
        }
    }

    /** What a person has to look at first ([confirmKey]); null: nothing, or it is locked. */
    fun keyQuestion(vaultId: String): VaultKeyQuestion? {
        val v = keyVersion(vaultId) ?: return null
        val tk = tk(vaultId, v) ?: return null
        val check = known.check(vaultId, v, tk) ?: return null
        return VaultKeyQuestion(check, known.code(v, tk), known.denied(vaultId, v, tk))
    }

    /** The person's answer to exactly the key that was shown; false: it is another one by now. */
    fun confirmKey(vaultId: String, code: String, deny: Boolean = false): Boolean {
        val v = keyVersion(vaultId) ?: return false
        return known.confirm(vaultId, v, tk(vaultId, v) ?: return false, code, deny).also { _keysSeen.update { it + 1 } }
    }

    private val _keysSeen = MutableStateFlow(0)
    /** Counts up whenever [keyQuestion] may answer differently. */
    val keysSeen: StateFlow<Int> = _keysSeen.asStateFlow()

    private fun learn(vaultId: String, l: List<DVaultWrap>) {
        wraps[vaultId] = l.associate { it.keyVersion to it.wrap }
        askedAt[vaultId] = clock()
        val now = current[vaultId] ?: return
        val open = l.mapNotNull { w -> tk(vaultId, w.keyVersion)?.let { KnownVaultKeys.Opened(w.keyVersion, w.wrap, it) } }
        known.opened(vaultId, open, now, deviceKey.publicKey())
        open.forEach { it.tk.fill(0) }
        _keysSeen.update { it + 1 }
    }

    /**
     * The server compares only the version of a key, and another key can have the same one: before something is written, and
     * before a file that took its time is made one of the vault, the keys are asked for again (not more often than [KEYS_MS]).
     */
    private suspend fun keysNow(vaultId: String): DResult<Unit> {
        if (!unlocked(vaultId) || known.learned(vaultId) && askedAt[vaultId]?.let { clock() - it < KEYS_MS } == true) return DResult.Ok(Unit)
        val r = api.vaultKeys(vaultId, deviceId())
        if (r !is DResult.Ok) return r.notOk()
        val same = r.value.state == "approved" && r.value.keyVersion.let { it == null || it == current[vaultId] } && r.value.keys.associate { it.keyVersion to it.wrap } == wraps[vaultId]
        // (other keys count as asked for only once they are here: [learn])
        if (same && known.learned(vaultId)) {
            askedAt[vaultId] = clock()
            return DResult.Ok(Unit)
        }
        val again = reload(vaultId)
        return if (again is DResult.Ok && again.value == Access.Open) DResult.Ok(Unit) else if (again is DResult.Ok) DResult.Failed(CODE_LOCKED, 0) else again.notOk()
    }

    /** The keys of [vaultId] as the server names them now ([keysNow]), before something is written. */
    suspend fun ready(vaultId: String): DResult<Unit> = keysNow(vaultId)

    /**
     * Is [k] still the vault's key? Asked right before a file encrypted with it becomes one of the vault. What the server names is
     * compared with the wrap [k] itself came in, so it is told also when the vault locked meanwhile or has other keys by now.
     */
    suspend fun stillCurrent(vaultId: String, k: WriteKey): DResult<Unit> {
        fun same(version: Int?, wrap: String?) = (version ?: k.version) == k.version && wrap != null && wrap == k.wrap
        if (askedAt[vaultId]?.let { clock() - it < KEYS_MS } == true && same(current[vaultId], wraps[vaultId]?.get(k.version))) return DResult.Ok(Unit)
        val r = api.vaultKeys(vaultId, deviceId())
        if (r !is DResult.Ok) return r.notOk()
        if (r.value.state == "approved" && same(r.value.keyVersion, r.value.keys.firstOrNull { it.keyVersion == k.version }?.wrap)) return DResult.Ok(Unit)
        val changed = DResult.Failed(CODE_KEY_CHANGED, 0)
        if (!unlocked(vaultId)) return changed
        // (the same key can come in another wrap)
        reload(vaultId).let { if (it !is DResult.Ok) return it.notOk() }
        val key = writeKey(vaultId)
        if (key !is DResult.Ok) return key.notOk()
        return if (key.value.version == k.version && key.value.tk.contentEquals(k.tk)) DResult.Ok(Unit) else changed
    }

    /** Vaults that locked since they were open (or while they were being opened): only the person opens them again ([allow]). */
    private val shut = ConcurrentHashMap.newKeySet<String>()

    /** Counts the locks: what was begun before one puts no key back after it. */
    private val lockCount = java.util.concurrent.atomic.AtomicInteger()

    /** What the person allowed, and after how many locks: one that comes before it is open counts as well. */
    private val allowedAt = ConcurrentHashMap<String, Int>()

    /** [vaultId] locked and waits for the person: no refresh, event or retry opens it. */
    fun isShut(vaultId: String): Boolean = vaultId in shut || allowedAt[vaultId]?.let { it != lockCount.get() } == true

    /** The person wants [vaultId] open again. */
    fun allow(vaultId: String) {
        allowedAt[vaultId] = lockCount.get()
        shut.remove(vaultId)
    }

    private val _locks = MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The vaults were locked ([lock]): an open vault page closes its content and asks again. */
    val locks: SharedFlow<Unit> = _locks.asSharedFlow()

    /** Some vault's keys are in memory. */
    fun anyUnlocked(): Boolean = keys.any()

    /**
     * Locks every vault (Drive 1.11: after a while without use, when the app goes to the background, or by hand): the
     * keys in memory are overwritten and forgotten, the decrypted names forgotten; what was handed to another app
     * ([DriveVaultShares]) and the ciphertexts of the viewer go. An open viewer closes on [locks] (it drops its plaintext).
     */
    fun lock() {
        shut += keys.ids()
        lockCount.incrementAndGet()
        keys.clear()
        synchronized(names) { names.clear() }
        // the folders kept only here lock with their vault
        local.lockKeys()
        DriveVaultShares.clear()
        wipeOpened()
        _locks.tryEmit(Unit)
    }

    /** Whether this device is approved for [vault] (the vault's own list; opening still asks for the confirmation). */
    fun approved(vault: DVault): Boolean {
        val me = runCatching { deviceId() }.getOrNull() ?: return false
        return vault.myDevices.any { it.deviceId == me && it.state == "approved" }
    }

    /** The vault's name for the menu: decrypted while it is open, else the one this phone remembers. */
    fun label(vault: DVault): String? = nameOf(vault) ?: vaultNames.get(vault.id)

    /** Only these vaults are still there (the remembered names of others go). */
    fun keepNames(vaultIds: Set<String>) = vaultNames.keep(vaultIds)

    /**
     * The device key under the protection the setting wants (Drive 1.11: behind the confirmation; the switch
     * "Mit Fingerabdruck öffnen"). Called right after the person confirmed; failure leaves the key as it was.
     */
    suspend fun protectDeviceKey(withAuth: Boolean): Boolean = withContext(Dispatchers.IO) {
        runCatching { deviceKey.protect(withAuth) }
            .onFailure { Timber.w("Drive vault: device key not moved (%s)", it.javaClass.simpleName) }
            .isSuccess
    }

    private fun keep(vaultId: String, version: Int, tk: ByteArray) {
        keys.put(vaultId, version, tk)
    }

    /** Keeps [tk] when nothing locked since [at] — what was begun before a lock puts no key back after it. */
    private fun keepSince(at: Int, vaultId: String, v: Int, tk: ByteArray) {
        if (lockCount.get() != at) return
        keep(vaultId, v, tk)
        if (lockCount.get() != at) keys.remove(vaultId)
    }

    // ─── approval and keys ──────────────────────────────────────────

    /** Where this device stands with a vault. */
    sealed class Access {
        /** The keys are in memory. */
        data object Open : Access()
        /** Not asked yet (or the request was declined / the device removed). */
        data class Unknown(val revoked: Boolean) : Access()
        /** Asked: an approved device compares [safetyNumber] and approves. */
        data class Pending(val safetyNumber: String) : Access()
    }

    /**
     * Fetches this device's keys of [vaultId] (`GET keys`) and unwraps them. Ok(Open) when they are there, else what
     * the device must do. [vault] gives the current key version.
     */
    suspend fun open(vault: DVault): DResult<Access> = withContext(Dispatchers.IO) {
        if (isShut(vault.id)) return@withContext DResult.Failed(CODE_LOCKED, 0)
        val at = lockCount.get()
        val r = openNow(vault)
        if (lockCount.get() == at) return@withContext r
        // it locked meanwhile: it stays locked
        shut += vault.id
        keys.remove(vault.id)
        local.lockKeys()
        DResult.Failed(CODE_LOCKED, 0)
    }

    private suspend fun openNow(vault: DVault): DResult<Access> = withContext(Dispatchers.IO) {
        current[vault.id] = vault.keyVersion
        if (keys.has(vault.id, vault.keyVersion)) return@withContext DResult.Ok(Access.Open)
        val did = deviceId()
        when (val r = api.vaultKeys(vault.id, did)) {
            is DResult.Ok -> {
                val k = r.value
                r.value.keyVersion?.let { current[vault.id] = it }
                // the folders kept only here lock while this device is not one of the vault (never deleted on their own)
                runCatching { local.setRevoked(vault.id, k.state == "revoked") }
                if (k.state != "approved") {
                    // no longer approved (or never): what this phone keeps of the vault offline goes
                    offline.vaultRevoked(vault.id)
                    return@withContext DResult.Ok(if (k.state == "pending") Access.Pending(safetyNumber()) else Access.Unknown(revoked = k.state == "revoked"))
                }
                // the wrapped keys (never the keys themselves) for opening without a connection, while files are offline
                offline.keepVaultKeys(vault, did, k.keys)
                try {
                    unwrapAll(vault.id, k.keys)
                } catch (e: DriveVaultDeviceKey.AuthRequired) {
                    // the device key waits for the person's confirmation (Drive 1.11)
                    return@withContext DResult.Failed(CODE_AUTH, 0)
                } catch (e: DriveVaultDeviceKey.NoScreenLock) {
                    return@withContext DResult.Failed(CODE_NO_LOCK, 0)
                } catch (e: DriveVaultDeviceKey.Unavailable) {
                    return@withContext DResult.Failed("decrypt", 0)
                }
                learn(vault.id, k.keys)
                if (unlocked(vault.id)) DResult.Ok(Access.Open) else DResult.Failed("decrypt", 0)
            }
            is DResult.Failed -> {
                // the device or the vault unknown, or the vault no longer mine: nothing of it stays offline
                if (r.code == "not_found" || r.http == 404 || com.gatecontrol.android.network.ServerAnswers.refused(r.http, r.code)) offline.vaultRevoked(vault.id)
                if (r.code == "not_found") DResult.Ok(Access.Unknown(revoked = false)) else r
            }
            DResult.Offline -> openOffline(vault.id)
            else -> r.notOk()
        }
    }

    /**
     * No connection: the vault opens with the wrapped keys this phone kept for its offline files (sealed to the device
     * key, which only the Keystore opens — after the person's confirmation like always). Offline without them.
     */
    private fun openOffline(vaultId: String): DResult<Access> {
        val e = offline.vaultEntry(vaultId, runCatching { deviceKey.storedDeviceId() }.getOrNull()) ?: return DResult.Offline
        try {
            unwrapAll(vaultId, e.keys)
        } catch (x: DriveVaultDeviceKey.AuthRequired) {
            return DResult.Failed(CODE_AUTH, 0)
        } catch (x: DriveVaultDeviceKey.NoScreenLock) {
            return DResult.Failed(CODE_NO_LOCK, 0)
        } catch (x: DriveVaultDeviceKey.Unavailable) {
            return DResult.Failed("decrypt", 0)
        }
        current.putIfAbsent(vaultId, e.vault.keyVersion)
        return if (unlocked(vaultId)) DResult.Ok(Access.Open) else DResult.Failed("decrypt", 0)
    }

    /** The vault as this phone kept it for its offline files (no connection); null when there is nothing usable. */
    fun offlineVault(vaultId: String): DVault? = offline.vaultEntry(vaultId, runCatching { deviceKey.storedDeviceId() }.getOrNull())?.vault

    /** The listing of [folderId] as last seen (no connection), for a vault with offline files. */
    fun offlineFolder(vaultId: String, folderId: Long): DFolder? =
        offline.vaultEntry(vaultId, runCatching { deviceKey.storedDeviceId() }.getOrNull())?.folders?.get(folderId)

    /** The name of the folder [folderId] of the vault as last seen, decrypted with the keys in memory (no connection). */
    fun offlineFolderName(vaultId: String, folderId: Long): String? {
        val e = offline.vaultEntry(vaultId, runCatching { deviceKey.storedDeviceId() }.getOrNull()) ?: return null
        val cipher = DriveVaultOfflineLogic.folderCipher(e, folderId) ?: return null
        return nameOfCipher(vaultId, cipher)
    }

    /** A listing of the vault as shown: kept for opening it without a connection while files of it are offline. */
    fun keepListing(vaultId: String, folder: DFolder) = offline.keepVaultFolder(vaultId, folder)

    /** The wrapped keys again (after a new key version), kept for the offline files; nothing is unwrapped. */
    suspend fun keepKeys(vaultId: String) = withContext(Dispatchers.IO) {
        if (!offline.hasVault(vaultId)) return@withContext
        val v = api.vault(vaultId).valueOrNull() ?: return@withContext
        val did = deviceId()
        val k = api.vaultKeys(vaultId, did).valueOrNull() ?: return@withContext
        if (DriveVaultOfflineLogic.revoked(k.state)) offline.vaultRevoked(vaultId) else offline.keepVaultKeys(v, did, k.keys)
    }

    private fun unwrapAll(vaultId: String, wraps: List<DVaultWrap>) {
        val pair = deviceKey.keyPair()
        try {
            for (w in wraps) {
                try {
                    val tk = DriveVaultCrypto.unwrapKey(w.wrap, pair, vaultId, w.keyVersion)
                    keep(vaultId, w.keyVersion, tk)
                    tk.fill(0)
                } catch (e: DriveVaultException) {
                    Timber.w("Drive vault: key version %d not readable (%s)", w.keyVersion, e.code)
                }
            }
            // the keys of the folders kept only on this phone open with the same device key (Drive 1.32)
            runCatching { local.unlock(vaultId, pair) }
        } finally {
            pair.wipe()
        }
    }

    /** The keys again (after `stale_key`, a rotation or an approval). */
    suspend fun reload(vaultId: String): DResult<Access> {
        if (isShut(vaultId)) return DResult.Failed(CODE_LOCKED, 0)
        val v = api.vault(vaultId)
        if (v !is DResult.Ok) return v.notOk()
        keys.remove(vaultId)
        return open(v.value)
    }

    /** This device asks for the vault: pending, with its safety number. */
    suspend fun ask(vaultId: String): DResult<Access> = withContext(Dispatchers.IO) {
        allow(vaultId)
        when (val r = api.vaultAsk(vaultId, deviceBody())) {
            is DResult.Ok -> DResult.Ok(if (r.value.state == "approved") reload(vaultId).valueOrNull() ?: Access.Pending(safetyNumber()) else Access.Pending(safetyNumber()))
            else -> r.notOk()
        }
    }

    /**
     * Opens the vault with the written-down recovery key [text]: its wraps give the keys, then this device approves
     * itself (`via: recovery` with the key's proof). Failed(`recovery_key`) for a wrong key.
     */
    suspend fun recover(vault: DVault, text: String): DResult<Access> = withContext(Dispatchers.IO) {
        allow(vault.id)
        val at = lockCount.get()
        val key = try {
            DriveVaultCrypto.parseRecoveryKey(text)
        } catch (e: DriveVaultException) {
            return@withContext DResult.Failed("recovery_key", 0)
        }
        val pair = DriveVaultCrypto.recoveryKeyPair(key)
        val auth = DriveVaultCrypto.recoveryAuth(key)
        key.fill(0)
        // (copies of their own: locking meanwhile does not touch them)
        var opened = emptyList<Pair<Int, ByteArray>>()
        try {
            val rec = api.vaultRecovery(vault.id)
            if (rec !is DResult.Ok) return@withContext rec.notOk()
            val pub = rec.value.recoveryPub ?: vault.recoveryPub
            if (pub == null || pub != DriveVaultCrypto.b64u(pair.publicKey)) return@withContext DResult.Failed("recovery_key", 0)
            val tks = rec.value.keys.mapNotNull { w ->
                runCatching { w.keyVersion to DriveVaultCrypto.unwrapKey(w.wrap, pair, vault.id, w.keyVersion) }.getOrNull()
            }
            if (tks.isEmpty()) return@withContext DResult.Failed("recovery_key", 0)
            tks.forEach { (v, tk) -> keepSince(at, vault.id, v, tk) }
            opened = tks
            rec.value.keyVersion?.let { current[vault.id] = it }
            // this device is the vault's from now on: asked, then approved with the recovery key's proof
            val ask = api.vaultAsk(vault.id, deviceBody())
            if (ask !is DResult.Ok) return@withContext ask.notOk()
            if (ask.value.state != "approved") {
                val mine = deviceKey.publicKey()
                val wraps = tks.map { (v, tk) -> DVaultWrap(v, wrapForMe(tk, mine, vault.id, v)) }
                val ok = api.vaultApprove(vault.id, deviceId(), wraps, recoveryAuth = auth)
                if (ok !is DResult.Ok) return@withContext ok.notOk()
            }
            known.met(vault.id, listOf(deviceId()), pub)
            // (the first time all of them are known; else the wraps tell whether the present one follows a known one)
            current[vault.id]?.let { now -> known.opened(vault.id, tks.map { (v, tk) -> KnownVaultKeys.Opened(v, null, tk) }, now, deviceKey.publicKey()) }
            if (lockCount.get() == at) {
                api.vaultKeys(vault.id, deviceId()).valueOrNull()?.let { learn(vault.id, it.keys) }
                return@withContext DResult.Ok(Access.Open)
            }
            // it locked meanwhile: this device is the vault's now, but it stays locked
            shut += vault.id
            keys.remove(vault.id)
            DResult.Failed(CODE_LOCKED, 0)
        } catch (e: DriveVaultException) {
            // a wrap that would not open again is not sent
            DResult.Failed("invalid", 0)
        } finally {
            pair.wipe()
            opened.forEach { (_, tk) -> tk.fill(0) }
        }
    }

    /**
     * Approves [device] of another phone or computer: every key version this device holds, wrapped for its public key.
     * The person compared [DriveVaultCrypto.safetyNumber] of [DVaultDevice.publicKey] before.
     */
    suspend fun approve(vaultId: String, device: DVaultDevice): DResult<DVaultDevice> = withContext(Dispatchers.IO) {
        val may = keysNow(vaultId).let { if (it is DResult.Ok) writeKey(vaultId) else it }
        if (may !is DResult.Ok) return@withContext may.notOk()
        val have = keys.all(vaultId)
        if (have.isEmpty()) return@withContext DResult.Failed("locked", 0)
        val pub = try {
            DriveVaultCrypto.unb64u(device.publicKey)
        } catch (e: DriveVaultException) {
            return@withContext DResult.Failed("invalid", 0)
        }
        if (DriveVaultCrypto.deviceId(pub) != device.deviceId) return@withContext DResult.Failed("invalid", 0)
        val wraps = have.entries.sortedBy { it.key }.map { (v, tk) -> DVaultWrap(v, DriveVaultCrypto.wrapKey(tk, pub, vaultId, v)).also { tk.fill(0) } }
        val r = api.vaultApprove(vaultId, device.deviceId, wraps)
        // the server wants the current version too: one this device lacks means its keys are old
        if (r is DResult.Failed && r.code == "invalid") reload(vaultId)
        // the person compared its number: a later key change includes it without asking
        if (r is DResult.Ok) known.met(vaultId, listOf(device.deviceId))
        r
    }

    // ─── a new key, a new recovery key ──────────────────────────────

    /** The keys of [vault] are in memory, the current version among them (loaded when not). */
    private suspend fun ensureKeys(vault: DVault): Boolean {
        current[vault.id] = vault.keyVersion
        if (!keys.has(vault.id, vault.keyVersion)) {
            keys.remove(vault.id)
            if (open(vault).valueOrNull() != Access.Open) return false
        }
        return keys.has(vault.id, vault.keyVersion)
    }

    @Volatile private var _rotateAsked: Pair<String, VaultRotateQuestion>? = null

    /** What [rotate] asked for the last time it answered [CODE_DEVICES_CHECK]. */
    fun rotateAsked(vaultId: String): VaultRotateQuestion? = _rotateAsked?.takeIf { it.first == vaultId }?.second

    /** The recovery key is typed once before a new key, so that it goes on fitting: is [text] the one [rotate] asked about? */
    suspend fun sawRecovery(vaultId: String, text: String): Boolean = withContext(Dispatchers.IO) {
        val pub = rotateAsked(vaultId)?.recoveryPub ?: return@withContext false
        val key = try {
            DriveVaultCrypto.parseRecoveryKey(text)
        } catch (e: DriveVaultException) {
            return@withContext false
        }
        val pair = DriveVaultCrypto.recoveryKeyPair(key)
        key.fill(0)
        (DriveVaultCrypto.b64u(pair.publicKey) == pub).also { ok ->
            pair.wipe()
            if (ok) known.met(vaultId, recoveryPub = pub)
        }
    }

    private fun rotateQuestion(vault: DVault, devices: List<DVaultDevice>, compared: Map<String, String>, newRecovery: Boolean): VaultRotateQuestion? {
        val me = deviceId()
        val ask = devices.filter { d ->
            d.state == "approved" && d.deviceId != me && !known.knowsDevice(vault.id, d.deviceId) &&
                compared[d.deviceId] != runCatching { DriveVaultCrypto.safetyNumber(DriveVaultCrypto.unb64u(d.publicKey)) }.getOrDefault("")
        }
        val recovery = vault.recoveryPub?.takeIf { !newRecovery && !known.knowsRecovery(vault.id, it) }
        return if (ask.isEmpty() && recovery == null) null else VaultRotateQuestion(ask, recovery)
    }

    /** A new vault key is in place; [recoveryKey]: a new recovery key had to be made (shown once). */
    data class Rotated(val vault: DVault, val recoveryKey: String?)

    /**
     * A new vault key (`POST vaults/<id>/rotate`, the write right): version n+1 for exactly every approved device and
     * for the recovery key. `409 { devices }` (the list changed) loads it again and tries once more; `409
     * recovery_required` (the holder of the recovery key no longer reads the area) makes a new recovery key with the
     * wraps of every version — this device must hold them all (else `old_keys`).
     */
    suspend fun rotate(vaultId: String, compared: Map<String, String> = emptyMap(), freshRecovery: Boolean = false): DResult<Rotated> = withContext(Dispatchers.IO) {
        var newRecovery = freshRecovery
        var last: DResult<Rotated> = DResult.Failed("conflict", 409)
        val at = lockCount.get()
        for (attempt in 0 until ROTATE_TRIES) {
            val v = api.vault(vaultId)
            if (v !is DResult.Ok) return@withContext v.notOk()
            val vault = v.value
            if (!ensureKeys(vault)) return@withContext DResult.Failed("locked", 0)
            val before = writeKey(vaultId)
            if (before !is DResult.Ok) return@withContext before.notOk()
            val have = keys.all(vaultId)
            val devices = api.vaultDevices(vaultId)
            if (devices !is DResult.Ok) return@withContext devices.notOk()
            // the new key goes only to devices, and for a recovery key, that were compared or seen here
            rotateQuestion(vault, devices.value, compared, newRecovery)?.let { _rotateAsked = vaultId to it; return@withContext DResult.Failed(CODE_DEVICES_CHECK, 0) }
            val next = vault.keyVersion + 1
            val tk = DriveVaultCrypto.newVaultKey()
            val recoveryKey = if (newRecovery || vault.recoveryPub == null) DriveVaultCrypto.randomBytes(32) else null
            try {
                val body = try {
                    val recovery = recoveryKey?.let { key ->
                        DriveVaultRotation.recovery(key, vaultId, have + (next to tk), next)
                    }
                    DriveVaultRotation.rotateBody(tk, vaultId, next, devices.value, vault.recoveryPub, recovery, before = before.value.tk)
                } catch (e: DriveVaultException) {
                    return@withContext DResult.Failed(if (e.code == "old_keys") "old_keys" else "invalid", 0)
                }
                when (val r = api.vaultRotate(vaultId, body)) {
                    is DResult.Ok -> {
                        known.made(vaultId, next, tk)
                        known.met(vaultId, devices.value.filter { it.state == "approved" }.map { it.deviceId }, recoveryKey?.let { k -> DriveVaultCrypto.recoveryKeyPair(k).let { p -> DriveVaultCrypto.b64u(p.publicKey).also { p.wipe() } } })
                        keepSince(at, vaultId, next, tk)
                        current[vaultId] = r.value.keyVersion
                        askedAt.remove(vaultId)
                        return@withContext DResult.Ok(Rotated(r.value, recoveryKey?.let(DriveVaultCrypto::formatRecoveryKey)))
                    }
                    is DResult.Failed -> {
                        last = r
                        if (r.http != 409) return@withContext r
                        when {
                            DriveJson.recoveryRequired(r.body) -> newRecovery = true
                            // another device list, or another device made a new key meanwhile: load it again
                            DriveJson.rotateDevices(r.body) != null -> Unit
                            DriveJson.staleKeyVersion(r.body) != null -> reload(vaultId)
                            else -> return@withContext r
                        }
                    }
                    else -> return@withContext r.notOk()
                }
            } finally {
                tk.fill(0)
                recoveryKey?.fill(0)
            }
        }
        last
    }

    /**
     * A new recovery key (`PUT vaults/<id>/recovery`, the write right): every key version wrapped for it, the old one
     * stops working. → the key to write down (shown once). This device must hold every version (else `old_keys`).
     */
    suspend fun newRecovery(vaultId: String): DResult<String> = withContext(Dispatchers.IO) {
        val v = api.vault(vaultId)
        if (v !is DResult.Ok) return@withContext v.notOk()
        if (!ensureKeys(v.value)) return@withContext DResult.Failed("locked", 0)
        writeKey(vaultId).let { if (it !is DResult.Ok) return@withContext it.notOk() }
        val key = DriveVaultCrypto.randomBytes(32)
        try {
            val part = try {
                DriveVaultRotation.recovery(key, vaultId, keys.all(vaultId), v.value.keyVersion)
            } catch (e: DriveVaultException) {
                return@withContext DResult.Failed(if (e.code == "old_keys") "old_keys" else "invalid", 0)
            }
            when (val r = api.vaultSetRecovery(vaultId, DriveJson.recoveryBody(part))) {
                is DResult.Ok -> {
                    known.met(vaultId, recoveryPub = part.pub)
                    DResult.Ok(DriveVaultCrypto.formatRecoveryKey(key))
                }
                else -> r.notOk()
            }
        } finally {
            key.fill(0)
        }
    }

    // ─── a new vault ────────────────────────────────────────────────

    /** A new vault and the recovery key the person writes down (shown once). */
    data class Created(val vault: DVault, val node: DNode?, val recoveryKey: String)

    suspend fun create(parentId: Long, name: String): DResult<Created> = withContext(Dispatchers.IO) {
        val id = DriveVaultCrypto.newVaultId()
        val tk = DriveVaultCrypto.newVaultKey()
        val recovery = DriveVaultCrypto.randomBytes(32)
        val rec = DriveVaultCrypto.recoveryKeyPair(recovery)
        val at = lockCount.get()
        var mine = ""
        try {
            val body = DriveJson.vaultBody(
                id = id,
                parentId = parentId,
                nameCipher = DriveVaultCrypto.encryptName(tk, id, 1, name.trim()),
                recoveryPub = DriveVaultCrypto.b64u(rec.publicKey),
                recoveryAuth = DriveVaultCrypto.recoveryAuth(recovery),
                recoveryWrap = DriveVaultCrypto.wrapChecked(tk, rec, id, 1),
                device = deviceBody(),
                wrap = wrapForMe(tk, deviceKey.publicKey(), id, 1).also { mine = it },
            )
            when (val r = api.createVault(body)) {
                is DResult.Ok -> {
                    known.made(id, 1, tk)
                    wraps[id] = mapOf(1 to mine)
                    askedAt[id] = clock()
                    known.met(id, listOf(deviceId()), DriveVaultCrypto.b64u(rec.publicKey))
                    keepSince(at, id, 1, tk)
                    if (!keys.has(id)) shut += id
                    current[id] = r.value.vault.keyVersion
                    vaultNames.put(r.value.vault.id, name.trim())
                    DResult.Ok(Created(r.value.vault, r.value.node, DriveVaultCrypto.formatRecoveryKey(recovery)))
                }
                else -> r.notOk()
            }
        } catch (e: DriveVaultException) {
            DResult.Failed("invalid", 0)
        } finally {
            tk.fill(0)
            recovery.fill(0)
            rec.wipe()
        }
    }

    // ─── "Nur auf diesem Gerät" (Drive 1.32) ─────────────────────────

    /** The vault key of [version] while the vault is open (the moves of a folder onto this phone and back). */
    internal fun vaultKey(vaultId: String, version: Int): ByteArray? = tk(vaultId, version)

    /** This phone's device key pair (needs the person's confirmation just before: [DriveVaultDeviceKey.AuthRequired]). */
    internal fun deviceKeyPair(): DriveVaultCrypto.KeyPair = deviceKey.keyPair()

    /** The device key protected by the confirmation (fingerprint, face or PIN); null: there is none yet. */
    fun deviceKeyNeedsAuth(): Boolean = deviceKey.protectedByAuth() != false

    /** A local entry (`kv = 0`): its folder's key LK, while the vault is open. */
    private fun localKeys(node: DNode): (Int) -> ByteArray? {
        val lk = local.keyOfItem(node.id)
        return { v -> if (v == DriveVaultCrypto.LOCAL_KEY_VERSION) lk else null }
    }

    private fun isLocal(node: DNode) = node.keyVersion == DriveVaultCrypto.LOCAL_KEY_VERSION

    // ─── a vault deleted (Drive 1.35) ───────────────────────────────

    /**
     * The vault [vaultId] is gone: its keys in memory are overwritten and forgotten, its remembered name and the
     * decrypted names go. What this phone kept of it otherwise (offline copies, folders kept here) goes in
     * [DriveVaultDelete.forget].
     */
    fun forget(vaultId: String) {
        shut.remove(vaultId)
        allowedAt.remove(vaultId)
        keys.remove(vaultId)
        current.remove(vaultId)
        synchronized(names) { names.clear() }
        vaultNames.remove(vaultId)
    }

    /**
     * The name of a vault from its folder's [cipher] (a push names it so): decrypted with the keys in memory, else the
     * one this phone remembers; null when neither is there.
     */
    fun nameFromCipher(vaultId: String, cipher: String?): String? =
        cipher?.let { nameOfCipher(vaultId, it) } ?: vaultNames.get(vaultId)

    /** The name of [cipher] in the vault [vaultId] with the keys in memory (null: locked or not readable). */
    fun nameOfCipherOrNull(vaultId: String, cipher: String?): String? = cipher?.let { nameOfCipher(vaultId, it) }

    // ─── names ──────────────────────────────────────────────────────

    /** The name of a vault node, decrypted with the keys in memory; null when they are not there. */
    fun nameOf(node: DNode): String? {
        val vaultId = node.vaultId ?: return null
        val cipher = node.nameCipher ?: return null
        synchronized(names) { names[cipher] }?.let { return it }
        if (!unlocked(vaultId)) return null
        val keys: (Int) -> ByteArray? = if (isLocal(node)) localKeys(node) else ({ tk(vaultId, it) })
        return try {
            DriveVaultCrypto.decryptName(keys, vaultId, cipher).also { n -> synchronized(names) { names[cipher] = n } }
        } catch (e: DriveVaultException) {
            null
        }
    }

    private fun nameOfCipher(vaultId: String, cipher: String): String? {
        synchronized(names) { names[cipher] }?.let { return it }
        if (!unlocked(vaultId)) return null
        return runCatching { DriveVaultCrypto.decryptName({ tk(vaultId, it) }, vaultId, cipher) }.getOrNull()?.also { n -> synchronized(names) { names[cipher] = n } }
    }

    /** The name of the vault itself (its folder's nameCipher); remembered for the menu ([label]). */
    fun nameOf(vault: DVault): String? {
        val cipher = vault.nameCipher ?: return null
        synchronized(names) { names[cipher] }?.let { return it }
        if (!unlocked(vault.id)) return null
        return runCatching { DriveVaultCrypto.decryptName({ tk(vault.id, it) }, vault.id, cipher) }.getOrNull()
            ?.also { n ->
                synchronized(names) { names[cipher] = n }
                vaultNames.put(vault.id, n)
            }
    }

    private fun encryptName(vaultId: String, name: String): DResult<Pair<String, Int>> = when (val k = writeKey(vaultId)) {
        is DResult.Ok -> DResult.Ok(DriveVaultCrypto.encryptName(k.value.tk, vaultId, k.value.version, name) to k.value.version)
        else -> k.notOk()
    }

    /** Tries [block] with the current key; after `409 stale_key` once more with the keys loaded again. */
    private suspend fun <T> fresh(vaultId: String, block: suspend () -> DResult<T>): DResult<T> {
        keysNow(vaultId).let { if (it !is DResult.Ok) return it.notOk() }
        val r = block()
        if (r is DResult.Failed && r.code == CODE_KEY_CHANGED) return block()
        if (r is DResult.Failed && r.http == 409 && DriveJson.staleKey(r.body)) {
            DriveJson.staleKeyVersion(r.body)?.let { current[vaultId] = it }
            val again = reload(vaultId)
            if (again !is DResult.Ok || again.value != Access.Open) return again.notOk()
            return block()
        }
        return r
    }

    suspend fun createFolder(vaultId: String, parentId: Long, name: String): DResult<DNode> = fresh(vaultId) {
        val (cipher, v) = encryptName(vaultId, name.trim()).let { if (it is DResult.Ok) it.value else return@fresh it.notOk() }
        api.createVaultFolder(parentId, cipher, v)
    }

    suspend fun rename(node: DNode, name: String): DResult<DNode> {
        val vaultId = node.vaultId ?: return DResult.Failed("invalid", 0)
        return fresh(vaultId) {
            val (cipher, _) = encryptName(vaultId, name.trim()).let { if (it is DResult.Ok) it.value else return@fresh it.notOk() }
            api.renameVault(node.id, cipher)
        }
    }

    // ─── contents ───────────────────────────────────────────────────

    private fun upDir() = File(context.cacheDir, "drive-vault-up")

    /** Where older versions of the app put decrypted copies (before Drive 1.22; nothing goes there any more). */
    private fun openDir() = File(context.cacheDir, "drive-vault-open")

    /**
     * Encrypts the picked [uri] (streamed, 1 MiB chunks) into a ciphertext file of the cache, uploads it and makes it a
     * file of folder [parentId] of the vault. [onProgress] gets 0..1. Ok only when the vault's answer is that very
     * ciphertext (its size, and its SHA-256 when the server gives one — [DriveVaultMove.verified]), else `verify`: only
     * then may the original go ("In Tresor verschieben"). The whole plaintext was read (encryptContent checks the size).
     */
    suspend fun upload(
        vaultId: String,
        parentId: Long,
        uri: Uri,
        /** The name in the vault (else the picked file's own). */
        name: String? = null,
        /** A new version of this file of the vault (its opaque name and `onConflict: version`). */
        version: DNode? = null,
        onProgress: (Float) -> Unit = {},
    ): DResult<DNode> = withContext(Dispatchers.IO) {
        val (picked, size) = describe(uri) ?: return@withContext DResult.Failed("read", 0)
        val name = name?.let { DriveLogic.safeName(it) } ?: picked
        val opaque = version?.takeIf { it.vaultId == vaultId && !it.isDir }?.name?.takeIf { OPAQUE.matches(it) }
        if (version != null && opaque == null) return@withContext DResult.Failed("invalid", 0)
        fresh(vaultId) {
            val k = writeKey(vaultId).let { if (it is DResult.Ok) it.value else return@fresh it.notOk() }
            val (v, tk) = k.version to k.tk
            val dir = upDir().apply { mkdirs() }
            val tmp = File.createTempFile("upload", ".gcdv", dir)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                try {
                    val stream = context.contentResolver.openInputStream(uri) ?: return@fresh DResult.Failed("read", 0)
                    stream.use { inp ->
                        DigestOutputStream(tmp.outputStream(), digest).buffered(256 * 1024).use { out ->
                            DriveVaultCrypto.encryptContent(tk, vaultId, v, inp, size, out, onProgress = { done ->
                                if (size > 0) onProgress(0.5f * done / size)
                            })
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    return@fresh DResult.Failed("read", 0)
                }
                val length = tmp.length()
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                val total = length.coerceAtLeast(1)
                val media = api.upload(tmp, "application/octet-stream") { sent -> onProgress(0.5f + 0.5f * sent / total) }
                if (media !is DResult.Ok) return@fresh media.notOk()
                stillCurrent(vaultId, k).let { if (it !is DResult.Ok) return@fresh it.notOk() }
                val cipher = DriveVaultCrypto.encryptName(tk, vaultId, v, name)
                when (val r = api.commitVault(media.value, parentId, cipher, v, null, opaqueName = opaque)) {
                    is DResult.Ok -> if (DriveVaultMove.verified(r.value.first, length, sha256)) {
                        DResult.Ok(r.value.first)
                    } else {
                        Timber.w("Drive vault: the uploaded file differs from the ciphertext sent")
                        DResult.Failed(CODE_VERIFY, 0)
                    }
                    else -> r.notOk()
                }
            } finally {
                tmp.delete()
            }
        }
    }

    /** Name and size of a picked file; null when it cannot be read. */
    private fun describe(uri: Uri): Pair<String, Long>? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val name = c.getString(0)?.let { DriveLogic.safeName(it) } ?: "file"
            val size = if (c.isNull(1)) -1L else c.getLong(1)
            name to size
        }
    }.getOrNull()?.let { (name, size) ->
        if (size >= 0) name to size
        else runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()?.takeIf { it >= 0 }?.let { name to it }
    }

    // ─── viewing (Drive plugin 1.22): in memory only ─────────────────

    /** The ciphertext of a video being watched (encrypted, as the server keeps it); [wipeViewed] empties it. */
    private fun viewDir() = File(context.cacheDir, "drive-vault-view")

    /**
     * Downloads [node]'s ciphertext and decrypts it into [output] (the caller's memory). `locked`, `stale_key` (a key
     * version this device did not hold: loaded now, try once more), `decrypt`, `invalid`, `too_large`.
     */
    private suspend fun decryptInto(node: DNode, output: OutputStream): DResult<Unit> {
        val vaultId = node.vaultId ?: return DResult.Failed("invalid", 0)
        if (!unlocked(vaultId)) return DResult.Failed("locked", 0)
        // kept only on this phone: its file here, its folder's own key
        if (isLocal(node)) {
            val file = localFile(node) ?: return DResult.Failed("failed", 0)
            return decryptStream(vaultId, output, localKeys(node)) { file.inputStream().buffered(256 * 1024) }.let { r -> if (r is DResult.Offline) DResult.Failed("failed", 0) else r }
        }
        // "offline verfügbar": the ciphertext on this phone (the version Drive has; without a connection an older one)
        offline.vaultCipher(node)?.let { return decryptFile(vaultId, it, output) }
        val r = api.download(node.id, expectedSha256 = node.sha256)
        if (r is DResult.Offline) offline.vaultCipher(node, anyVersion = true)?.let { return decryptFile(vaultId, it, output) }
        if (r !is DResult.Ok) return r.notOk()
        offline.noticeChanged(node)
        return decryptStream(vaultId, output) { r.value.body() ?: throw DriveVaultException("invalid", "no body") }
    }

    /** The kept ciphertext [file] decrypted into [output] — read from the disk, decrypted in memory. */
    private suspend fun decryptFile(vaultId: String, file: File, output: OutputStream): DResult<Unit> =
        decryptStream(vaultId, output) { file.inputStream().buffered(256 * 1024) }.let { r -> if (r is DResult.Offline) DResult.Failed("failed", 0) else r }

    /** The file of a local entry (null: not here). */
    private fun localFile(node: DNode): File? = local.folderOfItem(node.id)?.let { local.fileOf(it, node.id) }?.takeIf { it.isFile }

    private suspend fun decryptStream(
        vaultId: String,
        output: OutputStream,
        keysOf: ((Int) -> ByteArray?)? = null,
        open: () -> java.io.Closeable,
    ): DResult<Unit> {
        return try {
            var missing = false
            val src = open()
            src.use { s ->
                val inp = when (s) {
                    is okhttp3.ResponseBody -> s.byteStream()
                    is java.io.InputStream -> s
                    else -> throw DriveVaultException("invalid", "source")
                }
                val keys: (Int) -> ByteArray? = keysOf ?: { v -> tk(vaultId, v).also { if (it == null) missing = true } }
                inp.use { DriveVaultCrypto.decryptContent(keys, vaultId, it, output) }
            }
            if (missing) DResult.Failed("stale_key", 0) else DResult.Ok(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveVaultTooLarge) {
            DResult.Failed("too_large", 0)
        } catch (e: DriveVaultException) {
            if (e.message == "no key for this version" && keysOf == null) {
                reload(vaultId)
                DResult.Failed("stale_key", 0)
            } else {
                DResult.Failed(if (e.code == "decrypt") "decrypt" else "invalid", 0)
            }
        } catch (e: IOException) {
            DResult.Offline
        }
    }

    /** [node] decrypted into a byte array (a picture, a text) of at most [limit] bytes — never into a file. */
    suspend fun decryptToMemory(node: DNode, limit: Long): DResult<ByteArray> = withContext(Dispatchers.IO) {
        if (node.size > limit + 4096) return@withContext DResult.Failed("too_large", 0)
        val buf = PlainBuffer(DriveVaultCrypto.plainSizeOf(node.size).coerceAtMost(limit).toInt(), limit)
        when (val r = decryptInto(node, buf)) {
            is DResult.Ok -> DResult.Ok(buf.bytes())
            else -> { buf.wipe(); r.notOk() }
        }
    }

    /** [node] decrypted into an anonymous memory file (a PDF for PdfRenderer, a file for another app) — never a path. */
    suspend fun decryptToMemFile(node: DNode, limit: Long): DResult<DriveVaultMemFile> = withContext(Dispatchers.IO) {
        if (node.size > limit + 4096) return@withContext DResult.Failed("too_large", 0)
        val file = try {
            DriveVaultMemFile.create()
        } catch (e: Exception) {
            return@withContext DResult.Failed("unsupported", 0)
        }
        val out = file.output()
        val bounded = object : OutputStream() {
            var n = 0L
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                n += len
                if (n > limit) throw DriveVaultTooLarge()
                out.write(b, off, len)
            }
        }
        val r = try {
            decryptInto(node, bounded)
        } catch (e: Throwable) {
            file.close()
            throw e
        }
        if (r is DResult.Ok) DResult.Ok(file) else { file.close(); r.notOk() }
    }

    /**
     * A video being watched: its ciphertext in the cache (downloaded, or a link to the offline copy) and the chunks it
     * opens — the plaintext only while it plays. [owned]: the file goes on close (never the offline copy itself).
     */
    class Cipher(val file: File, val content: DriveVaultCrypto.Content, private val owned: Boolean = true) : java.io.Closeable {
        override fun close() {
            content.close()
            if (owned) file.delete()
        }
    }

    /**
     * The kept ciphertext [kept] for playing: a hard link in the viewer's folder (a newer version the background run
     * puts in place does not change what plays), else the copy itself. Never a second copy, never plaintext.
     */
    private fun openKept(vaultId: String, kept: File, keysOf: ((Int) -> ByteArray?)? = null): DResult<Cipher> {
        val dir = viewDir().apply { mkdirs() }
        val link = File(dir, "kept-" + System.nanoTime() + ".gcdv")
        val linked = runCatching { android.system.Os.link(kept.path, link.path) }.isSuccess
        val file = if (linked) link else kept
        return try {
            val head = ByteArray(DriveVaultCrypto.HEADER)
            java.io.RandomAccessFile(file, "r").use { it.readFully(head) }
            val content = DriveVaultCrypto.openContent(keysOf ?: { v -> tk(vaultId, v) }, vaultId, head, file.length())
            DResult.Ok(Cipher(file, content, owned = linked))
        } catch (e: DriveVaultException) {
            if (linked) link.delete()
            DResult.Failed(if (e.message == "no key for this version") "stale_key" else if (e.code == "decrypt") "decrypt" else "invalid", 0)
        } catch (e: IOException) {
            if (linked) link.delete()
            DResult.Failed("failed", 0)
        }
    }

    /** [node]'s ciphertext into the cache (encrypted, as on the server), opened for playing. [onProgress] gets 0..1. */
    suspend fun fetchCipher(node: DNode, onProgress: (Float) -> Unit = {}): DResult<Cipher> = withContext(Dispatchers.IO) {
        val vaultId = node.vaultId ?: return@withContext DResult.Failed("invalid", 0)
        if (!unlocked(vaultId)) return@withContext DResult.Failed("locked", 0)
        // kept only on this phone (Drive 1.32): played from its file here, with its folder's own key
        if (isLocal(node)) return@withContext localFile(node)?.let { openKept(vaultId, it, localKeys(node)) } ?: DResult.Failed("failed", 0)
        // "offline verfügbar": the ciphertext is on this phone already (streamed chunk by chunk from there)
        offline.vaultCipher(node)?.let { return@withContext openKept(vaultId, it) }
        val dir = viewDir().apply { mkdirs() }
        if (dir.usableSpace in 1 until node.size + 64L * 1_048_576) return@withContext DResult.Failed("no_space", 0)
        val file = File.createTempFile("view", ".gcdv", dir)
        var keep = false
        try {
            val r = api.download(node.id, expectedSha256 = node.sha256) { done, total -> if (total > 0) onProgress(0.5f * done / total) }
            if (r is DResult.Offline) offline.vaultCipher(node, anyVersion = true)?.let { return@withContext openKept(vaultId, it) }
            if (r !is DResult.Ok) return@withContext r.notOk()
            offline.noticeChanged(node)
            val body = r.value.body() ?: return@withContext DResult.Failed(DriveApi.CODE_INVALID, 0)
            val total = body.contentLength().takeIf { it > 0 } ?: node.size
            body.use { b ->
                b.byteStream().use { inp ->
                    file.outputStream().buffered(256 * 1024).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) onProgress((done.toFloat() / total).coerceAtMost(1f))
                        }
                    }
                }
            }
            val head = ByteArray(DriveVaultCrypto.HEADER)
            java.io.RandomAccessFile(file, "r").use { it.readFully(head) }
            val content = try {
                DriveVaultCrypto.openContent({ v -> tk(vaultId, v) }, vaultId, head, file.length())
            } catch (e: DriveVaultException) {
                if (e.message == "no key for this version") { reload(vaultId); return@withContext DResult.Failed("stale_key", 0) }
                return@withContext DResult.Failed(if (e.code == "decrypt") "decrypt" else "invalid", 0)
            }
            keep = true
            DResult.Ok(Cipher(file, content))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DResult.Offline
        } finally {
            if (!keep) file.delete()
        }
    }

    /** The ciphertexts of the viewer go (closed, locked, at the start). */
    fun wipeViewed() {
        runCatching { viewDir().deleteRecursively() }
    }

    /** Decrypted copies of older versions of the app (cacheDir/drive-vault-open, before Drive 1.22) go. */
    fun wipeOpened() {
        runCatching { openDir().deleteRecursively() }
    }

    companion object {
        /** `open`: the device key needs the person's confirmation first. */
        const val CODE_AUTH = "auth_required"
        /** Locked meanwhile, or still since it locked: the person opens it again. */
        const val CODE_LOCKED = "locked"
        /** `open`: the phone has no screen lock, the vault cannot be opened. */
        const val CODE_NO_LOCK = "no_screen_lock"
        /** `upload`: the vault's answer is not the file sent (size or SHA-256) — the original stays. */
        const val CODE_VERIFY = "verify"
        /** The vault has a key a person has to look at first ([keyQuestion]). */
        const val CODE_KEY_CHECK = "vault_key_check"
        /** What this phone knows of the keys cannot be read at the moment. */
        const val CODE_KEY_HOLD = "vault_key_hold"
        /** Before a new key: devices or a recovery key to confirm ([rotateAsked]). */
        const val CODE_DEVICES_CHECK = "vault_devices_check"
        /** The vault got another key while a file was on its way. */
        const val CODE_KEY_CHANGED = "vault_key_changed"
        private const val KNOWN_ALIAS = "gatecontrol_drive_vault_known"
        private const val KEYS_MS = 30_000L
        private const val PLATFORM = "android"
        private const val ROTATE_TRIES = 3
        /** The opaque name of a vault node (32 hex characters, plugin `vault.js` OPAQUE_RE). */
        private val OPAQUE = Regex("^[0-9a-f]{32}$")
    }
}
