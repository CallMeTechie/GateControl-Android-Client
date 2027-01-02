package com.gatecontrol.android.ui.notizen

import com.gatecontrol.android.drive.vault.VaultKeyQuestion
import com.gatecontrol.android.drive.vault.VaultRotateQuestion
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.account.BoundInput
import com.gatecontrol.android.notizen.NAttachment
import com.gatecontrol.android.notizen.NMe
import com.gatecontrol.android.notizen.NNote
import com.gatecontrol.android.notizen.NNotebook
import com.gatecontrol.android.notizen.NResult
import com.gatecontrol.android.notizen.NVault
import com.gatecontrol.android.notizen.NWritten
import com.gatecontrol.android.notizen.NoteMd
import com.gatecontrol.android.notizen.NotizenJson
import com.gatecontrol.android.notizen.NotizenOutbox
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.notizen.NotizenVaultSession
import com.gatecontrol.android.drive.DVaultDevice
import com.google.gson.JsonObject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import timber.log.Timber
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * One note (mockup Notiz): the text drawn or edited with the toolbar, autosaved (with `rev`: a change made elsewhere
 * meanwhile is not overwritten), pinned, coloured, check boxes ticked, a line made a task, pictures and files. In a
 * Tresor the title and text are decrypted in memory only and sent back encrypted.
 */
