package com.gatecontrol.android.remotefiles

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.Collator
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/** What the text editor holds of a file: endings and the mark at the start are kept for [FilesKit.textBack]. */
class TextIn(val text: String, val ends: List<String>, val most: String, val bom: Boolean, val latin1: Boolean)

/** Lines from [from] on differ: [before] in the old text, [now] in the new one. */
data class ChangedLines(val from: Int, val before: Int, val now: Int)

/** Characters nobody sees: how many, the line of the first, and whether they turn the writing direction. */
data class Unseen(val count: Int, val line: Int, val turns: Boolean)

/** Width and height a picture says it has. */
data class PictureSize(val w: Long, val h: Long)

/**
 * The file area without a screen or a server: sizes, order, names, paths for the shell, text and pictures. The rules are
 * those of the web page (`public/js/remote-files-kit.js` of the server); `files-kit-vectors.json` compares both.
 */
object FilesKit {
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    /** 1536 → „1,5 KB“ (in steps of 1024, as the terminal counts). */
    fun size(n: Long?, locale: Locale): String {
        if (n == null || n < 0) return ""
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var v = n.toDouble()
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        val f = NumberFormat.getNumberInstance(locale).apply {
            maximumFractionDigits = if (i > 0 && v < 100) 1 else 0
            roundingMode = java.math.RoundingMode.HALF_UP
        }
        return f.format(v) + " " + units[i]
    }

    fun count(n: Number, locale: Locale): String = NumberFormat.getIntegerInstance(locale).format(n)

    /** Seconds since 1970 → today the time, this year day and month, else with the year. */
    fun time(sec: Long?, locale: Locale, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (sec == null || sec == 0L) return ""
        val d = runCatching { Instant.ofEpochSecond(sec).atZone(zone) }.getOrNull() ?: return ""
        val n = Instant.ofEpochMilli(now).atZone(zone)
        val de = locale.language == "de"
        val pattern = when {
            d.toLocalDate() == n.toLocalDate() -> "HH:mm"
            d.year == n.year -> if (de) "dd.MM." else "dd MMM"
            else -> if (de) "dd.MM.yyyy" else "dd MMM yyyy"
        }
        return runCatching { DateTimeFormatter.ofPattern(pattern, locale).format(d) }.getOrDefault("")
    }

    /** Folders first; a new list. */
    fun sort(list: List<FEntry>, by: SortBy, desc: Boolean, locale: Locale): List<FEntry> {
        val names = names(locale)
        return list.sortedWith { a, b ->
            if (a.isFolder != b.isFolder) return@sortedWith if (a.isFolder) -1 else 1
            var d = when (by) {
                SortBy.SIZE -> (a.size ?: 0).compareTo(b.size ?: 0)
                SortBy.OWNER -> names.compare(a.owner.orEmpty(), b.owner.orEmpty())
                SortBy.TIME -> (a.mtime ?: 0).compareTo(b.mtime ?: 0)
                SortBy.NAME -> 0
            }
            if (d == 0) d = names.compare(a.name, b.name)
            if (desc) -d else d
        }
    }

    /** Names as people read them: „datei2“ before „datei10“, no difference between capitals and small letters. */
    fun names(locale: Locale): Comparator<String> {
        val c = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
        return Comparator { a, b ->
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val x = run(a, i)
                val y = run(b, j)
                val d = if (x[0].isAsciiDigit() && y[0].isAsciiDigit()) {
                    val p = x.trimStart('0')
                    val q = y.trimStart('0')
                    if (p.length != q.length) p.length - q.length else p.compareTo(q)
                } else {
                    c.compare(x, y)
                }
                if (d != 0) return@Comparator d
                i += x.length
                j += y.length
            }
            val rest = (a.length - i) - (b.length - j)
            if (rest != 0) rest else a.compareTo(b)
        }
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'

