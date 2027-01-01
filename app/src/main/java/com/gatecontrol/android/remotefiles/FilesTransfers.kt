package com.gatecontrol.android.remotefiles

import com.gatecontrol.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Uploads in parts that go on after a broken line, downloads that only count when every byte came, and the rows of both
 * (with copying and moving). One upload and one download at a time: GateControl allows two transfers per person. They
 * keep the folder and the role they began with and go on when the page closes ([FilesService] keeps the app alive).
 */
class FilesTransfers(private val core: FilesCore, private val store: FilesStore, private val refresh: suspend () -> Unit) {

    private inner class Row(val kind: TransferUi.Kind, var name: String, val w: Where) {
        val id = next.incrementAndGet()
        var state = TransferUi.State.WAIT
        var size: Long? = null
        var note: Words? = null
        var why: String? = null
        var saved: String? = null
        @Volatile var done = 0L
        var began = 0L
        var from = 0L
        var job: Job? = null
        // uploads
        var item: UpItem? = null
        var owner: String? = null
        var made: MutableMap<String, String> = mutableMapOf()
        // downloads
        var entry: FEntry? = null
        var zip: List<FEntry>? = null

        val active get() = state == TransferUi.State.WAIT || state == TransferUi.State.RUN

        fun ui(): TransferUi {
            val s = size
            val secs = if (state == TransferUi.State.RUN && s != null && note == null) (System.currentTimeMillis() - began) / 1000.0 else 0.0
            val here = done - from
            val left = if (secs > 2 && here > 0 && s != null) ((s - done) / (here / secs)).toLong().coerceIn(0, 360_000).toInt() else null
            return TransferUi(id, kind, name, state, if (state == TransferUi.State.DONE) s ?: done else done, s, if (state == TransferUi.State.FAILED) why?.let { core.why(it, w.root) } else note, left, w.root, saved)
        }
    }

    /** Copying or moving as a row; the work is in [FilesSession]. */
    inner class Pasting internal constructor(private val row: TransferUiRow) {
        var stopped = false
            private set
        var onStop: () -> Unit = {}
        internal fun stop() {
            stopped = true
            onStop()
            end()
        }

        fun progress(r: PasteStep, before: Int, n: Int) {
            // bytes say more than entries when there are any
            val part = if (r.all > 0) r.bytes.toDouble() / r.all else 0.0
            val all = (before + minOf(r.at + (if (r.at < r.of) part else 0.0), r.of.toDouble())) / n.coerceAtLeast(1)
            row.share = (if (n == 1) part else all).coerceIn(0.0, 1.0)
            row.note = when {
                r.all > 0 -> p(FilesKit.size(r.bytes, core.locale()) + " / " + FilesKit.size(r.all, core.locale()))
                r.files > 0 -> n(R.plurals.files_files_n, r.files)
                else -> null
            }
            show()
        }

        fun end() {
            pastes.remove(row)
            show()
        }
    }

    internal class TransferUiRow(val id: Long, val name: Words, val move: Boolean, val root: Boolean) {
        var share = 0.0
        var note: Words? = null
        lateinit var pasting: Pasting
    }

    private val rows = mutableListOf<Row>()
    private val pastes = mutableListOf<TransferUiRow>()
    private var uploader: Job? = null
    private var downloader: Job? = null
    private var ticker: Job? = null
    private var always: String? = null
    private var stayRoot = 0
    private var lostSpecial = 0
    private var lostGroup = 0

    /** Names of copies and moves are texts of the app, resolved where they are shown. */
    val pasteNames: Map<Long, Words> get() = pastes.associate { it.id to it.name }

    val rootActive: Boolean get() = rows.any { it.w.root && it.active }
    val active: Boolean get() = rows.any { it.active } || pastes.isNotEmpty()

    fun pasting(name: Words, move: Boolean, w: Where): Pasting {
        val r = TransferUiRow(next.incrementAndGet(), name, move, w.root)
        r.pasting = Pasting(r)
        pastes += r
        show()
        return r.pasting
    }

