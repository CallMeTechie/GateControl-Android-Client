package com.gatecontrol.android.vault

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.math.BigDecimal
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The ids of the copies of refused changes. All apps of a person give the same change the same id, so it is kept once:
 * HMAC-SHA256(user key, "gcv1:" + JSON of the parts), the first 16 bytes. Only with the key, as the id goes to the server.
 * The JSON is byte for byte what the other apps write (test vectors: vault-kept-id-vectors.json).
 */
object VaultKeptId {
    /** The keys of an entry every app knows, in the order they are written — after those it does not know. */
    private val ORDER = listOf("v", "type", "title", "fav", "notes", "urls", "apps", "fields", "custom", "match", "tags", "backup")
    private val SUFFIXES = listOf("(Konflikt)", "(conflict)")

    fun kept(userKey: ByteArray, id: String, baseRev: Int, data: EntryData): String = of(userKey, "\"kept\",${quote(id)},$baseRev,${quote(json(data))}")

    fun next(userKey: ByteArray, id: String): String = of(userKey, "\"next\",${quote(id)}")

    private fun of(userKey: ByteArray, parts: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(userKey, "HmacSHA256")) }
        return VaultCrypto.b64(mac.doFinal("gcv1:[$parts]".toByteArray(Charsets.UTF_8)).copyOf(16))
    }

    /** The title of a conflict copy without its suffix, in either language. */
    fun withoutSuffix(title: String): String = SUFFIXES.firstOrNull { title.endsWith(it) }?.let { title.removeSuffix(it).trim() } ?: title

    /** Do both hold the same (whatever order their keys came in)? [copies]: "(Konflikt)" and "(conflict)" aside. */
    fun same(a: EntryData, b: EntryData, copies: Boolean): Boolean {
        fun plain(d: EntryData) = write(JsonParser.parseString((if (copies) d.copy(title = withoutSuffix(d.title)) else d).toJson()), sorted = true)
        return plain(a) == plain(b)
    }

    /** The entry as JSON.stringify writes it in the other apps. */
    internal fun json(data: EntryData): String {
        val o = JsonParser.parseString(data.toJson()).asJsonObject
        val out = JsonObject()
        o.entrySet().filter { it.key !in ORDER }.forEach { (k, v) -> out.add(k, v) }
        ORDER.forEach { k -> o.get(k)?.let { out.add(k, it) } }
        return write(out, sorted = false)
    }

    private fun write(e: JsonElement, sorted: Boolean): String = when {
        e is JsonObject -> keys(e, sorted).joinToString(",", "{", "}") { quote(it) + ":" + write(e.get(it), sorted) }
        e is JsonArray -> e.joinToString(",", "[", "]") { write(it, sorted) }
        e is JsonPrimitive && e.isString -> quote(e.asString)
        e is JsonPrimitive && e.isNumber -> number(e)
        else -> e.toString()
    }

    /** JavaScript lists keys that are whole numbers first, by value. */
    private fun keys(o: JsonObject, sorted: Boolean): List<String> {
        if (sorted) return o.keySet().sorted()
        val (index, other) = o.keySet().partition { k -> k.toLongOrNull()?.let { it in 0..4294967294L && it.toString() == k } == true }
        return index.sortedBy { it.toLong() } + other
    }

    /** 1.0 → 1, 1.50 → 1.5 */
    private fun number(p: JsonPrimitive): String {
        val d = p.asDouble
        val size = Math.abs(d)
        if (d == 0.0) return "0"
        if (size.isInfinite() || size.isNaN()) return "null"
        if (size >= 1e21 || size < 1e-6) return p.toString()
        return BigDecimal(d.toString()).stripTrailingZeros().toPlainString()
    }

    private fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        s.forEachIndexed { i, c ->
            val lone = (c.isHighSurrogate() && s.getOrNull(i + 1)?.isLowSurrogate() != true) || (c.isLowSurrogate() && s.getOrNull(i - 1)?.isHighSurrogate() != true)
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c == '\b' -> append("\\b")
                c.code == 12 -> append("\\f")
                c.code < 0x20 || lone -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> append(c)
            }
        }
        append('"')
    }
}
