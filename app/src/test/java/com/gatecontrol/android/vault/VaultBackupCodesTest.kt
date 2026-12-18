package com.gatecontrol.android.vault

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Backup codes (plugin gatecontrol-vault 1.8.0) against `backup-code-vectors.json` — the plugin's
 * `test/fixtures/backup-code-vectors.json`, copied as it is (client-core checks the same file) — every section; the
 * PDFs of `test/fixtures/backup-pdf` through this app's own reader ([VaultPdfText]). Then what the app adds: the
 * editor's text, the entry JSON round trip, a later format kept.
 */
class VaultBackupCodesTest {

    private val vectors: JsonObject = JsonParser.parseString(
        requireNotNull(javaClass.classLoader!!.getResource("backup-code-vectors.json")).readText(),
    ).asJsonObject
    private val today = vectors.get("today").asString

    private fun cases(name: String): List<JsonObject> = vectors.getAsJsonArray(name).map { it.asJsonObject }
    private fun what(c: JsonObject, i: Int) = c.get("\$comment")?.asString ?: "$i"
    private fun entry(e: JsonElement): EntryData = requireNotNull(EntryData.fromJson(e.toString())) { e.toString() }
    private fun stored(d: EntryData): JsonObject = JsonParser.parseString(d.toJson()).asJsonObject
    private fun str(e: JsonElement?): String? = if (e == null || e is JsonNull) null else e.asString
    private fun int(e: JsonElement?): Int? = if (e == null || e is JsonNull) null else e.asInt
    private fun newCodes(e: JsonElement): List<VaultBackupCodes.NewCode> = e.asJsonArray.map { x ->
        val o = x.asJsonObject
        val u = o.get("used")
        VaultBackupCodes.NewCode(
            o.get("c").asString,
            used = (u as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean == true,
            day = (u as? JsonPrimitive)?.takeIf { it.isString }?.asString,
        )
    }

    /** NewCodes as the vectors write an offer's / a note's codes: { c, used: bool }. */
    private fun asJson(list: List<VaultBackupCodes.NewCode>): JsonElement = JsonParser.parseString(
        list.joinToString(",", "[", "]") { "{\"c\":${JsonPrimitive(it.c)},\"used\":${it.used}}" },
    )

    @Test
    fun `vectors - limits, cleanCode, sameCode`() {
        val l = vectors.getAsJsonObject("limits")
        assertEquals(l.get("maxCodes").asInt, VaultBackupCodes.MAX_CODES)
        assertEquals(l.get("maxChars").asInt, VaultBackupCodes.MAX_CHARS)
        assertEquals(l.get("maxText").asInt, VaultBackupCodes.MAX_TEXT)
        assertEquals(l.get("low").asInt, VaultBackupCodes.LOW)
        for (c in cases("cleanCode")) assertEquals(c.get("out").asString, VaultBackupCodes.clean(c.get("in").asString), c.get("in").toString())
        for (c in cases("sameCode")) {
            assertEquals(c.get("same").asBoolean, VaultBackupCodes.key(c.get("a").asString) == VaultBackupCodes.key(c.get("b").asString), c.toString())
        }
    }

    @Test
    fun `vectors - normalize`() {
        for ((i, c) in cases("normalize").withIndex()) {
            val out = c.get("out")
            assertEquals(if (out is JsonNull) null else out, VaultBackupCodes.normalize(c.get("in")), "normalize $i")
            val editable = c.get("editable").asBoolean
            assertEquals(editable, VaultBackupCodes.isShape(c.get("in")), "editable $i")
        }
    }

    @Test
    fun `vectors - entry JSON - normalised, no key without codes, another shape kept, stable`() {
        for ((i, c) in cases("entry").withIndex()) {
            val d = entry(c.get("in"))
            val o = stored(d)
            assertEquals(c.get("hasKey").asBoolean, o.has("backup"), what(c, i))
            if (c.get("hasKey").asBoolean) assertEquals(c.get("stored"), o.get("backup"), what(c, i))
            assertEquals(c.get("editable").asBoolean, d.backupEditable, what(c, i))
            assertEquals(d.toJson(), EntryData.fromJson(d.toJson())!!.toJson(), "stable: ${what(c, i)}")
        }
    }

    @Test
    fun `vectors - info and summary`() {
        for ((i, c) in cases("info").withIndex()) {
            val r = requireNotNull(VaultBackupCodes.info(c.get("backup"))) { what(c, i) }
            assertEquals(c.get("total").asInt, r.total, what(c, i))
            assertEquals(c.get("left").asInt, r.left, what(c, i))
            assertEquals(c.get("used").asInt, r.used, what(c, i))
            assertEquals(c.get("single").asBoolean, r.single, what(c, i))
            assertEquals(c.get("state").asString, r.state, what(c, i))
            assertEquals(str(c.get("lastUsed")), r.lastUsed, what(c, i))
        }
        for ((i, c) in cases("summary").withIndex()) {
            val s = VaultBackupCodes.summary(entry(c.get("entry")))
            assertEquals(int(c.get("backupLeft")), s?.left, what(c, i))
            assertEquals(int(c.get("backupTotal")), s?.total, what(c, i))
            assertEquals(c.get("low").asBoolean, s?.low == true, what(c, i))
        }
    }

    @Test
    fun `vectors - setUsed and apply`() {
        val base = EntryData(type = "login", title = "Beispiel-Cloud")
        for ((i, c) in cases("setUsed").withIndex()) {
            val d = base.copy(backup = c.get("backup"))
            val r = VaultBackupCodes.setUsed(d, c.get("key").asString, str(c.get("day")))
            if (c.get("out") is JsonNull) assertNull(r, "setUsed $i") else assertEquals(c.get("out"), stored(r!!).get("backup"), "setUsed $i")
        }
        for ((i, c) in cases("apply").withIndex()) {
            val r = VaultBackupCodes.apply(entry(c.get("before")), newCodes(c.get("codes")), c.get("source").asString, c.get("today").asString)
            assertEquals(stored(entry(c.get("out"))), stored(r), "apply $i")
        }
    }

    private fun checkParse(c: JsonObject, r: VaultBackupCodes.Parsed, label: String) {
        if (c.has("error")) assertEquals(c.get("error").asString, r.error, label) else assertNull(r.error, label)
        if (c.has("codes")) {
            val want = c.getAsJsonArray("codes").map { it.asJsonObject.let { o -> Triple(o.get("c").asString, o.get("used").asBoolean, o.get("sure").asBoolean) } }
            assertEquals(want, r.codes.map { Triple(it.c, it.used, it.sure) }, label)
        }
        if (c.has("shape")) assertEquals(str(c.get("shape")), r.shape?.key, label)
        if (c.has("expected")) assertEquals(int(c.get("expected")), r.expected, label)
        if (c.has("service")) assertEquals(c.get("service").asString, r.service, label)
        if (c.has("serviceFrom")) assertEquals(str(c.get("serviceFrom")), r.serviceFrom, label)
        if (c.has("account")) assertEquals(c.get("account").asString, r.account, label)
        if (c.has("single")) assertEquals(c.get("single").asBoolean, r.single, label)
        val lines = c.get("lines")
        if (lines != null && lines.isJsonArray) assertEquals(lines.asJsonArray.map { it.asString }, r.lines.map { it.k }, "lines: $label")
    }

    @Test
    fun `vectors - parse`() {
        for ((i, c) in cases("parse").withIndex()) {
            val text = if (c.get("text") is JsonNull) {
                val rep = c.getAsJsonObject("textRepeat")
                rep.get("line").asString.repeat(rep.get("times").asInt)
            } else c.get("text").asString
            checkParse(c, VaultBackupCodes.parse(text, str(c.get("fileName"))), what(c, i))
        }
    }

    @Test
    fun `vectors - decode, serviceFromFile`() {
        for ((i, c) in cases("decode").withIndex()) {
            val hex = c.get("hex").asString
            val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            assertEquals(c.get("text").asString, VaultBackupCodes.decode(bytes), what(c, i))
        }
        for (c in cases("serviceFromFile")) assertEquals(c.get("out").asString, VaultBackupCodes.serviceFromFile(c.get("in").asString), c.get("in").asString)
    }

    @Test
    fun `vectors - pdfText - lines of the items, then parse`() {
        for ((i, c) in cases("pdfText").withIndex()) {
            val items = c.getAsJsonArray("items").map { x ->
                val o = x.asJsonObject
                fun d(k: String) = o.get(k)?.takeIf { it !is JsonNull }?.asDouble
                VaultBackupCodes.PdfItem(o.get("str").asString, d("x")!!, d("y")!!, d("w"), d("h"), o.get("page")?.asInt ?: 1)
            }
            val text = VaultBackupCodes.pdfText(items)
            assertEquals(c.get("text").asString, text, what(c, i))
            checkParse(c, VaultBackupCodes.parse(text, c.get("fileName").asString), what(c, i))
        }
    }

    private fun pdf(name: String): ByteArray = requireNotNull(javaClass.classLoader!!.getResource("backup-pdf/$name")) { name }.readBytes()

    @Test
    fun `vectors - pdfFiles - this app's own PDF reader`() {
        for (c in cases("pdfFiles")) {
            val file = c.get("file").asString
            val (text, error) = VaultPdfText.text(pdf(file))
            assertEquals(str(c.get("error")), error, file)
            val codes = text?.let { VaultBackupCodes.parse(it, file).codes.map { x -> x.c } }.orEmpty()
            assertEquals(c.getAsJsonArray("codes").map { it.asString }, codes, file)
        }
    }

    @Test
    fun `pdf reader - the same lines as the reference for the real PDFs`() {
        for (c in cases("pdfText")) {
            val file = c.get("fileName").asString
            val bytes = javaClass.classLoader!!.getResource("backup-pdf/$file")?.readBytes() ?: continue
            val r = VaultPdfText.textItems(bytes)
            assertNull(r.error, file)
            assertEquals(c.get("text").asString, VaultBackupCodes.pdfText(r.items), file)
            // the items themselves, as the reference rounds them
            val want = c.getAsJsonArray("items").map { it.asJsonObject.let { o -> o.get("str").asString to Pair(o.get("x").asDouble, o.get("y").asDouble) } }
            val got = r.items.map { it.str to Pair(Math.round(it.x * 100) / 100.0, Math.round(it.y * 100) / 100.0) }
            assertEquals(want, got, file)
        }
    }

    @Test
    fun `pdf reader - not a PDF, too large`() {
        assertEquals("not_pdf", VaultPdfText.textItems("just text".toByteArray()).error)
        assertEquals("too_large", VaultPdfText.textItems(ByteArray(VaultPdfText.MAX_BYTES + 1)).error)
        // broken bytes after the header: no crash, no items
        val r = VaultPdfText.text("%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >>\n%%EOF".toByteArray())
        assertNull(r.first)
        assertNotNull(r.second)
    }

    @Test
    fun `vectors - note, offer, takeOver`() {
        for ((i, c) in cases("note").withIndex()) {
            val r = VaultBackupCodes.noteBlock(c.get("notes").asString)
            if (c.get("codes") is JsonNull) {
                assertNull(r, what(c, i))
            } else {
                assertEquals(c.get("codes"), asJson(r!!.codes), what(c, i))
                assertEquals(c.getAsJsonArray("lines").map { it.asInt }, r.lines, what(c, i))
            }
        }
        for ((i, c) in cases("offer").withIndex()) {
            val r = VaultBackupCodes.offer(entry(c.get("entry")))
            val want = c.get("offer")
            if (want is JsonNull) {
                assertNull(r, what(c, i))
                continue
            }
            val w = want.asJsonObject
            assertEquals(w.get("from").asString, r!!.from, what(c, i))
            assertEquals(w.get("codes"), asJson(r.codes), what(c, i))
            if (w.has("lines")) assertEquals(w.getAsJsonArray("lines").map { it.asInt }, r.lines, what(c, i))
            if (w.has("index")) assertEquals(w.get("index").asInt, r.index, what(c, i))
            if (w.has("name")) assertEquals(w.get("name").asString, r.name, what(c, i))
        }
        for ((i, c) in cases("takeOver").withIndex()) {
            val d = entry(c.get("entry"))
            val offer = requireNotNull(VaultBackupCodes.offer(d)) { "takeOver $i" }
            val r = VaultBackupCodes.takeOver(d, offer, remove = c.get("remove").asBoolean, today = c.get("today").asString)
            assertEquals(stored(entry(c.get("out"))), stored(r), "takeOver $i")
        }
    }

    @Test
    fun `vectors - merge`() {
        for ((i, c) in cases("merge").withIndex()) {
            val base = c.get("base")?.takeIf { it !is JsonNull }?.let { entry(it) }
            val r = VaultBackupCodes.merge(entry(c.get("mine")), entry(c.get("theirs")), base)
            if (c.get("out") is JsonNull) assertNull(r, what(c, i)) else assertEquals(stored(entry(c.get("out"))), stored(r!!), what(c, i))
        }
    }

    @Test
    fun `vectors - csvLine, target, importRedirect`() {
        for ((i, c) in cases("csvLine").withIndex()) {
            assertEquals(c.get("line").asString, VaultBackupCodes.csvLine(c.get("backup")), "csvLine $i")
            val back = VaultBackupCodes.fromCsv(c.get("line").asString.removePrefix("backup: "), today)
            assertEquals(c.getAsJsonArray("back").map { it.asJsonObject.let { o -> o.get("c").asString to str(o.get("used")) } }, back.map { it.c to it.day }, "back $i")
        }
        val summaries = cases("targetSummaries").map { o ->
            VaultBackupCodes.TargetEntry(
                o.get("id").asString, o.get("vaultId").asString, o.get("type").asString, o.get("title").asString, o.get("username").asString,
                o.getAsJsonArray("urls").map { it.asString }, o.getAsJsonArray("apps").map { it.asString }, o.get("trashed").asBoolean,
            )
        }
        for ((i, c) in cases("target").withIndex()) {
            val q = c.getAsJsonObject("query")
            val writable = c.get("writable")?.asJsonArray?.map { it.asString }?.toSet()
            val r = VaultBackupCodes.target(summaries, q.get("service").asString, q.get("account").asString, writable)
            assertEquals(str(c.get("best")), r.best, what(c, i))
            val want = c.getAsJsonArray("ranked").map { it.asJsonObject.let { o -> Triple(o.get("id").asString, o.get("score").asInt, o.getAsJsonArray("why").map { w -> w.asString }) } }
            assertEquals(want, r.ranked.map { Triple(it.id, it.score, it.why) }, what(c, i))
        }
        for (c in cases("importRedirect")) {
            val text = c.get("text").asString
            val code = when (val o = VaultImport.parse(text)) {
                is VaultImport.Outcome.Ok -> "ok"
                VaultImport.Outcome.Encrypted -> "encrypted"
                VaultImport.Outcome.BackupCodes -> "backup_codes"
                VaultImport.Outcome.Unknown -> "unknown"
            }
            assertEquals(c.get("code").asString, code, text)
        }
    }

    // ─── what the app adds ────────────────────────────────────────────

    @Test
    fun `editor text - ticks keep their day, a new tick is today, empty removes the key`() {
        val d = EntryData(type = "login", title = "Beispiel-Cloud").copy(
            backup = JsonParser.parseString("""{"codes":[{"c":"1047 2291","used":"2026-12-01"},{"c":"3385 6102"}],"added":"2026-12-02","source":"file"}"""),
        )
        val text = VaultBackupCodes.toText(d.backup)
        assertEquals("1047 2291 ✓\n3385 6102", text)
        val r = VaultBackupCodes.fromText(d, "1047 2291 ✓\n3385 6102 ✓\n\n7741 9023", today = "2026-12-18")
        assertEquals(
            JsonParser.parseString("""{"codes":[{"c":"1047 2291","used":"2026-12-01"},{"c":"3385 6102","used":"2026-12-18"},{"c":"7741 9023"}],"added":"2026-12-02","source":"file"}"""),
            stored(r).get("backup"),
        )
        assertFalse(stored(VaultBackupCodes.fromText(d, "  \n")).has("backup"))
        val fresh = VaultBackupCodes.fromText(EntryData(type = "totp", title = "T"), "k7m2-qp9x", today = "2026-12-18")
        assertEquals(JsonParser.parseString("""{"codes":[{"c":"k7m2-qp9x"}],"added":"2026-12-18","source":"manual"}"""), stored(fresh).get("backup"))
    }

    @Test
    fun `entry JSON - unknown keys inside backup and of the entry survive a save`() {
        val json = """{"v":1,"type":"login","title":"B","urls":[],"apps":[],"fields":{},"custom":[],"later":{"x":1},
            "backup":{"codes":[{"c":"1047 2291","note":"k"}],"future":true}}"""
        val d = entry(JsonParser.parseString(json))
        val o = stored(d.copy(title = "C"))
        assertEquals(JsonParser.parseString("""{"x":1}"""), o.get("later"))
        assertEquals(JsonParser.parseString("""{"codes":[{"c":"1047 2291","note":"k"}],"future":true}"""), o.get("backup"))
        // a later format: not editable, never ticked, written back as it was
        val later = entry(JsonParser.parseString("""{"v":1,"type":"login","title":"B","backup":{"codes":"v2"}}"""))
        assertFalse(later.backupEditable)
        assertNull(VaultBackupCodes.setUsed(later, "x", "2026-12-18"))
        assertNull(VaultBackupCodes.merge(later, later))
        assertEquals(JsonParser.parseString("""{"codes":"v2"}"""), stored(later).get("backup"))
        assertTrue(EntryData(type = "login", title = "x").backupEditable)
    }

    @Test
    fun `low entries - fewest left first, the trash and other types left out`() {
        fun e(id: String, title: String, json: String, trashed: Boolean = false, type: String = "login") =
            Entry(id, "v", 1, trashed, null, null, null, null, EntryData(type = type, title = title, backup = JsonParser.parseString(json)))
        val two = """{"codes":[{"c":"1047 2291"},{"c":"3385 6102"},{"c":"7741 9023","used":"2026-12-01"}]}"""
        val none = """{"codes":[{"c":"1047 2291","used":"2026-12-01"},{"c":"3385 6102","used":"2026-12-01"}]}"""
        val many = """{"codes":[{"c":"1047 2291"},{"c":"3385 6102"},{"c":"7741 9023"}]}"""
        val list = listOf(e("a", "Chat-App", two), e("b", "Codeplattform", none), e("c", "Ok", many), e("d", "Weg", none, trashed = true), e("f", "Karte", none, type = "card"))
        assertEquals(listOf("b", "a"), VaultBackupCodes.lowEntries(list).map { it.id })
    }
}
