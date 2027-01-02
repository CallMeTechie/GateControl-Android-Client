package com.gatecontrol.android.vault

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * A form (or a button) saves an entry that became another one meanwhile. An entry is taken as its parts: "title", "urls",
 * "fields.password", … A list (web addresses, more fields) is one part. The same rules in every app (test vectors:
 * vault-entry-merge-vectors.json).
 */
object VaultEntryMerge {
    /** Parts that only work together: the login, a card, a Wi-Fi, a key pair. Never some from here and some from there. */
    internal val GROUPS = listOf(
        listOf("fields.username", "fields.email", "fields.password"),
        listOf("fields.holder", "fields.number", "fields.expiry", "fields.cvc", "fields.pin"),
        listOf("fields.ssid", "fields.security", "fields.password"),
        listOf("fields.keyId", "fields.secret"),
    )

    /**
     * @property data what to save: parts only one side changed come from that side, [clashes] from theirs (or from mine, when asked so)
     * @property clashes parts both changed, each to something else
     * @property kept parts of theirs that were not in the form
     */
    data class Result(val data: EntryData, val clashes: List<String>, val kept: List<String>)

    /** Do both hold the same? Blanks around a text are no difference, an empty list is the same as none. */
    fun same(a: EntryData, b: EntryData): Boolean = parts(a).filterValues { key(it).isNotEmpty() }.mapValues { key(it.value) } == parts(b).filterValues { key(it).isNotEmpty() }.mapValues { key(it.value) }

    /** [mine] was made from [base] (null: not known) while the entry became [theirs]. */
    fun merge(base: EntryData?, mine: EntryData, theirs: EntryData, preferMine: Boolean = false): Result {
        val b = base?.let(::parts)
        val m = parts(mine)
        val t = parts(theirs)
        val clashes = ArrayList<String>()
        val out = LinkedHashMap(t)
        fun put(k: String, from: Map<String, JsonElement>) { from[k]?.let { out[k] = it } ?: out.remove(k) }
        val keys = LinkedHashSet<String>().apply { b?.let { addAll(it.keys) }; addAll(t.keys); addAll(m.keys) }
        val byMe = keys.filter { b == null || key(m[it]) != key(b[it]) }
        val byThem = keys.filter { b == null || key(t[it]) != key(b[it]) }.toSet()
        fun differ(k: String) = key(m[k]) != key(t[k])
        for (k in byMe) {
            if (!differ(k)) continue
            if (k !in byThem) {
                put(k, m)
                continue
            }
            if (k == "backup" && base != null) {
                // codes ticked on both sides
                fun only(d: EntryData) = EntryData(type = "login", title = "", backup = d.backup)
                val both = VaultBackupCodes.merge(only(mine), only(theirs), only(base))
                if (both != null) {
                    both.backup?.let { out[k] = it } ?: out.remove(k)
                    continue
                }
            }
            clashes += k
            if (preferMine) put(k, m)
        }
        // a type changed on one side goes with nothing changed on the other
        if (differ("type") && byMe.isNotEmpty() && byThem.isNotEmpty() && "type" !in clashes) {
            clashes += "type"
            if (preferMine) put("type", m)
        }
        for (group in GROUPS) {
            if (group.none { it in byMe && differ(it) } || group.none { it in byThem && differ(it) }) continue
            // both changed something of it: all of it that differs is one question, taken from one side
            for (k in group) {
                if (!differ(k)) continue
                if (k !in clashes) clashes += k
                put(k, if (preferMine) m else t)
            }
        }
        val kept = byThem.filter { differ(it) && it !in clashes && it !in byMe }
        return Result(entry(out), clashes, kept)
    }

    /** The value of [part] as text, for the person to compare; "" when it is not there. */
    fun text(part: String, d: EntryData): String {
        val v = parts(d)[part] ?: return ""
        return when {
            part == "custom" -> d.custom.joinToString("\n") { "${it.name}: ${it.value}" }
            part == "backup" -> runCatching { v.asJsonObject.getAsJsonArray("codes").joinToString("\n") { it.asJsonObject.get("c").asString } }.getOrDefault(v.toString())
            v is JsonArray -> v.joinToString("\n") { if (it is JsonPrimitive) it.asString else it.toString() }
            v is JsonPrimitive -> v.asString
            else -> v.toString()
        }
    }

    private fun parts(d: EntryData): Map<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        JsonParser.parseString(d.toJson()).asJsonObject.entrySet().forEach { (k, v) ->
            if (k == "fields" && v is JsonObject) v.entrySet().forEach { (f, x) -> out["fields.$f"] = x } else if (k != "v") out[k] = v
        }
        return out
    }

    private fun entry(parts: Map<String, JsonElement>): EntryData {
        val o = JsonObject().apply { addProperty("v", 1) }
        val fields = JsonObject()
        parts.forEach { (k, v) -> if (k.startsWith("fields.")) fields.add(k.removePrefix("fields."), v) else o.add(k, v) }
        o.add("fields", fields)
        return EntryData.fromJson(o.toString()) ?: throw IllegalStateException("not an entry")
    }

    private fun key(v: JsonElement?): String = when {
        v == null || v is JsonArray && v.isEmpty || v is JsonPrimitive && v.isString && v.asString.isEmpty() -> ""
        else -> canon(v)
    }

    private fun canon(v: JsonElement): String = when {
        v is JsonObject -> v.entrySet().sortedBy { it.key }.joinToString(",", "{", "}") { JsonPrimitive(it.key).toString() + ":" + canon(it.value) }
        v is JsonArray -> v.joinToString(",", "[", "]") { canon(it) }
        v is JsonPrimitive && v.isString -> JsonPrimitive(v.asString.trim()).toString()
        else -> v.toString()
    }
}