    private fun show() {
        val order = listOf(TransferUi.State.RUN, TransferUi.State.FAILED, TransferUi.State.WAIT, TransferUi.State.DONE, TransferUi.State.STOPPED)
        val list = pastes.map {
            TransferUi(it.id, if (it.move) TransferUi.Kind.MOVE else TransferUi.Kind.COPY, "", TransferUi.State.RUN, (it.share * 1000).toLong(), 1000, it.note, null, it.root)
        } + rows.map { it.ui() }.sortedBy { order.indexOf(it.state) }
        core.set { copy(transfers = list) }
        if (rows.any { it.state == TransferUi.State.RUN }) {
            if (ticker?.isActive != true) ticker = core.scope.launch {
                while (rows.any { it.state == TransferUi.State.RUN }) {
                    delay(400)
                    show()
                }
            }
        }
    }

    // ─── Uploads ───

    /** [w]: where and as whom, from the moment the person chose the files. */
    suspend fun add(items: List<UpItem>, w: Where) {
        if (items.isEmpty() || !core.now.write || w.dir == null || core.now.over) return
        var owner = if (w.root) "folder" else null
        if (w.root && core.now.ask && core.shows(w)) owner = whose(items.size, false) ?: return
        val made = mutableMapOf<String, String>()
        items.forEach { i ->
            rows += Row(TransferUi.Kind.UP, (i.folders + listOfNotNull(i.file?.name)).joinToString("/"), w).apply {
                item = i
                this.owner = owner
                this.made = made
            }
        }
        show()
        if (uploader?.isActive != true) uploader = core.scope.launch { uploads() }
    }

    /** As administrator into a folder of somebody else → folder | root | account; null: cancelled. */
    suspend fun whose(n: Int, made: Boolean): String? {
        val s = core.now
        return core.ask(FilesAsk.Whose(n, made, s.folderName, s.owner.orEmpty(), s.account?.takeIf { it != s.owner }))
    }

    private suspend fun uploads() {
        var good = 0
        var bad = 0
        while (true) {
            val r = rows.firstOrNull { it.kind == TransferUi.Kind.UP && it.state == TransferUi.State.WAIT } ?: break
            run(r) { upload(r) }
            if (r.state == TransferUi.State.DONE) good++
            if (r.state == TransferUi.State.FAILED) bad++
        }
        always = null
        if (good + bad > 0) core.say(j(if (good > 0) n(R.plurals.files_up_ready, good) else null, if (bad > 0) n(R.plurals.files_up_bad, bad) else null))
        if (good > 0 && core.now.bin == null && core.now.fault == null && !core.now.over) refresh()
        val notes = core.notes(stayRoot, lostSpecial, lostGroup)
        stayRoot = 0
        lostSpecial = 0
        lostGroup = 0
        if (notes.isNotEmpty()) core.go { core.tell(t(R.string.files_upload), *notes.toTypedArray()) }
    }

    /** One row from its begin to its end, whatever happens; stopping it only ends this one. */
    private suspend fun run(r: Row, work: suspend () -> Unit) {
        r.state = TransferUi.State.RUN
        r.began = System.currentTimeMillis()
        val job = core.scope.launch {
            try {
                work()
                if (r.state == TransferUi.State.RUN) r.state = TransferUi.State.DONE
            } catch (e: CancellationException) {
                if (r.state == TransferUi.State.RUN) r.state = TransferUi.State.STOPPED
                throw e
            } catch (e: FilesFault) {
                if (r.state != TransferUi.State.STOPPED) {
                    r.state = TransferUi.State.FAILED
                    r.why = e.code
                }
            }
        }
        r.job = job
        show()
        try {
            job.join()
        } finally {
            job.cancel()
        }
        r.note = null
        r.job = null
        show()
    }

    /** Again and again while the line is bad, a few minutes long (contract §6). */
    private suspend fun <T> patient(r: Row, block: suspend () -> T): T {
        var tries = 0
        while (true) {
            try {
                return block().also { r.note = null }
            } catch (e: FilesFault) {
                val ms = if (FilesKit.again(e.code)) FilesKit.backoff(tries++) else null
                if (ms == null) throw e
                r.note = t(R.string.files_up_again)
                show()
                delay(ms)
            }
        }
    }