    /** The digits, or what is between digits, from [from] on. */
    private fun run(s: String, from: Int): String {
        val digit = s[from].isAsciiDigit()
        var i = from
        while (i < s.length && s[i].isAsciiDigit() == digit) i++
        return s.substring(from, i)
    }

    /** Can this be a name on the device? null: yes. */
    fun nameFault(v: String?): NameFault? = when {
        v.isNullOrBlank() -> NameFault.EMPTY
        v.indexOf('/') >= 0 || v.indexOf('\u0000') >= 0 -> NameFault.SLASH
        v == "." || v == ".." -> NameFault.DOTS
        v.toByteArray().size > 255 -> NameFault.LONG
        else -> null
    }

    /** The id of the entry [id] in the folder [dir]: both as bytes, whatever their encoding is. */
    fun within(dir: String, id: String): String {
        val d = decoder.decode(dir)
        val i = decoder.decode(id)
        val root = d.size == 1 && d[0] == '/'.code.toByte()
        return encoder.encodeToString((if (root) d else d + '/'.code.toByte()) + i)
    }

    /** A path or name as the server gives it: base64url that can be read. */
    fun isId(v: String?): Boolean = v != null && v.length <= 24_000 && ID.matches(v) && runCatching { decoder.decode(v).isNotEmpty() }.getOrDefault(false)

    private val ID = Regex("^[A-Za-z0-9_-]+$")