@HiltViewModel
class NotizenNoteViewModel @Inject constructor(
    private val repo: NotizenRepository,
    private val vault: NotizenVaultSession,
    saved: SavedStateHandle,
) : ViewModel() {
    private var id: Long = saved.get<String>("id")?.toLongOrNull() ?: 0L
    /** A notebook made offline has a negative id until the server's is known. */
    private val notebookArg: Long? = saved.get<String>("notebook")?.toLongOrNull()?.takeIf { it != 0L }
    private val startText: String = saved.get<String>("text").orEmpty()

    data class Ui(
        val note: NNote? = null,
        val me: NMe? = null,
        val title: String = "",
        val body: String = "",
        val editing: Boolean = false,
        val dirty: Boolean = false,
        val saving: Boolean = false,
        val savedOnce: Boolean = false,
        val loading: Boolean = true,
        val offline: Boolean = false,
        /** The note is in a Tresor that is locked on this phone. */
        val locked: Boolean = false,
        val vaultId: String? = null,
        /** Typed before the Tresor locked and not on the server yet: kept encrypted until it is ([unlocked] brings it back). */
        val waiting: Boolean = false,
        /** Counts the changes of title and text: which state of them a save is about. */
        val typed: Int = 0,
        val conflict: Boolean = false,
        val gone: Boolean = false,
        /** attachment id → its bytes (pictures shown in the text; Tresor pictures decrypted in memory). */
        val pictures: Map<Long, ByteArray> = emptyMap(),
        val notebooks: List<NNotebook> = emptyList(),
        /** Plugin 1.1.0: changes made offline wait and are sent later. */
        val offlineEdits: Boolean = false,
    )

    private val _ui = MutableStateFlow(Ui(editing = id == 0L))
    val ui: StateFlow<Ui> = _ui.asStateFlow()
    private val _message = MutableStateFlow<NMessage?>(null)
    val message: StateFlow<NMessage?> = _message.asStateFlow()

    /** The note belongs to the sign-in it was opened under. */
    private val input = BoundInput(repo.setup, viewModelScope) { _ui.value.let { it.waiting || it.dirty && (it.title.isNotBlank() || it.body.isNotBlank()) } }

    private var saveJob: Job? = null
    /** A new note: the text it began with is on the page. */
    private var started = false

    /** What was typed when the Tresor locked, as ciphertext, and which state of the text it is ([Ui.typed]). */
    private class Sealed(val cipher: Triple<String, String, Int>, val typed: Int, /** Sealed with a key that may be written with. */ val mayGo: Boolean)

    @Volatile private var sealed: Sealed? = null
    private val closing = vault.onClosing(::close)

    init {
        vault.touch()
        load()
        // what waited was sent or refused: the page as it is now (not while typing)
        input.launch { repo.changed.collect { if ((it.isEmpty() || "notes" in it) && !_ui.value.dirty && !_ui.value.editing) { delay(300); load() } } }
    }

    fun consumeMessage() { _message.value = null }

    fun load() {
        input.launch {
            val me = repo.meOrCached()
            val area = repo.currentArea()
            val nbs = repo.nav(area).valueOrNull()?.value?.notebooks.orEmpty()
            _ui.update { it.copy(me = me, notebooks = nbs, offlineEdits = me?.has(NotizenRepository.FEATURE_OFFLINE) == true) }
            if (id == 0L) {
                val (t, b) = if (startText.isNotBlank()) NoteMd.splitTitle(startText) else ("" to "")
                val nb = nbs.firstOrNull { it.id == notebookArg }
                // (loaded again: what is on the page, or sealed since it locked, is the newer one)
                _ui.update {
                    if (started || it.locked) it.copy(loading = false, vaultId = nb?.vault?.id)
                    else it.copy(loading = false, title = t, body = b, dirty = startText.isNotBlank(), vaultId = nb?.vault?.id)
                }
                started = true
                return@launch
            }
            when (val r = repo.note(id)) {
                is NResult.Ok -> {
                    show(r.value.value, r.value.offline)
                    // a change of this phone refused in the background: the person decides now
                    repo.conflictFor(NotizenOutbox.NOTE, id)?.let { w ->
                        // (made on this phone and never sent: there is no other text, it is only sealed again)
                        if (w.kind == NotizenOutbox.CREATE) { if (!_ui.value.locked) keepMine() } else _ui.update { it.copy(conflict = true) }
                    }
                }
                is NResult.Failed -> {
                    _ui.update { it.copy(loading = false, gone = r.http == 404) }
                    _message.value = r.code()
                }
                else -> _ui.update { it.copy(loading = false, offline = true) }
            }
        }
    }

    private fun vaultIdOf(n: NNote): String? = _ui.value.notebooks.firstOrNull { it.id == n.summary.notebookId }?.vault?.id

    /**
     * The Tresor locks now (its key is still here): what is not saved yet is sealed and sent, or waits in the outbox as
     * ciphertext; title, text and pictures go from the page. Only what cannot be sealed stays.
     */
    private fun close() {
        while (true) {
            val u = _ui.value
            val vid = u.vaultId ?: return
            val unsaved = u.dirty && (u.title.isNotBlank() || u.body.isNotBlank())
            val s = if (unsaved) (runCatching { vault.sealHere(vid, u.title, u.body) }.getOrNull() ?: return).let { Sealed(it.first, u.typed, it.second) } else sealed
            val before = sealed
            sealed = s
            if (!_ui.compareAndSet(u, u.copy(title = "", body = "", pictures = emptyMap(), editing = false, dirty = false, locked = true, waiting = s != null))) {
                sealed = before
                continue
            }
            saveJob?.cancel()
            if (s != null) input.launch { sendSealed() }
            return
        }
    }

    /** Sends what [close] sealed. While something else is being saved, that one goes on with it. */
    private suspend fun sendSealed() {
        val s = sealed ?: return
        // a person has yet to look at the Tresor's key: it waits here until it is opened again
        if (!s.mayGo) return
        if (_ui.value.saving) return
        if (input.changed) {
            _message.value = BoundInput.CHANGED
            return
        }
        begin() ?: return
        withContext(NonCancellable) { done(answer { input.told { store(s.cipher) } } ?: return@withContext, s.typed) }
    }

    /** One save at a time: the page as this one takes it, or null while another is under way (that one goes on with the rest). */
    private fun begin(): Ui? {
        while (true) {
            val u = _ui.value
            if (u.saving) return null
            if (_ui.compareAndSet(u, u.copy(saving = true))) return u
        }
    }

    /** Whatever happens to a request, the save comes to its end. */
    private inline fun <T> answer(ask: () -> NResult<T>?): NResult<T>? = try {
        ask()
    } catch (e: Exception) {
        Timber.w("Notizen: note not saved (%s)", e.javaClass.simpleName)
        NResult.Offline
    }

    /** Title and text of a Tresor note as ciphertext: a new note, or its next version. */
    private suspend fun store(cipher: Triple<String, String, Int>): NResult<NWritten<NNote>> {
        val nbId = notebookArg
        val with = _ui.value.vaultId?.let { vault.sealedWith(it, cipher.third) }
        if (id == 0L && nbId != null) return repo.createNote(NotizenJson.vaultNoteBody(nbId, cipher.first, cipher.second, cipher.third).apply { with?.let { add(NotizenOutbox.SEALED, it) } })
        return repo.patchNote(id, withRev().apply {
            addProperty("titleCipher", cipher.first)
            addProperty("cipher", cipher.second)
            addProperty("keyVersion", cipher.third)
            with?.let { add(NotizenOutbox.SEALED, it) }
        })
    }

    /** The outbox may have saved this note meanwhile: its revision goes on from there. */
    private fun withRev() = JsonObject().apply {
        (listOfNotNull(_ui.value.note?.summary?.rev, repo.knownRev(id)).maxOrNull())?.let { addProperty("rev", it) }
    }

    private fun show(n: NNote, offline: Boolean) {
        // what waits to be saved is the newer text: it comes back with [unlocked]
        if (sealed != null) return _ui.update { it.copy(note = n, loading = false, offline = offline) }
        val vid = if (n.summary.encrypted) vaultIdOf(n) else null
        if (n.summary.encrypted) {
            val title = vid?.let { vault.name(it, n.summary.titleCipher) }
            val body = vid?.let { vault.text(it, n.cipher) }
            if (title == null && body == null) {
                _ui.update { it.copy(note = n, loading = false, offline = offline, locked = true, vaultId = vid) }
                return
            }
            _ui.update { it.copy(note = n, loading = false, offline = offline, locked = false, vaultId = vid, title = if (it.dirty) it.title else title.orEmpty().trim(), body = if (it.dirty) it.body else body.orEmpty()) }
        } else {
            _ui.update { it.copy(note = n, loading = false, offline = offline, locked = false, title = if (it.dirty) it.title else n.summary.title.orEmpty(), body = if (it.dirty) it.body else n.body.orEmpty()) }
        }
        loadPictures(n)
    }

    private fun loadPictures(n: NNote) {
        val wanted = NoteMd.attachments(_ui.value.body).toSet()
        val pics = n.attachments.filter { it.id in wanted && (it.encrypted || it.mime?.startsWith("image/") == true) && it.id !in _ui.value.pictures }
        if (pics.isEmpty()) return
        input.launch {
            for (a in pics.take(20)) {
                val raw = a.url?.let { repo.api.download(it) } ?: continue
                val bytes = if (a.encrypted) _ui.value.vaultId?.let { vault.openFile(it, raw) } ?: continue else raw
                _ui.update { it.copy(pictures = it.pictures + (a.id to bytes)) }
            }
        }
    }

    /** Back on the page: the Tresor may have been opened on the vault screen. What waited comes back and is saved. */
    fun unlocked() {
        val u = _ui.value
        val vid = u.vaultId ?: return
        if (!u.locked || !vault.unlocked(vid)) return
        vault.touch()
        val s = sealed
        if (s != null) {
            val title = vault.name(vid, s.cipher.first) ?: return
            val body = vault.text(vid, s.cipher.second) ?: return
            sealed = null
            _ui.update { it.copy(title = title.trim(), body = body, dirty = true, typed = it.typed + 1, locked = false, waiting = false) }
            saveNow()
        } else if (u.dirty || u.note == null && id == 0L) {
            _ui.update { it.copy(locked = false) }
            saveNow()
        } else {
            u.note?.let { show(it, u.offline) } ?: load()
        }
    }

    /** The Tresor's key a person has to look at before anything of this note is saved. */
    fun keyQuestion(): VaultKeyQuestion? = _ui.value.vaultId?.let { vault.keyQuestion(it) }

    fun tresorName(): String = _ui.value.vaultId?.let { v -> _ui.value.notebooks.firstOrNull { it.vault?.id == v }?.vault?.let { vault.name(v, it.nameCipher) } }.orEmpty()

    /** [done]: was it the answer to the key that is there now? What waited on the page is saved. */
    fun answerKey(q: VaultKeyQuestion, deny: Boolean, done: (Boolean) -> Unit) {
        val vid = _ui.value.vaultId ?: return
        input.launch {
            val ok = vault.confirmKey(vid, q.code, deny)
            done(ok)
            if (ok && !deny && _ui.value.dirty) save()
        }
    }

    /** „Verwerfen“, when the page closes while something typed still waits. */
    fun discardWaiting() {
        sealed = null
        _ui.update { it.copy(waiting = false, dirty = false) }
    }

    /** Plugin 1.2.0: the note's notebook is shared with me to view only (`canEdit` false). */
    fun viewOnly(): Boolean = _ui.value.note?.let { n -> _ui.value.notebooks.firstOrNull { it.id == n.summary.notebookId }?.canEdit == false } == true

    fun startEditing() {
        vault.touch()
        if ((_ui.value.offline && !_ui.value.offlineEdits) || _ui.value.locked || _ui.value.me?.readOnly == true || viewOnly()) {
            _message.value = if (_ui.value.offline) "offline_read" else if (_ui.value.locked) "locked" else "read_only"
            return
        }
        _ui.update { it.copy(editing = true) }
    }

    fun stopEditing() {
        _ui.update { it.copy(editing = false) }
        saveNow()
    }

    fun setTitle(t: String) {
        vault.touch()
        _ui.update { if (it.locked) it else it.copy(title = t.take(300), dirty = true, typed = it.typed + 1) }
        saveSoon()
    }

    fun setBody(b: String) {
        vault.touch()
        _ui.update { if (it.locked) it else it.copy(body = b, dirty = true, typed = it.typed + 1) }
        saveSoon()
    }

    private fun saveSoon() {
        saveJob?.cancel()
        saveJob = input.launch {
            delay(AUTOSAVE_MS)
            save()
        }
    }

    fun saveNow() {
        saveJob?.cancel()
        input.launch { save() }
    }

    /**
     * Saves what is typed. Once the request is under way it is carried through: typing on starts a new wait ([saveSoon]), it
     * never breaks off a request — what was typed meanwhile is saved after it ([done]).
     */
    private suspend fun save() {
        val now = _ui.value
        if (!now.dirty || now.saving) return
        if (now.title.isBlank() && now.body.isBlank()) return
        if (input.changed) {
            _message.value = BoundInput.CHANGED
            return
        }
        val u = begin() ?: return
        withContext(NonCancellable) { done(answer { input.told { send(u) ?: return@answer null } } ?: return@withContext locked(), u.typed) }
    }

    /** Null: the Tresor is locked, nothing can be sealed. */
    private suspend fun send(u: Ui): NResult<NWritten<NNote>>? {
        val vid = u.vaultId
        // a Tresor: only ciphertext leaves the screen (also into the outbox)
        if (vid != null) {
            val ready = vault.ready(vid)
            if (ready is NResult.Failed && ready.code != "locked") return ready
            return store(vault.seal(vid, u.title, u.body) ?: return null)
        }
        if (id == 0L) return repo.createNote(NotizenJson.noteBody(notebookArg, repo.currentArea(), u.title.trim(), u.body))
        return repo.patchNote(id, withRev().apply { addProperty("title", u.title.trim()); addProperty("body", u.body) })
    }

    /** The answer to a save of the text in its state [at] ([typed]). */
    private suspend fun done(r: NResult<NWritten<NNote>>, at: Int) {
        when (r) {
            is NResult.Ok -> {
                id = r.value.id
                // only what was saved is clean: typing meanwhile stays dirty (or sealed, when it locked)
                if (sealed?.typed == at) sealed = null
                _ui.update {
                    it.copy(note = r.value.value ?: it.note, saving = false, savedOnce = true, dirty = it.dirty && it.typed != at, waiting = sealed != null, conflict = false)
                }
                if (r.value.offline) _message.value = "queued"
            }
            is NResult.Failed -> {
                _ui.update { it.copy(saving = false, conflict = r.http == 409 && r.code == "conflict") }
                _message.value = if (r.http == 409 && r.code == "conflict") "note_conflict" else r.code()
            }
            else -> {
                _ui.update { it.copy(saving = false) }
                _message.value = "offline_write"
            }
        }
        // it locked while this was being saved: what was sealed then goes out now (not once more after its own failure)
        if (sealed != null && sealed?.typed != at) sendSealed()
        // typed on meanwhile: that is saved as well
        else if (_ui.value.let { it.dirty && it.typed != at }) saveSoon()
    }

    private fun locked(): Unit {
        _ui.update { it.copy(saving = false, locked = true) }
        _message.value = "locked"
    }

    /** The other device's text wins: the note as it is now (this phone's text is offered to copy first). */
    fun takeTheirs() {
        input.launch {
            repo.conflictFor(NotizenOutbox.NOTE, id)?.let { repo.dropChange(it) }
            discardWaiting()
            _ui.update { it.copy(dirty = false, conflict = false) }
            load()
        }
    }

    /** This phone's text wins: saved over the newer one. */
    fun keepMine() {
        if (_ui.value.locked) return locked()
        input.launch {
            val waiting = repo.conflictFor(NotizenOutbox.NOTE, id)
            if (waiting != null) {
                // refused in the background: sent again without rev — a Tresor note sealed again with the key of now
                // (its version may be older: a new key meanwhile, `stale_key`)
                val vid = _ui.value.vaultId
                val body = if (vid != null) {
                    vault.ready(vid).let { if (it is NResult.Failed && it.code != "locked") return@launch run { _message.value = it.code() } }
                    val u = _ui.value
                    val sealed = (if (u.locked) null else vault.seal(vid, u.title, u.body)) ?: return@launch locked()
                    waiting.body?.deepCopy()?.apply { addProperty("titleCipher", sealed.first); addProperty("cipher", sealed.second); addProperty("keyVersion", sealed.third); add(NotizenOutbox.SEALED, vault.sealedWith(vid, sealed.third)) }
                } else {
                    null
                }
                repo.keepMine(waiting, body)
                _ui.update { it.copy(conflict = false) }
                return@launch
            }
            val r = repo.api.note(repo.serverId(id) ?: return@launch)
            if (r is NResult.Ok) {
                _ui.update { it.copy(note = r.value.first, conflict = false, dirty = true) }
                save()
            }
        }
    }

    private fun patch(body: JsonObject) {
        if (id == 0L) return
        input.launch {
            val r = repo.patchNote(id, body)
            when {
                r is NResult.Ok && !r.value.queued -> _ui.update { it.copy(note = r.value.value ?: it.note) }
                r is NResult.Ok -> { if (r.value.offline) _message.value = "queued"; load() }
                else -> _message.value = r.code()
            }
        }
    }

    fun setPinned(v: Boolean) = patch(JsonObject().apply { addProperty("pinned", v) })
    fun setColor(c: String?) = patch(JsonObject().apply { if (c == null) addProperty("color", "none") else addProperty("color", c) })
    fun moveTo(notebookId: Long) = patch(JsonObject().apply { addProperty("notebookId", notebookId) })

    fun delete(done: () -> Unit) {
        if (id == 0L) { done(); return }
        input.launch {
            val r = repo.deleteNote(id)
            if (r is NResult.Ok) done() else _message.value = r.code()
        }
    }

    /** A check box of the text ticked (the server ticks a line that became a task too). */
    fun check(line: Int, done: Boolean) {
        val u = _ui.value
        val local = NoteMd.toggle(u.body, line, done) ?: return
        if (u.vaultId != null || id <= 0L || u.dirty || repo.pending.value.any { !it.conflict }) {
            setBody(local)
            return
        }
        _ui.update { it.copy(body = local) }
        input.launch {
            val r = repo.api.checkLine(id, line, done)
            when {
                r is NResult.Ok -> _ui.update { it.copy(note = r.value, body = r.value.body ?: local) }
                // offline (plugin 1.1.0): the ticked text is saved like any change and waits
                r is NResult.Offline && u.offlineEdits -> setBody(local)
                else -> {
                    _message.value = r.code()
                    load()
                }
            }
        }
    }

    /** „Zeile als Aufgabe übernehmen“: the line becomes a task, the line links it („[Aufgabe](task:<id>)“). */
    fun lineToTask(line: Int) {
        val u = _ui.value
        if (u.vaultId != null) { _message.value = "vault_no_task"; return }
        if (NoteMd.lineText(u.body, line) == null) { _message.value = "line_empty"; return }
        input.launch {
            if (u.dirty || id == 0L) save()
            if (id == 0L) return@launch
            val sid = repo.serverId(id) ?: run { _message.value = "line_offline"; return@launch }
            val r = repo.api.lineToTask(sid, line)
            if (r is NResult.Offline) { _message.value = "line_offline"; return@launch }
            _message.value = r.code() ?: "line_task"
            if (r is NResult.Ok) {
                _ui.update { it.copy(dirty = false) }
                repo.touched("tasks", "notes")
                load()
            }
        }
    }

    /** A picture (taken or picked) or a file → an attachment, linked in the text at the cursor. */
    fun attach(bytes: ByteArray, mime: String, name: String, cursor: Int, ocr: (suspend (ByteArray) -> String?)? = null) {
        input.launch {
            val u = _ui.value
            val limit = (u.me?.attachMB ?: 25) * 1024L * 1024L
            if (bytes.size > limit) { _message.value = "too_large"; return@launch }
            if (id == 0L) save()
            if (id == 0L) { _message.value = "save_first"; return@launch }
            // pictures and files need the server (and a note it knows)
            val sid = repo.serverId(id) ?: run { _message.value = "attach_offline"; return@launch }
            // one after the other with the saves of the text; carried through like them
            while (begin() == null) _ui.first { !it.saving }
            withContext(NonCancellable) { attachNow(sid, u.vaultId, bytes, mime, name, cursor, ocr) }
        }
    }

    private suspend fun attachNow(sid: Long, vid: String?, bytes: ByteArray, mime: String, name: String, cursor: Int, ocr: (suspend (ByteArray) -> String?)?) {
        try {
            val up: NResult<String>
            var nameCipher: String? = null
            if (vid != null) {
                vault.ready(vid).let { if (it is NResult.Failed && it.code != "locked") return run { _ui.update { u -> u.copy(saving = false) }; _message.value = it.code() } }
                val sealed = vault.sealFile(vid, bytes, name) ?: run { _ui.update { it.copy(saving = false) }; locked(); return }
                nameCipher = sealed.second
                up = repo.api.upload(sealed.first, "application/octet-stream")
            } else {
                up = repo.api.upload(bytes, mime)
            }
            if (up is NResult.Offline) { _ui.update { it.copy(saving = false) }; _message.value = "attach_offline"; return }
            val r = if (up is NResult.Ok) repo.api.attach(NotizenJson.attachBody("note", sid, up.value, if (vid == null) name else null, nameCipher)) else up.let { NResult.Failed(it.code() ?: "failed", 0) }
            _ui.update { it.copy(saving = false) }
            if (_ui.value.locked) {
                // it locked meanwhile: the text is not here, nothing is put into it
                sendSealed()
                return locked()
            }
            if (r is NResult.Ok) {
                val a: NAttachment = r.value
                val label = name.replace(Regex("[\\[\\]()]"), "").take(80).ifEmpty { "Bild" }
                val snippet = if (mime.startsWith("image/")) "![$label](att:${a.id})" else "[$label](att:${a.id})"
                _ui.update { it.copy(pictures = if (mime.startsWith("image/")) it.pictures + (a.id to bytes) else it.pictures) }
                setBody(NoteMd.insertLine(_ui.value.body, cursor, snippet).text)
                // the text the phone recognises in a picture goes to the search (never for a Tresor)
                if (vid == null && ocr != null && mime.startsWith("image/")) ocr(bytes)?.takeIf { it.isNotBlank() }?.let { repo.api.attachmentText(a.id, it) }
            } else {
                _message.value = r.code()
            }
        } catch (e: Exception) {
            Timber.w("Notizen: nothing attached (%s)", e.javaClass.simpleName)
            _ui.update { it.copy(saving = false) }
            _message.value = "failed"
        }
        // what was typed during it
        if (_ui.value.dirty) saveSoon()
    }

    suspend fun download(a: NAttachment): ByteArray? {
        val url = a.url ?: repo.api.attachment(a.id).valueOrNull()?.url ?: return null
        return repo.api.download(url)
    }

    override fun onCleared() {
        // what was typed last goes out even when the screen closes before the autosave
        val u = _ui.value
        if (!u.dirty && sealed == null) return closing.close()
        if (!input.changed) repo.saveLater(input.signIn) {
            try {
                // a save under way comes to its end first, then the rest goes out (sealed, when the Tresor locks meanwhile)
                _ui.first { !it.saving }
                save()
                _ui.first { !it.saving }
                sendSealed()
            } finally {
                closing.close()
            }
        } else {
            // somebody else is signed in: nothing of it can be kept, nothing of it stays
            closing.close()
            sealed = null
            _ui.value = Ui()
            if (_message.value != BoundInput.CHANGED) repo.sayFormer()
        }
    }

    private companion object {
        const val AUTOSAVE_MS = 1_500L
    }
}

