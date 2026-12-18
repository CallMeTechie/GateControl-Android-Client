package com.gatecontrol.android.vault

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale

/**
 * Backup codes of a login or 2FA entry (plugin gatecontrol-vault 1.8.0, README "Backup-Codes") — the port of the
 * reference in the plugin's `ui/logic.js` (normalizeBackup, parseBackupCodes, pdfText, backupTarget, backupMerge, …).
 * The top-level key `backup` = `{ codes: [{ c, used? }], added?, source? }` of the entry JSON ([EntryData.backup]):
 *
 * - a code: NFC; U+0000–U+001F, U+007F and `,` → a blank; runs of JavaScript `\s` → one blank; trimmed; 1–64 code
 *   points (a longer one is dropped, never cut); kept as the original writes it (to compare with the printout);
 * - the same code: without blanks and `-`, upper case equal — the first stays, used when either one is (the earlier day);
 * - at most 50 codes in their order; `used` an ISO day or missing — another value (a later version's) is kept and counts
 *   as used; other keys of the object and of each code are kept; no key without codes (never `{ codes: [] }`);
 * - a `backup` of another shape is kept exactly as it is: shown read-only, never ticked.
 *
 * `backup-code-vectors.json` (test resources, the plugin's `test/fixtures` file copied as it is; client-core checks the
 * same file) holds the cases. Pure, unit-tested; nothing in here is sent anywhere — the server never learns a code, a
 * count or a service.
 */
object VaultBackupCodes {
    const val MAX_CODES = 50
    const val MAX_CHARS = 64
    const val MAX_TEXT = 65536
    const val LOW = 2
    val TYPES = listOf("login", "totp")
    val SOURCES = listOf("file", "pdf", "paste", "manual", "note", "import")

    const val STATE_OK = "ok"
    const val STATE_LOW = "low"
    const val STATE_EMPTY = "empty"

    // ─── JavaScript's character classes, built here (Java's `\s`, `\d` and `\b` differ, Android's ICU even more) ───

    /** JavaScript's `\s`: ECMAScript WhiteSpace + LineTerminator. */
    private const val WS = "[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"
    private const val NOT_WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    /** JavaScript's `\b` (ASCII word characters). */
    private const val WB = "(?:(?<=[A-Za-z0-9_])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])(?=[A-Za-z0-9_]))"
    private val WS_RUN = Regex("$WS+")
    private fun isJsSpace(c: Char) = c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r' || c == ' ' || c == '\u00A0' ||
        c == '\u1680' || c in '\u2000'..'\u200A' || c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000' || c == '\uFEFF'

    /** String.prototype.trim(). */
    internal fun jsTrim(s: String): String = s.trim { isJsSpace(it) }
    private fun jsTrimEnd(s: String): String = s.trimEnd { isJsSpace(it) }

    /** toLocaleLowerCase('de-DE') without the accents (NFD, U+0300–U+036F gone): "Bäckerei" = "backerei". */
    fun fold(s: String?): String = Normalizer.normalize(s.orEmpty().lowercase(Locale.GERMAN), Normalizer.Form.NFD).replace(Regex("[\\u0300-\\u036f]"), "")

    private fun upper(s: String) = s.uppercase(Locale.ROOT)
    private fun lower(s: String) = s.lowercase(Locale.ROOT)

    // ─── days ────────────────────────────────────────────────────────

