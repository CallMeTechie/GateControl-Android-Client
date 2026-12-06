package com.gatecontrol.android.vault

import java.text.Normalizer
import java.util.Locale

/**
 * Tags of Vault entries (plugin gatecontrol-vault 1.7.0, README "Tags"): the top-level `tags` of an entry, an array of
 * strings, missing when there are none (never `[]`). No hierarchy ("Privat/Familie" is one tag), no colours, no list of
 * their own — a tag exists while an entry carries it. The same rules as the portal (ui/logic.js) and client-core;
 * `tag-vectors.json` (test resources, a copy of the plugin's file) holds the cases all of them check:
 *
 * - Unicode NFC; U+0000–U+001F, U+007F and `,` → a blank; runs of white space (JavaScript `\s`, the no-break space too)
 *   → one blank; trimmed; leading `#` (and one blank after them) removed; the first 40 code points, trimmed again;
 * - two tags are the same when their German lower case is (the first spelling stays: `bank` = `Bank`, `Büro` ≠ `Buro`);
 * - at most 20 per entry (the first 20 distinct ones), stored sorted: German collation on the base letters
 *   (`localeCompare('de', { sensitivity: 'base' })`), equal ones by their UTF-16 code units;
 * - `tags` that is not an array of strings (a later version's format) is kept exactly as it is — see [EntryData].
 *
 * Pure, unit-tested.
 */
object VaultTags {
    const val MAX_TAGS = 20
    const val MAX_CHARS = 40

    /** U+0000–U+001F, U+007F and the comma: they become a blank. */
    private val BLANK = Regex("[\\u0000-\\u001F\\u007F,]")

    /** JavaScript's `\s` (ECMAScript WhiteSpace + LineTerminator), built here: Java's `\s` knows no no-break space. */
    private val JS_SPACE = Regex("[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")
    private val HASHES = Regex("^#+ ?")

    /** One tag as every client writes it ("" when nothing is left). */
    fun clean(raw: String?): String {
        if (raw == null) return ""
        var t = Normalizer.normalize(raw, Normalizer.Form.NFC).replace(BLANK, " ").replace(JS_SPACE, " ").trim(' ')
        t = t.replace(HASHES, "").trim(' ')
        if (t.codePointCount(0, t.length) > MAX_CHARS) t = t.substring(0, t.offsetByCodePoints(0, MAX_CHARS))
        return t.trim(' ')
    }

    /** The key two tags are the same by (`toLocaleLowerCase('de')`). */
    fun key(tag: String): String = tag.lowercase(Locale.GERMAN)

    /** The stored order (and the order shown): German collation on the base letters, equal ones by code units. */
    val ORDER: Comparator<String> = Comparator { a, b -> TagCollation.compare(a, b).takeIf { it != 0 } ?: a.compareTo(b) }

