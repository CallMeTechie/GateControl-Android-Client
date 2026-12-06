package com.gatecontrol.android.vault

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Tags (plugin gatecontrol-vault 1.7.0) against `tag-vectors.json` — the plugin's `test/fixtures/tag-vectors.json`,
 * copied as it is (client-core checks the same file): cleaning, normalising, the same tag, the entry JSON, the line
 * `tags:` of Vault's own CSV, KeePass groups, cells, renaming. Then the import formats, the filter, the index, the
 * suggestions and the plan of "Tags verwalten".
 */
class VaultTagsTest {

    private val vectors: JsonObject = JsonParser.parseString(
        requireNotNull(javaClass.classLoader!!.getResource("tag-vectors.json")).readText(),
    ).asJsonObject

    private fun cases(name: String): List<JsonObject> = vectors.getAsJsonArray(name).map { it.asJsonObject }
    private fun strings(e: JsonElement?): List<String>? = if (e == null || e is JsonNull) null else e.asJsonArray.map { it.asString }
    /** A JSON array as the input of normalize: anything that is not a string counts as nothing (as in JavaScript). */
    private fun inputs(e: JsonElement): List<String?> = e.asJsonArray.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.asString }
    private fun stored(d: EntryData): JsonElement? = JsonParser.parseString(d.toJson()).asJsonObject.let { if (it.has("tags")) it.get("tags") else null }

    // ─── the reference's exportCsv (logic.js), ported for the round trip ────────

    private val exportColumns = listOf("vault", "type", "title", "favorite", "url", "username", "password", "totp", "notes", "fields")

    private fun referenceExport(vaultName: String, d: EntryData): String {
        val rest = mutableListOf<String>()
        d.fields.toSortedMap().forEach { (k, v) -> if (k !in listOf("username", "password", "totp")) rest += "$k: $v" }
        d.urls.drop(1).forEach { rest += "url: $it" }
        d.apps.forEach { rest += "app: $it" }
        if (d.shownTags.isNotEmpty()) rest += "tags: " + d.shownTags.joinToString(", ")
        d.custom.forEach { rest += "${it.name.ifEmpty { "field" }}: ${it.value}" }
        val row = listOf(vaultName, d.type, d.title, if (d.fav) "1" else "", d.urls.firstOrNull().orEmpty(), d.field("username"), d.field("password"), d.field("totp"), d.notes, rest.joinToString("\n"))
        return "﻿" + exportColumns.joinToString(",") + "\r\n" + row.joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" } + "\r\n"
    }

    private fun imported(text: String): VaultImport.Result = (VaultImport.parse(text) as VaultImport.Outcome.Ok).result

    // ─── the shared vectors ─────────────────────────────────────────

    @Test
    fun `vectors - limits, cleanTag, normalizeTags, sameTag`() {
        val limits = vectors.getAsJsonObject("limits")
        assertEquals(limits.get("maxTags").asInt, VaultTags.MAX_TAGS)
        assertEquals(limits.get("maxChars").asInt, VaultTags.MAX_CHARS)
        for (c in cases("cleanTag")) assertEquals(c.get("out").asString, VaultTags.clean(c.get("in").asString), c.get("in").toString())
        for (c in cases("normalizeTags")) assertEquals(strings(c.get("out")), VaultTags.normalize(inputs(c.get("in"))), c.get("in").toString())
        for (c in cases("sameTag")) {
            val a = VaultTags.key(VaultTags.clean(c.get("a").asString))
            val b = VaultTags.key(VaultTags.clean(c.get("b").asString))
            assertEquals(c.get("same").asBoolean, a == b, "${c.get("a")} / ${c.get("b")}")
        }
    }

    @Test
    fun `vectors - entry JSON - normalised, no key without tags, a later format kept, shown and not editable`() {
        for (c in cases("entry")) {
            val what = c.get("\$comment").asString
            val d = requireNotNull(EntryData.fromJson(c.get("in").toString())) { what }
            val out = stored(d)
            assertEquals(c.get("hasKey").asBoolean, out != null, what)
            if (c.get("hasKey").asBoolean) assertEquals(c.get("stored"), out, what)
            assertEquals(c.get("editable").asBoolean, d.tagsEditable, what)
            assertEquals(strings(c.get("shown")), d.shownTags, what)
            // stable: read and written again, the same JSON
            assertEquals(d.toJson(), EntryData.fromJson(d.toJson())!!.toJson(), "stable: $what")
        }
    }

    @Test
    fun `vectors - own CSV - the line tags, written and read back`() {
        for (c in cases("csvLine")) {
            val d = EntryData(type = "note", title = "N", tags = VaultTags.normalize(strings(c.get("tags")).orEmpty()))
            val csv = referenceExport("P", d)
            assertEquals(c.get("fields").asString, VaultImport.csvRows(csv.removePrefix("﻿"))[1][9])
            val back = imported(csv).entries.single()
            assertEquals(strings(c.get("back")) ?: emptyList<String>(), back.tags)
            assertFalse(back.toJson().contains("\"tags\":[]"))
        }
        for (c in cases("ownCsvRead")) {
            val fields = c.get("fields").asString
            val csv = exportColumns.joinToString(",") + "\r\n\"P\",\"note\",\"N\",\"\",\"\",\"\",\"\",\"\",\"\",\"" + fields.replace("\"", "\"\"") + "\"\r\n"
            val e = imported(csv).entries.single()
            assertEquals(strings(c.get("tags")) ?: emptyList<String>(), e.tags, fields)
            assertEquals(0, c.getAsJsonArray("custom").size())
            assertEquals(emptyList<EntryData.CustomField>(), e.custom, fields)
        }
    }

    @Test
    fun `vectors - KeePass groups, cells, renaming`() {
        for (c in cases("keepassGroup")) {
            assertEquals(c.get("tag").asString to c.get("recycled").asBoolean, VaultTags.keepassGroup(c.get("in").asString), c.get("in").asString)
        }
        for (c in cases("splitCell")) assertEquals(strings(c.get("out")), VaultTags.normalize(VaultTags.splitCell(c.get("in").asString)), c.get("in").asString)
        for (c in cases("retag")) {
            val d = EntryData(type = "login", title = "X", tags = VaultTags.normalize(strings(c.get("tags"))!!))
            val to = c.get("to").takeIf { it !is JsonNull }?.asString
            val n = VaultTags.retag(d, c.get("from").asString, to)
            assertEquals(c.get("changed").asBoolean, n != null, c.toString())
            val tags = stored(n ?: d)
            assertEquals(c.get("out").takeIf { it !is JsonNull }, tags, c.toString())
        }
    }

    // ─── order and cleaning beyond the vectors ──────────────────────

    @Test
    fun `order - German base letters as localeCompare sorts them, ties by code units`() {
        // sorted by Node 22 with a.localeCompare(b, 'de', { sensitivity: 'base' }) || code units
        val expected = listOf(
            "#1", "😀", "$", "€uro", "1", "10", "2 Zimmer", "9", "a b", "a_b", "a-b", "a.b", "a/b", "a&b", "ab", "ae", "æble",
            "Arbeit", "Arbeit Server", "Arbeit-Server", "Arbeit/Server", "arger", "Ärger", "Arzt", "Ärzte", "Buro", "Büro", "büro",
            "Café", "cafe", "eva", "Éva", "Haus", "Haus & Hof", "Haus2", "ile", "Ïle", "oeuvre", "Œuvre", "olfabrik", "Ølfabrik",
            "ss", "ß", "st", "Strasse", "Straße", "tm", "™", "x y", "x,y", "x;y", "x:y", "x!y", "x?y", "x'y", "x\"y", "x(y)", "x[y]",
            "x{y}", "x@y", "x*y", "x\\y", "x%y", "x`y", "x^y", "x+y", "x<y", "x=y", "x>y", "x|y", "x~y", "xa", "Zeitung", "Zurich",
            "Zürich", "Ω", "Я", "日本",
        )
        assertEquals(expected, expected.reversed().sortedWith(VaultTags.ORDER))
        assertEquals(expected, expected.shuffled(java.util.Random(7)).sortedWith(VaultTags.ORDER))
    }

    @Test
    fun `clean - every JavaScript blank, also those Java's trim does not know`() {
        assertEquals("a b", VaultTags.clean(" a　 b﻿"))
        assertEquals("Bank", VaultTags.clean(" # Bank "))
        assertEquals("", VaultTags.clean(null))
    }

    // ─── entry JSON ─────────────────────────────────────────────────

    @Test
    fun `entry - tags after custom and sorted, none - byte for byte as before, other keys stay`() {
        val plain = """{"v":1,"type":"login","title":"Bank","urls":["https://bank.example.test"],"apps":[],"fields":{"username":"u"},"custom":[],"x":{"a":1}}"""
        val d = EntryData.fromJson(plain)!!
        assertFalse(d.toJson().contains("tags"))
        assertEquals(d.toJson(), EntryData.fromJson(d.toJson())!!.toJson())
        val t = d.copy(tags = listOf("Finanzen", "Bank"))
        assertTrue(t.toJson().endsWith(""""custom":[],"tags":["Bank","Finanzen"]}"""), t.toJson())
        assertTrue(t.toJson().contains(""""x":{"a":1}"""))
        // the editor's order is no change once written
        assertEquals(EntryData.fromJson(t.toJson()), EntryData.fromJson(t.copy(tags = listOf("Bank", "Finanzen")).toJson()))
        // other copies (autofill "Diese App merken", a conflict copy) keep the tags
        assertEquals(listOf("Bank", "Finanzen"), EntryData.fromJson(EntryData.fromJson(t.toJson())!!.copy(apps = listOf("x.y")).toJson())!!.tags)
        // a later format is written back as it is, even when the editor's list says otherwise
        val later = EntryData.fromJson("""{"v":1,"type":"login","title":"X","tags":["Bank",{"name":"Arbeit"}]}""")!!
        assertEquals(JsonParser.parseString("""["Bank",{"name":"Arbeit"}]"""), stored(later.copy(title = "Y", tags = listOf("Neu"))))
        assertNull(VaultTags.retag(later, "Bank", "Geld"), "a later format is not renamed")
    }

    // ─── import ─────────────────────────────────────────────────────

    @Test
    fun `import - Bitwarden JSON folders and collections become tags, a folder path stays one`() {
        val json = """
            {"encrypted":false,
             "folders":[{"id":"f1","name":"Arbeit/Server"},{"id":"f2","name":"Bank, Konto"}],
             "collections":[{"id":"c1","name":"Familie"}],
             "items":[
               {"type":1,"name":"A","folderId":"f1","login":{"username":"a","password":"p"}},
               {"type":2,"name":"B","folderId":"f2","collectionIds":["c1","gone"],"notes":"n"},
               {"type":2,"name":"C","folderId":null,"notes":"n"}
             ]}
        """.trimIndent()
        val r = imported(json)
        assertEquals(listOf(listOf("Arbeit/Server"), listOf("Bank Konto", "Familie"), emptyList()), r.entries.map { it.tags })
        assertEquals(listOf("folders", "collections"), r.tagsFrom)
        val noTags = imported("""{"items":[{"type":2,"name":"C","notes":"n"}]}""")
        assertEquals(emptyList<String>(), noTags.tagsFrom)
    }

    @Test
    fun `import - CSV columns - Bitwarden folder never split, collections split, KeePass group, 1Password tags, LastPass grouping`() {
        val bw = imported("folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n\"Bank, Konto\",,login,A,,,0,https://a.example.test,u,p,\n,,login,B,,,0,https://b.example.test,u,p,\n")
        assertEquals("Bitwarden", bw.source)
        assertEquals(listOf(listOf("Bank Konto"), emptyList()), bw.entries.map { it.tags })
        assertEquals(listOf("folders"), bw.tagsFrom)
        val org = imported("collections,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n\"Familie,Arbeit\",login,A,,,0,https://a.example.test,u,p,\n")
        assertEquals(listOf("Arbeit", "Familie"), org.entries.single().tags)
        assertEquals(listOf("collections"), org.tagsFrom)
        val kp = imported(
            "\"Group\",\"Title\",\"Username\",\"Password\",\"URL\",\"Notes\"\n" +
                "\"Root/Internet/Mail\",\"Mail\",\"u\",\"p\",\"\",\"\"\n" +
                "\"Root\",\"Top\",\"u\",\"p\",\"\",\"\"\n" +
                "\"Root/Recycle Bin/Alt\",\"Old\",\"u\",\"p\",\"\",\"\"\n",
        )
        assertEquals("KeePass", kp.source)
        assertEquals(listOf(listOf("Internet/Mail"), emptyList(), listOf("Alt")), kp.entries.map { it.tags })
        assertEquals(listOf(false, false, true), kp.recycled)
        assertEquals(1, kp.recycledCount)
        assertEquals(listOf("Mail", "Top"), kp.chosen(false).map { it.title })
        assertEquals(3, kp.chosen(true).size)
        assertEquals(listOf("groups"), kp.tagsFrom)
        val op = imported("Title,Url,Username,Password,OTPAuth,Favorite,Archived,Tags,Notes\nA,https://a.example.test,u,p,,,,\"Bank; Finanzen,Privat\",\n")
        assertEquals("1Password", op.source)
        assertEquals(listOf("Bank", "Finanzen", "Privat"), op.entries.single().tags)
        assertEquals(listOf("tags"), op.tagsFrom)
        val lp = imported("url,username,password,totp,extra,name,grouping,fav\nhttps://a.example.test,u,p,,,A,Arbeit/Server,0\n")
        assertEquals(listOf("Arbeit/Server"), lp.entries.single().tags)
        assertEquals(listOf("folders"), lp.tagsFrom)
        val chrome = imported("name,url,username,password,note\nA,https://a.example.test,u,p,\n")
        assertEquals(emptyList<String>(), chrome.tagsFrom)
        assertEquals(emptyList<String>(), chrome.entries.single().tags)
    }

    @Test
    fun `import - preview - drop the tags, one more for all, duplicates found without tags`() {
        val list = listOf(
            EntryData(type = "note", title = "A", tags = listOf("Bank")),
            EntryData(type = "note", title = "B"),
        )
        val t = VaultTags.importTags(list)
        assertEquals(listOf("Bank" to 1), t.tags)
        assertEquals(1, t.tagged)
        assertEquals(1, t.untagged)
        assertEquals(listOf(listOf("Bank"), emptyList()), VaultTags.importWithTags(list, keep = true, extra = " ").map { it.tags })
        assertEquals(listOf(listOf("Import 06.12.2026"), listOf("Import 06.12.2026")), VaultTags.importWithTags(list, keep = false, extra = "Import 06.12.2026").map { it.tags })
        val full = listOf(EntryData(type = "note", title = "F", tags = (1..20).map { "T%02d".format(it) }))
        assertTrue("Neu" in VaultTags.importWithTags(full, keep = true, extra = "#Neu").single().tags, "the extra tag always fits")
        val (keep, dupes) = VaultImport.withoutDuplicates(listOf(EntryData(type = "note", title = "A", tags = listOf("Neu"))), listOf(list[0]))
        assertEquals(0, keep.size)
        assertEquals(1, dupes)
    }

    // ─── list, filter, suggestions, "Tags verwalten" ───────────────

    private fun entry(id: String, vault: String, title: String, tags: List<String>, trashed: Boolean = false, data: EntryData? = null) =
        Entry(id, vault, 1, trashed, null, null, null, null, data ?: EntryData(type = "login", title = title, tags = VaultTags.normalize(tags)))

    @Test
    fun `filter - one tag in any spelling, or the entries without one`() {
        assertTrue(VaultTags.Filter(tag = "BANK").matches(listOf("Bank", "Finanzen")))
        assertFalse(VaultTags.Filter(tag = "Bank").matches(listOf("Finanzen")))
        assertTrue(VaultTags.Filter(untagged = true).matches(emptyList()))
        assertFalse(VaultTags.Filter(untagged = true).matches(listOf("Bank")))
        assertTrue(VaultTags.Filter(tag = "#").matches(listOf("x")), "nothing left of the tag: no filter")
        assertFalse(VaultTags.Filter(tag = "#").active)
    }

    @Test
    fun `index, the most used, suggestions, spelling, adding`() {
        val v1 = "V1"
        val v2 = "V2"
        val index = VaultTags.index(
            listOf(v1 to listOf("Bank", "Versicherung"), v1 to listOf("Bank"), v2 to listOf("bank", "Server"), v2 to listOf("Server", "Netzwerk")),
        )
        assertEquals(
            listOf(
                VaultTags.Count("Bank", "bank", 3, mapOf(v1 to 2, v2 to 1)),
                VaultTags.Count("Netzwerk", "netzwerk", 1, mapOf(v2 to 1)),
                VaultTags.Count("Server", "server", 2, mapOf(v2 to 2)),
                VaultTags.Count("Versicherung", "versicherung", 1, mapOf(v1 to 1)),
            ),
            index,
        )
        assertEquals(listOf("Bank", "Server"), VaultTags.top(index, 2).map { it.tag })
        val s = VaultTags.suggestions(index, "ver", v1, emptyList())
        assertEquals(listOf(Triple("Versicherung", 1, true), Triple("Server", 2, false)), s.items.map { Triple(it.tag, it.count, it.here) })
        assertEquals(mapOf(v2 to 2), s.items[1].vaults)
        assertEquals("ver", s.create)
        assertNull(VaultTags.suggestions(index, "BANK", v1, emptyList()).create)
        assertEquals(emptyList<String>(), VaultTags.suggestions(index, "ban", v1, listOf("bank")).items.map { it.tag })
        assertEquals(listOf("Server" to 2, "Bank" to 1, "Netzwerk" to 1), VaultTags.suggestions(index, "", v2, emptyList()).items.map { it.tag to it.count })
        assertEquals("Bank", VaultTags.canonical(index, " #bank "))
        assertEquals("Neu Tag", VaultTags.canonical(index, "Neu, Tag"))
        assertEquals(VaultTags.AddRefusal.DOUBLE, VaultTags.add(listOf("Bank"), "bank").second)
        assertEquals(listOf("Bank", "Zeitung"), VaultTags.add(listOf("Bank"), "Zeitung").first)
        assertEquals(VaultTags.AddRefusal.EMPTY, VaultTags.add(listOf("Bank"), " # ").second)
        assertEquals(VaultTags.AddRefusal.FULL, VaultTags.add((0 until 20).map { "T$it" }, "mehr").second)
    }

    @Test
    fun `plan - writable vaults and their trash, read-only kept and counted, later format locked, merge, one vault`() {
        val later = EntryData.fromJson("""{"v":1,"type":"login","title":"L","tags":["Streaming",{"x":1}]}""")!!
        val list = listOf(
            entry("a", "P", "a", listOf("Streaming", "Filme")),
            entry("b", "H", "b", listOf("streaming"), trashed = true),
            entry("c", "E", "c", listOf("Streaming")),
            entry("d", "P", "d", emptyList(), data = later),
            entry("e", "P", "e", listOf("Musik")),
        )
        val p = VaultTags.plan(list, "Streaming", "Filme", writable = setOf("P", "H"))!!
        assertEquals(listOf("a", "b"), p.changes.map { it.first.id })
        assertEquals(listOf(listOf("Filme"), listOf("Filme")), p.changes.map { it.second.tags })
        assertEquals(mapOf("E" to 1), p.kept)
        assertEquals(1, p.locked)
        assertTrue(p.merge)
        val removed = VaultTags.plan(list, "Streaming", null, writable = setOf("P", "H"), scope = "H")!!
        assertEquals(listOf("b"), removed.changes.map { it.first.id })
        assertEquals(emptyList<String>(), removed.changes.single().second.tags)
        assertFalse(removed.changes.single().second.toJson().contains("tags"))
        assertNull(VaultTags.plan(list, "#", null, setOf("P")))
        assertNull(VaultTags.plan(list, "Streaming", " , ", setOf("P")))
    }
}
