package com.gatecontrol.android.remotefiles

import com.gatecontrol.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the choice of a folder shows. */
data class BrowseUi(val dir: String? = null, val crumbs: List<Crumb> = emptyList(), val folders: List<FEntry> = emptyList(), val loading: Boolean = true, val fault: Words? = null, val becomes: String? = null)

/** „Kopieren nach …“: the folders of the device, one level at a time. */
class FolderBrowser(private val core: FilesCore, private val w: Where) {
    private val _ui = MutableStateFlow(BrowseUi())
    val ui: StateFlow<BrowseUi> = _ui.asStateFlow()
    private var job: Job? = null

    fun open(dir: String?) {
        if (dir == null) return
        job?.cancel()
        _ui.value = _ui.value.copy(loading = true)
        job = core.scope.launch {
            _ui.value = try {
                val l = FilesJson.listing(core.act(w.copy(dir = dir), "list")) ?: throw FilesFault("other")
                val all = l.entries.filter { it.isFolder && (core.now.hidden || !it.hidden) }
                BrowseUi(l.dir, l.crumbs, FilesKit.sort(all, SortBy.NAME, false, core.locale()), loading = false, becomes = l.becomes)
            } catch (e: FilesFault) {
                // where it stood still counts, there is a way back
                _ui.value.copy(loading = false, folders = emptyList(), fault = core.fault(e.code, null, w))
            }
        }
    }

    fun into(e: FEntry) = open(_ui.value.dir?.let { FilesKit.within(it, e.id) })
    fun back() {
        _ui.value = _ui.value.copy(fault = null)
        open(_ui.value.dir)
    }
}

/**
 * One device's files as the person works with them: folder, bin, search, changes, „Als Administrator“; the transfers are
 * in [FilesTransfers], text and pictures in [FilesViewer]. The order of the requests, the questions and the words follow
 * the web page (`public/js/remote-files.js`); the server decides everything, this only asks.
 */