    /**
     * The path of the entry [id] in the folder [dir] as one word for a shell, always quoted. Nothing in it can end the
     * quotes or break the line: control characters, bytes that are no UTF-8 and what nobody sees are written as numbers
     * ($'…', which bash, zsh and ksh read back as the very bytes). A quote and a backslash stand outside the quotes.
     */
    fun shellPath(dir: String, id: String): String {
        val bytes = decoder.decode(within(dir, id))
        val text = utf8(bytes)
        if (text != null && text.codePoints().noneMatch { hidden(it) }) {
            return "'" + text.replace(Regex("['\\\\]")) { "'\\" + it.value + "'" } + "'"
        }
        val out = StringBuilder("$'")
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c < 32 || c > 126 || c == 39 || c == 92) out.append('\\').append(c.toString(8).padStart(3, '0')) else out.append(c.toChar())
        }
        return out.append('\'').toString()
    }

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    // ─── Text ───

    private val END = Regex("\r\n|\r|\n")

    /** A text for the editor, which knows only \n. [latin1]: no UTF-8, each character is one byte. */
    fun textIn(raw: String, latin1: Boolean): TextIn {
        val bom = !latin1 && raw.startsWith('\ufeff')
        val s = if (bom) raw.substring(1) else raw
        val ends = END.findAll(s).map { it.value }.toList()
        val most = ends.groupingBy { it }.eachCount().entries.maxByOrNull { it.value }?.key ?: "\n"
        return TextIn(s.replace("\r\n", "\n").replace('\r', '\n'), ends, most, bom, latin1)
    }

    /** Bytes that were saved, as [textIn] takes them. */
    fun textOf(bytes: ByteArray, latin1: Boolean): TextIn = textIn(String(bytes, if (latin1) Charsets.ISO_8859_1 else Charsets.UTF_8), latin1)

    fun changed(old: String, text: String): ChangedLines {
        val a = old.split('\n')
        val b = text.split('\n')
        var i = 0
        while (i < a.size && i < b.size && a[i] == b[i]) i++
        var j = 0
        while (j < a.size - i && j < b.size - i && a[a.size - 1 - j] == b[b.size - 1 - j]) j++
        return ChangedLines(i, a.size - i - j, b.size - i - j)
    }

    /**
     * What the editor holds as the bytes to save. A line that was not touched keeps its ending, a new one gets the most
     * common. null: a character that one byte cannot hold (only latin1; [utf8] true: as UTF-8 then).
     */
    fun textBack(t: TextIn, text: String, utf8: Boolean): ByteArray? {
        val c = changed(t.text, text)
        val lines = text.split('\n')
        val shift = c.now - c.before
        val out = StringBuilder(text.length + 16)
        if (t.bom) out.append('\ufeff')
        lines.forEachIndexed { i, l ->
            out.append(l)
            if (i < lines.size - 1) {
                val kept = when {
                    i < c.from -> t.ends.getOrNull(i)
                    i >= c.from + c.now -> t.ends.getOrNull(i - shift)
                    else -> null
                }
                out.append(kept ?: t.most)
            }
        }
        if (!t.latin1 || utf8) return out.toString().toByteArray(Charsets.UTF_8)
        val b = ByteArray(out.length)
        for (i in out.indices) {
            val ch = out[i].code
            if (ch > 255) return null
            b[i] = ch.toByte()
        }
        return b
    }

    /** What a text holds that nobody sees; not meant: line ends, tabs and what holds an emoji together. */
    fun unseen(text: String, bytes: Boolean): Unseen? {
        var count = 0
        var first = -1
        var turns = false
        var i = 0
        while (i < text.length) {
            val c = text.codePointAt(i)
            val at = i
            i += Character.charCount(c)
            // nearly every character of nearly every file
            if (c in 32..126 || c == 10 || c == 13 || c == 9) continue
            if (!hidden(c) && c !in 0xfff9..0xfffb) continue
            if (bytes && c >= 0x80) continue
            val before = if (at > 0) text.codePointBefore(at) else -1
            val next = if (i < text.length) text.codePointAt(i) else -1
            if (c == 0x200d && (pictographic(before) || before in 0x1f3fb..0x1f3ff || before == 0x20e3 || before == 0xfe0f) && pictographic(next)) continue
            if (c == 0xfe0f && (pictographic(before) || (before in KEYCAP && next == 0x20e3))) continue
            count++
            val turn = c == 0x61c || c == 0x200e || c == 0x200f || c in 0x202a..0x202e || c in 0x2066..0x2069
            if (first < 0 || (turn && !turns)) first = at
            turns = turns || turn
        }
        if (count == 0) return null
        return Unseen(count, 1 + (0 until first).count { text[it] == '\n' }, turns)
    }

    private val KEYCAP = "0123456789#*".map { it.code }.toSet()

    /** Control characters, separators of lines and paragraphs, and what Unicode says is not to be shown. */
    fun hidden(c: Int): Boolean =
        Character.getType(c) == Character.CONTROL.toInt() || c == 0x2028 || c == 0x2029 || IGNORABLE.any { c in it }

    // Default_Ignorable_Code_Point as numbers: Java's own patterns do not know it, Android's do
    private val IGNORABLE = listOf(
        0xad..0xad, 0x34f..0x34f, 0x61c..0x61c, 0x115f..0x1160, 0x17b4..0x17b5, 0x180b..0x180f, 0x200b..0x200f, 0x202a..0x202e,
        0x2060..0x206f, 0x3164..0x3164, 0xfe00..0xfe0f, 0xfeff..0xfeff, 0xffa0..0xffa0, 0xfff0..0xfff8, 0x1bca0..0x1bca3, 0x1d173..0x1d17a, 0xe0000..0xe0fff,
    )

    /** Extended_Pictographic, the same way. */
    private fun pictographic(c: Int): Boolean = c >= 0xa9 && PICTURES.any { c in it }

    private val PICTURES = listOf(
        0xa9..0xa9, 0xae..0xae, 0x203c..0x203c, 0x2049..0x2049, 0x2122..0x2122, 0x2139..0x2139, 0x2194..0x2199, 0x21a9..0x21aa, 0x231a..0x231b,
        0x2328..0x2328, 0x2388..0x2388, 0x23cf..0x23cf, 0x23e9..0x23f3, 0x23f8..0x23fa, 0x24c2..0x24c2, 0x25aa..0x25ab, 0x25b6..0x25b6, 0x25c0..0x25c0,
        0x25fb..0x25fe, 0x2600..0x2605, 0x2607..0x2612, 0x2614..0x2685, 0x2690..0x2705, 0x2708..0x2712, 0x2714..0x2714, 0x2716..0x2716, 0x271d..0x271d,
        0x2721..0x2721, 0x2728..0x2728, 0x2733..0x2734, 0x2744..0x2744, 0x2747..0x2747, 0x274c..0x274c, 0x274e..0x274e, 0x2753..0x2755, 0x2757..0x2757,
        0x2763..0x2767, 0x2795..0x2797, 0x27a1..0x27a1, 0x27b0..0x27b0, 0x27bf..0x27bf, 0x2934..0x2935, 0x2b05..0x2b07, 0x2b1b..0x2b1c, 0x2b50..0x2b50,
        0x2b55..0x2b55, 0x3030..0x3030, 0x303d..0x303d, 0x3297..0x3297, 0x3299..0x3299, 0x1f000..0x1f0ff, 0x1f10d..0x1f10f, 0x1f12f..0x1f12f,
        0x1f16c..0x1f171, 0x1f17e..0x1f17f, 0x1f18e..0x1f18e, 0x1f191..0x1f19a, 0x1f1ad..0x1f1e5, 0x1f201..0x1f20f, 0x1f21a..0x1f21a, 0x1f22f..0x1f22f,
        0x1f232..0x1f23a, 0x1f23c..0x1f23f, 0x1f249..0x1f3fa, 0x1f400..0x1f53d, 0x1f546..0x1f64f, 0x1f680..0x1f6ff, 0x1f774..0x1f77f, 0x1f7d5..0x1f7ff,
        0x1f80c..0x1f80f, 0x1f848..0x1f84f, 0x1f85a..0x1f85f, 0x1f888..0x1f88f, 0x1f8ae..0x1f8ff, 0x1f90c..0x1f93a, 0x1f93c..0x1f945, 0x1f947..0x1faff,
        0x1fc00..0x1fffd,
    )

    // ─── Names ───

    /** Take up room and show nothing, though Unicode counts them as letters or signs. */
    private fun blank(c: Int): Boolean = c == 0x2800 || c == 0x3164 || c == 0xffa0 || c == 0x115f || c == 0x1160 || c == 0x1d159 ||
        c == 0x180e || Character.isWhitespace(c) || Character.isSpaceChar(c)

    /** A name keeps these: Persian, Hindi and emoji need them. After a plain ASCII character they only hide something. */
    private fun joins(c: Int, before: Int) = (c == 0x200c || c == 0x200d || c in 0xfe00..0xfe0f || c in 0xe0100..0xe01ef) && before > 0x7f

    /**
     * A foreign name as one to save under or to show in this app's own words. The set of characters is that of the Windows
     * app (`utils/foreign-file.js` of the core) and more: what looks empty counts as a blank, and blanks in a row are one, so that nothing
     * can push the real ending out of sight. [mark]: put in place of what nobody sees.
     */
    fun plainName(name: String, mark: String = ""): String {
        val out = StringBuilder(name.length)
        var before = 0
        var i = 0
        while (i < name.length) {
            val c = name.codePointAt(i)
            i += Character.charCount(c)
            when {
                blank(c) -> {
                    if (before != ' '.code) out.append(' ')
                    before = ' '.code
                }
                joins(c, before) -> out.appendCodePoint(c)
                // the flags of England, Scotland and Wales are a black flag and tags: the flag alone is enough
                before == 0x1f3f4 && c in 0xe0020..0xe007f -> Unit
                hidden(c) || c in 0xfff9..0xfffb || Character.getType(c) == Character.FORMAT.toInt() || Character.getType(c) == Character.SURROGATE.toInt() -> out.append(mark)
                else -> {
                    out.appendCodePoint(c)
                    before = c
                }
            }
        }
        return out.toString()
    }

    /** A name of the device on the screen: each hidden character as „�“, as the web page shows it. */
    fun shown(name: String): String = plainName(name, "\uFFFD")

    // ─── Pictures ───

    /** What kind of picture these bytes are, by their beginning, never by the name; null: none. */
    fun pictureType(b: ByteArray): String? {
        fun has(at: Int, s: String) = b.size >= at + s.length && s.indices.all { b[at + it] == s[it].code.toByte() }
        return when {
            has(0, "\u0089PNG\r\n\u001a\n") -> "image/png"
            has(0, "\u00ff\u00d8\u00ff") -> "image/jpeg"
            has(0, "GIF87a") || has(0, "GIF89a") -> "image/gif"
            has(0, "RIFF") && has(8, "WEBP") -> "image/webp"
            has(4, "ftypavif") || has(4, "ftypavis") -> "image/avif"
            has(0, "BM") -> "image/bmp"
            has(0, "\u0000\u0000\u0001\u0000") -> "image/x-icon"
            else -> null
        }
    }

    /** How large a picture is, from what its bytes say and without decoding it; null: they do not say. */
    fun pictureSize(b: ByteArray, type: String): PictureSize? = try {
        PictureReader(b).size(type)
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    // ─── Requests ───

    /** Ids in pieces one request can carry. */
    fun pieces(ids: List<String>): List<List<String>> {
        val out = mutableListOf(mutableListOf<String>())
        var long = 0
        for (id in ids) {
            if (out.last().isNotEmpty() && (out.last().size >= 500 || long + id.length > 60_000)) {
                out += mutableListOf<String>()
                long = 0
            }
            out.last() += id
            long += id.length + 3
        }
        return out
    }

    const val PART_FIRST = 1024 * 1024
    private const val PART_LEAST = 128 * 1024

    /**
     * How much the next part of an upload holds. It begins small and grows while a part takes less than 5 s; one that
     * took more than 20 s or broke off ([ms] null) halves it.
     */
    fun nextPart(last: Int?, ms: Long?, max: Int): Int = when {
        last == null -> minOf(max, PART_FIRST)
        ms == null || ms > 20_000 -> maxOf(minOf(max, PART_LEAST), last / 2)
        ms < 5_000 -> minOf(max.toLong(), last * 2L).toInt()
        else -> last
    }

    /** Is it worth sending the same part of an upload again? */
    fun again(code: String): Boolean = code in AGAIN

    private val AGAIN = setOf("offline", "timeout", "closed", "protocol", "unreachable", "source", "busy")

    /** Milliseconds before try [n] (0, 1, …); null: give up (after about 5 minutes). */
    fun backoff(n: Int): Long? = if (n < 14) minOf(30_000L, 1000L shl minOf(n, 10)) else null
}

