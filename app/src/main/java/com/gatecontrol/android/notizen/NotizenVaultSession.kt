package com.gatecontrol.android.notizen

import android.content.Context
import android.os.Build
import androidx.compose.runtime.mutableIntStateOf
import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.DriveJson
import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.gatecontrol.android.drive.vault.DriveVaultCrypto.DriveVaultException
import com.gatecontrol.android.drive.vault.DriveVaultDeviceKey
import com.gatecontrol.android.drive.vault.DriveVaultKeystore
import com.gatecontrol.android.drive.vault.DriveVaultRotation
import com.gatecontrol.android.drive.vault.KnownVaultKeys
import com.gatecontrol.android.drive.vault.VaultKeyQuestion
import com.gatecontrol.android.drive.vault.VaultKeyRing
import com.gatecontrol.android.drive.vault.VaultRotateQuestion
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import com.gatecontrol.android.vault.VaultCheck
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * The Tresor notebooks on this phone — Drive's vault code reused with the label prefix `gcnotes-v1`
 * ([NotesVault.PREFIX]): a device key of its own in the Android Keystore ([DriveVaultDeviceKey] with its own file and
 * aliases, behind the device confirmation), HPKE wraps of the notebook keys, the recovery key and a new key after a
 * member left. The notebook keys and every decrypted title and text live in memory only ([lock] forgets them).
 */
