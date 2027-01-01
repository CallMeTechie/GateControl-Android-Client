package com.gatecontrol.android.remotefiles

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.util.Base64
import java.util.Locale

/** The rules of the web page and those of the app give the same (`files-kit-vectors.json`, made with the page's own code). */
class FilesKitTest {
    private val v: JsonObject = JsonParser.parseString(javaClass.getResource("/remotefiles/files-kit-vectors.json")!!.readText()).asJsonObject
    private fun rows(k: String): List<JsonArray> = v.getAsJsonArray(k).map { it.asJsonArray }
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `sizes as people read them`() = rows("size").forEach { r ->
        assertEquals(r[1].asString, FilesKit.size(r[0].asDouble.toLong(), Locale.GERMAN))
        assertEquals(r[2].asString, FilesKit.size(r[0].asDouble.toLong(), Locale.ENGLISH))
    }

    @Test
    fun `paths for the shell never end their quotes or the line`() = rows("shell").forEach { r ->
        assertEquals(r[2].asString, FilesKit.within(r[0].asString, r[1].asString))
        val word = FilesKit.shellPath(r[0].asString, r[1].asString)
        assertEquals(r[3].asString, word)
        assertTrue(word.none { Character.isISOControl(it) || it == '\u2028' })
    }

    @Test
    fun `texts keep their line ends, their mark and say what nobody sees`() = v.getAsJsonArray("text").map { it.asJsonObject }.forEach { o ->
        val t = FilesKit.textIn(o["raw"].asString, o["latin1"].asBoolean)
        assertEquals(o["text"].asString, t.text)
        assertEquals(o["ends"].asJsonArray.map { it.asString }, t.ends)
        assertEquals(o["bom"].asBoolean, t.bom)
        val u = o["unseen"].takeIf { it.isJsonObject }?.asJsonObject?.let { Unseen(it["count"].asInt, it["line"].asInt, it["turns"].asBoolean) }
        assertEquals(u, FilesKit.unseen(t.text, t.latin1), o["raw"].toString())
        // untouched it goes back as it came
        val cs = if (t.latin1) Charsets.ISO_8859_1 else Charsets.UTF_8
        assertArrayEquals(o["raw"].asString.toByteArray(cs), FilesKit.textBack(t, t.text, false))
    }

    @Test
    fun `an edited text keeps the ends of the other lines`() = v.getAsJsonArray("back").map { it.asJsonObject }.forEach { o ->
        val t = FilesKit.textIn(o["old"].asString, o["latin1"].asBoolean)
        val c = o["changed"].asJsonObject
        assertEquals(ChangedLines(c["from"].asInt, c["before"].asInt, c["now"].asInt), FilesKit.changed(t.text, o["now"].asString))
        val back = FilesKit.textBack(t, o["now"].asString, false)
        if (o["hex"].isJsonNull) assertNull(back) else assertArrayEquals(hex(o["hex"].asString), back)
    }

    @Test
    fun `names, parts and pauses`() {
        rows("fault").forEach { r -> assertEquals(r[1].takeIf { !it.isJsonNull }?.asString, FilesKit.nameFault(r[0].asString)?.name?.lowercase(), r[0].toString()) }
        rows("next").forEach { r -> assertEquals(r[3].asInt, FilesKit.nextPart(r[0].takeIf { !it.isJsonNull }?.asInt, r[1].takeIf { !it.isJsonNull }?.asLong, r[2].asInt), r.toString()) }
        v.getAsJsonArray("backoff").forEachIndexed { i, x -> assertEquals(x.takeIf { !it.isJsonNull }?.asLong, FilesKit.backoff(i)) }
        assertEquals(listOf(500, 500, 200), FilesKit.pieces(List(1200) { "a$it" }).map { it.size })
        assertTrue(FilesKit.pieces(List(400) { "x".repeat(300) }).all { p -> p.sumOf { it.length + 3 } <= 60_303 })
    }

    @Test
    fun `every sentence of the page is one of the app`() = rows("error").forEach { r ->
        assertTrue(FilesText.error(r[0].asString) != com.gatecontrol.android.R.string.files_err_other, r[0].asString)
    }

