package com.gatecontrol.android.vault

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * The text of a PDF, read on this device for the backup code import (plugin gatecontrol-vault 1.8.0): a Kotlin port
 * of the plugin's own reader `ui/pdftext.js` — no library (PDFBox for Android adds several MB, Android's PdfRenderer
 * has text only from API 35 and without the positions the columns need). Backup code files are small PDFs a browser,
 * an office suite or a service printed. [textItems] reads:
 *   - the objects of the file (also those in object streams, also after incremental updates), the page tree, each
 *     page's content streams and the Form XObjects it draws (FlateDecode with [Inflater], ASCIIHex, ASCII85, PNG
 *     predictors);
 *   - the text operators (BT/ET, Tf, Td/TD/Tm/T*, Tc/Tw/Tz/TL/Ts, Tj/TJ/'/") with the transformation matrices, so each
 *     shown string becomes an item { str, x, y, w, h, page } in user space ([VaultBackupCodes.pdfText] makes lines and
 *     columns of them);
 *   - characters through the font's ToUnicode CMap, else its encoding (WinAnsi / Differences, glyph names), widths
 *     from Widths / W (Type0) for the positions.
 * Not read: encrypted PDFs ("encrypted"), scans (pictures without a text layer: no items — the screen says so
 * honestly, no OCR), forms, annotations. The bytes stay in memory and are dropped afterwards; nothing is written.
 */
object VaultPdfText {
    const val MAX_BYTES = 5 * 1024 * 1024
    private const val MAX_PAGES = 50
    private const val MAX_ITEMS = 20000
    private const val MAX_DECODED = 16 * 1024 * 1024
    private const val MAX_OPS = 2_000_000

    /** The items of a PDF, or [error]: "not_pdf", "too_large", "encrypted", "unreadable". No items: no text layer. */
    data class Result(val items: List<VaultBackupCodes.PdfItem>, val pages: Int, val error: String? = null)

    private class TooLarge : RuntimeException()

    private class Name(val n: String)
    private class Ref(val num: Int)
    private class Str(val s: String)
    private class Op(val op: String)
    private class Dict : LinkedHashMap<String, Any?>()

    private fun isName(v: Any?, n: String? = null) = v is Name && (n == null || v.n == n)

    /** Bytes → a string of one char per byte (offsets stay the same). */
    private fun binary(b: ByteArray): String = String(b, Charsets.ISO_8859_1)

    // ─── tokens and objects ──────────────────────────────────────────

    private class Tok(val t: String, val v: Any? = null)

    private class Lexer(val s: String, var p: Int = 0) {
        private fun at(i: Int) = if (i < s.length) s[i].code else -1

        fun skip() {
            while (true) {
                val c = at(p)
                if (c >= 0 && isWsC(c)) { p++; continue }
                if (c == 37) {
                    while (p < s.length && s[p].code != 10 && s[p].code != 13) p++
                    continue
                }
                return
            }
        }

        private fun isWsC(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32
        private fun isDelimC(c: Int) = c == 40 || c == 41 || c == 60 || c == 62 || c == 91 || c == 93 || c == 123 || c == 125 || c == 47 || c == 37

        fun token(): Tok? {
            skip()
            if (p >= s.length) return null
            val c = at(p)
            if (c == 40) return Tok("str", literal())
            if (c == 60) {
                if (at(p + 1) == 60) { p += 2; return Tok("<<") }
                return Tok("str", hex())
            }
            if (c == 62) { p += if (at(p + 1) == 62) 2 else 1; return Tok(">>") }
            if (c == 91 || c == 93 || c == 123 || c == 125) { p++; return Tok(c.toChar().toString()) }
            if (c == 41) { p++; return Tok("kw", ")") }
            if (c == 47) {
                p++
                val start = p
                while (p < s.length && !isWsC(at(p)) && !isDelimC(at(p))) p++
                return Tok("name", HEX_ESC.replace(s.substring(start, p)) { it.groupValues[1].toInt(16).toChar().toString() })
            }
            val b = p
            while (p < s.length && !isWsC(at(p)) && !isDelimC(at(p))) p++
            val w = s.substring(b, p)
            if (NUMBER.matches(w)) return Tok("num", w.toDouble())
            if (w.isEmpty()) { p++; return Tok("kw", s[b].toString()) }
            return Tok("kw", w)
        }

        fun literal(): String {
            var depth = 0
            val out = StringBuilder()
            p++
            while (p < s.length) {
                val ch = s[p++]
                if (ch == '\\') {
                    if (p >= s.length) break
                    val n = s[p++]
                    when {
                        n == 'n' -> out.append('\n')
                        n == 'r' -> out.append('\r')
                        n == 't' -> out.append('\t')
                        n == 'b' -> out.append('\b')
                        n == 'f' -> out.append('\u000c')
                        n == '(' || n == ')' || n == '\\' -> out.append(n)
                        n in '0'..'7' -> {
                            var oct = n.toString()
                            while (oct.length < 3 && p < s.length && s[p] in '0'..'7') oct += s[p++]
                            out.append((oct.toInt(8) and 0xff).toChar())
                        }
                        n == '\r' -> if (p < s.length && s[p] == '\n') p++
                        n != '\n' -> out.append(n)
                    }
                } else if (ch == '(') { depth++; out.append(ch) }
                else if (ch == ')') { if (depth == 0) break; depth--; out.append(ch) }
                else out.append(ch)
            }
            return out.toString()
        }

        fun hex(): String {
            p++
            var end = s.indexOf('>', p)
            if (end < 0) end = s.length
            var h = s.substring(p, end).filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            p = end + 1
            if (h.length % 2 != 0) h += "0"
            val out = StringBuilder(h.length / 2)
            var i = 0
            while (i < h.length) { out.append(h.substring(i, i + 2).toInt(16).toChar()); i += 2 }
            return out.toString()
        }

        companion object {
            val HEX_ESC = Regex("#([0-9a-fA-F]{2})")
            val NUMBER = Regex("^[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)$")
        }
    }

    private class Deep : RuntimeException()

    /** A token → its value (arrays and dictionaries read on; refs "n g R" only where [refs] is set). */
    private fun parse(lx: Lexer, tok: Tok?, refs: Boolean, depth: Int = 0): Any? {
        if (tok == null) return null
        if (depth > 64) throw Deep()
        val d = depth + 1
        return when (tok.t) {
            "num" -> {
                val v = tok.v as Double
                if (refs && v % 1.0 == 0.0 && v >= 0 && v < Int.MAX_VALUE) {
                    val save = lx.p
                    val t2 = lx.token()
                    if (t2 != null && t2.t == "num" && (t2.v as Double) % 1.0 == 0.0) {
                        val t3 = lx.token()
                        if (t3 != null && t3.t == "kw" && t3.v == "R") return Ref(v.toInt())
                    }
                    lx.p = save
                }
                v
            }
            "name" -> Name(tok.v as String)
            "str" -> Str(tok.v as String)
            "[" -> {
                val arr = ArrayList<Any?>()
                var t = lx.token()
                while (t != null && t.t != "]") {
                    arr += parse(lx, t, refs, d)
                    t = lx.token()
                }
                arr
            }
            "<<" -> {
                val dict = Dict()
                var k = lx.token()
                while (k != null && k.t != ">>") {
                    if (k.t == "name") {
                        val vt = lx.token()
                        if (vt == null || vt.t == ">>") break
                        dict[k.v as String] = parse(lx, vt, refs, d)
                    }
                    k = lx.token()
                }
                dict
            }
            "kw" -> when (tok.v) {
                "true" -> true
                "false" -> false
                "null" -> null
                else -> Op(tok.v as String)
            }
            else -> Op(tok.t)
        }
    }

    // ─── filters ─────────────────────────────────────────────────────

    /** zlib (or raw) deflate → bytes; what came out before an error (junk after the end) is kept; null: nothing. */
    private fun inflate(b: ByteArray, raw: Boolean): ByteArray? {
        val inf = Inflater(raw)
        val out = ByteArrayOutputStream()
        try {
            inf.setInput(b)
            val buf = ByteArray(16 * 1024)
            while (!inf.finished()) {
                val n = try { inf.inflate(buf) } catch (e: DataFormatException) { break }
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                    continue
                }
                out.write(buf, 0, n)
                if (out.size() > MAX_DECODED) throw TooLarge()
            }
        } finally {
            inf.end()
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    private fun asciiHex(b: ByteArray): ByteArray {
        var h = binary(b).substringBefore('>').filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (h.length % 2 != 0) h += "0"
        return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun ascii85(b: ByteArray): ByteArray {
        var s = binary(b)
        val endAt = s.indexOf("~>")
        if (endAt >= 0) s = s.substring(0, endAt)
        s = s.removePrefix("<~").filter { !it.isWhitespace() }
        val out = ByteArrayOutputStream()
        val group = ArrayList<Long>(5)
        for (ch in s) {
            val c = ch.code
            if (c == 122 && group.isEmpty()) { repeat(4) { out.write(0) }; continue }
            if (c < 33 || c > 117) continue
            group += (c - 33).toLong()
            if (group.size == 5) {
                val v = (((group[0] * 85 + group[1]) * 85 + group[2]) * 85 + group[3]) * 85 + group[4]
                out.write(((v ushr 24) and 255).toInt()); out.write(((v ushr 16) and 255).toInt()); out.write(((v ushr 8) and 255).toInt()); out.write((v and 255).toInt())
                group.clear()
            }
        }
        if (group.size > 1) {
            val n = group.size
            while (group.size < 5) group += 84L
            val w = (((group[0] * 85 + group[1]) * 85 + group[2]) * 85 + group[3]) * 85 + group[4]
            val tail = intArrayOf(((w ushr 24) and 255).toInt(), ((w ushr 16) and 255).toInt(), ((w ushr 8) and 255).toInt(), (w and 255).toInt())
            for (k in 0 until n - 1) out.write(tail[k])
        }
        return out.toByteArray()
    }

    /** PNG predictors (10–15) of a FlateDecode stream (object streams written with them). */
    private fun unpredict(b: ByteArray, parms: Dict?): ByteArray {
        val pred = (parms?.get("Predictor") as? Double)?.toInt() ?: 1
        if (pred < 10) return b
        val colors = (parms?.get("Colors") as? Double)?.toInt() ?: 1
        val bpc = (parms?.get("BitsPerComponent") as? Double)?.toInt() ?: 8
        val cols = (parms?.get("Columns") as? Double)?.toInt() ?: 1
        val bpp = maxOf(1, (colors * bpc + 7) / 8)
        val row = (colors * bpc * cols + 7) / 8
        if (row <= 0) return b
        val rows = b.size / (row + 1)
        val out = ByteArray(rows * row)
        var prev = ByteArray(row)
        var at = 0
        var r = 0
        while (at + row + 1 <= b.size) {
            val type = b[at++].toInt() and 255
            val dstOff = r * row
            for (i in 0 until row) {
                val left = if (i >= bpp) out[dstOff + i - bpp].toInt() and 255 else 0
                val up = prev[i].toInt() and 255
                val ul = if (i >= bpp) prev[i - bpp].toInt() and 255 else 0
                var v = b[at + i].toInt() and 255
                when (type) {
                    1 -> v += left
                    2 -> v += up
                    3 -> v += (left + up) shr 1
                    4 -> {
                        val p = left + up - ul
                        val pa = kotlin.math.abs(p - left)
                        val pb = kotlin.math.abs(p - up)
                        val pc = kotlin.math.abs(p - ul)
                        v += if (pa <= pb && pa <= pc) left else if (pb <= pc) up else ul
                    }
                }
                out[dstOff + i] = (v and 255).toByte()
            }
            prev = out.copyOfRange(dstOff, dstOff + row)
            at += row
            r++
        }
        return out
    }

    // ─── the file ────────────────────────────────────────────────────

    private class Stream(val dict: Dict, val start: Int, val end: Int)
    private class Obj(val value: Any?, val stream: Stream?)
    private class PageRef(val dict: Dict, val resources: Any?)

    private class Doc(val bytes: ByteArray) {
        val s = binary(bytes)
        val objects = HashMap<Int, Obj>()
        val trailer = HashMap<String, Any?>()
        val decoded = HashMap<Int, ByteArray?>()

        fun scan() {
            val re = Regex("([0-9]+)[\\t\\n\\f\\r \\u0000]+([0-9]+)[\\t\\n\\f\\r \\u0000]+obj(?![A-Za-z0-9_])")
            var from = 0
            while (true) {
                val m = re.find(s, from) ?: break
                from = m.range.last + 1
                val num = m.groupValues[1].toIntOrNull() ?: continue
                val lx = Lexer(s, from)
                val value = try { parse(lx, lx.token(), true) } catch (e: Deep) { continue }
                var stream: Stream? = null
                var after = lx.p
                lx.skip()
                if (value is Dict && s.startsWith("stream", lx.p)) {
                    var start = lx.p + 6
                    if (start < s.length && s[start] == '\r') start++
                    if (start < s.length && s[start] == '\n') start++
                    val len = (value["Length"] as? Double)?.toInt() ?: -1
                    var end: Int
                    if (len >= 0 && start + len <= s.length && Regex("^[\\t\\n\\f\\r \\u0000]*endstream").containsMatchIn(s.substring(start + len, minOf(s.length, start + len + 24)))) {
                        end = start + len
                    } else {
                        var e = s.indexOf("endstream", start)
                        if (e < 0) e = s.length
                        end = e
                        if (end > start && s[end - 1] == '\n') end--
                        if (end > start && s[end - 1] == '\r') end--
                    }
                    stream = Stream(value, start, end)
                    after = end
                }
                objects[num] = Obj(value, stream)
                if (value is Dict && isName(value["Type"], "XRef")) mergeTrailer(value)
                from = maxOf(from, after)
            }
            var at = 0
            while (true) {
                at = s.indexOf("trailer", at)
                if (at < 0) break
                val tl = Lexer(s, at + 7)
                try {
                    val t = parse(tl, tl.token(), true)
                    if (t is Dict) mergeTrailer(t)
                } catch (e: Deep) { /* a broken trailer */ }
                at += 7
            }
        }

        fun mergeTrailer(t: Dict) {
            for (k in listOf("Root", "Encrypt", "Info")) if (t.containsKey(k)) trailer[k] = t[k]
        }

        fun get(v: Any?): Any? {
            var x = v
            var guard = 0
            while (x is Ref && guard++ < 16) x = objects[x.num]?.value
            return if (x is Ref) null else x
        }

        /** The decoded bytes of a stream object (by its number), or null. */
        fun stream(num: Int): ByteArray? {
            if (decoded.containsKey(num)) return decoded[num]
            val o = objects[num]
            val st = o?.stream ?: return null
            val filters = get(st.dict["Filter"])
            val parms = get(st.dict["DecodeParms"])
            val fl = when (filters) {
                null -> emptyList()
                is List<*> -> filters.map { get(it) }
                else -> listOf(filters)
            }
            val pl = if (parms is List<*>) parms.map { get(it) } else listOf(parms)
            var data: ByteArray? = bytes.copyOfRange(st.start, maxOf(st.start, st.end))
            try {
                fl.forEachIndexed { i, f ->
                    val b = data ?: return@forEachIndexed
                    val n = (f as? Name)?.n.orEmpty()
                    val p = pl.getOrNull(i) as? Dict
                    data = when (n) {
                        "FlateDecode", "Fl" -> (inflate(b, false) ?: inflate(b, true))?.let { unpredict(it, p) }
                        "ASCIIHexDecode", "AHx" -> asciiHex(b)
                        "ASCII85Decode", "A85" -> ascii85(b)
                        else -> null
                    }
                }
            } catch (e: TooLarge) {
                decoded[num] = null
                throw e
            }
            decoded[num] = data
            return data
        }

        /** Objects inside object streams (PDF 1.5) that no plain object defines. */
        fun expand() {
            val list = objects.entries.filter { it.value.stream != null && isName(it.value.stream!!.dict["Type"], "ObjStm") }.map { it.key }.sorted()
            for (num in list) {
                val b = stream(num) ?: continue
                val dict = objects[num]!!.stream!!.dict
                val n = (get(dict["N"]) as? Double)?.toInt() ?: continue
                val first = (get(dict["First"]) as? Double)?.toInt() ?: continue
                val s = binary(b)
                val lx = Lexer(s, 0)
                val pairs = ArrayList<Pair<Int, Int>>()
                for (i in 0 until n) {
                    val a = lx.token()
                    val c = lx.token()
                    if (a == null || c == null || a.t != "num" || c.t != "num") break
                    pairs += (a.v as Double).toInt() to (c.v as Double).toInt()
                }
                for ((objNum, off) in pairs) {
                    if (objects.containsKey(objNum)) continue
                    try {
                        val ol = Lexer(s, first + off)
                        objects[objNum] = Obj(parse(ol, ol.token(), true), null)
                    } catch (e: Deep) { /* skip it */ } catch (e: IndexOutOfBoundsException) { /* skip it */ }
                }
                decoded.remove(num)
            }
        }

        /** The pages in order (inherited Resources). */
        fun pages(): List<PageRef> {
            val out = ArrayList<PageRef>()
            val seen = HashSet<Int>()
            fun walk(ref: Any?, inherited: Any?, depth: Int) {
                if (out.size >= MAX_PAGES || depth > 32) return
                if (ref is Ref) { if (!seen.add(ref.num)) return }
                val node = get(ref) as? Dict ?: return
                val res = if (node.containsKey("Resources")) node["Resources"] else inherited
                val kids = get(node["Kids"])
                if (kids is List<*> && !isName(node["Type"], "Page")) {
                    kids.forEach { walk(it, res, depth + 1) }
                    return
                }
                if (isName(node["Type"], "Page") || node.containsKey("Contents")) out += PageRef(node, get(res))
            }
            var root = get(trailer["Root"]) as? Dict
            if (root == null) root = objects.values.firstOrNull { it.value is Dict && isName((it.value as Dict)["Type"], "Catalog") }?.value as? Dict
            if (root != null) walk(root["Pages"], null, 0)
            if (out.isEmpty()) {
                objects.keys.sorted().forEach { n ->
                    val v = objects[n]!!.value
                    if (out.size < MAX_PAGES && v is Dict && isName(v["Type"], "Page")) out += PageRef(v, get(v["Resources"]))
                }
            }
            return out
        }

        // ─── fonts ───────────────────────────────────────────────

        class Font(var bytes: Int, val map: Map<Int, String>?, var enc: Map<Int, String>?, var widths: Map<Int, Double>?, var dw: Double, var scale: Double)

        fun font(ref: Any?, cache: HashMap<String, Any?>): Font? {
            val key = (ref as? Ref)?.let { "r" + it.num }
            if (key != null && cache.containsKey(key)) return cache[key] as? Font
            val f = get(ref) as? Dict ?: return null
            val sub = (f["Subtype"] as? Name)?.n.orEmpty()
            val type0 = sub == "Type0"
            val tu = (f["ToUnicode"] as? Ref)?.let { stream(it.num) }
            val cmap = tu?.let { parseCMap(binary(it)) }
            val font = Font(if (type0) 2 else 1, cmap?.second, null, null, if (type0) 1000.0 else 500.0, 0.001)
            if (cmap != null && cmap.first != 0 && (type0 || cmap.first == 1)) font.bytes = if (type0) cmap.first else 1
            if (type0) {
                val desc = get(f["DescendantFonts"])
                val cid = (desc as? List<*>)?.let { get(it.firstOrNull()) } as? Dict
                if (cid != null) {
                    (get(cid["DW"]) as? Double)?.let { font.dw = it }
                    val w = get(cid["W"]) as? List<*>
                    if (w != null) {
                        val widths = HashMap<Int, Double>()
                        var i = 0
                        while (i < w.size && widths.size < 70000) {
                            val first = (get(w[i]) as? Double)?.toInt() ?: break
                            val next = get(w.getOrNull(i + 1))
                            if (next is List<*>) {
                                next.forEachIndexed { j, x -> (get(x) as? Double)?.let { widths[first + j] = it } }
                                i += 2
                            } else {
                                val last = (next as? Double)?.toInt() ?: break
                                val wv = get(w.getOrNull(i + 2)) as? Double
                                var c = first
                                while (c <= last && c - first < 70000) { if (wv != null) widths[c] = wv; c++ }
                                i += 3
                            }
                        }
                        font.widths = widths
                    }
                }
            } else {
                val fc = (get(f["FirstChar"]) as? Double)?.toInt()
                val ws = get(f["Widths"]) as? List<*>
                if (fc != null && ws != null) {
                    val wm = HashMap<Int, Double>()
                    ws.forEachIndexed { j, x -> (get(x) as? Double)?.let { wm[fc + j] = it } }
                    font.widths = wm
                }
                val fd = get(f["FontDescriptor"]) as? Dict
                (fd?.let { get(it["MissingWidth"]) } as? Double)?.let { font.dw = it }
                if (sub == "Type3") {
                    val fm = get(f["FontMatrix"]) as? List<*>
                    (fm?.firstOrNull() as? Double)?.let { font.scale = it }
                }
                val enc = get(f["Encoding"]) as? Dict
                val diffs = enc?.let { get(it["Differences"]) } as? List<*>
                if (diffs != null) {
                    val table = HashMap<Int, String>()
                    var code = 0
                    diffs.forEach { x ->
                        when (val v = get(x)) {
                            is Double -> code = v.toInt()
                            is Name -> {
                                glyphUnicode(v.n)?.let { table[code] = it }
                                code++
                            }
                        }
                    }
                    font.enc = table
                }
            }
            if (key != null) cache[key] = font
            return font
        }

        /** Fonts and Form XObjects a page draws (decoded ahead). */
        fun prepare(resources: Any?, cache: HashMap<String, Any?>, depth: Int) {
            val res = get(resources) as? Dict ?: return
            if (depth > 4) return
            val fonts = get(res["Font"]) as? Dict
            val xobjs = get(res["XObject"]) as? Dict
            fonts?.values?.forEach { font(it, cache) }
            xobjs?.values?.forEach { r ->
                if (r !is Ref) return@forEach
                val o = objects[r.num]
                if (o?.stream == null || !isName(o.stream.dict["Subtype"], "Form") || cache.containsKey("x" + r.num)) return@forEach
                cache["x" + r.num] = null
                val b = stream(r.num)
                cache["x" + r.num] = b
                prepare(if (o.stream.dict.containsKey("Resources")) o.stream.dict["Resources"] else res, cache, depth + 1)
            }
        }

        /** Runs a content stream → adds text items. */
        fun run(content: String, resources: Any?, ctm0: DoubleArray, page: Int, cache: HashMap<String, Any?>, out: MutableList<VaultBackupCodes.PdfItem>, depth: Int) {
            val res = get(resources) as? Dict
            val fonts = res?.let { get(it["Font"]) } as? Dict
            val xobjs = res?.let { get(it["XObject"]) } as? Dict
            var gs = GState(ctm0.copyOf())
            val stack = ArrayList<GState>()
            var tm = ID.copyOf()
            var tlm = ID.copyOf()
            val lx = Lexer(content, 0)
            var args = ArrayList<Any?>()
            var count = 0
            fun td(tx: Double, ty: Double) {
                tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, ty), tlm)
                tm = tlm.copyOf()
            }
            fun origin(): Pair<Double, Double> {
                val m = mul(doubleArrayOf(gs.fs * gs.th, 0.0, 0.0, gs.fs, 0.0, gs.rise), mul(tm, gs.ctm))
                return m[4] to m[5]
            }
            var item: Triple<StringBuilder, Double, Double>? = null
            fun flush() {
                val it = item
                if (it != null && VaultBackupCodes.jsTrim(it.first.toString()).isNotEmpty() && out.size < MAX_ITEMS) {
                    val end = origin()
                    val m = mul(tm, gs.ctm)
                    val h = kotlin.math.abs(gs.fs) * kotlin.math.hypot(m[2], m[3])
                    out += VaultBackupCodes.PdfItem(it.first.toString(), it.second, it.third, kotlin.math.abs(end.first - it.second), if (h != 0.0 && !h.isNaN()) h else kotlin.math.abs(gs.fs), page)
                }
                item = null
            }
            fun show(bytes: String) {
                val f = gs.font ?: return
                if (item == null) { val o = origin(); item = Triple(StringBuilder(), o.first, o.second) }
                val n = if (f.bytes > 0) f.bytes else 1
                var i = 0
                while (i + n <= bytes.length) {
                    var code = 0
                    for (j in 0 until n) code = code * 256 + (bytes[i + j].code and 0xff)
                    item!!.first.append(fontText(f, code))
                    val tx = (fontWidth(f, code) * gs.fs + gs.tc + (if (n == 1 && code == 32) gs.tw else 0.0)) * gs.th
                    tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                    i += n
                }
            }
            fun adjust(v: Double) {
                val em = -v / 1000
                // a gap of a blank or more: a new item (pdfText makes a blank or a new column of it)
                if (em >= 0.15) flush()
                tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, em * gs.fs * gs.th, 0.0), tm)
            }
            while (true) {
                val tok = lx.token() ?: break
                if (++count > MAX_OPS) break
                val v = try { parse(lx, tok, false) } catch (e: Deep) { break }
                if (v !is Op) {
                    args.add(v)
                    if (args.size > 64) args.removeAt(0)
                    continue
                }
                val a = args
                args = ArrayList()
                fun num(i: Int) = a.getOrNull(i) as? Double ?: 0.0
                when (v.op) {
                    "q" -> stack += gs.copy(ctm = gs.ctm.copyOf())
                    "Q" -> { flush(); if (stack.isNotEmpty()) gs = stack.removeAt(stack.size - 1) }
                    "cm" -> if (a.size >= 6) gs.ctm = mul(doubleArrayOf(num(0), num(1), num(2), num(3), num(4), num(5)), gs.ctm)
                    "BT" -> { flush(); tm = ID.copyOf(); tlm = ID.copyOf() }
                    "ET" -> flush()
                    "Tf" -> {
                        flush()
                        val fr = (a.getOrNull(0) as? Name)?.let { fonts?.get(it.n) }
                        gs.font = (fr as? Ref)?.let { cache["r" + it.num] as? Font }
                        gs.fs = num(1)
                    }
                    "Tc" -> gs.tc = num(0)
                    "Tw" -> gs.tw = num(0)
                    "Tz" -> gs.th = num(0) / 100
                    "TL" -> gs.tl = num(0)
                    "Ts" -> gs.rise = num(0)
                    "Td" -> { flush(); td(num(0), num(1)) }
                    "TD" -> { flush(); gs.tl = -num(1); td(num(0), num(1)) }
                    "Tm" -> { flush(); tlm = doubleArrayOf(num(0), num(1), num(2), num(3), num(4), num(5)); tm = tlm.copyOf() }
                    "T*" -> { flush(); td(0.0, -gs.tl) }
                    "Tj" -> (a.getOrNull(0) as? Str)?.let { show(it.s) }
                    "'" -> { flush(); td(0.0, -gs.tl); (a.getOrNull(0) as? Str)?.let { show(it.s) } }
                    "\"" -> { flush(); gs.tw = num(0); gs.tc = num(1); td(0.0, -gs.tl); (a.getOrNull(2) as? Str)?.let { show(it.s) } }
                    "TJ" -> ((a.getOrNull(0) as? List<*>) ?: emptyList<Any?>()).forEach { x ->
                        if (x is Str) show(x.s) else if (x is Double) adjust(x)
                    }
                    "Do" -> {
                        flush()
                        val xr = (a.getOrNull(0) as? Name)?.let { xobjs?.get(it.n) } as? Ref
                        val data = xr?.let { cache["x" + it.num] as? ByteArray }
                        if (xr != null && data != null && depth < 4) {
                            val xo = objects[xr.num]!!.stream!!.dict
                            val mx = get(xo["Matrix"]) as? List<*>
                            val m6 = if (mx != null && mx.size == 6) DoubleArray(6) { (mx[it] as? Double) ?: 0.0 } else ID
                            run(binary(data), if (xo.containsKey("Resources")) xo["Resources"] else resources, mul(m6, gs.ctm), page, cache, out, depth + 1)
                        }
                    }
                    "ID" -> {
                        // an inline picture: its bytes up to "EI"
                        val hit = INLINE_END.find(lx.s, minOf(lx.s.length, lx.p + 1))
                        lx.p = if (hit != null) hit.range.first + 3 else lx.s.length
                    }
                    else -> Unit
                }
            }
            flush()
        }
    }

    private data class GState(var ctm: DoubleArray, var font: Doc.Font? = null, var fs: Double = 0.0, var tc: Double = 0.0, var tw: Double = 0.0, var th: Double = 1.0, var tl: Double = 0.0, var rise: Double = 0.0)

    private val INLINE_END = Regex("[\\t\\n\\f\\r \\u0000]EI(?=[\\t\\n\\f\\r \\u0000]|\\z)")
    private val ID = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

    private fun mul(m: DoubleArray, n: DoubleArray) = doubleArrayOf(
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3], m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    )

    // ─── fonts ───────────────────────────────────────────────────────

    private const val CP1252 = "\u20ac\ufffd\u201a\u0192\u201e\u2026\u2020\u2021\u02c6\u2030\u0160\u2039\u0152\ufffd\u017d\ufffd\ufffd\u2018\u2019\u201c\u201d\u2022\u2013\u2014\u02dc\u2122\u0161\u203a\u0153\ufffd\u017e\u0178"
    private fun winAnsi(code: Int) = if (code in 0x80..0x9f) CP1252[code - 0x80].toString() else code.toChar().toString()
    private val GLYPHS = mapOf(
        "space" to " ", "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
        "period" to ".", "comma" to ",", "colon" to ":", "semicolon" to ";", "hyphen" to "-", "minus" to "-", "endash" to "\u2013", "emdash" to "\u2014", "slash" to "/",
        "parenleft" to "(", "parenright" to ")", "bracketleft" to "[", "bracketright" to "]", "braceleft" to "{", "braceright" to "}", "at" to "@", "numbersign" to "#",
        "asterisk" to "*", "plus" to "+", "equal" to "=", "underscore" to "_", "quotesingle" to "'", "quotedbl" to "\"", "quoteright" to "\u2019", "quoteleft" to "\u2018",
        "quotedblleft" to "\u201c", "quotedblright" to "\u201d", "question" to "?", "exclam" to "!", "ampersand" to "&", "percent" to "%", "dollar" to "$",
        "bullet" to "\u2022", "periodcentered" to "\u00b7", "less" to "<", "greater" to ">", "bar" to "|", "backslash" to "\\", "asciitilde" to "~", "grave" to "`",
        "adieresis" to "\u00e4", "odieresis" to "\u00f6", "udieresis" to "\u00fc", "Adieresis" to "\u00c4", "Odieresis" to "\u00d6", "Udieresis" to "\u00dc",
        "germandbls" to "\u00df", "eacute" to "\u00e9", "egrave" to "\u00e8", "agrave" to "\u00e0", "ccedilla" to "\u00e7", "section" to "\u00a7", "degree" to "\u00b0",
        "nbspace" to " ", "uni00A0" to " ", "check" to "\u2713", "checkmark" to "\u2713", "a20" to "\u2714", "a19" to "\u2713",
    )
    private val UNI = Regex("^uni((?:[0-9A-F]{4})+)$")
    private val U = Regex("^u([0-9A-F]{4,6})$")

    private fun glyphUnicode(name: String?): String? {
        if (name.isNullOrEmpty()) return null
        val n = name.split('.')[0]
        if (n.length == 1 && (n[0] in 'A'..'Z' || n[0] in 'a'..'z')) return n
        GLYPHS[n]?.let { return it }
        UNI.matchEntire(n)?.let { m -> return m.groupValues[1].chunked(4).joinToString("") { it.toInt(16).toChar().toString() } }
        U.matchEntire(n)?.let { m -> val cp = m.groupValues[1].toInt(16); return if (cp <= 0x10ffff) String(Character.toChars(cp)) else null }
        return null
    }

    /** A ToUnicode CMap's text → (code length in bytes, code → text). */
    private fun parseCMap(s: String): Pair<Int, Map<Int, String>> {
        val lx = Lexer(s, 0)
        val map = HashMap<Int, String>()
        val lens = LinkedHashMap<Int, Int>()
        fun utf16(h: String): String {
            if (h.length == 1) return h
            val out = StringBuilder()
            var i = 0
            while (i + 1 < h.length) { out.append(((h[i].code shl 8) or h[i + 1].code).toChar()); i += 2 }
            return out.toString()
        }
        fun num(h: String): Int { var v = 0L; for (c in h) v = v * 256 + c.code; return v.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
        var guard = 0
        while (true) {
            val tok = lx.token() ?: break
            if (guard++ >= 200000) break
            if (tok.t != "kw") continue
            when (tok.v) {
                "begincodespacerange" -> while (true) {
                    val t = lx.token() ?: break
                    if (t.t == "kw" && t.v == "endcodespacerange") break
                    if (t.t == "str") { val l = (t.v as String).length; lens[l] = (lens[l] ?: 0) + 1; lx.token() }
                }
                "beginbfchar" -> while (true) {
                    val t = lx.token() ?: break
                    if (t.t == "kw" && t.v == "endbfchar") break
                    if (t.t != "str") continue
                    val src = t.v as String
                    val dst = lx.token()
                    lens.putIfAbsent(src.length, 0)
                    if (dst != null && dst.t == "str") map[num(src)] = utf16(dst.v as String)
                    else if (dst != null && dst.t == "name") map[num(src)] = glyphUnicode(dst.v as String) ?: ""
                }
                "beginbfrange" -> while (true) {
                    val t = lx.token() ?: break
                    if (t.t == "kw" && t.v == "endbfrange") break
                    if (t.t != "str") continue
                    val hi = lx.token()
                    val d = lx.token()
                    if (hi == null || hi.t != "str" || d == null) continue
                    val lo = num(t.v as String)
                    val top = minOf(num(hi.v as String), lo + 65535)
                    lens.putIfAbsent((t.v as String).length, 0)
                    if (d.t == "str") {
                        val base = utf16(d.v as String)
                        if (base.isEmpty()) continue
                        val last = base.last().code
                        for (c in lo..top) map[c] = base.dropLast(1) + (last + (c - lo)).toChar()
                    } else if (d.t == "[") {
                        val arr = try { parse(lx, d, false) as List<*> } catch (e: Deep) { emptyList<Any?>() }
                        var k = 0
                        while (k < arr.size && lo + k <= top) { (arr[k] as? Str)?.let { map[lo + k] = utf16(it.s) }; k++ }
                    }
                }
            }
        }
        val bytes = lens.keys.sortedWith { a, b -> (lens[b]!! - lens[a]!!).takeIf { it != 0 } ?: (b - a) }.firstOrNull() ?: 0
        return bytes to map
    }

    private fun fontText(font: Doc.Font, code: Int): String {
        font.map?.get(code)?.let { return it }
        if (font.bytes == 1) {
            font.enc?.get(code)?.let { return it }
            return if (code < 32) "" else winAnsi(code)
        }
        return "\ufffd"
    }

    private fun fontWidth(font: Doc.Font, code: Int): Double = (font.widths?.get(code) ?: font.dw) * font.scale

    /** A PDF's bytes → its text items (see above). */
    fun textItems(bytes: ByteArray): Result {
        if (bytes.size > MAX_BYTES) return Result(emptyList(), 0, "too_large")
        if (!binary(bytes.copyOfRange(0, minOf(bytes.size, 1024))).contains("%PDF-")) return Result(emptyList(), 0, "not_pdf")
        return try {
            val doc = Doc(bytes)
            doc.scan()
            if (doc.trailer["Encrypt"] != null) return Result(emptyList(), 0, "encrypted")
            doc.expand()
            val pages = doc.pages()
            val cache = HashMap<String, Any?>()
            val items = ArrayList<VaultBackupCodes.PdfItem>()
            pages.forEachIndexed { i, pg ->
                doc.prepare(pg.resources, cache, 0)
                val contents = doc.get(pg.dict["Contents"])
                val refs = if (contents is List<*>) contents else listOf(pg.dict["Contents"])
                val text = refs.mapNotNull { r -> (r as? Ref)?.let { doc.stream(it.num) } }.joinToString("\n") { binary(it) }
                doc.run(text, pg.resources, ID, i + 1, cache, items, 0)
            }
            Result(items, pages.size)
        } catch (e: TooLarge) {
            Result(emptyList(), 0, "too_large")
        } catch (e: RuntimeException) {
            Result(emptyList(), 0, "unreadable")
        } catch (e: StackOverflowError) {
            Result(emptyList(), 0, "unreadable")
        }
    }

    /** A PDF's bytes → the text [VaultBackupCodes.parse] reads, or the error ("no_text": a scan without a text layer). */
    fun text(bytes: ByteArray): Pair<String?, String?> {
        val r = textItems(bytes)
        if (r.error != null) return null to r.error
        if (r.items.isEmpty()) return null to "no_text"
        return VaultBackupCodes.pdfText(r.items) to null
    }
}