    /** A list → the tags to store: cleaned, without doubles (the first spelling), at most 20, sorted. */
    fun normalize(list: Iterable<String?>): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (raw in list) {
            if (out.size >= MAX_TAGS) break
            val t = clean(raw)
            if (t.isNotEmpty() && seen.add(key(t))) out += t
        }
        return out.sortedWith(ORDER)
    }

    fun has(tags: List<String>, key: String): Boolean = tags.any { key(clean(it)) == key }

    /** A cell with several tags ("Bank; Finanzen", "Bank, Finanzen") → the tags (1Password, generic CSV). */
    fun splitCell(cell: String): List<String> = cell.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * A KeePass(XC) group path ("Root/Internet/Mail") → the tag without the root group ("Internet/Mail"; only the root:
     * "") and whether the entry is in the recycle bin ("Recycle Bin" / "Papierkorb" right below the root; its tag is
     * the rest of the path without the bin).
     */
    fun keepassGroup(path: String): Pair<String, Boolean> {
        var rest = path.split('/').map { it.trim() }.drop(1).filter { it.isNotEmpty() }
        val recycled = rest.isNotEmpty() && rest[0].lowercase(Locale.ROOT).let { it == "recycle bin" || it == "papierkorb" }
        if (recycled) rest = rest.drop(1)
        return rest.joinToString("/") to recycled
    }

    // ─── the tags of many entries ────────────────────────────────────

    /** A tag with its entries: [count] in all, [vaults] per vault id. [tag] is the spelling most entries use. */
    data class Count(val tag: String, val key: String, val count: Int, val vaults: Map<String, Int>)

    /** The tags of (vault id, tags) pairs → one [Count] per tag, in the stored order. */
    fun index(list: Iterable<Pair<String, List<String>>>): List<Count> {
        class Acc(val first: String) {
            var count = 0
            val vaults = LinkedHashMap<String, Int>()
            val spell = LinkedHashMap<String, Int>()
        }
        val byKey = LinkedHashMap<String, Acc>()
        for ((vaultId, tags) in list) {
            val seen = HashSet<String>()
            for (raw in tags) {
                val t = clean(raw)
                val k = key(t)
                if (t.isEmpty() || !seen.add(k)) continue
                val a = byKey.getOrPut(k) { Acc(t) }
                a.count++
                a.vaults[vaultId] = (a.vaults[vaultId] ?: 0) + 1
                a.spell[t] = (a.spell[t] ?: 0) + 1
            }
        }
        return byKey.map { (k, a) ->
            var best = a.first
            a.spell.forEach { (t, n) -> if (n > a.spell.getValue(best)) best = t }
            Count(best, k, a.count, a.vaults)
        }.sortedWith { a, b -> ORDER.compare(a.tag, b.tag) }
    }

    /** The [n] tags with the most entries (the filter's chips beyond 8), in the stored order. */
    fun top(index: List<Count>, n: Int): List<Count> =
        index.sortedWith(compareByDescending<Count> { it.count }.thenComparator { a, b -> ORDER.compare(a.tag, b.tag) }).take(n)
            .sortedWith { a, b -> ORDER.compare(a.tag, b.tag) }

    /** The spelling a typed tag takes: an existing tag's ("bank" → "Bank"), else the cleaned text. */
    fun canonical(index: List<Count>, text: String): String {
        val t = clean(text)
        if (t.isEmpty()) return t
        val k = key(t)
        return index.firstOrNull { it.key == k }?.tag ?: t
    }

    /** One suggestion: the count in the target vault ([here]) or in all ([vaults] then names where). */
    data class Suggestion(val tag: String, val count: Int, val here: Boolean, val vaults: Map<String, Int>)

    /** [items] below the tag field and [create] (the new tag, "Neuer Tag „…“") unless it exists. */
    data class Suggestions(val items: List<Suggestion>, val create: String?)

    /**
     * Suggestions below the tag field. Typed text: the tags that start with it, then those that contain it — first
     * the target vault's (count there), then the other vaults'; [Suggestions.create] unless the tag exists. An empty
     * field: the 6 most used tags of the target vault. Tags the entry has ([taken]) are left out.
     */
    fun suggestions(index: List<Count>, text: String, vaultId: String?, taken: List<String>, limit: Int = 8): Suggestions {
        val takenKeys = taken.map { key(clean(it)) }.toSet()
        val q = clean(text)
        val k = key(q)
        val free = index.filter { it.key !in takenKeys }
        fun inVault(c: Count) = vaultId != null && (c.vaults[vaultId] ?: 0) > 0
        fun asHere(c: Count) = Suggestion(c.tag, c.vaults[vaultId] ?: 0, true, emptyMap())
        if (q.isEmpty()) {
            val items = free.filter(::inVault)
                .sortedWith(compareByDescending<Count> { it.vaults[vaultId] ?: 0 }.thenComparator { a, b -> ORDER.compare(a.tag, b.tag) })
                .take(6).map(::asHere)
            return Suggestions(items, null)
        }
        val rank = compareBy<Count> { if (it.key.startsWith(k)) 0 else 1 }.thenComparator { a, b -> ORDER.compare(a.tag, b.tag) }
        val hits = free.filter { it.key.contains(k) }
        val here = hits.filter(::inVault).sortedWith(rank).map(::asHere)
        val other = hits.filterNot(::inVault).sortedWith(rank).map { Suggestion(it.tag, it.count, false, it.vaults) }
        val exists = k in takenKeys || index.any { it.key == k }
        return Suggestions((here + other).take(limit), if (exists) null else q)
    }

    enum class AddRefusal { EMPTY, DOUBLE, FULL }

    /** A tag added to an entry's list in the editor (its order kept) → the new list, or why not. */
    fun add(list: List<String>, raw: String): Pair<List<String>, AddRefusal?> {
        val t = clean(raw)
        return when {
            t.isEmpty() -> list to AddRefusal.EMPTY
            has(list, key(t)) -> list to AddRefusal.DOUBLE
            list.size >= MAX_TAGS -> list to AddRefusal.FULL
            else -> (list + t) to null
        }
    }

    // ─── filter ──────────────────────────────────────────────────────

    /** The tag filter of the list: one tag (any spelling) or the entries without one; neither: everything. */
    data class Filter(val tag: String? = null, val untagged: Boolean = false) {
        val active get() = untagged || (tag != null && clean(tag).isNotEmpty())
        fun matches(tags: List<String>): Boolean {
            if (untagged) return tags.isEmpty()
            val k = tag?.let { key(clean(it)) }.orEmpty()
            return k.isEmpty() || has(tags, k)
        }
    }

    // ─── renaming / removing across vaults ──────────────────────────

    /**
     * An entry with tag [from] renamed to [to] (null: removed) → its new data, or null when nothing changes (it does not
     * carry the tag, its tags are of a later format, or its type is one this version does not save). Renaming onto an
     * existing tag merges them: an entry with both keeps one.
     */
    fun retag(d: EntryData, from: String, to: String?): EntryData? {
        val k = key(clean(from))
        val target = to?.let(::clean).orEmpty()
        if (k.isEmpty() || (to != null && target.isEmpty()) || !d.known || !d.tagsEditable) return null
        val now = normalize(d.tags)
        if (!has(now, k)) return null
        val next = normalize((if (target.isNotEmpty()) listOf(target) else emptyList()) + now.filter { key(it) != k })
        if (next == now) return null
        return d.copy(tags = next)
    }

    /**
     * What "Umbenennen" / "Entfernen" in "Tags verwalten" does: [changes] (entry, new data) in the vaults one may write
     * — the trash too, so a restored entry shows no old name; [kept] per read-only vault; [locked] entries of a later
     * format or type; [merge] when [to] exists already. Null for an invalid request.
     */
    data class Plan(val changes: List<Pair<Entry, EntryData>>, val kept: Map<String, Int>, val locked: Int, val merge: Boolean)

    fun plan(entries: List<Entry>, from: String, to: String?, writable: Set<String>, scope: String? = null): Plan? {
        val k = key(clean(from))
        if (k.isEmpty() || (to != null && clean(to).isEmpty())) return null
        val toKey = to?.let { key(clean(it)) }
        val changes = ArrayList<Pair<Entry, EntryData>>()
        val kept = LinkedHashMap<String, Int>()
        var locked = 0
        var merge = false
        for (e in entries) {
            if (scope != null && e.vaultId != scope) continue
            val tags = e.data.shownTags
            if (toKey != null && toKey != k && has(tags, toKey)) merge = true
            if (!has(tags, k)) continue
            if (e.vaultId !in writable) {
                kept[e.vaultId] = (kept[e.vaultId] ?: 0) + 1
                continue
            }
            val data = retag(e.data, from, to)
            if (data != null) changes += e to data else if (!e.data.tagsEditable || !e.data.known) locked++
        }
        return Plan(changes, kept, locked, merge)
    }

    // ─── import ──────────────────────────────────────────────────────

    /** The tags an import brings, for its preview: (tag, entries) in the stored order, and how many entries have one. */
    data class ImportTags(val tags: List<Pair<String, Int>>, val tagged: Int, val untagged: Int)

    fun importTags(entries: List<EntryData>): ImportTags {
        val index = index(entries.map { "" to it.shownTags })
        val tagged = entries.count { it.shownTags.isNotEmpty() }
        return ImportTags(index.map { it.tag to it.count }, tagged, entries.size - tagged)
    }

    /**
     * The entries an import saves: [keep] false drops the tags it brought ("… als Tags übernehmen" off), [extra] adds one
     * tag to every entry ("Allen importierten Einträgen zusätzlich den Tag …"; taken first, so it always fits).
     */
    fun importWithTags(entries: List<EntryData>, keep: Boolean, extra: String): List<EntryData> {
        val x = clean(extra)
        return entries.map { e ->
            e.copy(tags = normalize((if (x.isNotEmpty()) listOf(x) else emptyList()) + (if (keep) e.shownTags else emptyList())))
        }
    }
}

