package com.gatecontrol.android.vault

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest

/**
 * What this app remembers about the keys of the vaults. Everything is readable with whatever key opens it; written is only
 * with one of these. Kept as one text wrapped with the user key (AD [AD]): it opens only for this account, and nothing but
 * the apps of this account writes it. Local only, not part of the plugin's format. Not thread-safe: [VaultSession] guards it.
 */
class VaultTrust {
    /** [use]: one of [READ], [WRITE], [CONFIRMED], [REPLACED]. */
    class Known(val rev: Int, val key: ByteArray, var use: Int) {
        val writes: Boolean get() = use == WRITE || use == CONFIRMED
    }

    private class Vault {
        /** In the order they were learned. */
        val keys = ArrayList<Known>()
        /** User id → public key (base64url) that a person here compared for this vault. */
        val people = LinkedHashMap<Int, String>()
        /** [codeOf] of keys a person here said nobody made. */
        val denied = ArrayList<String>()
        /** [codeOf] of keys made here for a change the server never answered: none of them may be the vault's. */
        val tried = ArrayList<String>()
        /** [codeOf] of the key that counted last: the server named it as the vault's, and it may be written with. */
        var top: String? = null
        /** [codeOf] of the keys the server names now: never given up for want of room. Not written. */
        var named = emptySet<String>()
    }

    /** The personal vault: it keeps its key and its kind. */
    var personal: String? = null
    /** The own user id. */
    var me: Int? = null
    private val vaults = LinkedHashMap<String, Vault>()

    val isEmpty: Boolean get() = vaults.isEmpty()

    fun knows(id: String): Boolean = id in vaults

    fun keysOf(id: String): List<Known> = vaults[id]?.keys.orEmpty()

    private fun find(id: String, rev: Int, key: ByteArray): Known? = keysOf(id).firstOrNull { it.rev == rev && same(it.key, key) }

    /** Remembers [key] as generation [rev] of vault [id]; true when it is new. */
    fun add(id: String, rev: Int, key: ByteArray, use: Int = WRITE): Boolean {
        val v = vaults.getOrPut(id) { Vault() }
        if (find(id, rev, key) != null) return false
        v.keys += Known(rev, key.copyOf(), use)
        while (v.keys.size > MAX_KEYS) {
            val i = v.keys.dropLast(1).indexOfFirst { codeOf(it.key).let { c -> c !in v.named && c != v.top } }.takeIf { it >= 0 } ?: break
            v.keys.removeAt(i).key.fill(0)
        }
        return true
    }

    /** A key made here, before it is sent: earlier ones for generation [rev] without an answer go (one that got there proves itself again). */
    fun tryKey(id: String, rev: Int, key: ByteArray) {
        val v = vaults.getOrPut(id) { Vault() }
        v.keys.removeAll { k -> (k.rev == rev && codeOf(k.key) in v.tried && codeOf(k.key) !in v.named).also { if (it) k.key.fill(0) } }
        v.tried.retainAll(v.keys.map { codeOf(it.key) }.toSet())
        if (add(id, rev, key)) v.tried += codeOf(key)
    }

    /** The server names these keys for vault [id] now; true when one that was only tried turns out to have got there. */
    fun name(id: String, named: List<ByteArray>): Boolean {
        val v = vaults[id] ?: return false
        v.named = named.map(::codeOf).toSet()
        return v.tried.removeAll(v.named)
    }

    /**
     * A person says: this key is the vault's. The others then only open what they made; the one it replaces ([before]) may
     * also be the source of entries encrypted anew, but no key counts as its successor any more. [earlier]: an earlier key is
     * back, so that holds for all that came after it.
     */
    fun confirm(id: String, rev: Int, key: ByteArray, before: ByteArray? = null, earlier: Boolean = false) {
        add(id, rev, key)
        val v = vaults.getValue(id)
        v.denied.remove(codeOf(key))
        for (k in v.keys) {
            k.use = when {
                k.rev == rev && same(k.key, key) -> CONFIRMED
                k.use != READ && (earlier || (before != null && same(k.key, before))) -> REPLACED
                else -> READ
            }
        }
    }

    /** A person says: nobody here made this key. It stays unused until someone confirms it after all. */
    fun deny(id: String, key: ByteArray) {
        val v = vaults[id] ?: return
        val code = codeOf(key)
        if (code !in v.denied) v.denied += code
        while (v.denied.size > MAX_KEYS) v.denied.removeAt(0)
    }

    fun isDenied(id: String, key: ByteArray): Boolean = vaults[id]?.denied?.contains(codeOf(key)) == true

    /** The key that counted last ([Vault.top]). */
    fun top(id: String): Known? = vaults[id]?.let { v -> v.top?.let { t -> v.keys.lastOrNull { codeOf(it.key) == t } } }

    fun setTop(id: String, key: ByteArray) {
        vaults[id]?.top = codeOf(key)
    }

    fun personOf(id: String, userId: Int): String? = vaults[id]?.people?.get(userId)

    fun setPerson(id: String, userId: Int, publicKey: String) {
        vaults[id]?.people?.set(userId, publicKey)
    }