    /** The folder a file goes to: the one that was open, in it the folders of the upload. */
    private suspend fun folderOf(r: Row, i: UpItem): String {
        if (i.folders.isEmpty()) return r.w.dir!!
        if (i.folders.any { FilesKit.nameFault(it) != null }) throw FilesFault("phone_name")
        val key = i.folders.joinToString("/")
        return r.made[key] ?: patient(r) {
            val b = core.act(r.w, "folders", "names" to i.folders, "owner" to r.owner)
            count(FilesJson.finished(b))
            with(FilesJson) { b.str("dir") }?.takeIf { FilesKit.isId(it) } ?: throw FilesFault("other")
        }.also { r.made[key] = it }
    }

    private fun count(f: Finished) {
        stayRoot += f.root
        lostSpecial += f.special
        lostGroup += f.group
    }

    private suspend fun upload(r: Row) {
        val i = r.item ?: return
        val w = r.w.copy(dir = folderOf(r, i))
        val file = i.file ?: return // an empty folder
        if (FilesKit.nameFault(file.name) != null) throw FilesFault("phone_name")
        val size = phone("phone_read") { file.size() }
        if (size > UriSource.MAX_FILE) throw FilesFault("too_large")
        r.size = size
        PartReader(file, size).use { from ->
            var taken = "ask"
            var again = true
            while (true) {
                val b = begin(r, w, file.name, size, taken)
                if (b == null) {
                    r.state = TransferUi.State.STOPPED // skipped
                    return
                }
                taken = b.second
                val u = b.first
                try {
                    send(r, w, u, from, size)
                    phone("phone_read", close = from::close) { from.checkEnd() }
                    count(finish(r, w, u, from, size))
                    return
                } catch (e: FilesFault) {
                    takeAway(r.w, u)
                    // it is gone from the server (the area began anew): once more from the start
                    if (e.code != "not_found" || !again) throw e
                    again = false
                    r.done = 0
                } catch (e: CancellationException) {
                    takeAway(r.w, u)
                    throw e
                }
            }
        }
    }

    /** → the upload and what to do with a taken name; null: skipped. */
    private suspend fun begin(r: Row, w: Where, name: String, size: Long, taken: String): Pair<Begun, String>? {
        try {
            val b = patient(r) { core.act(w, "upload", "name" to name, "size" to size, "taken" to taken, "owner" to r.owner) }
            return (FilesJson.begun(b) ?: throw FilesFault("other")) to taken
        } catch (e: FilesFault) {
            if (e.code != "exists" || taken != "ask") throw e
        }
        val how = always ?: run {
            val many = rows.any { it.kind == TransferUi.Kind.UP && it.state == TransferUi.State.WAIT }
            val v = core.ask<TakenAnswer>(FilesAsk.Taken(name, many), keeps = true) ?: TakenAnswer("skip", false)
            if (v.all) always = v.taken
            v.taken
        }
        return if (how == "skip") null else begin(r, w, name, size, how)
    }

    private suspend fun send(r: Row, w: Where, u: Begun, from: PartReader, size: Long, start: Long = 0) {
        var at = start
        var tries = 0
        var part = FilesKit.nextPart(null, 0, u.part)
        var jumps = 0
        while (at < size) {
            val began = System.currentTimeMillis()
            try {
                val n = phone("phone_read", close = from::close) { from.load(at, part) }
                val base = at
                val to = core.ticket().put(u.upload, at, w.root, from.buffer, from.offset(at), n) { sent -> r.done = base + sent }
                // the server says how far it is; anything else would never come to an end
                if (to <= at || to > size) throw FilesFault("other")
                at = to
                r.done = at
                tries = 0
                r.note = null
                part = FilesKit.nextPart(part, System.currentTimeMillis() - began, u.part)
            } catch (e: FilesFault) {
                core.lost(e.code, w)
                part = FilesKit.nextPart(part, null, u.part)
                // the server knows better where the upload stands (an answer that was lost)
                if (e.code == "offset" && e.at != null && e.at != at && e.at <= size && jumps++ < 100) {
                    at = e.at
                    r.done = at
                    continue
                }
                val ms = if (FilesKit.again(e.code)) FilesKit.backoff(tries++) else null
                if (ms == null) throw e
                r.done = at
                r.note = t(R.string.files_up_again)
                show()
                delay(ms)
                r.from = at
                r.began = System.currentTimeMillis()
            }
        }
    }

