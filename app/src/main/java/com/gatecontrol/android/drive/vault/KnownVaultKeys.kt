package com.gatecontrol.android.drive.vault

import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.vault.VaultCheck
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.AEADBadTagException

/** What a person has to look at before a vault folder or Tresor goes on: [code] names the key that is shown. */
data class VaultKeyQuestion(val check: VaultCheck, val code: String, val denied: Boolean)

/** Before a new key: the devices whose number was never compared here, and the recovery key ([recoveryPub]) when it is one never seen here. */
data class VaultRotateQuestion(val devices: List<DVaultDevice>, val recoveryPub: String?)

/**
 * What this phone knows of the keys of Drive's vault folders, or of the Tresor notebooks ([prefix]) — prints only, never a key.
 * Everything is readable with whatever key opens it. New names and files take the vault's present key only when it is one this
 * phone knows: made here, there when the vault came to this phone, handed on by a holder of the one before
 * ([DriveVaultCrypto.follows]), or confirmed by a person ([confirm]). [seal] and [unseal] protect the file.
 */
internal class KnownVaultKeys(
    private val file: File,
    private val prefix: String,
    private val seal: (ByteArray) -> ByteArray,
    private val unseal: (ByteArray) -> ByteArray,
) {
    /** A key of the vault as it was opened: its version, the wrap it came in, the key. */
    class Opened(val version: Int, val wrap: String?, val tk: ByteArray)

    private class Vault {
        /** "version:print" of the keys that may be written with, or could be before another one was confirmed. */
        val known = LinkedHashSet<String>()
        /** The one of [known] that counted last as the vault's key. */
        var top: String? = null
        /** Devices approved or compared on this phone, and recovery keys it saw. */
        val devices = LinkedHashSet<String>()
        val recovery = LinkedHashSet<String>()
        /** Keys a person here said nobody made. */
        val denied = LinkedHashSet<String>()
    }

    private var vaults: HashMap<String, Vault>? = null
    /** The record was damaged once: a vault without one of its own is asked about, not taken as new. */
    private var lost = false

    private fun print(version: Int, tk: ByteArray): String =
        "$version:" + MessageDigest.getInstance("SHA-256").apply { update("$prefix:known-key:".toByteArray()) }.digest(tk).joinToString("") { "%02x".format(it) }.take(32)

    private fun version(print: String) = print.substringBefore(':').toInt()

    /** Null: it cannot be read for a moment; then nothing is learned or written. */
    private fun all(): HashMap<String, Vault>? {
        vaults?.let { return it }
        if (!file.exists()) return HashMap<String, Vault>().also { vaults = it }
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            Timber.w("%s: known keys not readable now (%s)", prefix, e.javaClass.simpleName)
            return null
        }
        val plain = try {
            unseal(bytes)
        } catch (e: Exception) {
            // (too short, or another checksum: the file itself is not right; anything else is the Keystore, for a moment)
            if (e !is AEADBadTagException && e !is IllegalArgumentException) {
                Timber.w("%s: known keys not readable now (%s)", prefix, e.javaClass.simpleName)
                return null
            }
            null
        }
        val read = runCatching {
            val o = JsonParser.parseString(plain!!.decodeToString()).asJsonObject
            require(o.get("v").asInt == 1)
            lost = o.get("lost")?.asBoolean == true
            val m = HashMap<String, Vault>()
            for ((id, e) in o.getAsJsonObject("vaults").entrySet()) m[id] = Vault().apply {
                val x = e.asJsonObject
                fun into(name: String, set: MutableSet<String>) = x.getAsJsonArray(name)?.forEach { set += it.asString }
                into("known", known)
                into("devices", devices)
                into("recovery", recovery)
                into("denied", denied)
                top = x.get("top")?.asString?.takeIf { it in known }
            }
            m
        }.getOrElse {
            Timber.w("%s: known keys damaged, asked again", prefix)
            lost = true
            HashMap()
        }
        return read.also { vaults = it }
    }

    private fun save() {
        val m = vaults ?: return
        val o = JsonObject().apply {
            addProperty("v", 1)
            if (lost) addProperty("lost", true)
            add("vaults", JsonObject().also { all ->
                for ((id, v) in m) all.add(id, JsonObject().apply {
                    fun put(name: String, set: Collection<String>) = add(name, JsonArray().also { a -> set.toList().takeLast(MAX).forEach(a::add) })
                    put("known", v.known)
                    put("devices", v.devices)
                    put("recovery", v.recovery)
                    put("denied", v.denied)
                    v.top?.let { addProperty("top", it) }
                })
            })
        }
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use {
                it.write(seal(o.toString().toByteArray()))
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("rename")
        } catch (e: Exception) {
            Timber.w("%s: known keys not written (%s)", prefix, e.javaClass.simpleName)
        }
    }

    /**
     * The vault's keys were opened ([keys], [current]: the version the server names as the present one; [mine]: this device's
     * public key). The first time all of them are known; later those that follow the one that counted last, one after the other.
     */
    @Synchronized
    fun opened(vaultId: String, keys: List<Opened>, current: Int, mine: ByteArray) {
        val m = all() ?: return
        val byVersion = keys.associateBy { it.version }
        val now = byVersion[current] ?: return
        val new = vaultId !in m
        val v = m.getOrPut(vaultId) { Vault() }
        val before = v.known.toList() to v.top
        if (v.known.isEmpty() && v.denied.isEmpty() && !lost) {
            keys.forEach { v.known += print(it.version, it.tk) }
            v.top = print(now.version, now.tk)
        } else {
            var at = v.top?.let { t -> byVersion[version(t)]?.takeIf { print(it.version, it.tk) == t } }
            while (at != null && at.version < current) {
                val from = at.tk
                at = byVersion[at.version + 1]?.takeIf { n -> n.wrap != null && DriveVaultCrypto.follows(n.wrap, n.tk, mine, from, vaultId, n.version, prefix) }
                if (at != null) {
                    v.known += print(at.version, at.tk)
                    v.top = print(at.version, at.tk)
                }
            }
            if (v.top == null && print(now.version, now.tk) in v.known) v.top = print(now.version, now.tk)
        }
        if (new || before != v.known.toList() to v.top) save()
    }

    /** The vault's keys were seen here from the server; before that (opened without a connection) nothing is asked and nothing written. */
    @Synchronized
    fun learned(vaultId: String): Boolean = all()?.get(vaultId)?.let { it.known.isNotEmpty() || it.denied.isNotEmpty() || lost } == true

    /** What a person has to look at before the present key ([version], [tk]) is written with; null: nothing. */
    @Synchronized
    fun check(vaultId: String, version: Int, tk: ByteArray): VaultCheck? {
        val m = all() ?: return null
        if (!learned(vaultId) && !lost) return null
        val v = m[vaultId] ?: return VaultCheck.KEY
        val p = print(version, tk)
        return if (p == v.top) null else if (p in v.known) VaultCheck.EARLIER else VaultCheck.KEY
    }

    /** May it be written with? False also while the record cannot be read. */
    @Synchronized
    fun writable(vaultId: String, version: Int, tk: ByteArray): Boolean = all()?.get(vaultId)?.top == print(version, tk)

    /** The record cannot be read at the moment. */
    val onHold: Boolean @Synchronized get() = all() == null

    /** Which key is asked about; nothing of the key itself. */
    fun code(version: Int, tk: ByteArray): String = print(version, tk)

    @Synchronized
    fun denied(vaultId: String, version: Int, tk: ByteArray): Boolean = check(vaultId, version, tk) != null && print(version, tk) in all()?.get(vaultId)?.denied.orEmpty()

    /** A person said who made the key shown as [code] — or, [deny], that nobody did. False: it is another one by now. */
    @Synchronized
    fun confirm(vaultId: String, version: Int, tk: ByteArray, code: String, deny: Boolean = false): Boolean {
        val m = all() ?: return false
        val p = print(version, tk)
        if (p != code || check(vaultId, version, tk) == null) return false
        val v = m.getOrPut(vaultId) { Vault() }
        if (deny) {
            v.denied += p
        } else {
            v.denied -= p
            v.known += p
            v.top = p
        }
        save()
        return true
    }

    /** A key made on this phone that the server took: it is the vault's now. */
    @Synchronized
    fun made(vaultId: String, version: Int, tk: ByteArray) {
        val v = (all() ?: return).getOrPut(vaultId) { Vault() }
        v.known += print(version, tk)
        v.top = print(version, tk)
        save()
    }

    /** Devices whose number a person here compared (or that are this phone itself), and a recovery key that was seen here. */
    @Synchronized
    fun met(vaultId: String, devices: Collection<String> = emptyList(), recoveryPub: String? = null) {
        val v = (all() ?: return).getOrPut(vaultId) { Vault() }
        val n = v.devices.size + v.recovery.size
        v.devices += devices
        recoveryPub?.let { v.recovery += it }
        if (v.devices.size + v.recovery.size != n) save()
    }

    @Synchronized
    fun knowsDevice(vaultId: String, deviceId: String): Boolean = deviceId in all()?.get(vaultId)?.devices.orEmpty()

    @Synchronized
    fun knowsRecovery(vaultId: String, pub: String): Boolean = pub in all()?.get(vaultId)?.recovery.orEmpty()

    @Synchronized
    fun drop(vaultId: String) {
        if (all()?.remove(vaultId) != null) save()
    }

    private companion object {
        const val MAX = 200
    }
}