@Singleton
class NotizenVaultSession internal constructor(
    private val api: NotizenApi,
    private val deviceKey: DriveVaultDeviceKey,
    private val now: () -> Long,
    private val idleMs: Long,
    /** Which keys of the Tresors this phone knows: only with those anything new is encrypted. */
    private val known: KnownVaultKeys,
) {
    @Inject constructor(@ApplicationContext context: Context, api: NotizenApi) : this(
        api,
        DriveVaultDeviceKey(
            File(File(context.noBackupFilesDir, "notizen-vault"), "device.key"),
            AesGcmCipher { AesGcmCipher.keystoreKey(KEYSTORE_ALIAS) },
            DriveVaultKeystore.authCipher(AUTH_ALIAS),
            { true },
            { DriveVaultKeystore.delete(KEYSTORE_ALIAS) },
            NotesVault.PREFIX,
        ),
        System::currentTimeMillis,
        IDLE_MS,
        AesGcmCipher { AesGcmCipher.keystoreKey(KNOWN_ALIAS) }.let { c -> KnownVaultKeys(File(File(context.noBackupFilesDir, "notizen-vault"), "known.bin"), NotesVault.PREFIX, c::encrypt, c::decrypt) },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timer: Job? = null

    /** Counts the locks: what was begun before one puts no key back after it. */
    private val lockCount = AtomicInteger()
    private val _locks = MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Called before the keys go ([lock]): an open note seals what it holds and closes. */
    private val closing = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    fun onClosing(block: () -> Unit): AutoCloseable {
        closing += block
        return AutoCloseable { closing -= block }
    }

    /** The Tresors were locked: an open page closes its content. */
    val locks: SharedFlow<Unit> = _locks.asSharedFlow()

    /** Read with every name: what is on the screen is drawn again when the Tresors open or lock. */
    private val shown = mutableIntStateOf(0)

    /** vault id → key version → TK. Never written anywhere. */
    private val keys = VaultKeyRing<String>()
    private val current = ConcurrentHashMap<String, Int>()
    private val names = ConcurrentHashMap<String, String>()

    @Volatile private var lastUse = 0L

    sealed class Access {
        data object Open : Access()
        data class Unknown(val revoked: Boolean) : Access()
        data class Pending(val safetyNumber: String) : Access()
    }

    fun deviceId(): String = deviceKey.deviceId()
    fun safetyNumber(): String = deviceKey.safetyNumber()
    private fun deviceName(): String = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifEmpty { "Android" }
    private fun deviceBody() = DriveJson.deviceBody(DriveVaultCrypto.b64u(deviceKey.publicKey()), deviceName(), "android")

    /** [tk] wrapped for this device; opened again and compared, as far as the device key can be used just now. */
    private fun wrapForMe(tk: ByteArray, mine: ByteArray, vaultId: String, v: Int): String {
        val wrap = DriveVaultCrypto.wrapKey(tk, mine, vaultId, v, prefix = NotesVault.PREFIX)
        // (it may want the person's confirmation once more: then the wrap goes as it is, made from our own copy)
        val pair = runCatching { deviceKey.keyPair() }.getOrNull()?.takeIf { it.publicKey.contentEquals(mine) } ?: return wrap
        try {
            DriveVaultCrypto.checkWrap(wrap, tk, pair, vaultId, v, NotesVault.PREFIX)
        } finally {
            pair.wipe()
        }
        return wrap
    }

    private fun tk(vaultId: String, v: Int): ByteArray? = keys.get(vaultId, v)

    /** vault id → key version → the wrap this device's key came in, as the server named them last, and when that was. */
    private val wraps = ConcurrentHashMap<String, Map<Int, String>>()
    private val askedAt = ConcurrentHashMap<String, Long>()

    private class WriteKey(val version: Int, val tk: ByteArray)

    /** The Tresor's present key, when this phone knows it; else why not: `locked`, [CODE_KEY_CHECK], [CODE_KEY_HOLD]. */
    private fun writeKey(vaultId: String): NResult<WriteKey> {
        val v = keyVersion(vaultId) ?: return NResult.Failed("locked", 0)
        val tk = tk(vaultId, v) ?: return NResult.Failed("locked", 0)
        return when {
            known.writable(vaultId, v, tk) -> NResult.Ok(WriteKey(v, tk))
            known.onHold -> NResult.Failed(CODE_KEY_HOLD, 0)
            !known.learned(vaultId) -> NResult.Offline
            else -> NResult.Failed(CODE_KEY_CHECK, 0)
        }
    }

    /** What a person has to look at first ([confirmKey]); null: nothing, or it is locked. */
    fun keyQuestion(vaultId: String): VaultKeyQuestion? {
        shown.intValue
        val v = keyVersion(vaultId) ?: return null
        val tk = tk(vaultId, v) ?: return null
        val check = known.check(vaultId, v, tk) ?: return null
        return VaultKeyQuestion(check, known.code(v, tk), known.denied(vaultId, v, tk))
    }

    /** The person's answer to exactly the key that was shown; false: it is another one by now. */
    fun confirmKey(vaultId: String, code: String, deny: Boolean = false): Boolean {
        val v = keyVersion(vaultId) ?: return false
        return known.confirm(vaultId, v, tk(vaultId, v) ?: return false, code, deny).also { shown.intValue++ }
    }

    private fun learn(vaultId: String, l: List<DVaultWrap>) {
        wraps[vaultId] = l.associate { it.keyVersion to it.wrap }
        askedAt[vaultId] = now()
        val version = current[vaultId] ?: return
        val open = l.mapNotNull { w -> tk(vaultId, w.keyVersion)?.let { KnownVaultKeys.Opened(w.keyVersion, w.wrap, it) } }
        known.opened(vaultId, open, version, deviceKey.publicKey())
        open.forEach { it.tk.fill(0) }
        shown.intValue++
    }

    /**
     * Before a note or an attachment is written: the server compares only the version of a key, and another key can have the same
     * one. So the keys are asked for again (not more often than [KEYS_MS]), and this phone has to know the present one.
     */
    suspend fun ready(vaultId: String): NResult<Unit> {
        if (!unlocked(vaultId)) return NResult.Failed("locked", 0)
        if (!known.learned(vaultId) || askedAt[vaultId]?.let { now() - it < KEYS_MS } != true) {
            val r = api.vaultKeys(vaultId, deviceId())
            // (without a connection: with what this phone knows, it waits in the outbox)
            if (r is NResult.Offline) return writeKey(vaultId).let { if (it is NResult.Ok) NResult.Ok(Unit) else it.notOk() }
            if (r !is NResult.Ok) return r.notOk()
            val same = r.value.state == "approved" && r.value.keyVersion.let { it == null || it == current[vaultId] } && r.value.keys.associate { it.keyVersion to it.wrap } == wraps[vaultId]
            // (other keys count as asked for only once they are here: [learn])
            if (same && known.learned(vaultId)) askedAt[vaultId] = now()
            else when (val again = reload(vaultId)) {
                is NResult.Ok -> if (again.value != Access.Open) return NResult.Failed("locked", 0)
                // the keys are others and did not come: nothing is written with the one of before
                NResult.Offline -> return NResult.Failed("stale_key", 0)
                else -> return again.notOk()
            }
        }
        val k = writeKey(vaultId)
        return if (k is NResult.Ok) NResult.Ok(Unit) else k.notOk()
    }
    private fun keyFn(vaultId: String): (Int) -> ByteArray? = { tk(vaultId, it) }

    fun unlocked(vaultId: String): Boolean {
        if (keys.any() && now() - lastUse > idleMs) lock()
        return keys.has(vaultId)
    }

    private fun keep(vaultId: String, v: Int, tk: ByteArray) {
        keys.put(vaultId, v, tk)
        lastUse = now()
        shown.intValue++
        watch()
    }

    /** Keeps [tk] when nothing locked since [at] — what was begun before a lock puts no key back after it. */
    private fun keepSince(at: Int, vaultId: String, v: Int, tk: ByteArray) {
        if (lockCount.get() != at) return
        keep(vaultId, v, tk)
        if (lockCount.get() != at) keys.remove(vaultId)
    }

    /** Locks once nobody used a Tresor for [idleMs], also when nothing asks for a key. */
    @Synchronized
    private fun watch() {
        if (timer?.isActive == true) return
        timer = scope.launch {
            while (keys.any()) {
                val wait = lastUse + idleMs - now()
                if (wait > 0) delay(wait) else lock()
            }
        }
    }

    /** Forgets every key and decrypted name (after 15 minutes without use, as the portal does, and by hand). */
    fun lock() {
        // what is typed and not saved yet is sealed first, with the key that is still here
        if (keys.any()) closing.forEach { it() }
        lockCount.incrementAndGet()
        keys.clear()
        names.clear()
        shown.intValue++
        _locks.tryEmit(Unit)
    }

    /** The person used a Tresor. Showing a name or a text is no use: that happens by itself as well. */
    fun touch() {
        if (now() - lastUse <= idleMs) lastUse = now()
    }

    private fun unwrapAll(vaultId: String, wraps: List<DVaultWrap>) {
        val pair = deviceKey.keyPair()
        try {
            for (w in wraps) {
                try {
                    val tk = DriveVaultCrypto.unwrapKey(w.wrap, pair, vaultId, w.keyVersion, NotesVault.PREFIX)
                    keep(vaultId, w.keyVersion, tk)
                    tk.fill(0)
                } catch (e: DriveVaultException) {
                    Timber.w("Notizen vault: key version %d not readable (%s)", w.keyVersion, e.code)
                }
            }
        } finally {
            pair.wipe()
        }
    }

    /** The keys of [vault] (`GET keys`) unwrapped — call right after the device confirmation (`auth_required` else). */
    suspend fun open(vault: NVault): NResult<Access> = withContext(Dispatchers.IO) {
        // (the time may have run out without a lock yet: that one belongs before this opening)
        unlocked(vault.id)
        val at = lockCount.get()
        val r = openNow(vault)
        if (lockCount.get() == at || !unlocked(vault.id)) return@withContext r
        // it locked meanwhile: it stays locked
        keys.remove(vault.id)
        NResult.Failed("locked", 0)
    }

    private suspend fun openNow(vault: NVault): NResult<Access> = withContext(Dispatchers.IO) {
        current[vault.id] = vault.keyVersion
        if (unlocked(vault.id) && keys.has(vault.id, vault.keyVersion)) return@withContext NResult.Ok(Access.Open)
        when (val r = api.vaultKeys(vault.id, deviceId())) {
            is NResult.Ok -> {
                val k = r.value
                k.keyVersion?.let { current[vault.id] = it }
                if (k.state != "approved") {
                    return@withContext NResult.Ok(if (k.state == "pending") Access.Pending(safetyNumber()) else Access.Unknown(k.state == "revoked"))
                }
                try {
                    unwrapAll(vault.id, k.keys)
                } catch (e: DriveVaultDeviceKey.AuthRequired) {
                    return@withContext NResult.Failed(CODE_AUTH, 0)
                } catch (e: DriveVaultDeviceKey.NoScreenLock) {
                    return@withContext NResult.Failed(CODE_NO_LOCK, 0)
                } catch (e: DriveVaultDeviceKey.Unavailable) {
                    return@withContext NResult.Failed("decrypt", 0)
                }
                learn(vault.id, k.keys)
                if (unlocked(vault.id)) NResult.Ok(Access.Open) else NResult.Failed("decrypt", 0)
            }
            is NResult.Failed -> if (r.code == "not_found") NResult.Ok(Access.Unknown(false)) else r
            else -> r.notOk()
        }
    }

    suspend fun reload(vaultId: String): NResult<Access> {
        val v = api.vault(vaultId)
        if (v !is NResult.Ok) return v.notOk()
        keys.remove(vaultId)
        return open(v.value)
    }

    /** This device asks for the Tresor: pending, with its safety number to compare. */
    suspend fun ask(vaultId: String): NResult<Access> = withContext(Dispatchers.IO) {
        when (val r = api.vaultAsk(vaultId, deviceBody())) {
            is NResult.Ok -> NResult.Ok(if (r.value.state == "approved") reload(vaultId).valueOrNull() ?: Access.Pending(safetyNumber()) else Access.Pending(safetyNumber()))
            else -> r.notOk()
        }
    }

    /** Opens the Tresor with the written-down recovery key and approves this device with its proof. */
    suspend fun recover(vault: NVault, text: String): NResult<Access> = withContext(Dispatchers.IO) {
        unlocked(vault.id)
        val at = lockCount.get()
        val key = try {
            DriveVaultCrypto.parseRecoveryKey(text)
        } catch (e: DriveVaultException) {
            return@withContext NResult.Failed("recovery_key", 0)
        }
        val pair = DriveVaultCrypto.recoveryKeyPair(key, NotesVault.PREFIX)
        val auth = DriveVaultCrypto.recoveryAuth(key, NotesVault.PREFIX)
        key.fill(0)
        // (copies of their own: locking meanwhile does not touch them)
        var opened = emptyList<Pair<Int, ByteArray>>()
        try {
            val rec = api.vaultRecovery(vault.id)
            if (rec !is NResult.Ok) return@withContext rec.notOk()
            val pub = rec.value.recoveryPub ?: vault.recoveryPub
            if (pub == null || pub != DriveVaultCrypto.b64u(pair.publicKey)) return@withContext NResult.Failed("recovery_key", 0)
            val tks = rec.value.keys.mapNotNull { w -> runCatching { w.keyVersion to DriveVaultCrypto.unwrapKey(w.wrap, pair, vault.id, w.keyVersion, NotesVault.PREFIX) }.getOrNull() }
            if (tks.isEmpty()) return@withContext NResult.Failed("recovery_key", 0)
            tks.forEach { (v, tk) -> keepSince(at, vault.id, v, tk) }
            opened = tks
            rec.value.keyVersion?.let { current[vault.id] = it }
            val ask = api.vaultAsk(vault.id, deviceBody())
            if (ask !is NResult.Ok) return@withContext ask.notOk()
            if (ask.value.state != "approved") {
                val mine = deviceKey.publicKey()
                val wraps = tks.map { (v, tk) -> DVaultWrap(v, wrapForMe(tk, mine, vault.id, v)) }
                val ok = api.vaultApprove(vault.id, deviceId(), wraps, recoveryAuth = auth)
                if (ok !is NResult.Ok) return@withContext ok.notOk()
            }
            known.met(vault.id, listOf(deviceId()), pub)
            // (the first time all of them are known; else the wraps tell whether the present one follows a known one)
            current[vault.id]?.let { now -> known.opened(vault.id, tks.map { (v, tk) -> KnownVaultKeys.Opened(v, null, tk) }, now, deviceKey.publicKey()) }
            if (lockCount.get() == at) {
                api.vaultKeys(vault.id, deviceId()).valueOrNull()?.let { learn(vault.id, it.keys) }
                return@withContext NResult.Ok(Access.Open)
            }
            // it locked meanwhile: this device is the Tresor's now, but it stays locked
            keys.remove(vault.id)
            NResult.Failed("locked", 0)
        } catch (e: DriveVaultException) {
            // a wrap that would not open again is not sent
            NResult.Failed("invalid", 0)
        } finally {
            pair.wipe()
            opened.forEach { (_, tk) -> tk.fill(0) }
        }
    }

    /** The devices asking for [vaultId] (shown with their safety numbers). */
    suspend fun requests(vaultId: String): List<DVaultDevice> = api.vaultDevices(vaultId).valueOrNull().orEmpty().filter { it.state == "pending" }

    /** The safety number of another device (compared on both before approving). */
    fun safetyOf(device: DVaultDevice): String? = runCatching { DriveVaultCrypto.safetyNumber(DriveVaultCrypto.unb64u(device.publicKey), NotesVault.PREFIX) }.getOrNull()

    /** Approves [device]: every key version this phone holds, wrapped for its public key. */
    suspend fun approve(vaultId: String, device: DVaultDevice): NResult<DVaultDevice> = withContext(Dispatchers.IO) {
        ready(vaultId).let { if (it !is NResult.Ok) return@withContext it.notOk() }
        val have = keys.all(vaultId)
        if (have.isEmpty()) return@withContext NResult.Failed("locked", 0)
        val pub = try {
            DriveVaultCrypto.unb64u(device.publicKey)
        } catch (e: DriveVaultException) {
            return@withContext NResult.Failed("invalid", 0)
        }
        if (DriveVaultCrypto.deviceId(pub, NotesVault.PREFIX) != device.deviceId) return@withContext NResult.Failed("invalid", 0)
        val wraps = have.entries.sortedBy { it.key }.map { (v, tk) -> DVaultWrap(v, DriveVaultCrypto.wrapKey(tk, pub, vaultId, v, prefix = NotesVault.PREFIX)).also { tk.fill(0) } }
        // the person compared its number: a later key change includes it without asking
        api.vaultApprove(vaultId, device.deviceId, wraps).also { if (it is NResult.Ok) known.met(vaultId, listOf(device.deviceId)) }
    }

    /** A new Tresor notebook and its recovery key (shown once, before anything is stored). */
    data class Created(val vault: NVault, val notebook: NNotebook?, val recoveryKey: String)

    /** Makes the keys of a new Tresor (the recovery key first, so the person can write it down) — nothing is sent yet. */
    class Draft internal constructor(val id: String, internal val tk: ByteArray, internal val recovery: ByteArray) {
        val recoveryText: String get() = DriveVaultCrypto.formatRecoveryKey(recovery)
        fun wipe() {
            tk.fill(0)
            recovery.fill(0)
        }
    }

    fun draft(): Draft = Draft(DriveVaultCrypto.newVaultId(), DriveVaultCrypto.newVaultKey(), DriveVaultCrypto.randomBytes(32))

    /** `POST vaults` of [draft] named [name] in [area] — call right after the device confirmation. */
    suspend fun create(draft: Draft, name: String, area: String): NResult<Created> = withContext(Dispatchers.IO) {
        // our own copy: closing the dialog meanwhile overwrites the draft
        val tk = draft.tk.copyOf()
        val recovery = draft.recovery.copyOf()
        val at = lockCount.get()
        if (!VaultKeyRing.usable(tk) || !VaultKeyRing.usable(recovery)) return@withContext NResult.Failed("invalid", 0)
        val rec = DriveVaultCrypto.recoveryKeyPair(recovery, NotesVault.PREFIX)
        try {
            val body = JsonObject().apply {
                addProperty("id", draft.id)
                addProperty("area", area)
                addProperty("nameCipher", NotesVault.encryptName(tk, draft.id, 1, name.trim()))
                addProperty("recoveryPub", DriveVaultCrypto.b64u(rec.publicKey))
                addProperty("recoveryAuth", DriveVaultCrypto.recoveryAuth(recovery, NotesVault.PREFIX))
                addProperty("recoveryWrap", DriveVaultCrypto.wrapChecked(tk, rec, draft.id, 1, NotesVault.PREFIX))
                add("device", deviceBody())
                addProperty("wrap", wrapForMe(tk, deviceKey.publicKey(), draft.id, 1))
            }
            when (val r = api.createVault(body)) {
                is NResult.Ok -> {
                    known.made(draft.id, 1, tk)
                    known.met(draft.id, listOf(deviceId()), DriveVaultCrypto.b64u(rec.publicKey))
                    keepSince(at, draft.id, 1, tk)
                    current[draft.id] = r.value.first.keyVersion
                    NResult.Ok(Created(r.value.first, r.value.second, DriveVaultCrypto.formatRecoveryKey(recovery)))
                }
                else -> r.notOk()
            }
        } catch (e: DriveVaultException) {
            NResult.Failed("invalid", 0)
        } finally {
            rec.wipe()
            tk.fill(0)
            recovery.fill(0)
            draft.wipe()
        }
    }

    @Volatile private var rotateAsked: Pair<String, VaultRotateQuestion>? = null

    /** What [rotate] asked for the last time it answered [CODE_DEVICES_CHECK]. */
    fun rotateAsked(vaultId: String): VaultRotateQuestion? = rotateAsked?.takeIf { it.first == vaultId }?.second

    /** A new key is in place; [recoveryKey]: the new recovery key to write down, when there is one. */
    data class Rotated(val vault: NVault, val recoveryKey: String?)

    /** The recovery key is typed once before a new key, so that it goes on fitting: is [text] the one [rotate] asked about? */
    suspend fun sawRecovery(vaultId: String, text: String): Boolean = withContext(Dispatchers.IO) {
        val pub = rotateAsked(vaultId)?.recoveryPub ?: return@withContext false
        val key = try {
            DriveVaultCrypto.parseRecoveryKey(text)
        } catch (e: DriveVaultException) {
            return@withContext false
        }
        val pair = DriveVaultCrypto.recoveryKeyPair(key, NotesVault.PREFIX)
        key.fill(0)
        (DriveVaultCrypto.b64u(pair.publicKey) == pub).also { ok ->
            pair.wipe()
            if (ok) known.met(vaultId, recoveryPub = pub)
        }
    }

    /** A new key for exactly the approved devices (after a member left: `needsRotation`). */
    suspend fun rotate(vaultId: String, compared: Map<String, String> = emptyMap(), freshRecovery: Boolean = false): NResult<Rotated> = withContext(Dispatchers.IO) {
        ready(vaultId).let { if (it !is NResult.Ok) return@withContext it.notOk() }
        val v = api.vault(vaultId)
        if (v !is NResult.Ok) return@withContext v.notOk()
        val vault = v.value
        if (!keys.has(vaultId, vault.keyVersion)) return@withContext NResult.Failed("locked", 0)
        val devices = api.vaultDevices(vaultId)
        if (devices !is NResult.Ok) return@withContext devices.notOk()
        // the new key goes only to devices that were compared here
        val me = deviceId()
        val ask = devices.value.filter { d -> d.state == "approved" && d.deviceId != me && !known.knowsDevice(vaultId, d.deviceId) && compared[d.deviceId].let { it == null || it != safetyOf(d) } }
        val recovery = vault.recoveryPub?.takeIf { !freshRecovery && !known.knowsRecovery(vaultId, it) }
        if (ask.isNotEmpty() || recovery != null) {
            rotateAsked = vaultId to VaultRotateQuestion(ask, recovery)
            return@withContext NResult.Failed(CODE_DEVICES_CHECK, 0)
        }
        val before = writeKey(vaultId).let { if (it is NResult.Ok && it.value.version == vault.keyVersion) it.value else return@withContext NResult.Failed("locked", 0) }
        val next = vault.keyVersion + 1
        val at = lockCount.get()
        val tk = DriveVaultCrypto.newVaultKey()
        val recoveryKey = if (freshRecovery) DriveVaultCrypto.randomBytes(32) else null
        try {
            val part = try {
                recoveryKey?.let { DriveVaultRotation.recovery(it, vaultId, keys.all(vaultId) + (next to tk), next, prefix = NotesVault.PREFIX) }
            } catch (e: DriveVaultException) {
                return@withContext NResult.Failed(e.code, 0)
            }
            val body = try {
                DriveVaultRotation.rotateBody(tk, vaultId, next, devices.value, vault.recoveryPub, part, prefix = NotesVault.PREFIX, before = before.tk)
            } catch (e: DriveVaultException) {
                return@withContext NResult.Failed(e.code, 0)
            }
            when (val r = api.vaultRotate(vaultId, body)) {
                is NResult.Ok -> {
                    known.made(vaultId, next, tk)
                    known.met(vaultId, devices.value.filter { it.state == "approved" }.map { it.deviceId }, part?.pub)
                    askedAt.remove(vaultId)
                    keepSince(at, vaultId, next, tk)
                    current[vaultId] = r.value.keyVersion
                    NResult.Ok(Rotated(r.value, recoveryKey?.let(DriveVaultCrypto::formatRecoveryKey)))
                }
                else -> r.notOk()
            }
        } finally {
            tk.fill(0)
            recoveryKey?.fill(0)
        }
    }

    // ── text ────────────────────────────────────────────────

    fun keyVersion(vaultId: String): Int? = current[vaultId] ?: keys.newest(vaultId)

    /** A name cipher (the notebook's, a note's title, an attachment's) with the keys in memory; null while locked. */
    fun name(vaultId: String, cipher: String?): String? {
        if (cipher == null) return null
        shown.intValue
        if (!unlocked(vaultId)) return null
        names[cipher]?.let { return it }
        return runCatching { NotesVault.decryptName(keyFn(vaultId), vaultId, cipher) }.getOrNull()?.also { names[cipher] = it }
    }

    /** A note's Markdown; null while locked or not readable. */
    fun text(vaultId: String, cipher: String?): String? {
        if (cipher == null || !unlocked(vaultId)) return null
        return runCatching { NotesVault.decryptText(keyFn(vaultId), vaultId, cipher) }.getOrNull()
    }

    /** Title and text → `{ titleCipher, cipher, keyVersion }` with the current key; null while locked. */
    fun seal(vaultId: String, title: String, body: String): Triple<String, String, Int>? {
        val (v, tk) = writeKey(vaultId).valueOrNull()?.let { it.version to it.tk } ?: return null
        touch()
        return Triple(NotesVault.encryptName(tk, vaultId, v, title.ifBlank { " " }), NotesVault.encryptText(tk, vaultId, v, body), v)
    }

    /** What a text sealed with version [v] goes into the outbox with: the keys of then, compared before it is sent ([NotizenOutbox.sealedWith]). */
    fun sealedWith(vaultId: String, v: Int): JsonObject? = wraps[vaultId]?.get(v)?.let { w ->
        JsonObject().apply { addProperty("id", vaultId); addProperty("device", deviceId()); addProperty("wrap", w) }
    }

    /**
     * As [seal], for text that stays on this phone while its Tresor locks: also when a person has yet to look at the key. Whether
     * it may be sent as it is, is the second part.
     */
    fun sealHere(vaultId: String, title: String, body: String): Pair<Triple<String, String, Int>, Boolean>? {
        seal(vaultId, title, body)?.let { return it to true }
        val v = keyVersion(vaultId) ?: return null
        val tk = tk(vaultId, v) ?: return null
        return Triple(NotesVault.encryptName(tk, vaultId, v, title.ifBlank { " " }), NotesVault.encryptText(tk, vaultId, v, body), v) to false
    }

    /** An attachment's bytes and name → ciphertext and name cipher; null while locked. */
    fun sealFile(vaultId: String, bytes: ByteArray, name: String): Pair<ByteArray, String>? {
        val (v, tk) = writeKey(vaultId).valueOrNull()?.let { it.version to it.tk } ?: return null
        touch()
        return NotesVault.encryptBytes(tk, vaultId, v, bytes) to NotesVault.encryptName(tk, vaultId, v, name)
    }

    fun openFile(vaultId: String, cipher: ByteArray): ByteArray? =
        if (!unlocked(vaultId)) null else runCatching { NotesVault.decryptBytes(keyFn(vaultId), vaultId, cipher) }.getOrNull()

    companion object {
        const val CODE_AUTH = "auth_required"
        const val CODE_NO_LOCK = "no_screen_lock"
        /** The Tresor has a key a person has to look at first ([keyQuestion]). */
        const val CODE_KEY_CHECK = "vault_key_check"
        /** What this phone knows of the keys cannot be read at the moment. */
        const val CODE_KEY_HOLD = "vault_key_hold"
        /** Before a new key: devices or a recovery key to confirm ([rotateAsked]). */
        const val CODE_DEVICES_CHECK = "vault_devices_check"
        private const val KNOWN_ALIAS = "gatecontrol_notizen_vault_known"
        private const val KEYS_MS = 30_000L
        private const val KEYSTORE_ALIAS = "gatecontrol_notizen_vault_device"
        private const val AUTH_ALIAS = "gatecontrol_notizen_vault_device_auth"
        /** As the portal: the keys go after 15 minutes without use. */
        private const val IDLE_MS = 15 * 60_000L
    }
}