    private suspend fun finish(r: Row, w: Where, u: Begun, from: PartReader, size: Long): Finished {
        var tries = 0
        var back = 0
        while (true) {
            try {
                return FilesJson.finished(core.act(w, "upload_finish", "upload" to u.upload))
            } catch (e: FilesFault) {
                if (e.code == "offset" && e.at != null && e.at < size && back++ < 5) {
                    send(r, w, u, from, size, e.at)
                    continue
                }
                // the answer to the first try was lost: most likely it went through. Look, never send it all again blindly
                if (e.code == "not_found" && tries > 0) {
                    val l = FilesJson.listing(patient(r) { core.act(w, "list") })
                    if (l != null && l.entries.any { it.name == (u.name ?: r.item?.file?.name) && it.size == size }) return Finished(null, null, null, false, 0, 0)
                    throw FilesFault("other")
                }
                val ms = if (FilesKit.again(e.code)) FilesKit.backoff(tries++) else null
                if (ms == null) throw e
                r.note = t(R.string.files_up_again)
                show()
                delay(ms)
            }
        }
    }

    /** Its part goes from the device. No reception just now: again, a few minutes long; then the server does it. */
    fun takeAway(w: Where, u: Begun) {
        core.scope.launch {
            var tries = 0
            while (!core.now.over) {
                try {
                    core.act(w.copy(dir = null), "upload_cancel", "upload" to u.upload)
                    return@launch
                } catch (e: FilesFault) {
                    if (!FilesKit.again(e.code) || tries >= 12) return@launch
                    delay(FilesKit.backoff(tries++) ?: return@launch)
                }
            }
        }
    }

    private suspend fun <T> phone(code: String, close: () -> Unit = {}, block: () -> T): T = onPhone(code, STALL_MS, close, foreign = code == "phone_read", block)

    /** All of [bytes] at once: a text is small. Broken off: again a few times. */
    suspend fun sendText(w: Where, u: Begun, bytes: ByteArray) {
        var at = 0L
        var tries = 0
        while (at < bytes.size) {
            try {
                val to = core.ticket().put(u.upload, at, w.root, bytes, at.toInt(), bytes.size - at.toInt()) {}
                if (to <= at || to > bytes.size) throw FilesFault("other")
                at = to
            } catch (e: FilesFault) {
                core.lost(e.code, w)
                if (e.code == "offset" && e.at != null && e.at != at && e.at <= bytes.size && tries < 6) {
                    tries++
                    at = e.at
                    continue
                }
                if (!FilesKit.again(e.code) || tries >= 3) throw e
                delay(FilesKit.backoff(tries++) ?: throw e)
            }
        }
    }

    // ─── Downloads ───

    fun download(e: FEntry) = download(listOf(e))

    /** One file as it is, a folder or several entries as one ZIP. */
    fun download(list: List<FEntry>) {
        val e = list.firstOrNull() ?: return
        if (core.now.over) return
        val one = list.size == 1 && e.isFile
        rows += Row(TransferUi.Kind.DOWN, if (list.size == 1) e.name else core.now.folderName.takeIf { it != "/" } ?: "dateien", core.hereOf(e)).apply {
            entry = e
            zip = if (one) null else list
            size = if (one && e.type == "file") e.size else null
        }
        show()
        if (downloader?.isActive != true) downloader = core.scope.launch { downloads() }
    }