    @Test
    fun `a picture is told by its bytes, and how large it is without decoding it`() = v.getAsJsonArray("pictures").map { it.asJsonObject }.forEach { o ->
        val b = hex(o["hex"].asString)
        val type = FilesKit.pictureType(b)
        assertEquals(o["type"].takeIf { !it.isJsonNull }?.asString, type)
        val size = o["size"].takeIf { it.isJsonObject }?.asJsonObject?.let { PictureSize(it["w"].asLong, it["h"].asLong) }
        assertEquals(size, type?.let { FilesKit.pictureSize(b, it) }, o["hex"].asString)
    }

    @Test
    fun `folders first, numbers as numbers`() {
        fun f(n: String, type: String = "file", size: Long = 0) = FEntry(n, n, type, size)
        val l = listOf(f("datei10"), f("Datei2", size = 9), f("zz", "dir"), f("alt", "dir"), f("datei1"))
        assertEquals(listOf("alt", "zz", "datei1", "Datei2", "datei10"), FilesKit.sort(l, SortBy.NAME, false, Locale.GERMAN).map { it.name })
        assertEquals(listOf("zz", "alt", "Datei2", "datei10", "datei1"), FilesKit.sort(l, SortBy.SIZE, true, Locale.GERMAN).map { it.name })
    }

    @Test
    fun `times by day and year`() {
        val z = ZoneId.of("Europe/Berlin")
        val now = 1_798_748_000_000L // 31.12.2026
        assertEquals(5, FilesKit.time(1_798_748_000, Locale.GERMAN, now, z).length)
        assertEquals("28.12.", FilesKit.time(1_798_488_000, Locale.GERMAN, now, z))
        assertEquals("01.01.2024", FilesKit.time(1_704_100_000, Locale.GERMAN, now, z))
        assertEquals("", FilesKit.time(null, Locale.GERMAN, now, z))
    }

    @Test
    fun `answers are checked, wrong entries left out`() {
        fun json(s: String) = JsonParser.parseString(s).asJsonObject
        val l = FilesJson.listing(json("""{"ok":true,"dir":"Lw","crumbs":[{"dir":"Lw","name":"/"}],"entries":[
            {"id":"YQ","name":"a","type":"file","size":-1},{"id":"../x","name":"b","type":"file"},{"id":"Yg","type":"file"},{"id":"Yw","name":"c","type":"weird"},{"id":"ZA","name":"d","type":"link","link":{"target":null}}, 7]}"""))!!
        assertEquals(listOf("a", "c", "d"), l.entries.map { it.name })
        assertNull(l.entries[0].size)
        assertEquals(FKind.OTHER, l.entries[1].kind)
        assertEquals(FKind.LINK, l.entries[2].kind)
        assertNull(FilesJson.listing(json("""{"ok":true,"entries":[]}""")))
        assertNull(FilesJson.begun(json("""{"upload":"../../x"}""")))
        assertNull(FilesJson.ticket(json("""{"session":{"engine":"files","ref":"kurz","files":{"mode":"view"}}}""")))
        assertEquals("R".repeat(43), FilesJson.ticket(json("""{"session":{"engine":"files","ref":"${"R".repeat(43)}","files":{"mode":"view"}}}""")))
        assertEquals(FilesOffer(control = false, sudo = false), FilesJson.offer(json("""{"mode":"view","sudo":true}""")))
        assertNull(FilesJson.offer(json("""{"mode":"all"}""")))
        assertNull(FilesJson.offer(null))
    }