    private val ISO = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})$")
    private val GERMAN_DAY = Regex("^([0-9]{1,2})\\.([0-9]{1,2})\\.([0-9]{4})$")
    private val ISO_DAY = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")

    /** "2027-03-05" or "05.03.2027" → "2027-03-05" (a real day), else "" (the reference's isoDay). */
    fun isoDay(text: String?): String {
        val s = jsTrim(text ?: return "")
        val (y, m, d) = ISO.matchEntire(s)?.groupValues?.let { Triple(it[1].toInt(), it[2].toInt(), it[3].toInt()) }
            ?: GERMAN_DAY.matchEntire(s)?.groupValues?.let { Triple(it[3].toInt(), it[2].toInt(), it[1].toInt()) }
            ?: return ""
        return runCatching { LocalDate.of(y, m, d).toString() }.getOrDefault("")
    }

    fun today(): String = LocalDate.now().toString()

    // ─── a code ──────────────────────────────────────────────────────

    private val BLANK = Regex("[\\u0000-\\u001f\\u007f,]")

    /** One code as every client stores it ("" when it is not a code: empty, or longer than 64 code points). */
    fun clean(raw: String?): String {
        if (raw == null) return ""
        val s = jsTrim(Normalizer.normalize(raw, Normalizer.Form.NFC).replace(BLANK, " ").replace(WS_RUN, " "))
        return if (s.isNotEmpty() && s.codePointCount(0, s.length) <= MAX_CHARS) s else ""
    }

    /** The key two codes are the same by: the cleaned code without blanks and "-", upper case. */
    fun key(raw: String?): String = upper(clean(raw).replace(" ", "").replace("-", ""))

    /** `backup` = { codes: [{ c: string, … }], … }: this version can read and change it. */
    fun isShape(b: JsonElement?): Boolean {
        val o = b as? JsonObject ?: return false
        val codes = o.get("codes") as? JsonArray ?: return false
        return codes.all { x -> (x as? JsonObject)?.get("c")?.let { it is JsonPrimitive && it.isString } == true }
    }

    private fun isUnset(v: JsonElement?) = v == null || v is JsonNull || (v is JsonPrimitive && ((v.isBoolean && !v.asBoolean) || (v.isString && v.asString.isEmpty())))
    private fun usedOf(v: JsonElement?): JsonElement? = if (isUnset(v)) null else v!!.deepCopy()
    private fun isUsed(x: JsonObject) = !isUnset(x.get("used"))
    private fun isoString(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { ISO_DAY.matches(it) }

    /** The earlier of two `used` values (ISO days compared as text; another value: the first one given wins). */
    private fun earlierUsed(a: JsonElement?, b: JsonElement?): JsonElement? {
        if (a == null) return b
        if (b == null) return a
        val sa = isoString(a)
        val sb = isoString(b)
        return if (sa != null && sb != null && sb < sa) b else a
    }

    /** A `backup` value → the object to store, or null when no code is left (then the entry has no key). */
    fun normalize(b: JsonElement?): JsonObject? {
        if (!isShape(b)) return null
        val src = b as JsonObject
        val codes = JsonArray()
        val byKey = HashMap<String, JsonObject>()
        for (e in src.getAsJsonArray("codes")) {
            val x = e as JsonObject
            val c = clean(x.get("c").asString)
            val k = upper(c.replace(" ", "").replace("-", ""))
            if (k.isEmpty()) continue
            val used = usedOf(x.get("used"))
            val had = byKey[k]
            if (had != null) {
                earlierUsed(had.get("used"), used)?.let { had.add("used", it) }
                continue
            }
            if (codes.size() >= MAX_CODES) continue
            val o = JsonObject()
            o.addProperty("c", c)
            if (used != null) o.add("used", used)
            for ((n, v) in x.entrySet()) if (n != "c" && n != "used") o.add(n, v.deepCopy())
            byKey[k] = o
            codes.add(o)
        }
        if (codes.size() == 0) return null
        val out = JsonObject()
        out.add("codes", codes)
        for (n in listOf("added", "source")) src.get(n)?.takeIf { !isUnset(it) || (it is JsonPrimitive && it.isBoolean) }?.let { out.add(n, it.deepCopy()) }
        for ((n, v) in src.entrySet()) if (n !in listOf("codes", "added", "source")) out.add(n, v.deepCopy())
        return out
    }

    /** One code as the screens show it. [used]: its day (or a later version's value as text), null when open. */
    data class Code(val c: String, val used: String?) {
        val key get() = key(c)
        val isUsed get() = used != null
    }

    /** The codes of a `backup` (normalised), [] for none or another shape. */
    fun codes(b: JsonElement?): List<Code> = normalize(b)?.getAsJsonArray("codes")?.map { e ->
        val x = e as JsonObject
        val u = x.get("used")
        Code(x.get("c").asString, if (isUnset(u)) null else (u as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: u.toString())
    }.orEmpty()

    /** The counts of an entry's codes (no codes in here). [state]: [STATE_EMPTY] (none left), [STATE_LOW] or [STATE_OK]. */
    data class Info(val total: Int, val left: Int, val used: Int, val single: Boolean, val state: String, val added: String?, val source: String?, val lastUsed: String?) {
        val low get() = state != STATE_OK
    }

    /** The counts of a `backup` → null (none, or a later format). */
    fun info(b: JsonElement?): Info? {
        val n = normalize(b) ?: return null
        val list = n.getAsJsonArray("codes").map { it as JsonObject }
        val total = list.size
        val used = list.filter { isUsed(it) }
        val left = total - used.size
        val last = used.mapNotNull { (it.get("used") as? JsonPrimitive)?.takeIf { p -> p.isString }?.asString?.takeIf { s -> isoDay(s).isNotEmpty() } }.sorted().lastOrNull()
        val added = (n.get("added") as? JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { isoDay(it).isNotEmpty() }
        val source = (n.get("source") as? JsonPrimitive)?.takeIf { it.isString }?.asString
        return Info(total, left, used.size, total == 1, state(total, left), added, source, last)
    }

    /** The warning of a count: 2 or fewer left yellow, none red; never for a single code. */
    fun state(total: Int, left: Int): String = when {
        total < 2 -> STATE_OK
        left <= 0 -> STATE_EMPTY
        left <= LOW -> STATE_LOW
        else -> STATE_OK
    }

    /** Does the entry's type have the section „Backup-Codes“ (login, 2FA)? Other types keep the key, unshown. */
    fun place(d: EntryData?): Boolean = d != null && d.type in TYPES

    /** The badge of a list row („7/10“): only for a login / 2FA entry with codes. */
    fun summary(d: EntryData): Info? = if (place(d)) info(d.backup) else null

    /** The entries whose codes run out („Wenige Backup-Codes“): fewest left first, then by title. */
    fun lowEntries(entries: List<Entry>): List<Entry> = entries.mapNotNull { e -> if (e.trashed) null else summary(e.data)?.takeIf { it.low }?.let { e to it } }
        .sortedWith { a, b -> a.second.left.compareTo(b.second.left).takeIf { it != 0 } ?: TagCollation.compare(a.first.data.title, b.first.data.title) }
        .map { it.first }

    /** An entry with one code (by its key) marked used on [day] (null: open again) → its new data, or null (no such code). */
    fun setUsed(d: EntryData, key: String, day: String?): EntryData? {
        if (!isShape(d.backup)) return null
        val out = d.backup!!.deepCopy() as JsonObject
        val k = key(key)
        var hit = false
        for (e in out.getAsJsonArray("codes")) {
            val x = e as JsonObject
            if (hit || key(x.get("c").asString) != k) continue
            hit = true
            if (day != null) x.addProperty("used", day) else x.remove("used")
        }
        return if (hit) d.copy(backup = normalize(out)) else null
    }

    /** A code for [apply]: [day] as it is, else [used] → today. */
    data class NewCode(val c: String, val used: Boolean = false, val day: String? = null)

    /**
     * A new set of codes for an entry (the import replaces the old set — it stays in the history) → the entry's new
     * data. No codes → the key goes. [source] one of [SOURCES] (another: none).
     */
    fun apply(d: EntryData, codes: List<NewCode>, source: String?, today: String = today()): EntryData {
        val list = JsonArray()
        codes.forEach { c ->
            list.add(JsonObject().apply {
                addProperty("c", c.c)
                if (!c.day.isNullOrEmpty()) addProperty("used", c.day) else if (c.used) addProperty("used", today)
            })
        }
        val b = JsonObject().apply {
            add("codes", list)
            addProperty("added", today)
            if (source in SOURCES) addProperty("source", source)
        }
        return d.copy(backup = normalize(b))
    }

    /** „Neuer Eintrag“ of the import: a login without a password, only with the codes. */
    fun newEntry(title: String, codes: List<NewCode>, source: String?, today: String = today()): EntryData =
        apply(EntryData(type = "login", title = jsTrim(title)), codes, source, today)

    /**
     * The codes as the editor's text: one per line, a used one with " ✓" ([fromText] reads it back, keeping the day a
     * code was used on).
     */
    fun toText(b: JsonElement?): String = codes(b).joinToString("\n") { it.c + if (it.isUsed) " ✓" else "" }

    /** The editor's text → the entry's new data (the days of codes it had are kept; a new tick: today). */
    fun fromText(d: EntryData, text: String, today: String = today()): EntryData {
        val before = normalize(d.backup)
        val days = HashMap<String, JsonElement>()
        before?.getAsJsonArray("codes")?.forEach { e -> (e as JsonObject).get("used")?.let { u -> days[key(e.get("c").asString)] = u } }
        val list = JsonArray()
        text.split('\n').forEach { raw ->
            var t = jsTrim(raw)
            val used = t.endsWith("✓") || t.endsWith("✔")
            if (used) t = jsTrim(t.dropLast(1))
            if (clean(t).isEmpty()) return@forEach
            list.add(JsonObject().apply {
                addProperty("c", t)
                if (used) add("used", days[key(t)] ?: JsonPrimitive(today))
            })
        }
        if (list.size() == 0) return d.copy(backup = null)
        val b = JsonObject().apply {
            add("codes", list)
            if (before != null) {
                for ((n, v) in before.entrySet()) if (n != "codes") add(n, v.deepCopy())
            } else {
                addProperty("added", today)
                addProperty("source", "manual")
            }
        }
        return d.copy(backup = normalize(b))
    }

    // ─── a conflict that differs only in used marks ───────────────────

    /** A stable text of a value (keys sorted): two entries compared whatever order their keys came in. */
    private fun canon(v: JsonElement?): String = when (v) {
        null, is JsonNull -> "null"
        is JsonArray -> v.joinToString(",", "[", "]") { canon(it) }
        is JsonObject -> v.keySet().sorted().joinToString(",", "{", "}") { JsonPrimitive(it).toString() + ":" + canon(v.get(it)) }
        is JsonPrimitive -> if (v.isNumber) {
            val d = v.asDouble
            if (d % 1.0 == 0.0 && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()
        } else v.toString()
        else -> v.toString()
    }

    private fun json(d: EntryData): JsonObject = JsonParser.parseString(d.toJson()).asJsonObject

    private fun withoutUsed(x: JsonObject): String {
        val c = x.deepCopy()
        if (isShape(c.get("backup"))) c.getAsJsonObject("backup").getAsJsonArray("codes").forEach { (it as JsonObject).remove("used") }
        return canon(c)
    }

    private fun usedByKey(x: JsonObject?): Map<String, JsonElement?> {
        val m = LinkedHashMap<String, JsonElement?>()
        if (x != null && isShape(x.get("backup"))) {
            x.getAsJsonObject("backup").getAsJsonArray("codes").forEach { e -> val o = e as JsonObject; m[key(o.get("c").asString)] = usedOf(o.get("used")) }
        }
        return m
    }

    /**
     * A save's conflict that differs only in which codes are used → the merged entry, else null (the normal conflict
     * copy). [mine]: what this device wanted to save, [theirs]: the server's newer version, [base] (optional): the
     * version mine was made from. Without base: theirs, each code used on the earliest day either side has (used wins).
     * With base (three-way): when only the used marks differ between mine and theirs, or one side changed nothing but
     * used marks since base, the other side's entry with each code's mark taken from the side that changed it (mine first).
     */
    fun merge(mine: EntryData, theirs: EntryData, base: EntryData? = null): EntryData? {
        if (!mine.known || !theirs.known || (base != null && !base.known)) return null
        if (!mine.backupEditable || !theirs.backupEditable || (base != null && !base.backupEditable)) return null
        val m = json(mine)
        val t = json(theirs)
        val b = base?.let { json(it) }
        val sm = withoutUsed(m)
        val st = withoutUsed(t)
        val sb = b?.let { withoutUsed(it) }
        val result = when {
            sm == st -> t
            b != null && sb == st -> m
            b != null && sb == sm -> t
            else -> return null
        }
        val mu = usedByKey(m)
        val tu = usedByKey(t)
        val bu = b?.let { usedByKey(it) }
        val out = result.deepCopy()
        if (isShape(out.get("backup"))) {
            out.getAsJsonObject("backup").getAsJsonArray("codes").forEach { e ->
                val c = e as JsonObject
                val k = key(c.get("c").asString)
                val u = if (bu != null) {
                    val mv = mu[k]
                    val bv = bu[k]
                    if (mu.containsKey(k) && canon(mv) != canon(bv)) mv else if (tu.containsKey(k)) tu[k] else mv
                } else {
                    earlierUsed(tu[k], mu[k])
                }
                if (u == null) c.remove("used") else c.add("used", u)
            }
        }
        return EntryData.fromJson(out.toString())
    }

    // ─── reading codes out of a text ──────────────────────────────────
    //
    // parse(text, fileName) — the same steps in every client (backup-code-vectors.json "parse"):
    //   1. at most 64 KB of text ([decode] reads a file's bytes: UTF-8, UTF-16 with BOM, else Windows-1252);
    //   2. NFKC; no-break / figure / narrow spaces → a blank, a tab → three; typographic dashes → "-"; CR LF / CR → LF;
    //   3. each line splits into columns at 3 or more blanks, at "," / ";" and before a list number in the line ("6. ");
    //   4. list marks at the start go; "[x]", "✓", "✔", "☑", "x " before, "~~…~~" around and "(used)" / "(verbraucht)" /
    //      "(benutzt)" / "(verwendet)" or "✓" after mark a code used;
    //   5. a candidate: 1–8 groups of letters / digits joined by one blank or "-", 6–32 of them without the joins, with a
    //      digit — or all one case with few vowels and no word of the stop list; an ISO date or a number after a line
    //      "Tel / Telefon / Phone / Support / Hotline / Fax" is none;
    //   6. its shape (group lengths with their joins and its characters); the most frequent layout with 3 or more codes
    //      wins (sure), the others not („sieht anders aus“); else exactly one candidate of 20 or more characters is a
    //      single recovery code; codes with distinct list numbers are ordered by them;
    //   7. the service from a head line or the file name, the account from an e-mail address, "Konto: …", "name@host" or
    //      a lone word in the head.

    private val STOP = setOf(
        "backup", "backups", "codes", "code", "recovery", "verification", "account", "konto", "user", "benutzer",
        "nutzer", "username", "einmal", "verwenden", "verwendet", "your", "ihre", "deine", "these", "diese", "keep", "safe", "page",
        "seite", "from", "with", "mit", "und", "and", "the", "der", "die", "das", "for", "fuer", "only", "nur", "once", "sicher",
        "wiederherstellung", "wiederherstellungscodes", "printed", "gedruckt", "erstellt", "created", "generated", "download",
    )
    private val PREFIX = Regex("^(?:([0-9]{1,2})[.):](?=$WS|\\z)|[-*•·▪◦‣](?=$WS|[A-Za-z0-9])|\\[([ xX✓✔]?)\\]|([☐☑✓✔])|([xX])(?=$WS+[A-Za-z0-9]))$WS*")
    private val USED_AFTER = Regex("\\((?:used|verbraucht|benutzt|verwendet)\\)\\z", RegexOption.IGNORE_CASE)
    private val CANDIDATE = Regex("^[A-Za-z0-9]{2,32}(?:[ -][A-Za-z0-9]{2,12}){0,7}$")
    private val ODD = Regex("^[A-Za-z0-9?]{2,32}(?:[ -][A-Za-z0-9?]{2,12}){0,7}$")
    private val PHONE_CTX = Regex("$WB(?:tel|telefon|phone|support|hotline|fax|mobil|mobile)$WB", RegexOption.IGNORE_CASE)
    private val PHONE = Regex("^0[0-9][0-9 ]{6,}$")
    private val HEAD = Regex("(?:backup|recovery)[- ]?codes?|wiederherstellungs-?codes?", RegexOption.IGNORE_CASE)
    private val KNOWN = mapOf("4+4 digit" to 10, "5-5 hex" to 16, "4-4 lower-alnum" to 10, "10 upper-alnum" to 10, "5-5-5-5-5 upper-alnum" to 1)
    private val CLASS_RANK = mapOf("digit" to 0, "hex" to 1, "lower-alnum" to 2, "upper-alnum" to 2, "mixed" to 3)

    /** A file's bytes → text: UTF-8 (BOM or valid), UTF-16 LE / BE with BOM, else Windows-1252 (as browsers decode it). */
    fun decode(b: ByteArray): String {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xff else -1
        if (at(0) == 0xef && at(1) == 0xbb && at(2) == 0xbf) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (at(0) == 0xff && at(1) == 0xfe) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (at(0) == 0xfe && at(1) == 0xff) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) {
            windows1252(b)
        }
    }

    private const val CP1252_HIGH = "\u20ac\u0081\u201a\u0192\u201e\u2026\u2020\u2021\u02c6\u2030\u0160\u2039\u0152\u008d\u017d\u008f" +
        "\u0090\u2018\u2019\u201c\u201d\u2022\u2013\u2014\u02dc\u2122\u0161\u203a\u0153\u009d\u017e\u0178"

    /** Windows-1252 as the WHATWG encoding standard reads it (0x81, 0x8D, 0x8F, 0x90, 0x9D stay as they are). */
    internal fun windows1252(b: ByteArray): String {
        val sb = StringBuilder(b.size)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append(if (v in 0x80..0x9f) CP1252_HIGH[v - 0x80] else v.toChar())
        }
        return sb.toString()
    }

    /** Step 2: the text every client reads codes from. */
    fun text(text: String): String = Normalizer.normalize(text.removePrefix("\uFEFF"), Normalizer.Form.NFKC)
        .replace(Regex("[\\u00a0\\u2007\\u202f]"), " ").replace("\t", "   ")
        .replace(Regex("[\\u2010-\\u2015\\u2212]"), "-").replace(Regex("\\r\\n?"), "\n")

    private fun cls(a: String) = when {
        a.all { it in '0'..'9' } -> "digit"
        a.all { it in '0'..'9' || it in 'a'..'f' } -> "hex"
        a.all { it in '0'..'9' || it in 'a'..'z' } -> "lower-alnum"
        a.all { it in '0'..'9' || it in 'A'..'Z' } -> "upper-alnum"
        else -> "mixed"
    }

    private fun fits(c: String, dom: String) = c == dom || c == "digit" || (c == "hex" && dom == "lower-alnum") || dom == "mixed"

    /** "4+4", "5-5", "10" — the group lengths with their joins. */
    private fun layout(code: String): String {
        val out = StringBuilder()
        var n = 0
        for (ch in code) {
            if (ch == ' ' || ch == '-') {
                out.append(n).append(if (ch == ' ') '+' else '-')
                n = 0
            } else n++
        }
        return out.append(n).toString()
    }

    private class Cand(val c: String, var used: Boolean, val n: Int?, val odd: Boolean = false) {
        var line = 0
    }

    /** One column of a line → a candidate or null. */
    private fun segment(seg: String, ctx: String): Cand? {
        var s = jsTrim(seg)
        var used = false
        var n: Int? = null
        var g = 0
        while (g < 3 && s.isNotEmpty()) {
            val m = PREFIX.find(s) ?: break
            if (m.value.isEmpty()) break
            m.groups[1]?.value?.takeIf { it.isNotEmpty() }?.let { n = it.toInt() }
            val box = m.groups[2]?.value.orEmpty()
            val mark = m.groups[3]?.value.orEmpty()
            val x = m.groups[4]?.value.orEmpty()
            if ((box.isNotEmpty() && box != " ") || (mark.isNotEmpty() && mark != "☐") || x.isNotEmpty()) used = true
            s = s.substring(m.value.length)
            g++
        }
        fun unstrike() {
            if (s.length > 4 && s.startsWith("~~") && s.endsWith("~~")) {
                used = true
                s = jsTrim(s.substring(2, s.length - 2))
            }
        }
        unstrike()
        val tail = s.lastOrNull()
        if (tail == '✓' || tail == '✔' || tail == '☑') {
            used = true
            s = jsTrim(s.dropLast(1))
        }
        if (USED_AFTER.containsMatchIn(s)) {
            used = true
            s = jsTrim(s.replace(USED_AFTER, ""))
        }
        unstrike()
        s = jsTrim(s)
        // a code with one or two "?" (a copying or reading mistake) is shown as one that looks different, never chosen
        if (!CANDIDATE.matches(s)) {
            val odd = ODD.matches(s) && s.count { it == '?' } <= 2 && s.any { it in '0'..'9' } && s.replace(" ", "").replace("-", "").length >= 6
            return if (odd) Cand(clean(s), used, n, odd = true) else null
        }
        val a = s.replace(" ", "").replace("-", "")
        if (a.length < 6 || a.length > 32) return null
        if (a.none { it in '0'..'9' }) {
            if (a != lower(a) && a != upper(a)) return null
            val vowels = a.count { it in "aeiouyAEIOUY" }
            if (vowels.toDouble() / a.length > 0.25) return null
            if (s.split(' ', '-').any { lower(it) in STOP }) return null
        }
        if (ISO_DAY.matches(s)) return null
        if (PHONE.matches(s) && ctx.isNotEmpty() && PHONE_CTX.containsMatchIn(ctx)) return null
        return Cand(clean(s), used, n)
    }

    private val COLUMN_SPLIT = Regex(" {3,}|[,;]")
    private val LIST_NUMBER = Regex("^[0-9]{1,2}[.)]$")

    /** A line → its columns (step 3). */
    private fun columns(line: String): List<String> {
        val out = ArrayList<String>()
        for (part in line.split(COLUMN_SPLIT)) {
            // a list number inside the part ("1. 1047 2291 6. 6219 0458") starts a new column
            val cur = ArrayList<String>()
            val all = part.split(' ').filter { it.isNotEmpty() }
            all.forEachIndexed { i, w ->
                if (cur.isNotEmpty() && LIST_NUMBER.matches(w) && i + 1 < all.size) {
                    out += cur.joinToString(" ")
                    cur.clear()
                }
                cur += w
            }
            if (cur.isNotEmpty()) out += cur.joinToString(" ")
        }
        return out
    }

    private class Item(val c: String, var used: Boolean, val n: Int?, val line: Int, val layout: String, val glen: String, val cls: String, val len: Int, val odd: Boolean) {
        var sure = false
    }

    /** A code's shape: its layout ("4+4") and the class of its characters. */
    data class Shape(val key: String, val layout: String, val cls: String, val count: Int)

    private class Analysis(val list: List<Item>, val shape: Shape?, val single: Boolean)

    /** Step 6 over candidates (in file order). */
    private fun analyze(cands: List<Cand>): Analysis {
        val seen = HashMap<String, Item>()
        val list = ArrayList<Item>()
        for (x in cands) {
            val k = upper(x.c.replace(" ", "").replace("-", ""))
            val had = seen[k]
            if (had != null) {
                if (x.used) had.used = true
                continue
            }
            val l = layout(x.c)
            val o = Item(x.c, x.used, x.n, x.line, l, l.replace('+', '.').replace('-', '.'), cls(x.c.replace(" ", "").replace("-", "")), k.length, x.odd)
            seen[k] = o
            list += o
        }
        // the group lengths decide ("1047 2291" and "7741-9023" are alike); the join most of them use names the shape
        val byLayout = LinkedHashMap<String, Int>()
        list.forEach { if (!it.odd) byLayout[it.glen] = (byLayout[it.glen] ?: 0) + 1 }
        var best: String? = null
        byLayout.forEach { (l, n) -> if (best == null || n > byLayout[best]!!) best = l }
        var shape: Shape? = null
        var single = false
        if (best != null && byLayout[best]!! >= 3) {
            val clsCount = LinkedHashMap<String, Int>()
            list.forEach { if (it.glen == best && !it.odd) clsCount[it.cls] = (clsCount[it.cls] ?: 0) + 1 }
            val dom = clsCount.keys.sortedWith { a, b -> (clsCount[b]!! - clsCount[a]!!).takeIf { it != 0 } ?: (CLASS_RANK[b]!! - CLASS_RANK[a]!!) }.first()
            val fit = list.filter { it.glen == best && !it.odd && fits(it.cls, dom) }
            if (fit.size >= 3) {
                val joins = LinkedHashMap<String, Int>()
                fit.forEach { it.sure = true; joins[it.layout] = (joins[it.layout] ?: 0) + 1 }
                var lay = fit[0].layout
                joins.forEach { (l, n) -> if (n > joins[lay]!!) lay = l }
                shape = Shape("$lay $dom", lay, dom, fit.size)
            }
        }
        if (shape == null) {
            val long = list.filter { it.len >= 20 && !it.odd }
            if (long.size == 1) {
                long[0].sure = true
                single = true
                shape = Shape(long[0].layout + " " + long[0].cls, long[0].layout, long[0].cls, 1)
            }
        }
        val sure = list.filter { it.sure }
        val nums = sure.map { it.n }
        var ordered: List<Item> = list
        if (sure.size >= 2 && nums.all { it != null } && nums.toSet().size == nums.size) {
            val at = list.withIndex().associate { (i, x) -> x to i }
            ordered = list.sortedWith(compareBy<Item>({ if (it.sure) it.n!!.toLong() else Long.MAX_VALUE }, { at[it]!! }))
        }
        return Analysis(ordered, shape, single)
    }

    /** s without the given characters at both ends. */
    private fun trimChars(s: String, chars: String): String = s.trim { it in chars }

    private val TITLE_START = Regex("(^|[$NOT_WS-])(\\p{L})")

    private fun titleCase(s: String): String =
        if (s == lower(s) || s == upper(s)) lower(s).replace(TITLE_START) { it.groupValues[1] + upper(it.groupValues[2]) } else s

    private val GENERIC_NAME = Regex("^(?:download|downloads|file|datei|dokument|document|scan|export|unbenannt|untitled|text|neu|new|codes?|backup|recovery|keys?|liste|list|notes?|notizen?)$", RegexOption.IGNORE_CASE)
    private val FILE_STEPS = listOf(
        Regex("\\([0-9]+\\)"),
        Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}(?:[ T_-]?[0-9]{2}[-.:]?[0-9]{2}(?:[-.:]?[0-9]{2})?)?"),
        Regex("[0-9]{1,2}\\.[0-9]{1,2}\\.[0-9]{2,4}"),
        Regex("(?:^|[-_ .])(?:backup|recovery|wiederherstellungs?|verification|2fa)(?:[-_ ]?(?:codes?|keys?|schl(?:ü|ue)ssel))?(?=\\z|[-_ .])", RegexOption.IGNORE_CASE),
        Regex("(?:^|[-_ .])(?:codes?)(?=\\z|[-_ .])", RegexOption.IGNORE_CASE),
        Regex("(?:^|[-_ .])[0-9]+(?=\\z|[-_ .])"),
    )

    /** The service a file name suggests ("beispiel-cloud-backup-codes.txt" → "Beispiel-Cloud"), else "". */
    fun serviceFromFile(name: String?): String {
        var s = name.orEmpty().split('\\', '/').last().replace(Regex("\\.[A-Za-z0-9]{1,5}\\z"), "")
        FILE_STEPS.forEach { s = s.replace(it, " ") }
        s = s.replace(Regex("[${NOT_WS}_.]+"), " ").replace(Regex(" ?- ?"), "-")
        s = trimChars(s, " -")
        if (s.length < 2 || s.length > 40 || GENERIC_NAME.matches(s) || !s.any { Character.isLetter(it) }) return ""
        return titleCase(s)
    }

    private val QUOTES = Regex("[„“”\"'‚‘’«»]")
    private val HEAD_ACCOUNT = Regex("^(?:account|konto|user|benutzer|nutzer)(?: *: *| +)([^$NOT_WS:]+)", RegexOption.IGNORE_CASE)

    /** What a head line names: a service, an account or nothing. */
    private fun headName(x: String): Pair<String?, String?>? {
        val v = jsTrim(x.split(Regex("[.!?,;:(]"))[0].replace(QUOTES, ""))
        HEAD_ACCOUNT.find(v)?.let { return null to it.groupValues[1] }
        if (v.contains('@')) return null to v.split('@')[0].split(WS_RUN).last()
        val words = v.split(WS_RUN).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 4 || v.length > 40 || words.all { lower(it) in STOP }) return null
        return titleCase(v) to null
    }

    private val HEAD_FOR = Regex("(?:backup|recovery|wiederherstellungs|verification)[- ]?codes?$WS+(?:for|für|fuer|von)$WS+(.+)$", RegexOption.IGNORE_CASE)
    private val HEAD_TAIL = Regex("^(.+?)$WS*[-:]?$WS+(?:backup|recovery|verification)[- ]?codes?$WS*:?$", RegexOption.IGNORE_CASE)
    private val HEAD_TAIL_DE = Regex("^(.+?)$WS*[-:]?$WS+wiederherstellungs-?codes?$WS*:?$", RegexOption.IGNORE_CASE)
    private val MAIL = Regex("[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\\.[A-Za-z0-9-]{1,63}){1,8}")
    private val NAMED = Regex("$WB(?:account|konto|user|benutzer(?:name)?|username|nutzer)$WB(?: *: *| +)([^$NOT_WS,;:]{1,64})", RegexOption.IGNORE_CASE)
    private val LOCAL = Regex("(?:\\A|$WS)([A-Za-z0-9._-]{1,64})@[A-Za-z0-9-]{1,63}$WB(?!\\.)")
    private val LONE = Regex("^[a-z0-9][a-z0-9._+-]{2,63}$")

    private data class Names(val service: String, val from: String?, val account: String)

    /** Step 7 over the normalised lines, the index of the first code line and the file name. */
    private fun names(lines: List<String>, first: Int, fileName: String?): Names {
        val head = lines.subList(0, if (first < 0) minOf(lines.size, 12) else first).map { jsTrim(it) }.filter { it.isNotEmpty() }.take(12)
        var service = ""
        var from: String? = null
        var account = ""
        for (l in head) {
            if (l.length > 200) continue
            val line = trimChars(l, "-*•#= ")
            val m = HEAD_FOR.find(line) ?: HEAD_TAIL.find(line) ?: HEAD_TAIL_DE.find(line) ?: continue
            val r = headName(m.groupValues[1]) ?: continue
            if (r.first != null && service.isEmpty()) {
                service = r.first!!
                from = "head"
            }
            if (r.second != null && account.isEmpty()) account = r.second!!
        }
        val text = lines.joinToString("\n")
        MAIL.find(text)?.let { if (account.isEmpty()) account = it.value }
        val named = NAMED.find(head.joinToString("\n"))
        val namedValue = named?.let { trimChars(it.groupValues[1], ".!?") }.orEmpty()
        if (account.isEmpty() && namedValue.isNotEmpty() && lower(namedValue) !in STOP) account = namedValue
        if (account.isEmpty()) LOCAL.find(text)?.let { account = it.groupValues[1] }
        if (account.isEmpty()) {
            for (l in head) {
                if (!LONE.matches(l) || l.none { it in 'a'..'z' } || l in STOP) continue
                if (service.isNotEmpty() && fold(l) == fold(service)) continue
                account = l
                break
            }
        }
        if (service.isEmpty()) {
            service = serviceFromFile(fileName)
            if (service.isNotEmpty()) from = "file"
        }
        return Names(service, from, account)
    }

    /** A code found in a text: [sure] (the dominant shape) or not („sieht anders aus“, not chosen at first). */
    data class Found(val c: String, val used: Boolean, val sure: Boolean, val n: Int? = null)

    /** A line of the text and what it is: [LINE_CODE], [LINE_UNSURE], [LINE_IGNORED] or [LINE_EMPTY]. */
    data class Line(val t: String, val k: String)

    const val LINE_CODE = "code"
    const val LINE_UNSURE = "unsure"
    const val LINE_IGNORED = "ignored"
    const val LINE_EMPTY = "empty"

    /** What [parse] read: the codes, their shape, the service and account it suggests; [error] "too_large" / "too_many". */
    data class Parsed(
        val codes: List<Found>,
        val shape: Shape?,
        val expected: Int?,
        val service: String,
        val serviceFrom: String?,
        val account: String,
        val single: Boolean,
        val lines: List<Line>,
        val ignored: Int,
        val error: String?,
    ) {
        val sure get() = codes.filter { it.sure }
    }

    private fun empty(error: String?) = Parsed(emptyList(), null, null, "", null, "", false, emptyList(), 0, error)

    /** A text (a file's, a paste, a PDF's lines) → the codes in it, see above. */
    fun parse(text: String?, fileName: String? = null): Parsed {
        if (text == null) return empty(null)
        if (text.length > MAX_TEXT) return empty("too_large")
        val lines = text(text).split('\n').take(4000)
        val cands = ArrayList<Cand>()
        val perLine = lines.map { ArrayList<Cand>() }
        var prev = ""
        lines.forEachIndexed { i, line ->
            val ctx = prev + "\n" + line
            for (seg in columns(line)) {
                val c = segment(seg, ctx) ?: continue
                c.line = i
                cands += c
                perLine[i] += c
            }
            if (jsTrim(line).isNotEmpty()) prev = line
        }
        val r = analyze(cands)
        val byCode = r.list.associateBy { upper(it.c.replace(" ", "").replace("-", "")) }
        var firstSure = -1
        r.list.forEach { if (it.sure && (firstSure < 0 || it.line < firstSure)) firstSure = it.line }
        val firstAny = if (cands.isNotEmpty()) cands[0].line else -1
        val n = names(lines, if (firstSure >= 0) firstSure else firstAny, fileName)
        var ignored = 0
        val shown = lines.mapIndexed { i, line ->
            if (jsTrim(line).isEmpty()) return@mapIndexed Line(line, LINE_EMPTY)
            val cs = perLine[i].map { byCode[upper(it.c.replace(" ", "").replace("-", ""))] }
            when {
                cs.any { it != null && it.sure } -> Line(line, LINE_CODE)
                cs.isNotEmpty() -> Line(line, LINE_UNSURE)
                else -> {
                    ignored++
                    Line(line, LINE_IGNORED)
                }
            }
        }
        val codes = r.list.take(MAX_CODES).map { Found(it.c, it.used, it.sure, it.n) }
        return Parsed(
            codes, r.shape, r.shape?.let { KNOWN[it.key] }, n.service, n.from, n.account, r.single, shown, ignored,
            if (r.list.size > MAX_CODES) "too_many" else null,
        )
    }

    /** Is a text (an import that is no password manager's export) a file of backup codes? 3 sure codes, or one recovery code. */
    fun isCodeText(text: String): Boolean {
        val r = parse(text)
        return r.single || r.sure.size >= 3
    }

    // ─── a PDF's text items → lines ───────────────────────────────────

    /** A text item of a PDF in user space (x to the right, y up), as [VaultPdfText] (and pdf.js) give them. */
    data class PdfItem(val str: String, val x: Double, val y: Double, val w: Double?, val h: Double?, val page: Int = 1)

    /**
     * The text items of a PDF → lines of text for [parse]. Items of one page whose baselines are within 0.4 of their
     * height form a line, ordered by x; a gap of 1.5 heights or more becomes three blanks (a new column for the
     * parser), a smaller one of 0.15 heights a blank. Pages are separated by an empty line.
     */
    fun pdfText(items: List<PdfItem>): String {
        class It(val s: String, val x: Double, val y: Double, val w: Double, val h: Double, val p: Int, val i: Int)
        class Ln(var y: Double, var h: Double, val items: MutableList<It>)
        val list = items.filter { jsTrim(it.str).isNotEmpty() && it.x.isFinite() && it.y.isFinite() }.mapIndexed { i, it ->
            val hh = it.h?.takeIf { h -> h.isFinite() && h > 0 } ?: 10.0
            It(it.str, it.x, it.y, it.w?.takeIf { w -> w.isFinite() && w > 0 } ?: (it.str.length * hh * 0.5), hh, it.page, i)
        }.sortedWith(compareBy<It>({ it.p }, { -it.y }, { it.x }, { it.i }))
        val pages = ArrayList<MutableList<Ln>>()
        var lines: MutableList<Ln> = ArrayList()
        var page: Int? = null
        for (it in list) {
            if (it.p != page) {
                page = it.p
                lines = ArrayList()
                pages += lines
            }
            val last = lines.lastOrNull()
            if (last != null && kotlin.math.abs(last.y - it.y) <= 0.4 * maxOf(last.h, it.h)) {
                last.items += it
                last.h = maxOf(last.h, it.h)
            } else {
                lines += Ln(it.y, it.h, mutableListOf(it))
            }
        }
        return pages.joinToString("\n\n") { ls ->
            ls.joinToString("\n") { l ->
                val row = l.items.sortedWith(compareBy<It>({ it.x }, { it.i }))
                var out = ""
                var end: Double? = null
                for (it in row) {
                    if (end != null) {
                        val gap = it.x - end
                        val unit = maxOf(it.h, 1.0)
                        if (gap >= 1.5 * unit) out = jsTrimEnd(out) + "   "
                        else if (gap >= 0.15 * unit && !out.endsWith(" ") && !it.s.startsWith(" ")) out += " "
                    }
                    out += it.s
                    end = maxOf(end ?: Double.NEGATIVE_INFINITY, it.x + it.w)
                }
                jsTrimEnd(out)
            }
        }
    }

    // ─── codes kept elsewhere: a note, a custom field ─────────────────

    /** A block of codes under a heading in a note: its codes and the note lines it holds (heading included). */
    data class NoteBlock(val codes: List<NewCode>, val lines: List<Int>, val heading: Int)

    /** A block under a heading ("Backup-Codes:", "Recovery codes") in a note → null without one (≥ 3 sure codes). */
    fun noteBlock(notes: String?): NoteBlock? {
        if (notes.isNullOrEmpty()) return null
        val lines = notes.split(Regex("\\r?\\n")).take(2000)
        for (i in lines.indices) {
            if (!HEAD.containsMatchIn(lines[i]) || lines[i].length > 200) continue
            var cands = ArrayList<Cand>()
            val used = arrayListOf(i)
            val colon = lines[i].indexOf(':')
            if (colon >= 0) {
                columns(text(lines[i].substring(colon + 1))).forEach { seg -> segment(seg, "")?.let { it.line = i; cands += it } }
            }
            var started = cands.isNotEmpty()
            for (j in i + 1 until lines.size) {
                val line = text(lines[j])
                if (jsTrim(line).isEmpty()) {
                    if (started) break
                    used += j
                    continue
                }
                val found = ArrayList<Cand>()
                columns(line).forEach { seg -> segment(seg, "")?.let { it.line = j; found += it } }
                if (found.isEmpty()) break
                started = true
                cands = ArrayList(cands + found)
                used += j
            }
            val r = analyze(cands)
            val sure = r.list.filter { it.sure }
            if (sure.size >= 3 && !r.single) {
                // trailing blank lines are not the block's
                while (used.isNotEmpty() && jsTrim(lines[used.last()]).isEmpty()) used.removeAt(used.size - 1)
                return NoteBlock(sure.take(MAX_CODES).map { NewCode(it.c, it.used) }, used, i)
            }
        }
        return null
    }

    /** Codes an entry keeps elsewhere: [FROM_NOTE] (its [lines]) or [FROM_CUSTOM] (the field at [index], [name]). */
    data class Offer(val from: String, val codes: List<NewCode>, val lines: List<Int> = emptyList(), val index: Int = -1, val name: String = "")

    const val FROM_NOTE = "note"
    const val FROM_CUSTOM = "custom"

    /**
     * „In der Notiz stehen 10 Backup-Codes – übernehmen?“: a block in the entry's note, else a custom field named like
     * "Backup Codes" / "Recovery Codes" / "Wiederherstellungscodes" → the offer, or null (also when the entry already
     * holds every one of them).
     */
    fun offer(d: EntryData): Offer? {
        if (!place(d) || !d.backupEditable) return null
        val have = codes(d.backup).map { it.key }.toSet()
        fun fresh(list: List<NewCode>) = list.any { key(it.c) !in have }
        noteBlock(d.notes)?.let { n -> if (fresh(n.codes)) return Offer(FROM_NOTE, n.codes, lines = n.lines) }
        d.custom.forEachIndexed { i, c ->
            if (!HEAD.containsMatchIn(c.name)) return@forEachIndexed
            val r = parse(c.value)
            val list = r.sure.map { NewCode(it.c, it.used) }
            if ((list.size >= 3 || r.single) && fresh(list)) return Offer(FROM_CUSTOM, list, index = i, name = c.name)
        }
        return null
    }

    /** A note without the given lines; blank runs collapse (the reference's noteWithout). */
    fun noteWithout(notes: String, lineIndexes: Collection<Int>): String {
        val drop = lineIndexes.toSet()
        return jsTrim(notes.split(Regex("\\r?\\n")).filterIndexed { i, _ -> i !in drop }.joinToString("\n").replace(Regex("\\n{3,}"), "\n\n"))
    }

    /** The codes of an offer into the entry's `backup` (replacing a set it had); [remove]: the note lines / the field go. */
    fun takeOver(d: EntryData, offer: Offer, remove: Boolean = true, source: String = "note", today: String = today()): EntryData {
        var out = d
        if (remove) {
            out = when (offer.from) {
                FROM_NOTE -> out.copy(notes = noteWithout(out.notes, offer.lines))
                FROM_CUSTOM -> out.copy(custom = out.custom.filterIndexed { i, _ -> i != offer.index })
                else -> out
            }
        }
        return apply(out, offer.codes, source, today)
    }

    /** How many entries of an import hold backup codes in a note or a custom field. */
    fun importCount(entries: List<EntryData>): Int = entries.count { offer(it) != null }

    /** The entries an import saves with „Backup-Codes übernehmen“ ([take] on: the codes move into `backup`). */
    fun importWithBackup(entries: List<EntryData>, take: Boolean, today: String = today()): List<EntryData> =
        if (!take) entries else entries.map { e -> offer(e)?.let { takeOver(e, it, remove = true, source = "import", today = today) } ?: e }

    // ─── „Speichern in“ ───────────────────────────────────────────────

    /** What [target] needs of an entry (no secrets). */
    data class TargetEntry(
        val id: String,
        val vaultId: String,
        val type: String,
        val title: String,
        val username: String,
        val urls: List<String>,
        val apps: List<String>,
        val trashed: Boolean,
    )

    fun targetEntry(e: Entry) = TargetEntry(e.id, e.vaultId, e.data.type, e.data.title, e.data.username, e.data.urls, e.data.apps, e.trashed)

    data class Ranked(val id: String, val score: Int, val why: List<String>)

    data class Target(val best: String?, val ranked: List<Ranked>)

    /** The host of a web address, lower case, without "www." (the reference's urlHost). */
    internal fun urlHost(url: String?): String? {
        var s = lower(jsTrim(url ?: return null))
        if (s.isEmpty()) return null
        val i = s.indexOf("://")
        if (i >= 0) s = s.substring(i + 3)
        s = s.split('/')[0].split('?')[0].split('#')[0]
        s = s.substring(s.lastIndexOf('@') + 1).split(':')[0].trimEnd('.')
        if (s.startsWith("www.")) s = s.substring(4)
        if (s.isEmpty() || !Regex("^[\\p{L}\\p{Nd}.-]+$").matches(s)) return null
        return s
    }

    private val NOT_LETTER_DIGIT = Regex("[^\\p{L}\\p{N}]")

    /**
     * „Speichern in“: the writable login / 2FA entries that fit what the file names. Title equal to the service (folded:
     * case, umlauts and joins ignored) +3, contains it +2; a web address's host contains it +2; an app package +1; the
     * user name equal to the account +3 (its part before "@" +2). Only entries not in the trash, of [writable] vaults
     * (when given). best: the one top score of 3 or more — not by the user name alone when a service is known.
     */
    fun target(entries: List<TargetEntry>, service: String?, account: String?, writable: Set<String>? = null, limit: Int = 5): Target {
        fun compact(s: String?) = fold(s).replace(NOT_LETTER_DIGIT, "")
        val svc = compact(service)
        val acc = jsTrim(fold(account))
        fun local(s: String) = s.split('@')[0]
        val ranked = ArrayList<Pair<Ranked, String>>()
        for (e in entries) {
            if (e.trashed || e.type !in TYPES) continue
            if (writable != null && e.vaultId !in writable) continue
            var score = 0
            val why = ArrayList<String>()
            val t = compact(e.title)
            if (svc.isNotEmpty() && t.isNotEmpty()) {
                if (t == svc) {
                    score += 3
                    why += "title"
                } else if (t.contains(svc) || (t.length >= 4 && svc.contains(t))) {
                    score += 2
                    why += "title"
                }
            }
            if (svc.length >= 3 && e.urls.any { u -> urlHost(u)?.let { compact(it).contains(svc) } == true }) {
                score += 2
                why += "url"
            }
            if (svc.length >= 3 && e.apps.any { compact(it).contains(svc) }) {
                score += 1
                why += "app"
            }
            val user = jsTrim(fold(e.username))
            if (acc.isNotEmpty() && user.isNotEmpty()) {
                if (user == acc) {
                    score += 3
                    why += "user"
                } else if (local(user).isNotEmpty() && local(user) == local(acc)) {
                    score += 2
                    why += "user"
                }
            }
            if (score > 0) ranked += Ranked(e.id, score, why) to e.title
        }
        val sorted = ranked.sortedWith { a, b -> (b.first.score - a.first.score).takeIf { it != 0 } ?: TagCollation.compare(a.second, b.second) }.map { it.first }
        // the user name alone (people use the same one everywhere) never picks an entry for a service that names itself
        val top = sorted.firstOrNull()
        val named = top != null && (svc.isEmpty() || top.why.any { it != "user" })
        val best = if (top != null && named && top.score >= 3 && !(sorted.size > 1 && sorted[1].score == top.score)) top.id else null
        return Target(best, sorted.take(limit))
    }

    // ─── Vault's own CSV ──────────────────────────────────────────────

    /** The line `backup: 1047 2291 ✓, 3385 6102` of Vault's own CSV ("" without codes). */
    fun csvLine(b: JsonElement?): String {
        val list = codes(b)
        return if (list.isEmpty()) "" else "backup: " + list.joinToString(", ") { it.c + if (it.isUsed) " ✓" else "" }
    }

    /** The value of that line → codes (a "✓" → used today: the day is not in the file). */
    fun fromCsv(value: String, today: String = today()): List<NewCode> = value.split(',').mapNotNull { s ->
        val t = jsTrim(s)
        val used = t.endsWith("✓")
        val c = if (used) jsTrim(t.dropLast(1)) else t
        if (c.isEmpty()) null else NewCode(c, day = if (used) today else null)
    }
}
