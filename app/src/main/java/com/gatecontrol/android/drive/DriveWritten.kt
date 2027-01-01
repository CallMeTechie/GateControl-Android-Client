package com.gatecontrol.android.drive

import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.data.SignIn
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import timber.log.Timber
import java.io.File
import java.util.UUID

/**
 * Files written in the app or through the Files app (a scan, a "save as") that exist nowhere else until Drive has them:
 * kept here — not in the cache — until they are up, so neither a broken connection nor the end of the app loses one.
 * One `<id>.bin` with its `<id>.json`; only both together count. It does not grow without end: what is up goes at once, what
 * Drive refused after [REFUSED_DAYS] ([tidy]), and with [MAX_BYTES] waiting other apps can save nothing more ([room]).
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
        /** The server stumbled over it: it rests ([rest]) also after a new start of the app. */
        val stumbled: Boolean = false,
        /** Without an [owner]: a hash of the token then, if that could be read; tells later whose it is. */
        val token: String = "",
        /** The how manieth upload id it goes up under, and how often and since when the server is stuck with the present one. */
        val round: Int = 0,
        val stuckTries: Int = 0,
        val stuckSince: Long = 0,
    ) {
        /** Is it the sign-in [now]'s? Without an [owner] only the token proves it; otherwise the person is asked. */
        fun whose(now: SignIn): Whose = whose(owner, token, now)
    }

    enum class Whose { MINE, OTHER, UNCLEAR }

    /** Why Drive did not take a file: since when it lies here for that, the last try. */
    data class Refusal(val sinceMs: Long, val code: String, val triedMs: Long)

    fun newId(): String = UUID.randomUUID().toString()

    fun file(id: String) = File(dir, "$id.bin")
    private fun json(id: String) = File(dir, "$id.json")

    /** Room for one more file another app saves (asked before it writes: afterwards it cannot be told any more). */
    fun room(): Boolean =
        dir.listFiles { f -> f.extension == "bin" && !File(dir, "${f.nameWithoutExtension}.refused").exists() }.orEmpty().sumOf { it.length() } < maxBytes

    /** Takes [from] over; null when it could not be kept: then it is still where it was. */
    fun take(from: File, e: Entry): File? {
        val to = file(e.id)
        val note = File(dir, "${e.id}.tmp")
        return runCatching {
            dir.mkdirs()
            note.writeText(text(e))
            if (!from.renameTo(to)) {
                // never half a file under its final name
                val part = from.copyTo(File(dir, "${e.id}.part"), overwrite = true)
                check(part.renameTo(to))
            }
            // it only counts with its note ([tidy] may have taken the last step already)
            check(note.renameTo(json(e.id)) || json(e.id).isFile)
            from.delete()
            to
        }.onFailure {
            Timber.w("Drive: a written file could not be kept (%s)", it.javaClass.simpleName)
            note.delete()
            File(dir, "${e.id}.part").delete()
            if (from.exists()) to.delete() else to.renameTo(from)
        }.getOrNull()
    }

    /** What is known of a file that is here changes ([f]). */
    fun update(id: String, f: (Entry) -> Entry) {
        runCatching { read(json(id))?.let { write(f(it)) } }.onFailure { Timber.w("Drive: a written file's note was not changed (%s)", it.javaClass.simpleName) }
    }

    private fun write(e: Entry) {
        val tmp = File(dir, "${e.id}.tmp")
        tmp.writeText(text(e))
        check(tmp.renameTo(json(e.id)))
    }

    private fun text(e: Entry): String = JsonObject().apply {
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
        addProperty("stumbled", e.stumbled)
        addProperty("token", e.token)
        addProperty("round", e.round)
        addProperty("stuckTries", e.stuckTries)
        addProperty("stuckSince", e.stuckSince)
    }.toString()

    /** Drive does not take it ([code]): from the first time its days are counted. True: that is new. */
    fun refused(id: String, code: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val before = refusal(id)
        runCatching {
            // never half written: with the phone full the old one stays
            val tmp = File(dir, "$id.rtmp")
            tmp.writeText("${before?.sinceMs ?: nowMs} $nowMs $code")
            check(tmp.renameTo(File(dir, "$id.refused")))
        }.onFailure { Timber.w("Drive: a refusal was not noted (%s)", it.javaClass.simpleName) }
        return before?.code != code
    }

    /** Null: not refused. One that cannot be read counts from when it was written. */
    fun refusal(id: String): Refusal? {
        val f = File(dir, "$id.refused")
        if (!f.exists()) return null
        return runCatching {
            val (since, tried, code) = f.readText().split(' ', limit = 3)
            Refusal(since.toLong(), code, tried.toLong())
        }.getOrElse { Refusal(f.lastModified(), "failed", 0) }
    }

    /** The pause while the server stumbles, also over a new start of the app: how often it did, until when (0, 0: none). */
    var rest: Pair<Int, Long> by Counter(REST)

    /** As [rest], while Drive does not answer at all. */
    var offline: Pair<Int, Long> by Counter(OFFLINE)

    /** Jobs in a row that achieved nothing ([DriveTransfers.work]). */
    var idle: Pair<Int, Long> by Counter(IDLE)

    private inner class Counter(private val name: String) {
        operator fun getValue(w: Any?, p: kotlin.reflect.KProperty<*>): Pair<Int, Long> =
            runCatching { File(dir, name).readText().split(' ').let { it[0].toInt() to it[1].toLong() } }.getOrNull() ?: (0 to 0L)

        operator fun setValue(w: Any?, p: kotlin.reflect.KProperty<*>, value: Pair<Int, Long>) {
            runCatching { if (value.first == 0) File(dir, name).delete() else { dir.mkdirs(); File(dir, name).writeText("${value.first} ${value.second}") } }
        }
    }

    /** Before the first use of a run: what was refused long ago and the remains of an interrupted [take] go. */
    fun tidy(nowMs: Long = System.currentTimeMillis()) {
        // the app ended in the middle of [take]: both are here, only the last step is missing
        dir.listFiles { f -> f.extension == "tmp" }.orEmpty().filter { file(it.nameWithoutExtension).isFile && !json(it.nameWithoutExtension).exists() }
            .forEach { it.renameTo(json(it.nameWithoutExtension)) }
        val files = dir.listFiles().orEmpty()
        files.filter { f -> f.extension == "refused" && refusal(f.nameWithoutExtension).let { it != null && nowMs - it.sinceMs > REFUSED_DAYS * DAY_MS } }.forEach { drop(it.nameWithoutExtension) }
        files.filter { it.extension != "json" && it.name !in COUNTERS && it.exists() && (!json(it.nameWithoutExtension).isFile || it.extension in PASSING) && nowMs - it.lastModified() > DAY_MS }.forEach { it.delete() }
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
            stumbled = e("stumbled")?.asBoolean == true, token = e("token")?.asString.orEmpty(),
            round = e("round")?.asInt ?: 0, stuckTries = e("stuckTries")?.asInt ?: 0, stuckSince = e("stuckSince")?.asLong ?: 0,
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
        private const val REST = "rest"
        private const val OFFLINE = "offline"
        private const val IDLE = "idle"
        private val COUNTERS = setOf(REST, OFFLINE, IDLE)
        /** On the way to their final name; old ones were left behind. */
        private val PASSING = setOf("tmp", "rtmp", "part")

        /** Nobody knows which account the file belongs to: only the person can say. */
        const val WHOSE = "whose"

        fun tokenKey(signIn: SignIn): String = signIn.header().takeIf { it.isNotEmpty() }?.let { LoginOwner.raw("token", it) }.orEmpty()

        fun whose(owner: String, token: String, now: SignIn): Whose = when {
            owner.isNotEmpty() -> if (owner == now.owner) Whose.MINE else Whose.OTHER
            token.isNotEmpty() && token == tokenKey(now) -> Whose.MINE
            else -> Whose.UNCLEAR
        }

        private const val DAY_MS = 24 * 3600_000L
    }
}