/**
 * German collation on the base letters as ICU's `localeCompare('de', { sensitivity: 'base' })` sorts tags, built
 * without ICU (not on the JVM of the unit tests, and the result must not change with the device's ICU version):
 * compatibility decomposition (`™` → `tm`, `…` → `...`), accents, variation selectors and joiners ignored, case
 * ignored, `ß` = `ss`, `æ` = `ae`, `œ` = `oe`, `ø` = `o`, `đ` = `d`, `ł` = `l`; blanks before punctuation before symbols
 * before currency before digits (by value, every script) before letters — ASCII punctuation and symbols in ICU's
 * order (`_ - , ; : ! ? . ' " ( ) [ ] { } @ * / \ & # % ` ^ + < = > | ~ $`). Other punctuation and symbols, and letters
 * outside a–z, follow their group by code point (close to ICU, not always the same).
 */
internal object TagCollation {
    private const val ASCII_ORDER = " _-,;:!?.'\"()[]{}@*/\\&#%`^+<=>|~$"
    private const val G_SPACE = 1L
    private const val G_PUNCT = 2L
    private const val G_SYMBOL = 3L
    private const val G_CURRENCY = 4L
    private const val G_DIGIT = 5L
    private const val G_LETTER = 6L
    private const val G_OTHER = 7L

