package com.gatecontrol.android.remotefiles

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import com.gatecontrol.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/** What the head and the margin of the editor show. */
data class TextUi(val name: String, val dirty: Boolean = false, val saving: Boolean = false, val changed: ChangedLines? = null, val unseen: Unseen? = null, val version: Int = 0)

/**
 * A text that is open. What the person typed is only here, in memory: never in a saved state, a file or a log. [live] is
 * the content of the field (its own buffer, not a copy).
 */
class TextEdit internal constructor(val w: Where, name: String, internal var file: TextFile, val write: Boolean, internal var links: Int) {
    internal var was = FilesKit.textIn(file.text, file.latin1)
    var live: CharSequence = was.text
        internal set
    internal val state = MutableStateFlow(TextUi(name))
    val ui: StateFlow<TextUi> = state.asStateFlow()
    val name: String get() = state.value.name
    val dirty: Boolean get() = state.value.dirty
    internal var utf8 = false // agreed to
    internal var unlocked = !file.locked // agreed to
    internal var warned = file.danger == null // told once what a mistake in this file can do
}

/** Makes a picture small enough for the phone; apart, so that tests need no Android decoder. */
fun interface PictureDecoder {
    /** null: this is no picture that can be shown. */
    fun decode(bytes: ByteArray, type: String): Bitmap?
}

object AndroidPictures : PictureDecoder {
    private const val SIDE = 4096

