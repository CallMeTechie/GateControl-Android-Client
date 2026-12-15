package com.gatecontrol.android.drive.vault

import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultBlocking
import com.gatecontrol.android.drive.DVaultDeleted
import com.gatecontrol.android.drive.DVaultSummary
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveJson
import com.gatecontrol.android.drive.DriveOfflineStore
import com.gatecontrol.android.drive.notOk
import com.gatecontrol.android.drive.vault.DriveVaultCrypto.DriveVaultException
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Tresor löschen" (Drive 1.35, feature `vaultDelete`): a vault goes **at once and for good** — no trash, no undo. The
 * server wants the write right and one way: this device's proof (`POST vaults/<id>/challenge` opened with the device key,
 * as for "Nur auf diesem Gerät"), the recovery key's proof, or nothing but the confirmation — for a manager (until Drive
 * 1.36 only of a vault without any approved device) and, since Drive 1.37 (`vaultPurge`), for a person with any approved
 * device of the vault (`member`). After it (here, by a live event or by a push) [forget] removes everything of the vault on this
 * phone: the offline copies, the keys in memory, the remembered name and the folders kept only here.
 */
@Singleton
class DriveVaultDelete internal constructor(
    private val api: DriveApi,
    private val keys: Keys,
    private val local: DriveVaultLocalStore,
    /** The offline copies of the vault and what opening it without a connection needs (wrapped keys, listings). */
    private val dropOffline: (String) -> Unit,
) {
    /** What the delete needs of the vault session (faked in the tests). */
    interface Keys {
        fun deviceId(): String
        /** This phone's device key pair (throws [DriveVaultDeviceKey.AuthRequired] without the person's confirmation). */
        fun keyPair(): DriveVaultCrypto.KeyPair
        /** The vault's keys in memory, its names: forgotten. */
        fun forget(vaultId: String)
    }

    @Inject constructor(api: DriveApi, session: DriveVaultSession, local: DriveVaultLocalStore, offline: DriveOfflineStore) : this(
        api = api,
        keys = object : Keys {
            override fun deviceId() = session.deviceId()
            override fun keyPair() = session.deviceKeyPair()
            override fun forget(vaultId: String) = session.forget(vaultId)
        },
        local = local,
        dropOffline = { offline.vaultRevoked(it) },
    )

    private val _gone = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** A vault is gone (deleted here, or elsewhere — live event or push): an open page of it closes, the menu loads again. */
    val gone: SharedFlow<String> = _gone.asSharedFlow()

    private val deletedHere = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** [vaultId] was deleted from this phone (its page says nothing more: the question's own message names it). */
    fun deletedHere(vaultId: String): Boolean = vaultId in deletedHere

    suspend fun summary(vaultId: String): DResult<DVaultSummary> = api.vaultSummary(vaultId)

    /** Whether THIS device is approved for [vault] (`GET keys`; without an answer the vault's own list of my devices). */
    suspend fun approvedHere(vault: DVault): Boolean {
        val did = runCatching { keys.deviceId() }.getOrNull() ?: return false
        return when (val r = api.vaultKeys(vault.id, did)) {
            is DResult.Ok -> r.value.state == "approved"
            else -> vault.myDevices.any { it.deviceId == did && it.state == "approved" }
        }
    }

    /** The outcome of [delete]. */
    sealed class Outcome {
        data class Deleted(val deleted: DVaultDeleted) : Outcome()
        /** `409 local_only`: folders of "Nur auf diesem Gerät" are in the way (nothing was used up). */
        data class Blocked(val folders: List<DVaultBlocking>) : Outcome()
        /** [code] as [DriveVaultDeleteLogic.errorCode] names it. */
        data class Failed(val code: String) : Outcome()
    }

    /**
     * Deletes [vault] the [way] chosen ([DVaultSummary.WAY_DEVICE], `recovery` with the written-down key [recoveryText],
     * `manage`, `member`). A proof refused as old or used is asked once more with a new challenge. Deleted: [forget] ran already.
     */
    suspend fun delete(vault: DVault, way: String, recoveryText: String? = null): Outcome = withContext(Dispatchers.IO) {
        var last: Outcome = Outcome.Failed("failed")
        for (attempt in 0 until PROOF_TRIES) {
            val body = when (val b = body(vault, way, recoveryText)) {
                is DResult.Ok -> b.value
                else -> return@withContext Outcome.Failed(DriveVaultDeleteLogic.errorCode(b))
            }
            when (val r = api.vaultDelete(vault.id, body)) {
                is DResult.Ok -> {
                    deletedHere += vault.id
                    forget(vault.id)
                    return@withContext Outcome.Deleted(r.value)
                }
                is DResult.Failed -> {
                    DriveJson.vaultDeleteBlocked(r.body)?.let { return@withContext Outcome.Blocked(it) }
                    val code = DriveVaultDeleteLogic.errorCode(r)
                    // gone already (deleted elsewhere): nothing of it stays here either
                    if (code == DriveVaultDeleteLogic.ERR_GONE) forget(vault.id)
                    last = Outcome.Failed(code)
                    // a challenge is good for 60 seconds and once: one more try with a fresh one
                    if (code != DriveVaultDeleteLogic.ERR_PROOF || way != DVaultSummary.WAY_DEVICE) return@withContext last
                }
                else -> return@withContext Outcome.Failed(DriveVaultDeleteLogic.errorCode(r))
            }
        }
        last
    }

    /** The body of the delete for [way]; Failed(`recovery_key`) for a key of another shape or another vault. */
    private suspend fun body(vault: DVault, way: String, recoveryText: String?): DResult<JsonObject> = when (way) {
        DVaultSummary.WAY_DEVICE -> {
            val did = keys.deviceId()
            when (val c = api.vaultChallenge(vault.id, did)) {
                is DResult.Ok -> when (val p = proof(c.value, vault.id, did)) {
                    is DResult.Ok -> DResult.Ok(DriveJson.vaultDeleteBody(deviceId = did, proof = p.value))
                    else -> p.notOk()
                }
                else -> c.notOk()
            }
        }
        DVaultSummary.WAY_RECOVERY -> {
            val auth = recoveryAuth(vault, recoveryText.orEmpty())
            if (auth == null) DResult.Failed("recovery_key", 0) else DResult.Ok(DriveJson.vaultDeleteBody(recoveryAuth = auth))
        }
        else -> DResult.Ok(DriveJson.vaultDeleteBody())
    }

    /** The challenge opened with the device key → the proof; Failed(`auth_required`) without the person's confirmation. */
    private fun proof(challenge: String, vaultId: String, deviceId: String): DResult<String> {
        val pair = try {
            keys.keyPair()
        } catch (e: DriveVaultDeviceKey.AuthRequired) {
            return DResult.Failed(DriveVaultSession.CODE_AUTH, 0)
        } catch (e: DriveVaultDeviceKey.NoScreenLock) {
            return DResult.Failed(DriveVaultSession.CODE_NO_LOCK, 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return DResult.Failed("decrypt", 0)
        }
        return try {
            DResult.Ok(DriveVaultCrypto.openProof(challenge, pair, vaultId, deviceId))
        } catch (e: DriveVaultException) {
            DResult.Failed("decrypt", 0)
        } finally {
            pair.wipe()
        }
    }

    /** The recovery key's proof, when [text] is a recovery key of this vault (checked against its public key when known). */
    private fun recoveryAuth(vault: DVault, text: String): String? {
        val key = try {
            DriveVaultCrypto.parseRecoveryKey(text)
        } catch (e: DriveVaultException) {
            return null
        }
        return try {
            val pub = vault.recoveryPub
            if (pub != null) {
                val pair = DriveVaultCrypto.recoveryKeyPair(key)
                val same = DriveVaultCrypto.b64u(pair.publicKey) == pub
                pair.wipe()
                if (!same) return null
            }
            DriveVaultCrypto.recoveryAuth(key)
        } finally {
            key.fill(0)
        }
    }

    /**
     * The vault [vaultId] is gone (deleted here or elsewhere): its offline copies, its keys in memory, its remembered
     * name and the folders of "Nur auf diesem Gerät" go from this phone at once; open pages of it close ([gone]).
     */
    suspend fun forget(vaultId: String) = withContext(Dispatchers.IO) {
        if (DriveJson.vaultId(vaultId) == null) return@withContext
        runCatching { keys.forget(vaultId) }.onFailure { Timber.w("Drive vault: keys not forgotten (%s)", it.javaClass.simpleName) }
        runCatching { dropOffline(vaultId) }.onFailure { Timber.w("Drive vault: offline copies not dropped (%s)", it.javaClass.simpleName) }
        runCatching { local.removeVault(vaultId) }.onFailure { Timber.w("Drive vault: local folders not removed (%s)", it.javaClass.simpleName) }
        _gone.tryEmit(vaultId)
    }

    private companion object {
        /** A refused proof (old or used) is asked once more. */
        const val PROOF_TRIES = 2
    }
}

/** The pure rules of "Tresor löschen" (unit-tested): which way, what to type, when the button works, the error texts' codes. */
object DriveVaultDeleteLogic {
    const val ERR_DEVICE = "vault_delete_device"
    const val ERR_PROOF = "vault_delete_proof"
    const val ERR_RECOVERY = "vault_delete_recovery"
    const val ERR_MANAGE = "vault_delete_manage"
    const val ERR_FORBIDDEN = "vault_delete_forbidden"
    const val ERR_GONE = "vault_delete_gone"
    const val ERR_CONFIRM = "vault_delete_confirm"

    /**
     * The way of this phone: its own device when it is approved here and can be opened ([canUnlock]: a screen lock),
     * else (Drive 1.37) the person's other approved device (`member`: only the confirmation, also from a phone that is
     * not approved), else a manager's (until Drive 1.36 only a vault without approved devices), else the recovery key;
     * null: none — the person cannot delete it.
     */
    fun way(summary: DVaultSummary, approvedHere: Boolean, canUnlock: Boolean): String? = when {
        DVaultSummary.WAY_DEVICE in summary.ways && approvedHere && canUnlock -> DVaultSummary.WAY_DEVICE
        DVaultSummary.WAY_MEMBER in summary.ways -> DVaultSummary.WAY_MEMBER
        DVaultSummary.WAY_MANAGE in summary.ways -> DVaultSummary.WAY_MANAGE
        DVaultSummary.WAY_RECOVERY in summary.ways -> DVaultSummary.WAY_RECOVERY
        else -> null
    }

    /** Folders of "Nur auf diesem Gerät" stop the delete (not for a vault without approved devices: none can bring them back). */
    fun blocked(summary: DVaultSummary): Boolean = summary.local.isNotEmpty() && !summary.keyless

    /**
     * What is typed to confirm: the vault's name (only readable with its key — the device way, or the way `member` while
     * the vault is open here), else [word] („LÖSCHEN“).
     */
    fun confirmWord(way: String, name: String?, word: String): String =
        if (byName(way) && !name.isNullOrBlank()) name else word

    /** The ways whose question may ask for the vault's name (when this phone can read it). */
    fun byName(way: String): Boolean = way == DVaultSummary.WAY_DEVICE || way == DVaultSummary.WAY_MEMBER

    /** The typed text is the word (trimmed, the same Unicode form). */
    fun matches(typed: String, word: String): Boolean =
        word.isNotBlank() && Normalizer.normalize(typed.trim(), Normalizer.Form.NFC) == Normalizer.normalize(word.trim(), Normalizer.Form.NFC)

    /** "Endgültig löschen" works: the word typed, and for the recovery way a key in its field. */
    fun ready(way: String, typed: String, word: String, recovery: String): Boolean =
        matches(typed, word) && (way != DVaultSummary.WAY_RECOVERY || recovery.isNotBlank())

    /** A refused step as one code for the texts (`vault_delete_*`, `offline`, `auth_required`, or the server's code). */
    fun errorCode(r: DResult<*>): String = when (r) {
        is DResult.Ok -> "failed"
        DResult.Offline -> "offline"
        DResult.NotConfigured -> "not_configured"
        is DResult.Failed -> when {
            r.code == "recovery_key" -> ERR_RECOVERY
            r.code == "not_found" || r.http == 404 -> ERR_GONE
            r.code == "invalid" && r.http == 400 -> ERR_CONFIRM
            r.code == "forbidden" || r.http == 403 -> when (DriveJson.reason(r.body)) {
                "device" -> ERR_DEVICE
                "proof" -> ERR_PROOF
                "recovery_auth" -> ERR_RECOVERY
                "manage" -> ERR_MANAGE
                else -> ERR_FORBIDDEN
            }
            else -> r.code
        }
    }
}