enum class NameFault { EMPTY, SLASH, DOTS, LONG }

enum class SortBy { NAME, TIME, SIZE, OWNER }

/** The sizes a picture's own bytes tell; reading past the end throws [IndexOutOfBoundsException] = „does not say“. */
private class PictureReader(private val b: ByteArray) {
    private fun u8(at: Int): Int = b[at].toInt() and 0xff
    private fun be16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
    private fun le16(at: Int): Int = (u8(at + 1) shl 8) or u8(at)
    private fun be32(at: Int): Long = (be16(at).toLong() shl 16) or be16(at + 2).toLong()
    private fun le32(at: Int): Long = (le16(at + 2).toLong() shl 16) or le16(at).toLong()
    private fun le24(at: Int): Long = le16(at) + u8(at + 2) * 65536L
    private fun word(at: Int): String = String(CharArray(4) { u8(at + it).toChar() })
    private fun of(w: Long, h: Long): PictureSize? = if (w > 0 && h > 0) PictureSize(w, h) else null

    /** More than one in a file: the largest sides of all. */
    private fun most(all: List<PictureSize?>): PictureSize? {
        val l = all.filterNotNull()
        return if (l.isEmpty() || l.size != all.size) null else PictureSize(l.maxOf { it.w }, l.maxOf { it.h })
    }

