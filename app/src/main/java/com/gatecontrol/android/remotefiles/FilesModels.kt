package com.gatecontrol.android.remotefiles

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** The files a device offers to this person: [control] false = only looking, [sudo] = „Als Administrator“ may be offered. */
data class FilesOffer(val control: Boolean, val sudo: Boolean)

/** Where a link leads; [type] null: it leads nowhere. */
data class FLink(val target: String?, val type: String?)

/**
 * One entry of a folder. [id] and [dir] are bytes as base64url and only go back as they came; [name] is foreign text and
 * only shown. [dir] only for what a search found: it lies in that folder.
 */
data class FEntry(
    val id: String,
    val name: String,
    val type: String,
    val size: Long? = null,
    val mtime: Long? = null,
    val hidden: Boolean = false,
    val link: FLink? = null,
    val links: Int = 1,
    val owner: String? = null,
    val dir: String? = null,
    val where: String? = null,
) {
    /** A folder, or a link to one. */
    val isFolder: Boolean get() = type == "dir" || (type == "link" && link?.type == "dir")
    val isFile: Boolean get() = type == "file" || (type == "link" && link?.type == "file")

    val kind: FKind
        get() {
            if (isFolder) return FKind.FOLDER
            if (type == "link" && !isFile) return FKind.LINK
            if (!isFile) return FKind.OTHER
            return when (EXT.find(name)?.groupValues?.get(1)?.lowercase()) {
                "png", "jpg", "jpeg", "gif", "webp", "avif", "svg", "heic", "bmp", "ico" -> FKind.IMAGE
                "zip", "tar", "gz", "tgz", "bz2", "xz", "zst", "7z", "rar", "deb", "rpm" -> FKind.ARCHIVE
                "txt", "md", "log", "conf", "cfg", "ini", "yml", "yaml", "json", "csv", "sh", "env" -> FKind.TEXT
                else -> FKind.FILE
            }
        }

    /** Worth trying as text? An SVG is one: it can hold scripts. */
    val maybeText: Boolean get() = isFile && (name.endsWith(".svg", ignoreCase = true) || (kind != FKind.IMAGE && kind != FKind.ARCHIVE))
    val maybePicture: Boolean get() = isFile && kind == FKind.IMAGE && !maybeText

    private companion object {
        val EXT = Regex("\\.([A-Za-z0-9]{1,8})$")
    }
}

enum class FKind { FOLDER, LINK, IMAGE, ARCHIVE, TEXT, FILE, OTHER }

data class Crumb(val dir: String, val name: String)

data class Listing(
    val dir: String,
    val crumbs: List<Crumb>,
    val entries: List<FEntry>,
    val more: Boolean,
    val free: Long?,
    val owner: String?,
    val ask: Boolean,
    /** As administrator: who changes something in this folder; null: simply root, or not said. */
    val way: Way? = null,
) {
    /** What is pasted here usually belongs to this account; null: nothing to say. */
    val becomes: String? get() = (way as? Way.Account)?.name
}

/** Who changes something in a folder „Als Administrator“ (`way` of `list`), when it is not simply root. */
sealed interface Way {
    /** Others may change things here too: what is replaced is moved away first. */
    data object Move : Way

    /** With the rights of the account the folder belongs to. */
    data class Account(val name: String) : Way

    /** Those rights broke off: nothing is changed here until „Als Administrator“ starts anew. */
    data class Lost(val name: String) : Way
}

data class Started(val dir: String, val home: String, val write: Boolean, val account: String?, val sudo: Boolean)

/**
 * An entry of the bin; [at] in milliseconds. [whose]: as administrator in the folder of an account there are two bins, this
 * says which one it lies in (GateControl from #761 on; null: there is only one).
 */
data class BinItem(val id: String, val name: String, val from: String?, val at: Long?, val type: String, val size: Long?, val whose: String? = null) {
    val entry: FEntry get() = FEntry(id, name, type, size)
}

/** What lies in the bin; [unread]: why that of the account cannot be read just now. */
data class BinList(val items: List<BinItem>, val unread: String?)

/** Does what is deleted go into a bin? [whose]: into that of this account. [forever]: may it be deleted for good here? null: an older server does not say. */
data class HasBin(val bin: Boolean, val whose: String?, val forever: Boolean?)

data class Rights(val type: String, val mode: Int, val owner: String, val group: String, val mine: Boolean)

/** What a change did: [failed] id → code. [rest]: not begun, [error]: broken off on the way. */
data class Outcome(val done: List<String>, val failed: List<Pair<String, String>>, val rest: List<String>, val kept: List<String>, val error: String?)

