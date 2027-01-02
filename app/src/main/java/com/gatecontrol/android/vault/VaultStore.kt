package com.gatecontrol.android.vault

import android.content.Context
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.dataOwner
import com.gatecontrol.android.data.signIn
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The device's copy of the server's Vault data — still encrypted, exactly as the server sent it — plus the outbox of
 * saves made offline. Pure and immutable: [VaultStore] persists it, [merge] applies a sync page. Unit-tested.
 */
data class VaultState(
    val account: VaultCrypto.Account? = null,
    /** Vault is set up for this person (known after the first answer of GET account). */
    val known: Boolean = false,
    /** The server's change counter after the last complete sync. */
    val seq: Long = 0,
    val vaults: List<VVault> = emptyList(),
    val items: Map<String, VItem> = emptyMap(),
    /** Saves not yet confirmed by the server, oldest first; one per entry (the latest wins). */
    val outbox: List<VaultJson.SaveItem> = emptyList(),
    val lastSyncMs: Long = 0,
    /** The server does not know the account of this copy: [GONE_NONE] or [GONE_OTHER]. Nothing here goes for that. */
    val gone: String? = null,
    /** Vaults whose older entries are still to be fetched, all of them: kept until that went through to the end. */
    val toFetch: Set<String> = emptySet(),
    /** This app has a record of the keys it knows ([VaultTrust]); then a missing one was lost. */
    val hadKeys: Boolean = false,
    /** The vaults as a version without that record left them: until the first unlock, which learns their keys from here. */
    val before: List<VVault>? = null,
) {
    fun vault(id: String) = vaults.firstOrNull { it.id == id }

    /**
     * The server's answer about the account. "None" (a backup from before it was made was brought back), or one with another
     * key, never touches the copy: it stays readable with its own master password.
     */
    fun withAccount(now: VaultCrypto.Account?): VaultState = when {
        account == null -> copy(account = now, known = true, gone = null)
        now == null -> copy(gone = GONE_NONE)
        now.publicKey != account.publicKey -> copy(gone = GONE_OTHER)
        else -> copy(account = now, known = true, gone = null)
    }

    /** What may be sent now: nothing while the account is [gone], nor of a vault the server does not list. */
    fun sendable(): List<VaultJson.SaveItem> = if (gone != null) emptyList() else outbox.filter { o -> vault(o.vaultId)?.missing != true }

    /** The vault [id] with everything of it, here only. */
    fun without(id: String): VaultState =
        copy(vaults = vaults.filter { it.id != id }, items = items.filterValues { it.vaultId != id }, outbox = outbox.filter { it.vaultId != id })

    /**
     * Applies one page of GET sync. Its vault list is always complete. A vault not in it that the server says ended goes, with
     * its entries; only what was never sent stays until the person has seen it. Missing without that (a backup from before
     * it was made was brought back, an older plugin), everything of it stays, to be read ([VVault.missing]).
     */
    fun merge(page: VSync, nowMs: Long): VaultState {
        val listed = page.vaults.map { it.id }.toSet()
        // (the very first fetch brings all of them anyway)
        val new = if (seq > 0) listed - vaults.filter { !it.missing }.map { it.id }.toSet() else emptySet()
        val missing = vaults.filter { it.id !in listed }.mapNotNull { v ->
            val ended = v.ended || v.id in page.ended
            if (!ended || outbox.any { it.vaultId == v.id }) v.copy(missing = true, ended = ended) else null
        }
        val kept = missing.map { it.id }.toSet()
        val whole = listed + missing.filter { !it.ended }.map { it.id }
        val items = this.items.filterValues { it.vaultId in whole }.toMutableMap()
        for (i in page.items) {
            val cur = items[i.id]
            if (cur != null && i.seq < cur.seq) continue
            // a tombstone: every copy goes; an unsent change of it stays, and becomes an entry of its own when it is refused
            if (i.purged) {
                items.remove(i.id)
            } else {
                items[i.id] = i
            }
        }
        return copy(
            account = page.account ?: account,
            known = true,
            vaults = page.vaults + missing,
            items = items,
            outbox = outbox.filter { it.vaultId in listed || it.vaultId in kept },
            lastSyncMs = nowMs,
            toFetch = toFetch.filter { it in listed }.toSet() + new,
        )
    }

    /** A save put into the outbox (replacing an earlier one of the same entry, keeping its base revision). */
    fun queue(save: VaultJson.SaveItem): VaultState {
        val earlier = outbox.firstOrNull { it.id == save.id }
        val next = if (earlier != null) save.copy(baseRev = earlier.baseRev) else save
        return copy(outbox = outbox.filter { it.id != save.id } + next)
    }

    fun toJson(owner: String) = JsonObject().apply {
        addProperty("v", 1)
        addProperty("owner", owner)
        addProperty("known", known)
        account?.let { add("account", VaultJson.accountJson(it)) }
        addProperty("seq", seq)
        addProperty("lastSyncMs", lastSyncMs)
        gone?.let { addProperty("gone", it) }
        add("toFetch", JsonArray().also { a -> toFetch.forEach { a.add(it) } })
        addProperty("hadKeys", hadKeys)
        before?.let { b -> add("before", JsonArray().also { a -> b.forEach { a.add(VaultJson.vaultJson(it)) } }) }
        add("missing", JsonArray().also { a -> vaults.filter { it.missing }.forEach { a.add(it.id) } })
        add("ended", JsonArray().also { a -> vaults.filter { it.ended }.forEach { a.add(it.id) } })
        add("vaults", JsonArray().also { a -> vaults.forEach { a.add(VaultJson.vaultJson(it)) } })
        add("items", JsonArray().also { a -> items.values.forEach { a.add(VaultJson.itemJson(it)) } })
        add("outbox", JsonArray().also { a -> outbox.forEach { a.add(VaultJson.saveItemJson(it)) } })
    }

    companion object {
        fun fromJson(o: JsonObject, owner: String): VaultState? {
            if (o.int("v") != 1 || o.str("owner") != owner) return null
            fun ids(k: String) = o.arr(k)?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString }?.toSet().orEmpty()
            val missing = ids("missing")
            val ended = ids("ended")
            return VaultState(
                account = o.obj("account")?.let { VaultJson.account(it) },
                known = o.bool("known") == true,
                seq = o.long("seq") ?: 0,
                vaults = o.arr("vaults")?.mapNotNull { VaultJson.vault(it.objOrNull()) }?.map { if (it.id in missing) it.copy(missing = true, ended = it.id in ended) else it }.orEmpty(),
                items = o.arr("items")?.mapNotNull { VaultJson.item(it.objOrNull()) }?.associateBy { it.id }.orEmpty(),
                outbox = o.arr("outbox")?.mapNotNull { VaultJson.saveItem(it.objOrNull()) }.orEmpty(),
                lastSyncMs = o.long("lastSyncMs") ?: 0,
                gone = o.str("gone")?.takeIf { it == GONE_NONE || it == GONE_OTHER },
                toFetch = ids("toFetch"),
                hadKeys = o.bool("hadKeys") == true,
                before = o.arr("before")?.mapNotNull { VaultJson.vault(it.objOrNull()) },
            ).let { s -> if (o.has("hadKeys")) s else s.copy(before = s.vaults) }.let { s ->
                // a copy of an earlier version: a vault may have stayed empty or half fetched there — all once more
                if (o.has("toFetch") || s.seq == 0L) s else s.copy(toFetch = s.vaults.filter { !it.missing }.map { it.id }.toSet())
            }
        }

        const val GONE_NONE = "none"
        const val GONE_OTHER = "other"
    }
}