/** A Tresor notebook on this phone: open it (device confirmation), ask for access, recover, approve, a new key. */
@HiltViewModel
class NotizenVaultViewModel @Inject constructor(
    private val repo: NotizenRepository,
    val session: NotizenVaultSession,
    saved: SavedStateHandle,
) : ViewModel() {
    val vaultId: String = saved.get<String>("vault").orEmpty()

    data class Ui(
        val vault: NVault? = null,
        val access: NotizenVaultSession.Access? = null,
        val requests: List<DVaultDevice> = emptyList(),
        val busy: Boolean = false,
        val name: String? = null,
        val loading: Boolean = true,
        /** Before a new key: what to compare first. */
        val rotateAsk: VaultRotateQuestion? = null,
        val wrongRecovery: Boolean = false,
        /** A new recovery key to write down (shown once). */
        val recoveryKey: String? = null,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()
    private val _message = MutableStateFlow<NMessage?>(null)
    val message: StateFlow<NMessage?> = _message.asStateFlow()

    init {
        load()
        viewModelScope.launch { repo.vaultEvents.collect { if (it == vaultId) load() } }
        viewModelScope.launch { session.locks.collect { _ui.update { it.copy(access = null, name = null) } } }
    }

    fun consumeMessage() { _message.value = null }

    fun load() {
        viewModelScope.launch {
            val v = repo.api.vault(vaultId)
            val vault = v.valueOrNull()
            val open = session.unlocked(vaultId)
            _ui.update {
                it.copy(
                    vault = vault ?: it.vault,
                    loading = false,
                    access = if (open) NotizenVaultSession.Access.Open else it.access,
                    name = vault?.let { x -> session.name(x.id, x.nameCipher) },
                )
            }
            if (open && (vault?.pending ?: 0) > 0) _ui.update { it.copy(requests = session.requests(vaultId)) }
            if (v !is NResult.Ok) _message.value = v.code()
        }
    }

    /** Right after the device confirmation. */
    fun open(after: () -> Unit = {}) {
        val v = _ui.value.vault ?: return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true) }
            val r = session.open(v)
            _ui.update { it.copy(busy = false, access = r.valueOrNull() ?: it.access) }
            if (r is NResult.Ok && r.value == NotizenVaultSession.Access.Open) {
                load()
                after()
            } else if (r !is NResult.Ok) {
                _message.value = r.code()
            }
        }
    }

    fun ask() {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true) }
            val r = session.ask(vaultId)
            _ui.update { it.copy(busy = false, access = r.valueOrNull() ?: it.access) }
            _message.value = r.code()
        }
    }

    fun recover(text: String, after: () -> Unit = {}) {
        val v = _ui.value.vault ?: return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true) }
            val r = session.recover(v, text)
            _ui.update { it.copy(busy = false, access = r.valueOrNull() ?: it.access) }
            if (r is NResult.Ok) { load(); after() } else _message.value = r.code()
        }
    }

    fun approve(d: DVaultDevice) {
        viewModelScope.launch {
            _message.value = session.approve(vaultId, d).code() ?: "approved"
            load()
        }
    }

    fun answerKey(q: VaultKeyQuestion, deny: Boolean, done: (Boolean) -> Unit) = done(session.confirmKey(vaultId, q.code, deny))

    fun closeRotate() = _ui.update { it.copy(rotateAsk = null, wrongRecovery = false) }

    fun recoveryNoted() = _ui.update { it.copy(recoveryKey = null) }

    /** [compared]: device → the number a person compared; [recovery]: the recovery key there is, typed once; [fresh]: a new one instead. */
    fun rotate(compared: Map<String, String> = emptyMap(), recovery: String? = null, fresh: Boolean = false) {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, wrongRecovery = false) }
            if (recovery != null && !session.sawRecovery(vaultId, recovery)) {
                _ui.update { it.copy(busy = false, wrongRecovery = true) }
                return@launch
            }
            val r = session.rotate(vaultId, compared, fresh)
            val ask = if (r.code() == NotizenVaultSession.CODE_DEVICES_CHECK) session.rotateAsked(vaultId) else null
            _ui.update { it.copy(busy = false, rotateAsk = ask, recoveryKey = r.valueOrNull()?.recoveryKey ?: it.recoveryKey) }
            if (ask != null) return@launch
            _message.value = r.code() ?: "rotated"
            repo.touched("notebooks")
            load()
        }
    }

    fun lock() {
        session.lock()
        _ui.update { it.copy(access = null, name = null) }
    }
}