    override fun decode(bytes: ByteArray, type: String): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
            // sizes from the decoder itself, whatever the head of the file said
            var sample = 1
            while (info.size.width / sample > SIDE || info.size.height / sample > SIDE) sample *= 2
            d.setTargetSampleSize(sample)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
            d.setOnPartialImageListener { false }
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

/** Text files (up to 1 MB) to look at and to change, and pictures (up to 30 MB). HTML and SVG are text. */
class FilesViewer(
    private val core: FilesCore,
    private val transfers: FilesTransfers,
    private val after: suspend (Where) -> Unit,
    private val reopen: () -> Unit,
    private val pictures: PictureDecoder,
) {
    private var picture: Job? = null
    private var bytes: ByteArray? = null
    private var look: Job? = null

    private val edit: TextEdit? get() = core.now.text

    // ─── Text ───

    fun text(e: FEntry) {
        val w = core.hereOf(e)
        core.go { textNow(w, e) }
    }

    private suspend fun textNow(w: Where, e: FEntry) {
        if (e.type == "file" && (e.size ?: 0) > TEXT_MAX) return noText(w, e, "too_large")
        core.set { copy(busy = true) }
        val r = try {
            FilesJson.text(core.act(w, "text", "id" to e.id)) ?: throw FilesFault("other")
        } catch (x: FilesFault) {
            core.set { copy(busy = false) }
            return if (core.now.over) Unit else noText(w, e, x.code)
        }
        core.set { copy(busy = false) }
        if (w.turn != core.turn || edit != null) return
        show(TextEdit(w, e.name, r, core.now.write, e.links))
    }

    private fun show(t: TextEdit) {
        core.set { copy(text = t, picture = null) }
        look()
    }

    private suspend fun noText(w: Where, e: FEntry, code: String) {
        val plain = when (code) {
            "no_text" -> t(R.string.files_text_no_text)
            "too_large" -> t(R.string.files_text_too_large)
            else -> null
        }
        val get = if (code == "denied" || code == "not_found") emptyList() else listOf(FilesAsk.Action("get", t(R.string.files_download), primary = true))
        if (core.ask<String>(FilesAsk.Choice(if (plain != null) p(e.name) else t(R.string.files_text_failed), listOf(plain ?: core.fault(code, e.name, w)), get)) == "get") transfers.download(e)
    }

    fun newFile() {
        val w = core.here()
        core.go {
            val name = core.ask<String>(FilesAsk.Name(t(R.string.files_new_file), "", t(R.string.files_create)))?.takeIf { FilesKit.nameFault(it) == null } ?: return@go
            var owner = if (w.root) "folder" else null
            if (w.root && core.now.ask && core.shows(w)) owner = transfers.whose(1, true) ?: return@go
            val r = try {
                core.during {
                    val u = FilesJson.begun(core.act(w, "upload", "name" to name, "size" to 0, "taken" to "ask", "owner" to owner)) ?: throw FilesFault("other")
                    FilesJson.finished(core.act(w, "upload_finish", "upload" to u.upload))
                }
            } catch (x: FilesFault) {
                return@go core.tell(t(R.string.files_new_file), core.fault(x.code, name, w))
            }
            after(w)
            val notes = core.notes(r.root, r.special, r.group)
            if (notes.isNotEmpty()) core.tell(p(name), *notes.toTypedArray())
            r.id?.let { textNow(w, FEntry(it, name, "file", 0)) }
        }
    }

    /** The field changed; what follows from it is worked out when the person pauses. */
    fun typed(t: TextEdit, content: CharSequence) {
        t.live = content
        t.state.value = t.state.value.copy(dirty = true)
        look(150)
    }

    private fun look(after: Long = 0) {
        look?.cancel()
        val t = edit ?: return
        look = core.scope.launch {
            delay(after)
            val text = t.live.toString()
            val was = t.was
            val ui = withContext(Dispatchers.Default) {
                val dirty = text != was.text
                Triple(dirty, if (dirty) FilesKit.changed(was.text, text) else null, FilesKit.unseen(text, was.latin1))
            }
            if (was === t.was) t.state.value = t.state.value.copy(dirty = ui.first, changed = ui.second, unseen = ui.third)
        }
    }

    /** „Verwerfen“: back to what was opened. */
    fun revert() {
        val t = edit ?: return
        core.go {
            if (core.sure(t(R.string.files_text_drop_title), t(R.string.files_text_lost, t.name), t(R.string.files_text_drop)) && edit === t) {
                t.live = t.was.text
                t.state.value = TextUi(t.name, version = t.state.value.version + 1)
                look()
            }
        }
    }

    /** Back from the editor: asks when something is not saved. */
    fun leaveText() {
        val t = edit ?: return
        if (t.state.value.saving) return
        if (t.live.toString() == t.was.text) return end()
        core.go {
            val v = core.ask<String>(
                FilesAsk.Choice(
                    t(R.string.files_text_leave, t.name), listOf(t(R.string.files_text_leave_text)),
                    listOf(FilesAsk.Action("drop", t(R.string.files_text_drop), danger = true), FilesAsk.Action("save", t(R.string.files_text_save), primary = true)),
                ),
            )
            if (edit !== t) return@go
            if (v == "drop") end()
            if (v == "save" && saveNow(t) && edit === t && t.live.toString() == t.was.text) end()
        }
    }

    fun save() {
        val t = edit ?: return
        core.go { saveNow(t) }
    }

    private suspend fun agree(title: Words, lines: List<Words>, label: Words): Boolean =
        core.ask<String>(FilesAsk.Choice(title, lines, listOf(FilesAsk.Action("yes", label, primary = true)))) == "yes"

    /** The questions before the first saving, then the upload. → it is saved. */
    private suspend fun saveNow(t: TextEdit): Boolean {
        if (t.state.value.saving || !t.write) return false
        val text = t.live.toString()
        var bytes = FilesKit.textBack(t.was, text, t.utf8)
        if (bytes == null) {
            if (!agree(t(R.string.files_text_utf8_title), listOf(t(R.string.files_text_utf8)), t(R.string.files_text_utf8_do)) || edit !== t) return false
            t.utf8 = true
            bytes = FilesKit.textBack(t.was, text, true)!!
        }
        if (bytes.size > TEXT_MAX) {
            core.tell(t(R.string.files_text_not_saved), t(R.string.files_text_grown))
            return false
        }
        if (!t.warned) {
            val login = t.file.danger == "login"
            val lines = listOfNotNull(t(if (login) R.string.files_text_login else R.string.files_text_system), if (t.file.gap) t(R.string.files_text_gap) else null)
            if (!agree(t(if (login) R.string.files_text_login_title else R.string.files_text_system_title, t.name), lines, t(R.string.files_text_save)) || edit !== t) return false
            t.warned = true
        }
        if (!t.unlocked) {
            if (!agree(t(R.string.files_text_locked_title, t.name), listOf(t(R.string.files_text_locked)), t(R.string.files_text_locked_do)) || edit !== t) return false
            t.unlocked = true
        }
        if (t.links > 1) {
            if (!agree(t(R.string.files_text_links_title, t.name), listOf(n(R.plurals.files_text_links, t.links - 1)), t(R.string.files_text_locked_do)) || edit !== t) return false
            t.links = 1
        }
        saving(t, true)
        val f = t.file
        return try {
            val got = core.during { put(t.w, bytes, null, "dir" to f.dir, "id" to f.id, "taken" to "replace", "stamp" to f.stamp) }
            saved(t, got.first, bytes)
            saving(t, false)
            rightsOf(t, got.first)
            true
        } catch (e: FilesFault) {
            refused(t, e, text, bytes)
        } finally {
            saving(t, false)
            look()
        }
    }

    private fun saving(t: TextEdit, on: Boolean) {
        t.state.value = t.state.value.copy(saving = on)
    }

    /** The bytes to the device: an upload that replaces the file, if it is still the one that was opened. → and its name */
    private suspend fun put(w: Where, bytes: ByteArray, stampNow: String?, vararg a: Pair<String, Any?>): Pair<Finished, String?> {
        val u = FilesJson.begun(core.act(w, "upload", "size" to bytes.size, *a)) ?: throw FilesFault("other")
        try {
            if (bytes.isNotEmpty()) transfers.sendText(w, u, bytes)
            return FilesJson.finished(core.act(w, "upload_finish", "upload" to u.upload, "stamp" to stampNow)) to u.name
        } catch (e: FilesFault) {
            transfers.takeAway(w, u)
            throw e
        }
    }

    private suspend fun saved(t: TextEdit, x: Finished, bytes: ByteArray) {
        // without a stamp the next saving could not tell whether somebody else wrote: ask for it
        val f = if (x.stamp != null) {
            t.file.copy(id = x.id ?: t.file.id, stamp = x.stamp, rights = x.rights ?: t.file.rights)
        } else {
            FilesJson.text(core.act(t.w, "text", "dir" to t.file.dir, "id" to (x.id ?: t.file.id))) ?: t.file
        }
        t.file = f
        t.was = FilesKit.textOf(bytes, t.was.latin1 && !t.utf8)
        t.utf8 = false
        t.state.value = t.state.value.copy(dirty = false, changed = null)
        core.say(t(R.string.files_text_saved, t.name))
        after(t.w)
    }

    /** → true: what the person wrote is there after all, or was saved another way. */
    private suspend fun refused(t: TextEdit, e: FilesFault, text: String, bytes: ByteArray): Boolean {
        saving(t, false)
        if (e.code == "keeps_owner") {
            // as administrator it is the group that would go; the advice to become one helps nobody then
            val says = if (t.w.root) j(t(R.string.files_text_keeps_group), t(R.string.files_text_kept))
            else j(t(R.string.files_err_keeps_owner), if (core.now.sudo) t(R.string.files_text_as_root) else null, t(R.string.files_text_kept))
            return agree(t(R.string.files_text_not_saved), listOf(says), t(R.string.files_text_copy)) && edit === t && asCopy(t, bytes)
        }
        if (core.now.over) {
            // the text stays; a new ticket lets it be saved
            if (agree(t(R.string.files_text_not_saved), listOf(core.why(e.code, false), t(R.string.files_text_kept)), t(R.string.files_open_again))) reopen()
            return false
        }
        if (e.code != "stale") {
            core.tell(t(R.string.files_text_not_saved), core.fault(e.code, t.name, t.w), t(R.string.files_text_kept))
            return false
        }
        val now = try {
            FilesJson.text(core.act(t.w, "text", "dir" to t.file.dir, "id" to t.file.id)) ?: throw FilesFault("other")
        } catch (x: FilesFault) {
            return conflict(t, null, x.code, text, bytes)
        }
        // it is what we wanted: our own answer was lost on the way, or somebody had the same idea
        val there = FilesKit.textIn(now.text, now.latin1)
        if (there.text == text) {
            t.file = now
            t.was = there
            core.say(t(R.string.files_text_saved, t.name))
            after(t.w)
            return true
        }
        return conflict(t, now, null, text, bytes)
    }

    private suspend fun asCopy(t: TextEdit, bytes: ByteArray): Boolean {
        saving(t, true)
        try {
            val (x, name) = core.during { put(t.w, bytes, null, "dir" to t.file.dir, "id" to t.file.id, "taken" to "both", "rights" to t.file.rights) }
            val now = FilesJson.text(core.act(t.w, "text", "dir" to t.file.dir, "id" to (x.id ?: throw FilesFault("other")))) ?: throw FilesFault("other")
            t.file = now
            t.was = FilesKit.textIn(now.text, now.latin1)
            t.utf8 = false
            t.unlocked = true
            t.warned = true
            t.links = 1
            t.state.value = t.state.value.copy(name = name ?: t.name, saving = false)
            core.say(t(R.string.files_text_saved, t.name))
            after(t.w)
            rightsOf(t, x)
            return true
        } catch (e: FilesFault) {
            saving(t, false)
            core.tell(t(R.string.files_text_not_saved), core.fault(e.code, t.name, t.w), t(R.string.files_text_kept))
            return false
        } finally {
            saving(t, false)
        }
    }

    /** Saved, but not with the rights that were meant. */
    private suspend fun rightsOf(t: TextEdit, x: Finished) {
        val n = listOfNotNull(if (x.tight) t(R.string.files_text_tight) else null) + core.notes(x.root, x.special, x.group)
        if (n.isNotEmpty()) core.tell(t(R.string.files_text_saved, t.name), *n.toTypedArray())
    }

    /** Somebody else wrote meanwhile. [now]: what is there; else [code], why it cannot be shown. */
    private suspend fun conflict(t: TextEdit, now: TextFile?, code: String?, text: String, bytes: ByteArray): Boolean {
        val gone = code == "not_found"
        val other = now != null && now.rights != t.file.rights // whose it is or who may read it
        val says = when {
            gone -> t(R.string.files_text_gone)
            now == null -> core.why(code ?: "other", t.w.root)
            else -> j(
                if (FilesKit.textIn(now.text, now.latin1).text == t.was.text && other) null else t(R.string.files_text_stale, FilesKit.time(now.mtime, core.locale())),
                if (other) t(R.string.files_text_stale_rights) else null,
            )
        }
        val v = core.ask<String>(
            FilesAsk.Choice(
                t(if (gone) R.string.files_text_gone_title else R.string.files_text_stale_title, t.name), listOf(says, t(R.string.files_text_kept)),
                listOfNotNull(
                    FilesAsk.Action("copy", t(R.string.files_text_copy)),
                    if (now != null) FilesAsk.Action("reload", t(R.string.files_text_reload)) else null,
                    if (now != null || gone) FilesAsk.Action("replace", t(if (gone) R.string.files_text_save else R.string.files_text_replace), danger = !gone, primary = gone) else null,
                ),
            ),
        )
        if (v == null || edit !== t) return false
        if (v == "copy") return asCopy(t, bytes)
        if (v == "reload") {
            show(TextEdit(t.w, t.name, now!!, t.write, 1))
            return false
        }
        saving(t, true)
        try {
            val a: Array<Pair<String, Any?>> =
                if (gone) arrayOf("dir" to t.file.dir, "id" to t.file.id, "taken" to "ask", "rights" to t.file.rights)
                else arrayOf("dir" to t.file.dir, "id" to t.file.id, "taken" to "replace", "stamp" to now!!.stamp)
            val (x, _) = core.during { put(t.w, bytes, null, *a) }
            if (now != null) t.file = t.file.copy(rights = now.rights)
            saved(t, x, bytes)
            saving(t, false)
            rightsOf(t, x)
            return true
        } catch (e: FilesFault) {
            return refused(t, e, text, bytes)
        }
    }

    // ─── Pictures ───

    fun picture(e: FEntry) {
        val w = core.hereOf(e)
        stopPicture()
        core.set { copy(picture = PictureUi(e, w), text = null) }
        if (e.type == "file" && (e.size ?: 0) > PICTURE_MAX) return no(t(R.string.files_picture_big))
        picture = core.go {
            try {
                val key = FilesJson.key(core.act(w, "download", "id" to e.id, "view" to true), "download") ?: throw FilesFault("other")
                val out = okio.Buffer()
                var size: Long? = null
                val tick = core.scope.launch {
                    while (true) {
                        delay(300)
                        core.set { copy(picture = picture?.copy(got = size ?: picture.got)) }
                    }
                }
                try {
                    core.ticket().download(key, w.root, PICTURE_MAX, sink = { b, n -> out.write(b, 0, n) }, onGot = { size = it })
                } finally {
                    tick.cancel()
                }
                val all = withContext(Dispatchers.Default) { out.readByteArray() }
                val type = FilesKit.pictureType(all) ?: return@go no(t(R.string.files_picture_none))
                bytes = all
                val d = FilesKit.pictureSize(all, type)
                core.set { copy(picture = picture?.copy(got = all.size.toLong(), bytes = all.size.toLong(), size = d)) }
                when {
                    d == null -> huge(t(R.string.files_picture_unknown))
                    d.w > 100_000 || d.h > 100_000 || d.w * d.h > POINTS_MAX -> huge(t(R.string.files_picture_huge_text, core.num(d.w) + " × " + core.num(d.h)))
                    else -> decode(all, type)
                }
            } catch (x: FilesFault) {
                core.lost(x.code, w)
                no(if (x.code == "too_large") t(R.string.files_picture_big) else core.why(x.code, w.root))
            } catch (_: OutOfMemoryError) {
                no(t(R.string.files_picture_big))
            }
        }
    }

    /** „Trotzdem anzeigen“. */
    fun pictureAnyway() {
        val all = bytes ?: return
        val type = FilesKit.pictureType(all) ?: return
        core.set { copy(picture = picture?.copy(huge = null)) }
        picture = core.go { decode(all, type) }
    }

    private suspend fun decode(all: ByteArray, type: String) {
        val b = withContext(Dispatchers.Default) { pictures.decode(all, type) }
        bytes = null
        if (b == null) no(t(R.string.files_picture_none)) else core.set { copy(picture = picture?.copy(bitmap = b)) }
    }

    private fun no(w: Words) {
        bytes = null
        core.set { copy(picture = picture?.copy(fault = w)) }
    }

    private fun huge(w: Words) = core.set { copy(picture = picture?.copy(huge = w)) }

    private fun stopPicture() {
        picture?.cancel()
        picture = null
        bytes = null
    }

    /**
     * Nobody is administrator any more: what was opened as one closes. Only a text with changes stays, so that they are
     * not lost; it can be copied, but no more saved as administrator.
     */
    fun endRoot() {
        val s = core.now
        if (s.picture?.w?.root == true || s.text?.let { it.w.root && it.live.toString() == it.was.text } == true) end()
    }

    fun end() {
        look?.cancel()
        stopPicture()
        core.set { copy(text = null, picture = null) }
    }

    companion object {
        const val TEXT_MAX = 1024 * 1024
        const val PICTURE_MAX = 30L * 1024 * 1024
        /** More pixels may be too much for a phone: asked first. */
        const val POINTS_MAX = 50_000_000L
    }
}