    private fun at(v: Long): Int = if (v in 0..Int.MAX_VALUE) v.toInt() else throw IndexOutOfBoundsException()

    private fun dib(at: Int): PictureSize? =
        if (le32(at) == 12L) of(le16(at + 4).toLong(), le16(at + 6).toLong())
        else of(kotlin.math.abs(le32(at + 4).toInt().toLong()), kotlin.math.abs(le32(at + 8).toInt().toLong()))

    fun size(type: String): PictureSize? = when (type) {
        "image/png" -> if (word(12) == "IHDR") of(be32(16), be32(20)) else null
        "image/jpeg" -> jpeg()
        "image/gif" -> gif()
        "image/webp" -> webp()
        "image/avif" -> avif()
        "image/bmp" -> dib(14)
        "image/x-icon" -> most(
            List(le16(4)) { i ->
                val at = at(le32(6 + i * 16 + 12))
                if (word(at) == "\u0089PNG") of(be32(at + 16), be32(at + 20)) else dib(at)
            },
        )
        else -> null
    }

    private fun jpeg(): PictureSize? {
        var at = 2
        while (true) {
            if (u8(at) != 0xff) return null
            val m = u8(at + 1)
            when {
                m == 0xff -> at++
                m == 0x01 || m in 0xd0..0xd7 -> at += 2
                m in 0xc0..0xcf && m != 0xc4 && m != 0xc8 && m != 0xcc -> return of(be16(at + 7).toLong(), be16(at + 5).toLong())
                m == 0xda || m == 0xd9 || be16(at + 2) < 2 -> return null
                else -> at += 2 + be16(at + 2)
            }
        }
    }

