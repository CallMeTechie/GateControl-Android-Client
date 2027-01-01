package com.gatecontrol.android.drive

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import timber.log.Timber
import java.io.File
import java.util.UUID

/**
 * Files written in the app or through the Files app (a scan, a "save as") that exist nowhere else until Drive has them:
 * kept here — not in the cache — until they are up, so neither a broken connection nor the end of the app loses one.
 * One `<id>.bin` with its `<id>.json`; the JSON is written last and deleted first. It does not grow without end: what is up
 * goes at once, what Drive refused after [REFUSED_DAYS] ([tidy]), and beyond [MAX_BYTES] only scans are still taken.
 */
class DriveWritten(private val dir: File, private val maxBytes: Long = MAX_BYTES) {
    data class Entry(
        val id: String,
        val name: String,
        val mime: String?,
        val folderId: Long,
        val mtime: Long,
        val onExists: String,
        val text: String?,
        val dropEmpty: Boolean,
        val scan: Boolean,
        /** Key of the sign-in it was written under. */
        val owner: String,
        /** A change of a file of Drive: its node and the revision it was opened at ([DriveTransfers]: never over a newer one). */
        val nodeId: Long? = null,
        val baseRev: Int? = null,
        /** The last request went out and its answer never came: it may be in Drive already. */
        val sent: Boolean = false,
    )

    fun newId(): String = UUID.randomUUID().toString()

    fun file(id: String) = File(dir, "$id.bin")
    private fun json(id: String) = File(dir, "$id.json")

    /** Takes [from] over; null when it could not be kept (it stays where it is). */
    fun take(from: File, e: Entry): File? = runCatching {
        dir.mkdirs()
        // the original of a file another app saves is there; a scan is nowhere else
        if (!e.scan && from.length() + dir.listFiles().orEmpty().sumOf { it.length() } > maxBytes) return null
        val to = file(e.id)
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
        write(e)
        to
    }.onFailure { Timber.w("Drive: a written file could not be kept (%s)", it.javaClass.simpleName) }.getOrNull()

    /** What is known of a file that is here changes ([f]). */
    fun update(id: String, f: (Entry) -> Entry) {
        runCatching { read(json(id))?.let { write(f(it)) } }.onFailure { Timber.w("Drive: a written file's note was not changed (%s)", it.javaClass.simpleName) }
    }

    private fun write(e: Entry) {
        val o = JsonObject().apply {
            addProperty("name", e.name)
            addProperty("mime", e.mime)
            addProperty("folder", e.folderId)
            addProperty("mtime", e.mtime)
            addProperty("onExists", e.onExists)
            addProperty("text", e.text)
            addProperty("dropEmpty", e.dropEmpty)
            addProperty("scan", e.scan)
            addProperty("owner", e.owner)
            addProperty("node", e.nodeId)
            addProperty("baseRev", e.baseRev)
            addProperty("sent", e.sent)
        }
        val tmp = File(dir, "${e.id}.tmp")
        tmp.writeText(o.toString())
        check(tmp.renameTo(json(e.id)))
    }

    /** Drive does not take it: from now on its days are counted. */
    fun refused(id: String) {
        runCatching { File(dir, "$id.refused").createNewFile() }
    }

    /** Before the first use of a run: what was refused long ago and the remains of an interrupted [take] go. */
    fun tidy(nowMs: Long = System.currentTimeMillis()) {
        val files = dir.listFiles().orEmpty()
        files.filter { it.extension == "refused" && nowMs - it.lastModified() > REFUSED_DAYS * DAY_MS }.forEach { drop(it.nameWithoutExtension) }
        files.filter { it.extension != "json" && it.exists() && !json(it.nameWithoutExtension).isFile && nowMs - it.lastModified() > DAY_MS }.forEach { it.delete() }
    }

    fun drop(id: String) {
        json(id).delete()
        File(dir, "$id.refused").delete()
        file(id).delete()
    }

    /** What is still here, in the order it was written. */
    fun all(): List<Entry> = dir.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { f ->
        if (!file(f.nameWithoutExtension).isFile) return@mapNotNull null.also { f.delete() }
        read(f)
    }.sortedBy { it.mtime }

    private fun read(f: File): Entry? = runCatching {
        val o = JsonParser.parseString(f.readText()).asJsonObject
        fun e(k: String) = o.get(k)?.takeIf { it.isJsonPrimitive }
        Entry(
            f.nameWithoutExtension, e("name")!!.asString, e("mime")?.asString, o.get("folder").asLong, o.get("mtime").asLong, e("onExists")!!.asString,
            e("text")?.asString, o.get("dropEmpty").asBoolean, o.get("scan").asBoolean, e("owner")!!.asString,
            nodeId = e("node")?.asLong, baseRev = e("baseRev")?.asInt, sent = e("sent")?.asBoolean == true,
        )
    }.getOrNull()

    companion object {
        /** [name] as Drive numbers it when it is taken. */
        fun numbered(name: String, n: Int): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && name.length - dot <= 16) "${name.take(dot)} ($n)${name.drop(dot)}" else "$name ($n)"
        }

        const val REFUSED_DAYS = 30L
        const val MAX_BYTES = 500L * 1024 * 1024
        private const val DAY_MS = 24 * 3600_000L
    }
}
