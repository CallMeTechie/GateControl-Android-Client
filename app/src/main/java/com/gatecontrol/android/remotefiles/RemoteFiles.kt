package com.gatecontrol.android.remotefiles

import android.content.Context
import android.net.Uri
import com.gatecontrol.android.R
import com.gatecontrol.android.remote.RemoteApi
import com.gatecontrol.android.remote.RemoteResult
import com.gatecontrol.android.terminal.TermPhase
import com.gatecontrol.android.terminal.TermSessions
import com.gatecontrol.android.terminal.TermUi
import com.gatecontrol.android.ui.remotefiles.FilesShareActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** A device whose files are to be opened; [confirm]: „Vor jeder Sitzung bestätigen“. */
data class FilesTarget(val id: Long, val name: String, val confirm: Boolean)

/**
 * The one file area of the app at a time, like [TermSessions] for the terminal. It lives in memory only: a rotation or a
 * trip to another app keeps it, the end of the process ends it. The page may close while transfers run; then
 * [FilesService] keeps the app alive, and with the last transfer the area ends. Never logs a ref, a name or a path.
 */
@Singleton
class RemoteFiles @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: RemoteApi,
    private val terminals: TermSessions,
    private val store: DownloadsStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phone = PhoneFiles(context)

    private val _session = MutableStateFlow<FilesSession?>(null)
    val session: StateFlow<FilesSession?> = _session.asStateFlow()

    /** Something is transferred or about to be: [FilesService] runs as long as this is true. */
    private val _work = MutableStateFlow(false)
    val work: StateFlow<Boolean> = _work.asStateFlow()

    /** The page is there (also behind another app); [pageId] says which one, an older one may end later. */
    var page = false
        private set
    private var pageId = 0

    /** Where and as whom files were being chosen when Android's dialog opened. Outlives the page, not the process. */
    var pickFor: Where? = null
    /** The language of the app; the page knows it. */
    @Volatile var locale: Locale = Locale.getDefault()

    /** The rows of the area that ended last, for the notification. */
    var lastRows: List<TransferUi> = emptyList()
        private set

    private var watch: Job? = null
    private var preparing = 0
    private var shared: List<Uri> = emptyList()

    /** Opens [t] or goes back to it; [ofTerminal]: beside the running terminal, with its ticket. Then start the page. */
    fun open(t: FilesTarget, ofTerminal: Boolean = false, share: List<Uri> = emptyList()) {
        page = true // it comes right after this
        val old = _session.value
        if (old != null && old.state.value.deviceId == t.id && !old.state.value.over) {
            offer(old, share)
            return
        }
        val text = old?.state?.value?.text?.takeIf { it.dirty }?.name
        if (old != null && old.state.value.deviceId != t.id && (old.transfers.active || preparing > 0 || text != null)) {
            // asked on the page of the device that is open
            old.core.go {
                val yes = old.core.ask<String>(
                    FilesAsk.Choice(
                        t(if (text != null) R.string.files_text_drop_title else R.string.files_other_title),
                        listOfNotNull(
                            text?.let { t(R.string.files_text_lost, it) },
                            if (old.transfers.active || preparing > 0) t(R.string.files_other_text, old.state.value.deviceName) else null,
                        ),
                        listOf(FilesAsk.Action("yes", t(R.string.files_other_do), danger = true)),
                    ),
                    keeps = true,
                )
                if (yes == "yes") start(t, ofTerminal, share)
            }
            return
        }
        start(t, ofTerminal, share)
    }

    private fun start(t: FilesTarget, ofTerminal: Boolean, share: List<Uri>) {
        end()
        // a ticket that may already be spent is tried once; without files beside the terminal it is one of its own
        val link = if (ofTerminal) terminals.filesRef()?.let { link(it, ofTerminal = true) } else null
        val core = FilesCore(t.id, t.name, link, scope) { locale }
        val s = FilesSession(core, store, ticket = { ticket(core, t) }, terminal = { terminals.insert(t.id, it) })
        _session.value = s
        watch = scope.launch {
            launch { terminals.ui.collect { u -> core.set { copy(terminal = writable(u, t.id)) } } }
            s.state.collect { settle() }
        }
        offer(s, share)
        s.begin()
    }

    private fun writable(u: TermUi?, id: Long): Boolean {
        val p = u?.phase ?: return false
        return u.deviceId == id && p !is TermPhase.Exited && p !is TermPhase.Failed && !(p is TermPhase.Ready && p.view)
    }

    private fun link(ref: String, ofTerminal: Boolean): FilesLink? {
        val (url, client) = api.relayClient() ?: return null
        return FilesLink(url, client, ref, ofTerminal)
    }

    /** A new ticket, only because the person opens the files. null: said on the page why not. */
    private suspend fun ticket(core: FilesCore, t: FilesTarget): FilesLink? {
        var confirmed = false
        var ask = t.confirm
        while (true) {
            if (ask) {
                val yes = core.ask<String>(
                    FilesAsk.Choice(t(R.string.files_confirm_title), listOf(t(R.string.files_confirm_text, t.name)), listOf(FilesAsk.Action("yes", t(R.string.files_open), primary = true))),
                    keeps = true,
                )
                if (yes != "yes") {
                    core.set { copy(declined = dir == null, fault = Fault("ended", null)) }
                    return null
                }
                confirmed = true
            }
            val code = when (val r = api.filesTicket(t.id, confirmed)) {
                is RemoteResult.Ok -> link(r.value, ofTerminal = false)?.let { return it } ?: "network"
                is RemoteResult.Failed -> r.code
                RemoteResult.Offline -> "network"
            }
            if (code == "confirm_required" && !confirmed) {
                ask = true
                continue
            }
            core.set { copy(fault = Fault(code, null, plugin = true)) }
            return null
        }
    }

    // ─── Files of the phone ───

    /** Does any device take files? Only then „Zu Server hochladen“ is in Android's share sheet. */
    fun offered(any: Boolean) = FilesShareActivity.setEnabled(context, any)

    /** Chosen in Android's dialog for the place [w] the person was in when it opened. */
    fun upload(uris: List<Uri>, w: Where) = send(w, uris) { phone.files(uris.filter { phone.allowed(it, shared = false) }, unnamed()) }

    fun uploadFolder(tree: Uri, w: Where) = send(w, listOf(tree)) { if (phone.allowed(tree, shared = false)) phone.folder(tree) else emptyList() }

    /** What another app shared goes up only here, after the person chose device and folder. */
    fun uploadShared() {
        val s = _session.value ?: return
        val uris = shared
        dropShared()
        send(s.core.here(), uris) { phone.files(uris.filter { phone.allowed(it, shared = true) }, unnamed()) }
    }

    fun dropShared() {
        shared = emptyList()
        _session.value?.core?.set { copy(share = null) }
    }

    private fun offer(s: FilesSession, uris: List<Uri>) {
        val ok = uris.filter { phone.allowed(it, shared = true) }
        if (ok.isEmpty()) return
        shared = ok
        s.core.set { copy(share = ShareUi(ok.size)) }
    }

    private fun unnamed() = context.getString(R.string.files_share_unnamed)

    private fun send(w: Where, uris: List<Uri>, read: () -> List<UpItem>) {
        val s = _session.value ?: return
        if (uris.isEmpty()) return
        preparing++
        settle()
        // the service holds the right to read them, also when the page is closed
        FilesService.start(context, uris)
        s.core.go {
            try {
                val items = withContext(Dispatchers.IO) { read() }
                if (_session.value === s) s.transfers.add(items, w)
            } catch (e: FilesFault) {
                s.core.tell(t(R.string.files_upload), s.core.why(e.code, false))
            } finally {
                preparing--
                settle()
            }
        }
    }

    // ─── Page and end ───

    /** → the number of this page, for [pageClosed]. */
    fun pageOpened(): Int {
        page = true
        return ++pageId
    }

    /**
     * The person leaves „Dateien“: the administrator ends first (that may be a question). Transfers go on in the
     * background. → the page may close.
     */
    suspend fun leave(): Boolean {
        val s = _session.value ?: return true
        if (!s.leaveRoot()) return false
        s.viewer.end()
        s.find.none()
        page = false
        dropShared()
        settle()
        return true
    }

    /** The page [id] is gone without [leave] (swiped away): then nothing goes on. Not when another one took its place. */
    fun pageClosed(id: Int) {
        if (id != pageId || !page) return
        page = false
        end()
    }

    /** Everything ends now: transfers, the area on the server, what is in memory. */
    fun end() {
        watch?.cancel()
        watch = null
        val s = _session.value
        _session.value = null
        shared = emptyList()
        pickFor = null
        lastRows = s?.state?.value?.transfers.orEmpty()
        s?.bye()
        _work.value = false
    }

    private fun settle() {
        val s = _session.value
        val busy = s != null && (preparing > 0 || s.state.value.transferring || s.transfers.active)
        if (busy && !_work.value) {
            _work.value = true
            FilesService.start(context, emptyList())
        } else if (!busy) {
            _work.value = false
            // nobody looks and nothing runs any more
            if (s != null && !page && s.state.value.asks.isEmpty()) {
                if (s.core.running == 0) end()
                // a deletion or the like comes to its end first
                else scope.launch {
                    delay(500)
                    if (_session.value === s) settle()
                }
            }
        }
    }
}