    private val EXPAND = mapOf('ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'đ' to "d", 'ł' to "l", 'ħ' to "h", 'ŧ' to "t")

    fun compare(a: String, b: String): Int {
        val ka = weights(a)
        val kb = weights(b)
        for (i in 0 until minOf(ka.size, kb.size)) {
            val c = ka[i].compareTo(kb[i])
            if (c != 0) return c
        }
        return ka.size.compareTo(kb.size)
    }

    private fun weights(s: String): LongArray {
        val d = Normalizer.normalize(s, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        val out = ArrayList<Long>(d.length)
        var i = 0
        while (i < d.length) {
            val cp = d.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() || type == Character.FORMAT.toInt()
            ) continue
            val exp = if (cp < 0x10000) EXPAND[cp.toChar()] else null
            if (exp != null) {
                exp.forEach { out += weight(it.code) }
            } else {
                out += weight(cp)
            }
        }
        return out.toLongArray()
    }

    private fun w(group: Long, value: Long) = (group shl 40) or value

    private fun weight(cp: Int): Long {
        val ascii = if (cp < 0x80) ASCII_ORDER.indexOf(cp.toChar()) else -1
        val type = Character.getType(cp)
        return when {
            cp in 'a'.code..'z'.code -> w(G_LETTER, (cp - 'a'.code).toLong() * 4)
            cp == 'ı'.code -> w(G_LETTER, ('i'.code - 'a'.code).toLong() * 4 + 1)
            cp in '0'.code..'9'.code -> w(G_DIGIT, (cp - '0'.code).toLong())
            ascii == 0 -> w(G_SPACE, 0)
            ascii > 0 && ascii <= ASCII_ORDER.indexOf('%') -> w(G_PUNCT, ascii.toLong() shl 24)
            ascii > 0 && cp == '$'.code -> w(G_CURRENCY, 0)
            ascii > 0 -> w(G_SYMBOL, ascii.toLong() shl 24)
            type == Character.DECIMAL_DIGIT_NUMBER.toInt() -> w(G_DIGIT, Character.digit(cp, 10).coerceAtLeast(0).toLong())
            Character.isLetter(cp) -> w(G_LETTER, (cp.toLong() shl 2) + 0x1000)
            type == Character.SPACE_SEPARATOR.toInt() || type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() || type == Character.CONTROL.toInt() -> w(G_SPACE, cp.toLong())
            type == Character.CURRENCY_SYMBOL.toInt() -> w(G_CURRENCY, cp.toLong())
            type == Character.MATH_SYMBOL.toInt() || type == Character.MODIFIER_SYMBOL.toInt() || type == Character.OTHER_SYMBOL.toInt() ->
                w(G_SYMBOL, (64L shl 24) + cp)
            punctuation(type) -> w(G_PUNCT, (punctAnchor(type).toLong() shl 24) + cp)
            else -> w(G_OTHER, cp.toLong())
        }
    }

    private fun punctuation(type: Int) = type == Character.CONNECTOR_PUNCTUATION.toInt() || type == Character.DASH_PUNCTUATION.toInt() ||
        type == Character.START_PUNCTUATION.toInt() || type == Character.END_PUNCTUATION.toInt() ||
        type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() || type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
        type == Character.OTHER_PUNCTUATION.toInt()

    /** Other punctuation right after the ASCII mark of its kind (a dash after `-`, a quote after `"`, …). */
    private fun punctAnchor(type: Int): Int = ASCII_ORDER.indexOf(
        when (type) {
            Character.CONNECTOR_PUNCTUATION.toInt() -> '_'
            Character.DASH_PUNCTUATION.toInt() -> '-'
            Character.START_PUNCTUATION.toInt() -> '('
            Character.END_PUNCTUATION.toInt() -> ')'
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt() -> '"'
            else -> '%'
        },
    )
}