class FilesSession(
    val core: FilesCore,
    store: FilesStore,
    /** A new ticket for the same device, only when the person asks for one. */
    private val ticket: suspend () -> FilesLink?,
    /** Text into the terminal of this device; false: it is not connected. */
    private val terminal: (String) -> Boolean = { false },
    pictures: PictureDecoder = AndroidPictures,
) {
    val state: StateFlow<FilesState> = core.state
    val transfers = FilesTransfers(core, store, ::refresh)
    val find = FilesFind(core)
    val viewer = FilesViewer(core, transfers, ::after, ::reopen, pictures)
    private var load = 0
    private var started = false

    private val s: FilesState get() = core.now

    init {
        core.onRole = {
            find.none()
            transfers.endRoot()
            if (!s.root) viewer.endRoot()
        }
    }

    // ─── Folder ───

    fun begin() {
        core.go { if (core.link == null) reopenNow(null) else start(null) }
    }

    /** The first request with a ticket. [to]: go on there, not where the server would begin. */
    private suspend fun start(to: String?) {
        core.set { copy(opening = true, fault = null) }
        val r = try {
            FilesJson.started(core.area("start")) ?: throw FilesFault("other")
        } catch (e: FilesFault) {
            // the files beside this terminal are over (or never were): a ticket of their own, this one time
            if (e.code == "ended" && core.link?.ofTerminal == true && !started) {
                started = true
                return reopenNow(to)
            }
            return core.set { copy(opening = false, fault = Fault(e.code, null)) }
        }
        started = true
        core.setRoot(false)
        core.set { copy(opening = false, home = r.home, write = r.write, sudo = r.sudo, account = r.account, over = false) }
        open(to ?: r.dir)
    }

    /** „Neu öffnen“ after the end: a new ticket. Never by itself in a loop. */
    fun reopen() {
        core.go { reopenNow(s.dir) }
    }

    private suspend fun reopenNow(to: String?) {
        core.set { copy(opening = true, fault = null) }
        val link = ticket()
        if (link == null) {
            core.set { copy(opening = false, over = true, fault = fault ?: Fault("ended", null)) }
            return
        }
        core.renew(link)
        start(to)
    }

    fun openFolder(dir: String) {
        core.go { open(dir) }
    }

    suspend fun open(dir: String) {
        val n = ++load
        val w = core.here(dir)
        find.none()
        core.set { copy(bin = null, busy = true) }
        try {
            val l = FilesJson.listing(core.act(w, "list")) ?: throw FilesFault("other")
            if (n != load) return
            core.set {
                val same = this.dir == l.dir
                copy(
                    dir = l.dir, crumbs = l.crumbs, entries = l.entries, free = l.free, more = l.more, owner = l.owner, ask = l.ask, way = l.way, fault = null,
                    picked = if (same) picked.filterTo(mutableSetOf()) { id -> l.entries.any { it.id == id } } else emptySet(),
                )
            }
        } catch (e: FilesFault) {
            if (n == load && !s.over) core.set { copy(fault = Fault(e.code, dir), picked = emptySet()) }
        } finally {
            if (n == load) core.set { copy(busy = false) }
        }
    }

    fun reload() {
        core.go { refresh() }
    }

    suspend fun refresh() {
        val dir = s.dir ?: return start(null)
        when {
            s.over -> Unit
            s.find != null -> find.again()
            s.bin == null -> open(dir)
            else -> loadBin()
        }
    }

    /** After a fault: once more where it went wrong; after a long rest from the start. */
    fun retry() {
        val f = s.fault ?: return
        core.go { if (f.dir != null && f.code != "idle") open(f.dir) else start(null) }
    }

    /** Show what is there now, when the page still shows where it was done. */
    private suspend fun after(w: Where) {
        if (s.find != null && w.root == s.root) return find.again()
        if (s.fault == null && w.root == s.root && w.dir == s.dir) refresh()
    }

    fun enter(e: FEntry) {
        val dir = e.dir ?: s.dir ?: return
        openFolder(FilesKit.within(dir, e.id))
    }

    /** A tap on an entry. Nothing is ever run or handed to another app. */
    fun use(e: FEntry) {
        when {
            e.isFolder -> enter(e)
            e.maybeText -> viewer.text(e)
            e.maybePicture -> viewer.picture(e)
            e.isFile -> transfers.download(e)
            else -> core.go { core.tell(p(e.name), t(if (e.type == "link") R.string.files_link_gone else R.string.files_err_not_file)) }
        }
    }

    /** One folder up; false: there is none, the page closes. */
    fun up(): Boolean {
        val c = s.crumbs
        if (s.over || c.size < 2 || s.dir == s.home) return false
        openFolder(c[c.size - 2].dir)
        return true
    }

    fun sort(by: SortBy) = core.set { copy(desc = if (this.by == by) !desc else false, by = by) }
    fun toggleHidden() = core.set { copy(hidden = !hidden, picked = emptySet()) }
    fun pick(id: String) = core.set { copy(picked = if (id in picked) picked - id else picked + id) }
    fun pickAll(ids: Collection<String>) = core.set { copy(picked = if (picked.containsAll(ids)) emptySet() else ids.toSet()) }
    fun pickNone() = core.set { copy(picked = emptySet()) }

    /** The entries as they are shown. */
    fun shown(st: FilesState): List<FEntry> = FilesKit.sort(st.entries.filter { st.hidden || !it.hidden }, st.by, st.desc, core.locale())

    // ─── Changing ───

    fun newFolder() {
        val w = core.here()
        core.go {
            val name = askName(t(R.string.files_new_folder), "", t(R.string.files_create)) ?: return@go
            try {
                val r = FilesJson.finished(core.during { core.act(w, "mkdir", "name" to name) })
                val notes = core.notes(r.root, r.special, r.group)
                after(w)
                if (notes.isNotEmpty()) core.tell(p(name), *notes.toTypedArray())
            } catch (e: FilesFault) {
                core.tell(t(R.string.files_new_folder), core.fault(e.code, name, w))
            }
        }
    }

    private suspend fun askName(title: Words, value: String, label: Words): String? =
        core.ask<String>(FilesAsk.Name(title, value, label))?.takeIf { FilesKit.nameFault(it) == null }

    fun rename(e: FEntry) {
        val w = core.hereOf(e)
        core.go {
            val name = askName(t(R.string.files_rename), e.name, t(R.string.files_rename)) ?: return@go
            if (name != e.name) renameNow(w, e, name, null)
        }
    }

    private suspend fun renameNow(w: Where, e: FEntry, name: String, confirm: String?) {
        try {
            core.during { core.act(w, "rename", "id" to e.id, "name" to name, "confirm" to confirm) }
        } catch (x: FilesFault) {
            if (x.code != "system" || confirm != null) return core.tell(t(R.string.files_rename), core.fault(x.code, e.name, w))
            val typed = typeName(e.name, t(R.string.files_system_rename_title, e.name), t(R.string.files_rename)) ?: return
            return renameNow(w, e, name, typed)
        }
        unpick(w)
        after(w)
    }

    private fun unpick(w: Where) {
        if (w.dir == s.dir && w.root == s.root) pickNone()
    }

    private suspend fun typeName(name: String, title: Words, label: Words): String? =
        core.ask<String>(FilesAsk.TypeName(title, name, label))?.takeIf { it == name }

    fun remove(list: List<FEntry>) {
        if (list.isEmpty()) return
        val w = core.hereOf(list[0])
        core.go {
            // when it cannot say: the answer to the deletion does
            val has = try {
                FilesJson.hasBin(core.act(w, "has_bin"))
            } catch (_: FilesFault) {
                HasBin(bin = true, whose = null, forever = null)
            }
            if (w.turn != core.turn || s.over) return@go // the role changed while it was asked
            when {
                has.bin -> {
                    // a folder of somebody else in there goes into the bin of root
                    val his = has.whose?.takeIf { name -> list.none { it.type == "dir" && it.owner != name } }
                    val forever = core.ask<Boolean>(FilesAsk.Delete(n(R.plurals.files_del_title, list.size, list[0].name), list, his, mayForever = has.forever != false)) ?: return@go
                    removeNow(w, list, forever, null, has.forever == true)
                }
                w.root && has.forever != true -> core.tell(t(R.string.files_no_bin_root), core.why("no_trash", true))
                else -> noBin(w, list, null)
            }
        }
    }

    private suspend fun noBin(w: Where, list: List<FEntry>, confirm: String?) {
        val title = if (list.size == 1) t(R.string.files_del_forever_one, list[0].name) else n(R.plurals.files_del_title, list.size, list[0].name)
        if (core.sure(title, t(R.string.files_no_bin_text), t(R.string.files_delete_forever), list, warn = true)) removeNow(w, list, true, confirm)
    }

    private class Sum(val all: Int) {
        val done = mutableListOf<String>()
        val failed = mutableListOf<Pair<String, String>>()
        val kept = mutableListOf<String>()
        var error: String? = null
    }

    /** A request over many entries in pieces the server takes; one that does not go through ends it, what the ones before did is not lost. */
    private suspend fun inPieces(w: Where, op: String, ids: List<String>, vararg a: Pair<String, Any?>): Sum {
        val sum = Sum(ids.size)
        var left = ids
        try {
            core.during {
                while (left.isNotEmpty()) {
                    if (left.size < sum.all) core.set { copy(note = t(R.string.files_working, core.num(sum.all - left.size), core.num(sum.all))) }
                    val some = FilesKit.pieces(left)[0]
                    val r = FilesJson.outcome(core.act(w, op, *a, "ids" to some))
                    sum.done += r.done
                    sum.failed += r.failed
                    sum.kept += r.kept
                    if (r.error != null) {
                        core.lost(r.error, w)
                        throw FilesFault(r.error)
                    }
                    // rest: the server did not begin with these any more. Only what was asked, so that it comes to an end
                    val next = r.rest.filter { it in some }
                    if (next.size == some.size) delay(500)
                    left = next + left.drop(some.size)
                }
            }
        } catch (e: FilesFault) {
            sum.error = e.code
        } finally {
            core.set { copy(note = null) }
        }
        return sum
    }

    private fun partly(done: Int, all: Int, code: String, w: Where): Words =
        j(if (all > 1) t(R.string.files_partly, core.num(done), core.num(all)) else null, core.why(code, w.root))

    /** [may]: as root it may be deleted for good without a bin, with the rights of the account. */
    private suspend fun removeNow(w: Where, list: List<FEntry>, forever: Boolean, confirm: String?, may: Boolean = false) {
        val of = list.associateBy { it.id }
        val r = inPieces(w, "remove", list.map { it.id }, "forever" to forever, "confirm" to confirm)
        fun with(code: String) = r.failed.filter { it.second == code }.mapNotNull { of[it.first] }
        unpick(w)
        after(w)
        val system = with("system")
        // as administrator nothing is deleted without the bin (but over the rights of an account): there is nothing to ask
        val asks = !forever && (!w.root || may)
        val noBin = if (asks) with("no_trash") else emptyList()
        val rest = r.failed.filter { it.second != "system" && (!asks || it.second != "no_trash") }
        if (r.done.isNotEmpty()) core.say(n(if (forever && r.kept.isEmpty()) R.plurals.files_deleted else R.plurals.files_put_away, r.done.size))
        r.error?.let { core.tell(t(R.string.files_del_failed), partly(r.done.size, r.all, it, w)) }
        if (r.error == null && rest.isNotEmpty()) core.tell(t(R.string.files_del_failed), *failures(rest, of, w))
        // others may write there: it is only in the bin, to be looked at first
        if (r.kept.isNotEmpty()) core.tell(n(R.plurals.files_put_away, r.kept.size), n(R.plurals.files_del_kept, r.kept.size))
        if (r.error != null || w.turn != core.turn) return
        if (noBin.isNotEmpty()) noBin(w, noBin, confirm)
        system.firstOrNull()?.takeIf { confirm == null || list.size > 1 }?.let { e ->
            val typed = typeName(e.name, t(R.string.files_system_title, e.name), t(R.string.files_delete)) ?: return
            removeNow(w, listOf(e), forever, typed, may)
        }
    }

    private fun failures(l: List<Pair<String, String>>, of: Map<String, FEntry>, w: Where): Array<Words> =
        (l.take(5).map { core.fault(it.second, of[it.first]?.name, w) } + listOfNotNull(if (l.size > 5) n(R.plurals.files_and_more, l.size - 5) else null)).toTypedArray()

    // ─── Copying and moving ───

    fun paste(list: List<FEntry>, move: Boolean) {
        if (list.isEmpty()) return
        val w = core.hereOf(list[0])
        core.go {
            val title = if (list.size == 1) t(if (move) R.string.files_paste_name_move else R.string.files_paste_name_copy, list[0].name)
            else n(if (move) R.plurals.files_paste_many_move else R.plurals.files_paste_many_copy, list.size)
            val browse = FolderBrowser(core, w).also { it.open(w.dir) }
            val to = core.ask<String>(FilesAsk.Folder(title, t(if (move) R.string.files_paste_here_move else R.string.files_paste_here_copy), browse)) ?: return@go
            pasteNow(w, list, to, move, null)
        }
    }

    /** It goes on only while the app asks; closed, it stands still and what is not finished goes. */
    private suspend fun pasteNow(w: Where, list: List<FEntry>, to: String, move: Boolean, confirm: String?) {
        val of = list.associateBy { it.id }
        val row = transfers.pasting(n(if (move) R.plurals.files_pasting_move else R.plurals.files_pasting_copy, list.size), move, w)
        val done = mutableListOf<String>()
        val failed = mutableListOf<Pair<String, String>>()
        val kept = mutableListOf<String>()
        var at = 0
        var tight = 0
        var root = 0
        var special = 0
        var group = 0
        var given = 0
        var always: String? = null
        var error: String? = null
        try {
            core.during {
                for (piece in FilesKit.pieces(list.map { it.id })) {
                    if (row.stopped) break
                    val job = FilesJson.key(core.act(w, "paste", "ids" to piece, "to" to to, "move" to move, "confirm" to confirm, "taken" to (always ?: "ask")), "job") ?: throw FilesFault("other")
                    row.onStop = { core.scope.launch { try { core.act(w, "paste_stop", "job" to job) } catch (_: FilesFault) { /* it ends by itself */ } } }
                    if (row.stopped) row.onStop()
                    var answer: com.google.gson.JsonObject? = null
                    var tries = 0
                    while (true) {
                        val r = try {
                            FilesJson.paste(core.act(w, "paste_go", "job" to job, "answer" to answer)) ?: throw FilesFault("other")
                        } catch (e: FilesFault) {
                            // no reception: the server waits two minutes for the next question
                            if (row.stopped || (e.code != "busy" && (e.code != "offline" || tries > 5))) throw e
                            delay(if (e.code == "busy") 2000 else FilesKit.backoff(tries) ?: 30_000)
                            tries++
                            continue
                        }
                        tries = 0
                        answer = null
                        row.progress(r, at, list.size)
                        if (r.state == "done") {
                            done += r.done
                            failed += r.failed
                            kept += r.kept
                            at += r.of
                            tight += r.tight
                            root += r.root
                            special += r.special
                            group += r.group
                            given += r.given
                            if (r.error != null) {
                                core.lost(r.error, w)
                                throw FilesFault(r.error)
                            }
                            break
                        }
                        if (r.state == "ask") {
                            val v = askTaken(w, job, of[r.asks]?.name ?: "?", list.size > 1) ?: TakenAnswer("skip", false)
                            if (v.all) always = v.taken
                            answer = json("taken" to v.taken, "all" to v.all)
                        }
                    }
                }
            }
        } catch (e: FilesFault) {
            error = e.code
        } finally {
            row.end()
        }
        if (done.isNotEmpty() && s.bin == null && s.fault == null && !s.over && s.root == w.root && (s.dir == w.dir || s.dir == to)) {
            if (move) unpick(w)
            refresh()
        }
        if (done.isNotEmpty()) core.say(n(if (move) R.plurals.files_paste_done_move else R.plurals.files_paste_done_copy, done.size))
        val bad = failed.filter { it.second != "system" }
        val says = failures(bad, of, w).toMutableList()
        if (kept.isNotEmpty()) says += j(t(R.string.files_paste_kept, of[kept[0]]?.name ?: "?"), if (kept.size > 1) n(R.plurals.files_and_more, kept.size - 1) else null)
        if (tight > 0) says += n(R.plurals.files_paste_tight, tight)
        says += core.notes(root, special, group, given)
        if (error != null && error != "stopped" && !row.stopped) says += partly(done.size, list.size, error, w)
        if (says.isNotEmpty()) core.tell(t(if (move) R.string.files_move_short else R.string.files_copy_short), *says.toTypedArray())
        val e = failed.firstOrNull { it.second == "system" }?.let { of[it.first] } ?: return
        if (w.turn != core.turn || confirm != null || s.over) return
        val typed = typeName(e.name, t(R.string.files_system_move, e.name), t(R.string.files_paste_here_move)) ?: return
        pasteNow(w, listOf(e), to, move, typed)
    }

    /** While the person thinks, the server wants to be asked: after two minutes of silence it gives up. */
    private suspend fun askTaken(w: Where, job: String, name: String, many: Boolean): TakenAnswer? {
        val alive = core.scope.launch {
            while (true) {
                delay(30_000)
                try {
                    core.act(w, "paste_go", "job" to job)
                } catch (_: FilesFault) {
                    // the next answer finds out
                }
            }
        }
        try {
            return core.ask(FilesAsk.Taken(name, many), keeps = true)
        } finally {
            alive.cancel()
        }
    }

    // ─── Rights ───

    fun rights(e: FEntry) {
        val w = core.hereOf(e)
        core.go { showRights(w, e) }
    }

    private suspend fun showRights(w: Where, e: FEntry) {
        val r = try {
            FilesJson.rights(core.act(w, "rights", "id" to e.id)) ?: throw FilesFault("other")
        } catch (x: FilesFault) {
            return core.tell(t(R.string.files_rights), core.fault(x.code, e.name, w))
        }
        if (w.turn != core.turn) return
        val mode = core.ask<Int>(FilesAsk.RightsOf(e, r, s.write, s.sudo && !s.root)) ?: return
        if (mode == r.mode || !r.mine || !s.write) return
        setRights(w, e, r, mode, special = mode and r.mode.inv() and 3072 != 0, login = false, confirm = null)
    }

    /** The server asks for what the person has to agree to: a folder of the system, or that nobody gets in any more. */
    private suspend fun setRights(w: Where, e: FEntry, r: Rights, mode: Int, special: Boolean, login: Boolean, confirm: String?) {
        try {
            core.during { core.act(w, "chmod", "id" to e.id, "mode" to mode, "seen" to r.mode, "special" to special.takeIf { it }, "login" to login.takeIf { it }, "confirm" to confirm) }
        } catch (x: FilesFault) {
            if (x.code == "system" && confirm == null) {
                val typed = typeName(e.name, t(R.string.files_rights_system, e.name), t(R.string.files_rights_do)) ?: return
                return setRights(w, e, r, mode, special, login, typed)
            }
            if (x.code == "login" && !login) {
                if (!core.sure(t(R.string.files_rights_login_title), t(R.string.files_rights_login), t(R.string.files_rights_login_do), warn = true)) return
                return setRights(w, e, r, mode, special, true, confirm)
            }
            core.tell(t(R.string.files_rights), core.fault(x.code, e.name, w))
            if (x.code == "changed") showRights(w, e)
            return
        }
        core.say(t(R.string.files_rights_done, e.name))
        after(w)
    }

    // ─── Bin ───

    fun openBin() {
        if (s.dir == null) return
        find.none()
        core.go { loadBin() }
    }

    private suspend fun loadBin() {
        val w = core.here()
        core.set { copy(busy = true, picked = emptySet()) }
        try {
            val b = FilesJson.binList(core.act(w, "bin")) ?: throw FilesFault("other")
            if (core.shows(w)) core.set { copy(bin = b.items, unread = b.unread, fault = null) }
        } catch (e: FilesFault) {
            if (!s.over && core.shows(w)) core.set { copy(fault = Fault(e.code, dir), bin = null) }
        } finally {
            core.set { copy(busy = false) }
        }
    }

    fun closeBin() {
        val dir = s.dir ?: return
        openFolder(dir)
    }

    fun restore(i: BinItem) = binDo("restore", listOf(i))

    fun removeForever(i: BinItem) {
        core.go {
            if (core.sure(n(R.plurals.files_del_title, 1, i.name), t(R.string.files_forever_text), t(R.string.files_delete_forever))) binNow(core.here(), "remove", listOf(i))
        }
    }

    fun emptyBin() {
        val items = s.bin ?: return
        val w = core.here()
        core.go {
            if (!core.sure(t(R.string.files_bin_empty), n(R.plurals.files_bin_empty_text, items.size), t(R.string.files_bin_empty))) return@go
            try {
                val r = FilesJson.outcome(core.during { core.act(w, "bin_do", "what" to "empty") })
                refresh()
                if (r.failed.isNotEmpty()) core.tell(t(R.string.files_bin), *failures(r.failed, items.associate { it.id to it.entry }, w))
            } catch (e: FilesFault) {
                core.tell(t(R.string.files_bin), core.why(e.code, w.root))
            }
        }
    }

    private fun binDo(what: String, items: List<BinItem>) {
        val w = core.here()
        core.go { binNow(w, what, items) }
    }

    private suspend fun binNow(w: Where, what: String, items: List<BinItem>) {
        val r = inPieces(w, "bin_do", items.map { it.id }, "what" to what)
        after(w)
        if (what == "restore" && r.done.isNotEmpty()) core.say(n(R.plurals.files_restored, r.done.size))
        when {
            r.error != null -> core.tell(t(R.string.files_bin), partly(r.done.size, r.all, r.error!!, w))
            r.failed.isNotEmpty() -> core.tell(t(R.string.files_bin), *failures(r.failed, items.associate { it.id to it.entry }, w))
        }
    }

    // ─── „Als Administrator“ ───

    fun becomeRoot() {
        core.go { rise(null) }
    }

    private suspend fun rise(password: CharArray?) {
        if (core.running > 0) {
            password?.fill('\u0000')
            return core.tell(t(R.string.files_root_open), t(R.string.files_root_running))
        }
        // an end that is still to be told must not hit the role that begins now; root_on ends the one before by itself
        owesRootOff = false
        rootOff?.cancelAndJoin()
        val dir = s.fault?.dir ?: s.dir
        core.set { copy(busy = true) }
        try {
            // sent once and never again, also not after a fault of the line
            core.rootOn(password)
        } catch (e: FilesFault) {
            core.set { copy(busy = false) }
            when {
                s.over -> Unit
                e.code == "password_needed" && password == null -> askPassword(null)
                e.code == "password_wrong" && (e.left ?: 0) > 0 -> askPassword(n(R.plurals.files_root_wrong, e.left!!))
                e.code == "password_wrong" -> core.tell(t(R.string.files_root_open), t(R.string.files_root_wrong_last))
                e.code == "sudo_wait" -> core.tell(t(R.string.files_root_open), n(R.plurals.files_root_wait, (e.wait ?: 1).coerceAtLeast(1)))
                else -> core.tell(t(R.string.files_root_open), core.why(e.code, false))
            }
            return
        } finally {
            password?.fill('\u0000')
        }
        core.set { copy(busy = false) }
        core.setRoot(true)
        core.say(t(R.string.files_root_strip))
        dir?.let { open(it) }
    }

    private suspend fun askPassword(wrong: Words?) {
        val v = core.ask<CharArray>(FilesAsk.Password(s.account.orEmpty(), wrong)) ?: return
        if (v.isEmpty()) return
        rise(v)
    }

    /** → true: nobody is administrator any more. */
    suspend fun leaveRoot(): Boolean {
        if (!s.root) return true
        val edit = s.text
        val yes = when {
            core.running > 0 -> core.sure(t(R.string.files_root_end_label), t(R.string.files_root_running_end), t(R.string.files_root_end_anyway))
            edit != null && edit.w.root && edit.dirty -> core.sure(t(R.string.files_root_end_label), t(R.string.files_text_lost, edit.name), t(R.string.files_root_end))
            transfers.rootActive -> core.sure(t(R.string.files_root_end_label), t(R.string.files_leave_root_text), t(R.string.files_root_end))
            else -> true
        }
        if (!yes) return !s.root
        if (s.text?.w?.root == true || s.picture?.w?.root == true) viewer.end()
        transfers.endRoot()
        core.forget()
        try {
            core.area("root_off")
        } catch (e: FilesFault) {
            if (s.over) return true
            core.tell(t(R.string.files_root_end_label), core.why(e.code, false))
            return false
        }
        core.setRoot(false)
        return true
    }

    /**
     * The app was away for too long: the role ends without a question, with everything that was begun in it. The page says
     * why. No reception: the role is over here at once, the server is told as soon as it can be reached.
     */
    fun loseRoot(): Job = core.go {
        if (!s.root) return@go
        transfers.endRoot("root_away")
        core.forget()
        val dir = s.dir
        core.setRoot(false)
        core.set { copy(bin = null) }
        core.scope.launch { core.tell(t(R.string.files_root_over_title), t(R.string.files_err_root_away)) }
        owesRootOff = true
        tellRootOff().join()
        if (dir != null && !s.over && !s.root && s.text == null) open(dir)
    }

    /** The role is over here and the server does not know yet. */
    private var owesRootOff = false
    private var rootOff: Job? = null

    /** Tells the server, a few minutes long; once more when the page comes to the front ([front]). */
    private fun tellRootOff(): Job {
        rootOff?.takeIf { it.isActive }?.let { return it }
        return core.go {
            var tries = 0
            while (owesRootOff && !s.over && !s.root) {
                try {
                    core.area("root_off")
                    owesRootOff = false
                } catch (e: FilesFault) {
                    if (!FilesKit.again(e.code)) owesRootOff = false
                    else delay(FilesKit.backoff(tries++) ?: break)
                }
            }
        }.also { rootOff = it }
    }

    /** The page is in front again: what could not be said before is said now, without waiting for the next try. */
    fun front() {
        if (!owesRootOff) return
        rootOff?.cancel()
        rootOff = null
        tellRootOff()
    }

    fun endRoot() {
        core.go {
            if (leaveRoot() && !s.over) (s.fault?.dir ?: s.dir)?.let { open(it) }
        }
    }

    // ─── Into the terminal ───

    /** The paths as words for the line that is being typed. Nothing is run: that is up to the person. → it is there. */
    fun insertPath(list: List<FEntry>): Boolean {
        val words = list.take(100).map { FilesKit.shellPath(it.dir ?: s.dir ?: return false, it.id) }
        if (words.isEmpty()) return false
        if (!terminal(words.joinToString(" ") + " ")) {
            core.go { core.tell(n(R.plurals.files_path_insert, list.size), t(R.string.files_path_offline)) }
            return false
        }
        return true
    }

    // ─── The end ───

    /** The page is closed and nothing runs any more: the connection to the device goes now, not after half an hour. */
    fun bye() {
        viewer.end()
        find.none()
        transfers.stopAll()
        core.close()
        val link = core.link
        if (s.over || link == null) return
        core.scope.launch {
            try {
                link.bye()
            } catch (e: CancellationException) {
                throw e
            } catch (_: FilesFault) {
                // gone
            }
        }
    }
}