    private fun gif(): PictureSize? {
        // a frame may be larger than the picture says
        val all = mutableListOf(of(le16(6).toLong(), le16(8).toLong()) ?: PictureSize(1, 1))
        fun table(flags: Int) = if (flags and 0x80 != 0) 3 shl ((flags and 7) + 1) else 0
        var at = 13 + table(u8(10))
        var frames = 0
        try {
            var c = u8(at)
            while (c == 0x21 || c == 0x2c) {
                if (c == 0x21) {
                    at += 2
                } else {
                    all += of(le16(at + 1).toLong() + le16(at + 5), le16(at + 3).toLong() + le16(at + 7)) ?: return null
                    frames++
                    at += 10 + table(u8(at + 9)) + 1
                }
                while (u8(at) != 0) at += u8(at) + 1
                at++
                c = u8(at)
            }
        } catch (_: IndexOutOfBoundsException) {
            // cut off: what was there so far
        }
        return if (frames > 0) most(all) else null
    }

    private fun webp(): PictureSize? = when (word(12)) {
        "VP8X" -> of(le24(24) + 1, le24(27) + 1)
        "VP8 " -> if (le24(23) == 0x2a019dL) of((le16(26) and 0x3fff).toLong(), (le16(28) and 0x3fff).toLong()) else null
        "VP8L" -> if (u8(20) != 0x2f) null else le32(21).let { n -> of((n and 0x3fff) + 1, ((n ushr 14) and 0x3fff) + 1) }
        else -> null
    }

    private fun avif(): PictureSize? {
        // „ispe“ stands in the box „meta“; in any other it means nothing
        var from = 0
        while (word(from + 4) != "meta") {
            if (be32(from) < 8) return null
            from = at(from + be32(from))
        }
        val end = from + be32(from)
        if (end - from < 8 || end > 65536) return null
        val all = mutableListOf<PictureSize?>()
        var at = from + 8
        while (at + 16 <= minOf(end, b.size.toLong())) {
            if (word(at) == "ispe") all += of(be32(at + 8), be32(at + 12))
            at++
        }
        return most(all)
    }
}
