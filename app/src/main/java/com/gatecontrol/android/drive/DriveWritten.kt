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
        }
        val tmp = File(dir, "${e.id}.tmp")
        tmp.writeText(o.toString())
        check(tmp.renameTo(json(e.id)))
        to
    }.onFailure { Timber.w("Drive: a written file could not be kept (%s)", it.javaClass.simpleName) }.getOrNull()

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

    /** What is still here, oldest first. */
    fun all(): List<Entry> = dir.listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.lastModified() }.mapNotNull { f ->
        val id = f.nameWithoutExtension
        if (!file(id).isFile) return@mapNotNull null.also { f.delete() }
        runCatching {
            val o = JsonParser.parseString(f.readText()).asJsonObject
            fun s(k: String) = o.get(k)?.takeIf { it.isJsonPrimitive }?.asString
            Entry(
                id, s("name")!!, s("mime"), o.get("folder").asLong, o.get("mtime").asLong, s("onExists")!!, s("text"),
                o.get("dropEmpty").asBoolean, o.get("scan").asBoolean, s("owner")!!,
            )
        }.getOrNull()
    }

    companion object {
        const val REFUSED_DAYS = 30L
        const val MAX_BYTES = 500L * 1024 * 1024
        private const val DAY_MS = 24 * 3600_000L
    }
}