    private suspend fun downloads() {
        var good = 0
        var bad = 0
        while (true) {
            val r = rows.firstOrNull { it.kind == TransferUi.Kind.DOWN && it.state == TransferUi.State.WAIT } ?: break
            run(r) { download(r) }
            if (r.state == TransferUi.State.DONE) good++
            if (r.state == TransferUi.State.FAILED) bad++
        }
        if (good + bad > 0) {
            core.say(
                j(
                    if (good > 0) n(R.plurals.files_down_ready, good) else null, if (good > 0) t(R.string.files_down_where) else null,
                    if (bad > 0) n(R.plurals.files_down_bad, bad) else null,
                ),
            )
        }
    }

    private suspend fun download(r: Row) {
        // before anything is asked for: a file that does not fit is not begun
        r.entry?.takeIf { r.zip == null && it.type == "file" }?.size?.let { if (it > phone("phone_write") { store.room() }) throw FilesFault("phone_space") }
        var tries = 0
        while (true) {
            try {
                // a number is good once: every try gets its own
                val key = prepare(r) ?: run {
                    r.state = TransferUi.State.STOPPED
                    return
                }
                return fetch(r, key)
            } catch (e: FilesFault) {
                core.lost(e.code, r.w)
                if (!FilesKit.again(e.code) && e.code != "short") throw e
                // nothing came yet: as patient as an upload. A long one is not begun anew all night
                if (r.done > 0 && tries >= DOWN_TRIES) throw e
                r.note = t(R.string.files_down_again)
                r.done = 0
                show()
                delay(FilesKit.backoff(tries++) ?: throw e)
            }
        }
    }

    /** → the number to fetch; null: the person said no. */
    private suspend fun prepare(r: Row): String? {
        val list = r.zip
        if (list == null) return FilesJson.key(core.act(r.w, "download", "id" to r.entry!!.id), "download") ?: throw FilesFault("other")
        r.note = t(R.string.files_zip_looks)
        show()
        var to: String? = null
        while (true) {
            val b = core.act(r.w, "zip", "ids" to list.map { it.id }, "seen" to list.map { it.type }, "to" to to, "lang" to if (core.locale().language == "de") "de" else "en")
            val ask = FilesJson.zipAsk(b)
            if (ask != null) {
                val yes = core.ask<String>(
                    FilesAsk.Choice(
                        t(R.string.files_zip_link_title), listOf(t(R.string.files_zip_link_to, ask.name), p(ask.to)),
                        listOf(FilesAsk.Action("yes", t(R.string.files_download_zip), primary = true)),
                    ),
                )
                if (yes != "yes") return null
                to = ask.id
                continue
            }
            val z = FilesJson.zip(b) ?: throw FilesFault("other")
            r.name = z.name
            tellZip(z, list.size)
            return z.key
        }
    }

    private fun tellZip(z: ZipReady, n: Int) {
        val says = mutableListOf<Words>()
        if (z.left > 0) says += n(R.plurals.files_zip_left, z.left)
        // among several nobody would notice that one of them leads elsewhere
        if (z.links.isNotEmpty() && n > 1) {
            says += n(R.plurals.files_zip_links, z.links.size)
            says += z.links.take(5).map { p(it.first + " → " + it.second) }
            if (z.links.size > 5) says += n(R.plurals.files_and_more, z.links.size - 5)
        }
        if (says.isNotEmpty()) core.go { core.tell(p(z.name), *says.toTypedArray()) }
    }