    /** Forgets one key again (a change the server refused). */
    fun remove(id: String, rev: Int, key: ByteArray) {
        vaults[id]?.keys?.removeAll { k -> (k.rev == rev && same(k.key, key)).also { if (it) k.key.fill(0) } }
    }

    /** May [key] be written with as generation [rev]? */
    fun usable(id: String, rev: Int, key: ByteArray): Boolean = find(id, rev, key)?.writes == true

    /** May what [key] opens be encrypted anew (with a key one may write with)? */
    fun source(id: String, rev: Int, key: ByteArray): Boolean = (find(id, rev, key)?.use ?: READ) != READ

    /** Did a person here confirm it? */
    fun confirmed(id: String, rev: Int, key: ByteArray): Boolean = find(id, rev, key)?.use == CONFIRMED

    /** The newest key to write with: the highest generation, of those the one learned last. */
    fun latest(id: String): Known? = keysOf(id).filter { it.writes }.reduceOrNull { a, k -> if (k.rev >= a.rev) k else a }

    fun wipe() {
        vaults.values.forEach { v -> v.keys.forEach { it.key.fill(0) } }
        vaults.clear()
    }

    /** The text for the file. */
    fun seal(userKey: ByteArray): String {
        val o = JsonObject().apply {
            addProperty("v", 1)
            personal?.let { addProperty("personal", it) }
            me?.let { addProperty("me", it) }
            add("vaults", JsonArray().also { all ->
                for ((id, v) in vaults) all.add(JsonObject().apply {
                    addProperty("id", id)
                    add("keys", JsonArray().also { a -> v.keys.forEach { k -> a.add(JsonArray().apply { add(k.rev); add(VaultCrypto.b64(k.key)); add(k.use) }) } })
                    add("people", JsonArray().also { a -> v.people.forEach { (uid, pk) -> a.add(JsonArray().apply { add(uid); add(pk) }) } })
                    add("denied", JsonArray().also { a -> v.denied.forEach(a::add) })
                    v.top?.let { addProperty("top", it) }
                    if (v.tried.isNotEmpty()) add("tried", JsonArray().also { a -> v.tried.forEach(a::add) })
                })
            })
        }
        val plain = o.toString().toByteArray()
        try {
            return VaultCrypto.b64(VaultCrypto.wrap(userKey, plain, AD))
        } finally {
            plain.fill(0)
        }
    }

    companion object {
        /** Reading only. */
        const val READ = 0
        const val WRITE = 1
        /** To write with because a person said so: keys not known to follow it are then for reading only. */
        const val CONFIRMED = 2
        /** The one a confirmed key replaced. */
        const val REPLACED = 3

        private const val AD = "gcv1:known-keys"
        private const val MAX_KEYS = 50
        private val ID = Regex("^[A-Za-z0-9_-]{16,40}$")
        private val CODE = Regex("^[0-9a-f]{16}$")

        fun same(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

        private fun sha(vararg parts: ByteArray): String = MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest().joinToString("") { "%02x".format(it) }

        /** Per account, not per login: a new login of the same account keeps it. */
        fun fileName(publicKey: ByteArray): String = "known-${sha(publicKey).take(32)}.bin"

        /** A short name of a key, to say which one a person meant (nothing of the key itself). */
        fun codeOf(key: ByteArray): String = sha("gcv1:key-code:".toByteArray(), key).take(16)

        /** The file's text → the record; null when it is damaged or another account's. */
        fun open(text: String, userKey: ByteArray): VaultTrust? = runCatching {
            val plain = VaultCrypto.unwrap(userKey, text.trim(), AD)
            val o = try { JsonParser.parseString(plain.decodeToString()).asJsonObject } finally { plain.fill(0) }
            require(o.get("v").asInt == 1)
            val t = VaultTrust()
            t.personal = o.get("personal")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf(ID::matches)
            t.me = o.get("me")?.takeIf { it.isJsonPrimitive }?.asInt?.takeIf { it > 0 }
            for (e in o.getAsJsonArray("vaults")) {
                val v = e.asJsonObject
                val id = v.get("id").asString
                for (k in v.getAsJsonArray("keys")) k.asJsonArray.let { a ->
                    val key = VaultCrypto.unb64(a[1].asString)
                    require(key.size == VaultCrypto.KEY_BYTES)
                    t.add(id, a[0].asInt, key, a[2].asInt.takeIf { it in WRITE..REPLACED } ?: READ)
                }
                for (p in v.getAsJsonArray("people")) p.asJsonArray.let { a -> if (a[0].asInt > 0 && VaultCrypto.unb64(a[1].asString).size == 32) t.setPerson(id, a[0].asInt, a[1].asString) }
                v.get("top")?.asString?.takeIf(CODE::matches)?.let { t.vaults[id]?.top = it }
                v.getAsJsonArray("tried")?.forEach { c -> c.asString.takeIf(CODE::matches)?.let { t.vaults[id]?.tried?.add(it) } }
                v.getAsJsonArray("denied")?.forEach { c -> c.asString.takeIf(CODE::matches)?.let { t.vaults[id]?.denied?.add(it) } }
            }
            t
        }.getOrNull()
    }
}