/**
 * Persists [VaultState] per server and token (another login never sees this one's copy) in the app's private files.
 * Everything in it is either end-to-end encrypted or metadata the server holds anyway (ids, revisions, member names).
 */
@Singleton
class VaultStore @Inject constructor(
    @ApplicationContext context: Context,
    /** The sign-in the copy belongs to (`withSignIn`). */
    val setupRepository: SetupRepository,
) {
    private val dir = File(context.filesDir, "vault")

    fun owner(): String = setupRepository.signIn().owner

    private fun file(owner: String) = File(dir, "state-$owner.json")

    /** [owner]: as the caller looked it up, so its copy is never taken for an empty one because of a second look. */
    @Synchronized
    fun load(owner: String): VaultState {
        if (owner.isEmpty()) return VaultState()
        val f = file(owner)
        if (!f.exists()) return VaultState()
        return runCatching { VaultState.fromJson(JsonParser.parseString(f.readText()).asJsonObject, owner) }
            .onFailure { Timber.w("Vault: local copy unreadable (%s)", it.javaClass.simpleName) }
            .getOrNull() ?: VaultState()
    }

    @Synchronized
    fun save(state: VaultState, owner: String) {
        // Another sign-in meanwhile: the former one's entries are not written into its copy.
        // (Not readable for a moment: the file is [owner]'s own, so it is written.)
        if (owner.isEmpty() || setupRepository.dataOwner().let { it != null && it != owner }) return
        dir.mkdirs()
        val tmp = File(dir, "state-$owner.json.tmp")
        tmp.writeText(state.toJson(owner).toString())
        if (!tmp.renameTo(file(owner))) {
            file(owner).delete()
            tmp.renameTo(file(owner))
        }
    }

    /** Forget this login's copy (account deleted, logged out). */
    @Synchronized
    fun clear() {
        val owner = owner()
        if (owner.isNotEmpty()) file(owner).delete()
    }
}