data class PasteStep(
    val state: String,
    val at: Int,
    val of: Int,
    val files: Int,
    val bytes: Long,
    val all: Long,
    val asks: String?,
    val done: List<String>,
    val failed: List<Pair<String, String>>,
    val skipped: List<String>,
    val kept: List<String>,
    val tight: Int,
    val root: Int,
    val special: Int,
    val group: Int,
    /** Copies that belong to the account of the folder now. */
    val given: Int,
    val error: String?,
)

data class FindStep(val found: List<FEntry>, val seen: Long, val done: Boolean, val over: String?, val left: FindLeft)

data class FindLeft(val denied: Int = 0, val depth: Int = 0, val long: Int = 0, val madeUp: Int = 0, val hidden: Int = 0)

data class TextFile(
    val text: String,
    val latin1: Boolean,
    val stamp: String,
    val mtime: Long?,
    val locked: Boolean,
    val rights: String?,
    val danger: String?,
    val gap: Boolean,
    val dir: String,
    val id: String,
)

data class ZipReady(val key: String, val name: String, val size: Long?, val left: Int, val links: List<Pair<String, String>>)
data class ZipAsk(val name: String, val to: String, val id: String)

data class Begun(val upload: String, val part: Int, val name: String?)
data class Finished(val id: String?, val stamp: String?, val rights: String?, val tight: Boolean, val root: Int, val special: Int, val group: Int = 0)

/**
 * The answers of the file area. What comes from the server is checked: ids are base64url, numbers are numbers, texts have
 * a length; an entry that is wrong is left out, an answer without its main part is a fault.
 */
object FilesJson {
    val REF = Regex("^[A-Za-z0-9_-]{43}$")
    val KEY = Regex("^[0-9a-f]{24}$")
    private const val MAX_NAME = 1024

    fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    fun JsonObject.bool(k: String): Boolean? = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
    fun JsonObject.obj(k: String): JsonObject? = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
    fun JsonObject.arr(k: String): JsonArray? = get(k)?.takeIf { it.isJsonArray }?.asJsonArray
    fun JsonObject.long(k: String): Long? =
        get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() && it >= 0 && it < 9.0e15 }?.toLong()
    fun JsonObject.int(k: String): Int = long(k)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
    private fun JsonObject.id(k: String): String? = str(k)?.takeIf { FilesKit.isId(it) }
    private fun JsonObject.name(k: String): String? = str(k)?.take(MAX_NAME)?.takeIf { it.isNotEmpty() }
    private fun JsonArray?.objects(): Sequence<JsonObject> = this?.asSequence()?.mapNotNull { e -> e.takeIf { it.isJsonObject }?.asJsonObject } ?: emptySequence()
    private fun JsonObject.ids(k: String): List<String> = arr(k)?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }.orEmpty()
    private fun JsonObject.failed(): List<Pair<String, String>> = arr("failed").objects().mapNotNull { o -> o.str("id")?.let { it to (o.str("code") ?: "failed") } }.toList()

    /** `files` of a device or a ticket: `{ mode, sudo }`; anything else is none. */
    fun offer(o: JsonObject?): FilesOffer? = when (o?.str("mode")) {
        "control" -> FilesOffer(true, o.bool("sudo") == true)
        "view" -> FilesOffer(false, false)
        else -> null
    }

    /** `POST devices/<id>/files` → the ref; only a ticket of the file area. */
    fun ticket(body: JsonObject): String? {
        val s = body.obj("session") ?: return null
        if (s.str("engine") != "files" || offer(s.obj("files")) == null) return null
        return s.str("ref")?.takeIf { REF.matches(it) }
    }

    private val TYPES = setOf("file", "dir", "link", "other")

    fun entry(o: JsonObject): FEntry? {
        val id = o.id("id") ?: return null
        val link = o.obj("link")
        return FEntry(
            id = id, name = o.name("name") ?: return null, type = o.str("type")?.takeIf { it in TYPES } ?: "other", size = o.long("size"), mtime = o.long("mtime"),
            hidden = o.bool("hidden") == true, link = link?.let { FLink(it.name("target"), it.str("type")?.takeIf { t -> t in TYPES }) },
            links = o.int("links").coerceAtLeast(1), owner = o.str("owner")?.take(100), dir = o.id("dir"), where = o.name("where"),
        )
    }

    fun started(b: JsonObject): Started? {
        val dir = b.id("dir") ?: return null
        return Started(dir, b.id("home") ?: dir, b.bool("write") == true, b.str("account")?.take(100)?.takeIf { it.isNotBlank() }, b.bool("sudo") == true)
    }

    fun listing(b: JsonObject): Listing? {
        val dir = b.id("dir") ?: return null
        val crumbs = b.arr("crumbs").objects().mapNotNull { o -> o.id("dir")?.let { d -> o.name("name")?.let { Crumb(d, it) } } }.toList()
        val entries = b.arr("entries") ?: return null
        return Listing(
            dir, crumbs.ifEmpty { listOf(Crumb(dir, "/")) }, entries.objects().mapNotNull(::entry).distinctBy { it.id }.toList(), b.bool("more") == true,
            b.long("free"), b.str("owner")?.take(100), b.bool("ask") == true,
            way(b),
        )
    }

    private fun way(b: JsonObject): Way? {
        // nothing that turns the direction of the sentence around it
        val name = b.str("as")?.take(100)?.let { FilesKit.plainName(it) }?.trim()?.takeIf { it.isNotBlank() }
        return when (b.str("way")) {
            "move" -> Way.Move
            "account" -> name?.let { Way.Account(it) }
            "lost" -> name?.let { Way.Lost(it) }
            else -> null
        }
    }

    fun hasBin(b: JsonObject): HasBin = HasBin(b.bool("bin") == true, b.str("whose")?.take(100)?.takeIf { it.isNotBlank() }, b.bool("forever"))

    fun binList(b: JsonObject): BinList? = bin(b)?.let { BinList(it, b.str("unread")?.take(40)) }

    private fun bin(b: JsonObject): List<BinItem>? = b.arr("items")?.objects()?.mapNotNull { o ->
        val id = o.str("id")?.takeIf { it.length in 1..24_000 } ?: return@mapNotNull null
        BinItem(id, o.name("name") ?: return@mapNotNull null, o.name("from"), o.long("at"), o.str("type")?.takeIf { it in TYPES } ?: "other", o.long("size"), o.str("whose")?.take(100)?.takeIf { it.isNotBlank() })
    }?.distinctBy { it.id }?.toList()

    fun rights(b: JsonObject): Rights? {
        val mode = b.long("mode")?.takeIf { it <= 4095 } ?: return null
        return Rights(b.str("type") ?: "file", mode.toInt(), b.str("owner")?.take(100) ?: "?", b.str("group")?.take(100) ?: "?", b.bool("mine") == true)
    }

    fun outcome(b: JsonObject): Outcome = Outcome(b.ids("done"), b.failed(), b.ids("rest"), b.ids("kept"), b.str("error"))

    fun paste(b: JsonObject): PasteStep? = PasteStep(
        state = b.str("state") ?: return null, at = b.int("at"), of = b.int("of"), files = b.int("files"), bytes = b.long("bytes") ?: 0, all = b.long("all") ?: 0,
        asks = b.obj("asks")?.str("id"), done = b.ids("done"), failed = b.failed(), skipped = b.ids("skipped"), kept = b.ids("kept"),
        tight = b.int("tight"), root = b.int("root"), special = b.int("special"), group = b.int("group"), given = b.int("given"), error = b.str("error"),
    )

    fun find(b: JsonObject): FindStep {
        val l = b.obj("left")
        return FindStep(
            b.arr("found").objects().mapNotNull(::entry).filter { it.dir != null }.toList(), b.long("seen") ?: 0, b.bool("done") == true, b.str("over"),
            FindLeft(l?.int("denied") ?: 0, l?.int("depth") ?: 0, l?.int("long") ?: 0, l?.int("made_up") ?: 0, l?.int("hidden") ?: 0),
        )
    }

    fun text(b: JsonObject): TextFile? = TextFile(
        text = b.str("text") ?: return null, latin1 = b.bool("latin1") == true, stamp = b.str("stamp") ?: return null, mtime = b.long("mtime"), locked = b.bool("locked") == true,
        rights = b.str("rights"), danger = b.str("danger"), gap = b.bool("gap") == true, dir = b.id("dir") ?: return null, id = b.id("id") ?: return null,
    )

    fun begun(b: JsonObject): Begun? {
        val key = b.str("upload")?.takeIf { KEY.matches(it) } ?: return null
        return Begun(key, (b.long("part") ?: MAX_PART).coerceIn(1, MAX_PART).toInt(), b.name("name"))
    }

    fun finished(b: JsonObject): Finished = Finished(b.id("id"), b.str("stamp"), b.str("rights"), b.bool("tight") == true, b.int("root"), b.int("special"), b.int("group"))

    fun zipAsk(b: JsonObject): ZipAsk? = b.obj("ask")?.let { a -> ZipAsk(a.name("name") ?: "", a.name("to") ?: "", a.str("id") ?: return null) }

    fun zip(b: JsonObject): ZipReady? = ZipReady(
        b.str("download")?.takeIf { KEY.matches(it) } ?: return null, b.name("name") ?: "dateien.zip", b.long("size"), b.int("left"),
        b.arr("links").objects().mapNotNull { o -> o.name("name")?.let { it to (o.name("to") ?: "?") } }.toList(),
    )

    fun key(b: JsonObject, k: String): String? = b.str(k)?.takeIf { KEY.matches(it) }

    private const val MAX_PART = 8L * 1024 * 1024
}
