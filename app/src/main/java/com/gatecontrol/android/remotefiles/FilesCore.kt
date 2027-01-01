package com.gatecontrol.android.remotefiles

import com.gatecontrol.android.R
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * What all parts of the file area share: the state, the requests, the questions and the role „Als Administrator“. All of
 * it runs on one thread ([scope]: the main thread). Follows the web page (`public/js/remote-files.js` of the server).
 */
class FilesCore(deviceId: Long, deviceName: String, @Volatile var link: FilesLink?, val scope: CoroutineScope, val locale: () -> Locale) {
    private val _state = MutableStateFlow(FilesState(deviceId, deviceName))
    val state: StateFlow<FilesState> = _state.asStateFlow()
    val now: FilesState get() = _state.value

    /** A short sentence for the person (and TalkBack). */
    val says = kotlinx.coroutines.channels.Channel<Words>(kotlinx.coroutines.channels.Channel.BUFFERED)

    private class Open(val ask: FilesAsk, val keeps: Boolean, val answer: CompletableDeferred<Any?>)

    private val open = mutableListOf<Open>()

    /** Changes that run: until they are through nobody becomes administrator or stops being it. */
    var running = 0
        private set
    private var era = 0
    var turn = 0
        private set

    /** Called when the role changed: [FilesFind] ends, uploads as root end. */
    var onRole: () -> Unit = {}

    fun set(change: FilesState.() -> FilesState) {
        _state.value = _state.value.change()
    }

    fun say(w: Words) {
        says.trySend(w)
    }

    fun here(dir: String? = now.dir): Where = Where(dir, now.root, turn)

    /** The same for something about an entry: found by a search it lies in another folder than the one that is shown. */
    fun hereOf(e: FEntry): Where = here(e.dir ?: now.dir)

    /** Does the page still show where [w] was? */
    fun shows(w: Where): Boolean = w.root == now.root && w.turn == turn && w.dir == now.dir

    fun ticket(): FilesLink = link ?: throw FilesFault("ended")

    /** The only way to ask for something in a folder. */
    suspend fun act(w: Where, op: String, vararg p: Pair<String, Any?>): JsonObject {
        // of a root that ended: what is left of it does not go on under the next one
        if (w.root && now.root && w.turn != turn) throw FilesFault("root_over")
        val body = json(*p)
        if (w.dir != null && !body.has("dir")) body.addProperty("dir", w.dir)
        return try {
            ticket().act(op, w.root, body)
        } catch (e: FilesFault) {
            lost(e.code, w)
            throw e
        }
    }

    /** Asked of the area itself (start, root_on, root_off, bye), never as administrator. */
    suspend fun area(op: String): JsonObject = asked { ticket().act(op, false, json()) }

    /** [password]: wiped when this returns, however it ends. */
    suspend fun rootOn(password: CharArray?): JsonObject = asked { ticket().rootOn(password) }

    private suspend fun asked(block: suspend () -> JsonObject): JsonObject = try {
        block()
    } catch (e: FilesFault) {
        lost(e.code, Where(null, false, turn))
        throw e
    }

    /** What a refusal says about the area itself. */
    fun lost(code: String, w: Where) {
        if (code in FilesLink.ENDS && !now.over) {
            setRoot(false)
            set { copy(over = true, busy = false, fault = Fault(code, dir), picked = emptySet(), bin = null, find = null, note = null) }
        }
        if (code == "root_over" && w.root && now.root && w.turn == turn) {
            setRoot(false)
            set { copy(bin = null, fault = Fault(code, dir)) }
        }
    }

    fun setRoot(on: Boolean) {
        if (on != now.root) {
            turn++
            // a question was asked for the role before; answered now it would mean something else
            open.filter { !it.keeps }.forEach { it.answer.complete(null) }
            set { copy(root = on, picked = emptySet(), by = if (by == (if (on) SortBy.SIZE else SortBy.OWNER)) SortBy.NAME else by) }
            onRole()
        }
    }

    /** A ticket of its own took the place of the one that ended. */
    fun renew(l: FilesLink) {
        link = l
        running = 0
        era++
        setRoot(false)
        set { copy(over = false, fault = null, opening = true) }
    }

    /** Something that changes and takes a while. */
    suspend fun <T> during(block: suspend () -> T): T {
        running++
        val mine = era
        try {
            return block()
        } finally {
            if (mine == era) running--
        }
    }

    /** „Trotzdem beenden“: what hangs does not count any more. */
    fun forget() {
        running = 0
        era++
    }

    // ─── Questions ───

    /** Asks and waits; null: cancelled. [keeps]: it belongs to a transfer, not to the role that is shown. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> ask(a: FilesAsk, keeps: Boolean = false): T? {
        val o = Open(a, keeps, CompletableDeferred())
        open += o
        set { copy(asks = open.map { it.ask }) }
        try {
            return o.answer.await() as T?
        } finally {
            open -= o
            set { copy(asks = open.map { it.ask }) }
        }
    }

    fun answer(id: Long, value: Any?) {
        open.firstOrNull { it.ask.id == id }?.answer?.complete(value)
    }

    /** Nobody is there any more to answer. */
    fun close() {
        open.toList().forEach { it.answer.complete(null) }
    }

    suspend fun tell(title: Words, vararg lines: Words) {
        ask<String>(FilesAsk.Choice(title, lines.toList()))
    }

    suspend fun sure(title: Words, line: Words, label: Words, names: List<FEntry> = emptyList(), warn: Boolean = false): Boolean =
        ask<String>(FilesAsk.Choice(title, listOf(line), listOf(FilesAsk.Action("yes", label, danger = true)), names, warn)) == "yes"

    // ─── Words ───

    fun why(code: String, root: Boolean): Words = t(
        when {
            root && code == "denied" -> R.string.files_err_denied_root
            root && code == "no_trash" -> R.string.files_err_no_trash_root
            root && code == "account_lost" -> R.string.files_err_account_lost_root
            else -> FilesText.error(code)
        },
    )

    fun fault(code: String, name: String?, w: Where): Words = if (name == null) why(code, w.root) else Words.Join(listOf(p("„$name“:"), why(code, w.root)))

    fun num(n: Number): String = FilesKit.count(n, locale())

    /** What became of rights and owner, when it is not what was meant. */
    fun notes(root: Int, special: Int, group: Int = 0, given: Int = 0): List<Words> = listOfNotNull(
        if (root > 0) n(R.plurals.files_stays_root, root) else null,
        if (special > 0) n(R.plurals.files_special_gone, special) else null,
        if (group > 0) n(R.plurals.files_group_gone, group) else null,
        if (given > 0) n(R.plurals.files_paste_given, given) else null,
    )

    /** Starts something the person asked for; a fault nobody caught becomes a sentence, never a crash. */
    fun go(block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: FilesFault) {
            if (!now.over) tell(t(R.string.files_fault_title), why(e.code, now.root))
        }
    }
}