    @Test
    fun `names for the phone and from the phone hold no path and nothing hidden`() {
        assertEquals("con_a.txt", DownloadsStore.safeName("con:a.txt"))
        assertEquals("passwd", DownloadsStore.safeName("../../etc/passwd"))
        assertEquals("exe.gnp", DownloadsStore.safeName("\u202eexe.gnp"))
        assertEquals("bashrc", DownloadsStore.safeName(".bashrc"))
        assertEquals("datei", DownloadsStore.safeName("..."))
        assertEquals("rechnung.pdf .apk", DownloadsStore.safeName("rechnung.pdf" + "\u00a0 \u3000".repeat(30) + ".apk"))
        assertEquals("a.pdf .apk", DownloadsStore.safeName("a.pdf\u3164\u200b.apk"))
        // what looks empty is a blank, and there is never more than one
        for (c in listOf("\u2800", "\u3164", "\uffa0", "\u115f", "\u1160", "\uD834\uDD59", "\u2003", "\u180e")) {
            assertEquals("rechnung.pdf .apk", DownloadsStore.safeName("rechnung.pdf" + c.repeat(60) + ".apk"), c)
            assertEquals("rechnung.pdf .apk", PhoneFiles.remoteName("rechnung.pdf" + c.repeat(60) + ".apk", "Datei"), c)
            assertEquals("rechnung.pdf .apk", FilesKit.shown("rechnung.pdf" + c.repeat(60) + ".apk"), c)
        }
        // the set of the Windows app (utils/foreign-file.js): nothing of it is left
        val hidden = listOf(0x80..0x84, 0x86..0x9f, 0xad..0xad, 0x34f..0x34f, 0x61c..0x61c, 0x17b4..0x17b5, 0x200b..0x200b, 0x200e..0x200f, 0x202a..0x202e, 0x2060..0x206f, 0xfeff..0xfeff, 0xfff9..0xfffb, 0xe0000..0xe007f, 0xd800..0xdfff)
        hidden.flatten().forEach { c ->
            val s = "a" + (if (c in 0xd800..0xdfff) c.toChar().toString() else String(Character.toChars(c))) + "b"
            assertEquals("ab", FilesKit.plainName(s), c.toString(16))
            assertEquals("a\ufffdb", FilesKit.shown(s), c.toString(16))
        }
        // Persian, Hindi and emoji need their joiners
        for (s in listOf("\u0645\u06cc\u200c\u062e\u0648\u0627\u0647\u0645.txt", "\uD83D\uDC68\u200d\uD83D\uDC69\u200d\uD83D\uDC67.png", "\u2764\ufe0f.png")) assertEquals(s, FilesKit.plainName(s))
        assertEquals("a.apk", FilesKit.plainName("a.a\u200dpk"))
        assertEquals("x.sh", PhoneFiles.remoteName("../../.ssh/x.sh", "Datei"))
        assertEquals("Datei", PhoneFiles.remoteName("..", "Datei"))
        assertEquals("Datei", PhoneFiles.remoteName(null, "Datei"))
        assertFalse(PhoneFiles.remoteName("a\nb\u0000", "Datei").any { Character.isISOControl(it) })
        assertTrue(FilesKit.isId(Base64.getUrlEncoder().withoutPadding().encodeToString("/home".toByteArray())))
        assertFalse(FilesKit.isId("a/b"))
    }

    @Test
    fun `where a copy will belong to another account is said, otherwise nothing`() {
        fun whose(rest: String) = FilesJson.listing(com.google.gson.JsonParser.parseString("""{"ok":true,"dir":"Lw","crumbs":[],"entries":[]$rest}""").asJsonObject)!!.becomes
        assertEquals("demo", whose(""","way":"account","as":"demo""""))
        assertNull(whose(""","way":"lost","as":"demo""""))
        assertNull(whose(""))
    }

    @Test
    fun `who changes something in the folder, as far as the server says it`() {
        fun way(rest: String) = FilesJson.listing(com.google.gson.JsonParser.parseString("""{"ok":true,"dir":"Lw","crumbs":[],"entries":[]$rest}""").asJsonObject)!!.way
        assertEquals(Way.Move, way(""","way":"move""""))
        assertEquals(Way.Account("demo"), way(""","way":"account","as":"demo""""))
        assertEquals(Way.Lost("demo"), way(""","way":"lost","as":"demo""""))
        assertEquals(Way.Account("demo"), way(""","way":"account","as":"\u202ede\u2066mo""""))
        // simply root, an older server, something new, no name
        listOf(""","way":"root"""", "", ""","way":"neu","as":"demo"""", ""","way":"lost"""").forEach { assertNull(way(it)) }
    }
}