    private suspend fun fetch(r: Row, key: String) {
        // how much may come when nobody says how much it is
        val room = phone("phone_write") { store.room() }
        val limit = minOf(room, DOWN_MAX)
        val file = phone("phone_write") { store.create(r.name) } ?: throw FilesFault("phone_write")
        var ok = false
        try {
            r.note = null
            r.began = System.currentTimeMillis()
            r.from = 0
            r.done = 0
            show()
            val out = phone("phone_write") { file.open() }
            var size: Long? = r.size
            try {
                r.size = null
                core.ticket().download(
                    key, r.w.root, limit,
                    sink = { b, n ->
                        try {
                            out.write(b, 0, n)
                        } catch (e: IOException) {
                            throw FilesFault(if (e.message?.contains("ENOSPC") == true || e.cause?.message?.contains("ENOSPC") == true) "phone_space" else "phone_write")
                        }
                    },
                    onSize = {
                        size = it
                        r.size = it
                    },
                    onGot = { r.done = it },
                )
                phone("phone_space") { out.close() }
            } catch (e: FilesFault) {
                throw if (e.code == "too_large" && limit == room) FilesFault("phone_space") else e
            } finally {
                runCatching { out.close() }
            }
            if (!phone("phone_write") { file.publish() }) throw FilesFault("phone_write")
            ok = true
            r.size = size ?: r.done
            r.saved = file.uri
            val name = phone("phone_write") { file.name }
            r.name = if (name == r.name) r.name else name
        } finally {
            // broken off, refused or stopped: nothing half stays on the phone
            if (!ok) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file.discard() }
        }
    }

    // ─── Ending ───

    fun stop(id: Long) {
        rows.firstOrNull { it.id == id }?.let(::stop)
        pastes.firstOrNull { it.id == id }?.pasting?.stop()
        show()
    }

    private fun stop(r: Row) {
        if (!r.active) return
        r.state = TransferUi.State.STOPPED
        r.job?.cancel()
    }

    fun stopAll() {
        rows.toList().forEach(::stop)
        pastes.toList().forEach { it.pasting.stop() }
        show()
    }

    /** What was begun as administrator ends with it; nothing of it goes on as the account. */
    fun endRoot(why: String? = null) {
        rows.filter { it.w.root && it.active }.forEach {
            stop(it)
            if (why != null) {
                it.state = TransferUi.State.FAILED
                it.why = why
            }
        }
        pastes.filter { it.root }.toList().forEach { it.pasting.stop() }
        show()
    }

    /** Finished rows go from the list. */
    fun clear() {
        rows.removeAll { !it.active }
        show()
    }

    companion object {
        private val next = AtomicLong()
        private const val DOWN_TRIES = 3
        /** So long one part of a file may take to come out of the phone; the server waits no longer either. */
        private const val STALL_MS = 5 * 60_000L
        /** What a file or ZIP of unknown size may have at most: no source is endless (`/proc`). */
        private const val DOWN_MAX = 40L * 1024 * 1024 * 1024
    }
}

/**
 * The bytes of a file of the phone, part by part. A part stays in memory until the next one: sent again it is the same,
 * and the other app is not asked twice. Going back further opens the file anew.
 */
internal class PartReader(private val file: FilesSource, private val size: Long) : AutoCloseable {
    var buffer = ByteArray(0)
        private set
    private var from = 0L
    private var count = 0
    @Volatile private var input: InputStream? = null
    @Volatile private var closed = false
    private var pos = 0L

    fun offset(at: Long): Int = (at - from).toInt()

    /** Makes the bytes from [at] on ready, at most [part] → how many. */
    fun load(at: Long, part: Int): Int {
        val want = minOf(part.toLong(), size - at).toInt()
        if (at >= from && at < from + count) return minOf(want, (from + count - at).toInt())
        if (input == null || pos > at) {
            input?.close()
            val opened = file.open()
            input = opened
            pos = 0
            // given up while the other app was still thinking
            if (closed) {
                opened.close()
                throw IOException("closed")
            }
        }
        val i = input!!
        while (pos < at) {
            val n = i.skip(at - pos)
            if (n > 0) {
                pos += n
            } else {
                if (i.read() < 0) throw FilesFault("phone_changed")
                pos++
            }
        }
        count = 0
        if (buffer.size < want) buffer = ByteArray(want)
        var n = 0
        while (n < want) {
            val got = i.read(buffer, n, want - n)
            if (got < 0) throw FilesFault("phone_changed") // shorter than it said
            n += got
        }
        pos += n
        from = at
        count = n
        return n
    }

    /** Longer than it said: somebody wrote to it meanwhile. */
    fun checkEnd() {
        val i = input ?: return
        val more = try {
            pos == size && i.read() >= 0
        } catch (_: IOException) {
            false
        }
        if (more) throw FilesFault("phone_changed")
    }

    override fun close() {
        closed = true
        runCatching { input?.close() }
        input = null
        buffer = ByteArray(0)
    }
}
