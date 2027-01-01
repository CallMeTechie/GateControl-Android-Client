package com.gatecontrol.android.drive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.data.atOneMoment
import com.gatecontrol.android.data.dataOwner
import com.gatecontrol.android.data.holds
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.scan.MediaScanJson
import com.gatecontrol.android.support.CrashReports
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Uploads and downloads of the Drive tab. Uploads run one after the other in the app's scope, so they go on while the
 * person browses elsewhere: a picked file is copied to the cache (its SHA-256 on the way), `uploads/check` skips a
 * file that is there already, a name that is taken waits for the person's choice (new version, keep both, skip),
 * then the file goes up (resumable) and `uploads/commit` makes it a file. Downloads land in
 * `cacheDir/drive-open/<node>-<rev>/<name>` for opening or sharing through the FileProvider (pruned after a day).
 */
@Singleton
class DriveTransfers @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: DriveApi,
    private val previews: DrivePreviews,
    private val local: DriveLocal,
    private val live: DriveLive,
    private val dates: DriveTakenAt,
    private val network: DriveUploadNetwork,
    /** "Offline verfügbar": the copies kept on this phone open from there. */
    private val offline: DriveOfflineStore,
    private val setup: SetupRepository,
) : KeepsSignInData, HoldsUnsent {
    enum class State { QUEUED, RUNNING, CONFLICT, DONE, SAME, SKIPPED, FAILED }

    data class Upload(
        val id: Long,
        val name: String,
        val folderId: Long,
        val total: Long,
        val sent: Long = 0,
        val state: State = State.QUEUED,
        val code: String? = null,
        /** Drive had a newer state meanwhile: it lies beside that one under this name. */
        val beside: String? = null,
        /** Refused, but the copy is still on the phone: [retry] sends it again. */
        val kept: Boolean = false,
        /** Nobody knows whose it is ([DriveWritten.WHOSE]): [name] is empty then, only when it was written is said. */
        val writtenMs: Long? = null,
    )

    /**
     * One upload: a picked [uri] (copied first) or a [file] written through the Files app. [onExists] answers a taken
     * name without asking (`version` | `rename`); [onDone] hears the new file (null: failed or skipped).
     */
    private class Job(
        val id: Long,
        val uri: Uri?,
        val folderId: Long,
        var file: File? = null,
        var name: String = "",
        var mime: String? = null,
        var mtime: Long? = null,
        var sha: String? = null,
        val onExists: String? = null,
        val onDone: ((DNode?) -> Unit)? = null,
        /** Recognised text of a scan, sent with the commit (searchable). */
        val text: String? = null,
        /** An empty file is dropped unless the server takes empty files (a "save as" closed without content). */
        val dropEmpty: Boolean = false,
        /** Drive 1.14 (D4): the new file may get the filing suggestion; [scan]: it is a scan from the app. */
        val propose: Boolean = false,
        val scan: Boolean = false,
        /** Kept in [DriveWritten] under this id: it is nowhere else. */
        val kept: String? = null,
        /** A change of this file, made from its revision [baseRev] ([DriveWritten.Entry]). */
        val nodeId: Long? = null,
        @Volatile var baseRev: Int? = null,
        /** An answer to the commit never came: look whether it is there before sending it again. */
        @Volatile var sent: Boolean = false,
        /** The how manieth upload id ([stuck]), and how often and since when the present one is stuck. */
        @Volatile var round: Int = 0,
        @Volatile var stuckTries: Int = 0,
        @Volatile var stuckSince: Long = 0,
        /** Broke off in the middle of the file, in this run. */
        @Volatile var cuts: Int = 0,
        /** Whoever was signed in when it was picked: it goes up under this sign-in or not at all. */
        @Volatile var signIn: SignIn,
        /** [SignIn.owner] of it; empty: nobody knew who was signed in ([whose]). */
        @Volatile var owner: String = signIn.owner,
        /** [SetupRepository.revision] then: unchanged, it is still the same sign-in. */
        val revision: Long = -1,
    )

    /** [now] and [revision] of one moment. */
    private fun whose(job: Job, now: SignIn, revision: Long): DriveWritten.Whose =
        if (job.owner.isEmpty() && job.revision == revision) DriveWritten.Whose.MINE
        else DriveWritten.whose(job.owner, DriveWritten.tokenKey(job.signIn), now)

    /** From now on [job] is the sign-in [now]'s. */
    private fun adopt(job: Job, now: SignIn) {
        job.signIn = now
        if (job.owner == now.owner) return
        job.owner = now.owner
        job.kept?.let { id -> written.update(id) { it.copy(owner = now.owner) } }
    }

    /** With what is kept for a later start ([DriveWritten]): a scan Drive refused, one of an earlier run not in the list yet. */
    override suspend fun unsent(): Int {
        // one that just came to its end may still be the current one
        val open = _uploads.value.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT }.map { it.id }.toSet()
        val jobs = mutex.withLock { (queue + resting + waiting.values + listOfNotNull(current)).filter { it.id in open }.toSet() }
        val listed = jobs.mapNotNull { it.kept }.toSet()
        return jobs.size + withContext(Dispatchers.IO) { written.all().count { it.id !in listed && (it.owner.isEmpty() || setup.holds(it.owner)) } }
    }

    /** Uploads of another sign-in go, with their copies here. One nobody knows the owner of stays: [pump] asks about it. */
    override suspend fun dropFormer(owner: String) {
        val gone = mutex.withLock {
            val jobs = (queue + resting + waiting.values).filter { it.owner.isNotEmpty() && it.owner != owner }
            queue.removeAll(jobs.toSet())
            resting.removeAll(jobs.toSet())
            waiting.values.removeAll(jobs.toSet())
            jobs
        }
        gone.forEach { discard(it); it.onDone?.invoke(null) }
        val no = refused.values.filter { it.owner.isNotEmpty() && it.owner != owner }
        no.forEach { refused.remove(it.id); discard(it) }
        withContext(Dispatchers.IO) { written.all().filter { it.owner.isNotEmpty() && it.owner != owner }.forEach { written.drop(it.id) } }
        val ids = (gone + no).map { it.id }.toSet()
        _uploads.update { list -> list.filter { it.id !in ids } }
    }

    override suspend fun changed() {
        _uploads.update { list -> list.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT || refused.containsKey(it.id) } }
    }

    /** A file this device uploaded that may get the filing suggestion (D4): the person chose it, or a scan. */
    data class Committed(val node: DNode, val scan: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private val written = DriveWritten(File(context.noBackupFilesDir, "drive-written"))
    /** Files of this run: [restore] only takes those of an earlier one. */
    private val mine: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val mutex = Mutex()
    private val ids = AtomicLong(0)
    private val queue = ArrayDeque<Job>()
    private val waiting = HashMap<Long, Job>()
    @Volatile private var running = false
    /** [pump] was called while it ran; inside [mutex]. */
    private var wanted = false
    /** The server refused the sign-in: nothing goes up until the next one (or the next try of the person). */
    @Volatile private var signedOut = false
    /** No connection: what is kept here waits and is tried again ([waitForNetwork]). */
    @Volatile private var offlineWait: kotlinx.coroutines.Job? = null
    private var offlineTries = 0
    /** Jobs in a row that got nothing into Drive ([DriveWritten.idle]). */
    @Volatile private var idle = 0
    /** So often in a row there was a network and Drive did not answer ([DriveWritten.offline]). */
    private var silent = 0
    /** The pauses by the clock, for [due] and [planNext]: without a connection, and after [park]. */
    @Volatile private var offlineUntil = 0L
    @Volatile private var goOnAt = 0L
    /** Files taken over whose way into the queue is still under way (their hash). */
    private val taking = java.util.concurrent.atomic.AtomicInteger()
    /** The first wait; shorter in a test. */
    @Volatile internal var retryMs = RETRY_MS
    /** After [park] without a real sign-out. */
    private var goOn: kotlinx.coroutines.Job? = null
    /** Uploads the server stumbled over, until their next try; inside [mutex]. */
    private val resting = mutableListOf<Job>()
    private val restored = CompletableDeferred<Unit>()
    /** When the app should be back for the uploads, should Android end it meanwhile ([DriveUploadWork]); changed in a test. */
    @Volatile internal var plan: (Long) -> Unit = { DriveUploadWork.plan(context, it) }
    @Volatile internal var unplan: () -> Unit = { DriveUploadWork.cancel(context) }
    @Volatile internal var ensurePlan: () -> Unit = { DriveUploadWork.ensure(context) }
    @Volatile internal var daily: () -> Unit = { DriveUploadWork.daily(context) }
    /** The one timer for all of [resting], and how often in a row the server stumbled; inside [mutex]. */
    private var restTimer: kotlinx.coroutines.Job? = null
    private var restTries = 0
    /** [nudge]: the last one, one that comes later, and the time between (shorter in a test). */
    private var lastNudge: Long? = null
    private var nudgeLater: kotlinx.coroutines.Job? = null
    @Volatile internal var nudgeMs = NUDGE_MS
    /** [stuck]; shorter in a test. */
    @Volatile internal var stuckMs = NUDGE_MS
    /** Once a day what was refused is tried again. */
    private var dayTimer: kotlinx.coroutines.Job? = null
    /** Revisions this phone made itself: (file, the revision before) → the one after. */
    private val moved = java.util.concurrent.ConcurrentHashMap<Pair<Long, Int>, Int>()
    /** What Drive refused, still here, by upload id. */
    private val refused = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    /** The job under way; inside [mutex]. */
    private var current: Job? = null
    /** The person's answer to a taken name, by upload id. */
    private val conflictChoice = java.util.concurrent.ConcurrentHashMap<Long, String>()

    private val _uploads = MutableStateFlow<List<Upload>>(emptyList())
    val uploads: StateFlow<List<Upload>> = _uploads.asStateFlow()

    private val _paused = MutableStateFlow(false)
    /**
     * Drive stopped this device's writes (`423 device_locked`, ransomware protection): the uploads wait — the one that
     * was refused first in the queue — until the stop is lifted.
     */
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    private val _committed = MutableSharedFlow<Committed>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Files the person uploaded here (picked or scanned), once they are in Drive ([DriveFiling]). */
    val committed: SharedFlow<Committed> = _committed.asSharedFlow()

    /** A folder whose content changed through an upload here (reload it). */
    private val _changed = MutableSharedFlow<Long>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changed: SharedFlow<Long> = _changed.asSharedFlow()

    init {
        // "Hochladen nur im WLAN" (Drive 1.11): the queue goes on once WLAN is there (or the setting is off)
        scope.launch {
            network.allowed.collect { ok ->
                if (ok && mutex.withLock { queue.isNotEmpty() }) pump()
            }
        }
        scope.launch { network.better.drop(1).collect { nudge() } }
        // What an earlier run of the app could not send.
        scope.launch {
            try {
                restore()
            } finally {
                restored.complete(Unit)
            }
        }
        // Signed in again: what waited goes on (another person's was dropped first, [dropFormer]).
        scope.launch {
            setup.revision.drop(1).collect {
                if (setup.isConfigured()) {
                    signedOut = false
                    pump(rested = true)
                }
            }
        }
        scope.launch {
            live.locked.collect { locked ->
                if (!locked && _paused.value) {
                    _paused.value = false
                    pump()
                }
            }
        }
    }

    private companion object {
        /** An upload waits for WLAN ("Hochladen nur im WLAN"). */
        const val WAIT_WIFI = "wifi_wait"
        /** A file that is only here waits for a connection. */
        const val WAIT_NETWORK = "network_wait"
        const val RETRY_MS = 30_000L
        private const val MAX_BESIDES = 20
        /** So many failures in a row are bad luck, more are trouble. */
        private const val FEW = 3
        private const val REST_MAX_MS = 6 * 3600_000L
        /** The longest silence while a scan of today waits: it exists nowhere else, and the person looks for it in Drive. */
        private const val SCAN_MAX_MS = 3600_000L
        private const val SLACK_MS = 5_000L
        private const val SETTLE_MS = 500L
        private const val NUDGE_MS = 5 * 60_000L
        private const val AGAIN_MS = 3600_000L
        private const val DAY_MS = 24 * 3600_000L
        private const val QUOTA = "quota"
        private const val WHOSE = DriveWritten.WHOSE
        const val RETRY_MAX_MS = 15 * 60_000L
    }

    private fun set(id: Long, f: (Upload) -> Upload) = _uploads.update { list -> list.map { if (it.id == id) f(it) else it } }

    /** Queues [uris] for the folder [folderId]. */
    fun upload(uris: List<Uri>, folderId: Long) {
        if (uris.isEmpty()) return
        tryNow()
        val (revision, signIn, owner) = setup.atOneMoment { Triple(this.revision.value, signIn(), dataOwner().orEmpty()) }
        scope.launch {
            mutex.withLock {
                for (uri in uris) {
                    // Now, while the picker's grant holds: "delete on this device" needs the file later.
                    local.hold(uri)
                    val id = ids.incrementAndGet()
                    val (name, size) = describe(uri)
                    queue.addLast(Job(id, uri, folderId, name = name, propose = true, signIn = signIn, owner = owner, revision = revision))
                    _uploads.update { it + Upload(id, name, folderId, size) }
                }
            }
            pump(rested = few())
        }
    }

    /**
     * A [file] written here (through the Files app, a scan, a share; it is taken over and deleted afterwards): goes up
     * as [name] into [folderId], with a scan's recognised [text]. The same content is skipped; a taken name becomes
     * [onExists] (`version` | `rename`) without asking. [changeOf]: the file it was opened from — a new version only of that
     * state; over a newer one it never goes, then both stay.
     *
     * True: taken over, from here on the end of the app loses nothing. False (the phone is full): with [onlyKept] nothing was
     * done and [file] is still the caller's, who can say so; else it is sent in this run all the same.
     */
    fun uploadWritten(
        file: File,
        name: String,
        mime: String?,
        folderId: Long,
        onExists: String,
        text: String? = null,
        dropEmpty: Boolean = false,
        scan: Boolean = false,
        changeOf: DNode? = null,
        onlyKept: Boolean = false,
        onDone: (DNode?) -> Unit = {},
    ): Boolean {
        tryNow()
        val (revision, signIn, owner) = setup.atOneMoment { Triple(this.revision.value, signIn(), dataOwner().orEmpty()) }
        val now = System.currentTimeMillis()
        val entry = DriveWritten.Entry(written.newId(), name, mime, folderId, now, onExists, text, dropEmpty, scan, owner, changeOf?.id, changeOf?.rev, token = if (owner.isEmpty()) DriveWritten.tokenKey(signIn) else "")
        mine += entry.id
        // before the caller goes on (a rename and a small note): from here on the end of the app loses nothing
        val taken = written.take(file, entry)
        val kept = taken ?: file
        if (taken == null && onlyKept) return false
        // first this, then the plan: the job may start at once
        taking.incrementAndGet()
        if (taken != null) {
            anew()
            plan(0)
        }
        scope.launch {
            try {
                val sha = runCatching { sha256(kept) }.getOrNull()
                mutex.withLock {
                    val id = ids.incrementAndGet()
                    queue.addLast(
                        Job(
                            id, null, folderId, file = kept, name = name, mime = mime, mtime = now, sha = sha, kept = entry.id.takeIf { taken != null },
                            onExists = onExists, onDone = onDone, text = text, dropEmpty = dropEmpty, propose = scan, scan = scan, signIn = signIn, owner = owner, revision = revision,
                            nodeId = changeOf?.id, baseRev = changeOf?.let { own(it.id, it.rev) },
                        ),
                    )
                    _uploads.update { it + Upload(id, name, folderId, kept.length()) }
                }
            } finally {
                taking.decrementAndGet()
            }
            pump(rested = few())
        }
        return taken != null
    }

    /**
     * For [DriveUploadWorker], in a new process or in one Android had frozen with all its timers: tries what is due by now,
     * returns once nothing works any more and has planned the next time if something still waits.
     */
    suspend fun work(daily: Boolean = false) {
        restored.await()
        // the daily one is for what Drive refused: it says nothing about the others
        if (!daily) {
            idle = maxOf(idle, written.idle.first) + 1
            written.idle = idle to 0L
        }
        // never in the job itself: Android ends that (its time is over, a new plan takes its place), and the upload goes on
        scope.launch { due() }.join()
        while (taking.get() > 0 || mutex.withLock { running }) delay(SETTLE_MS)
        scope.launch { planNext() }.join()
    }

    /** Something new: a file, a network, the person looking. The next job comes soon again, whatever the ones before achieved. */
    private fun anew() {
        idle = 0
        written.idle = 0 to 0L
    }

    /** Ends every pause that is over by the clock; the rules of the pauses stay as they are. */
    private suspend fun due() {
        val now = System.currentTimeMillis() + SLACK_MS
        if (signedOut && setup.isConfigured() && now >= goOnAt) signedOut = false
        if (now >= offlineUntil) {
            offlineWait?.cancel()
            offlineWait = null
        }
        mutex.withLock {
            if (resting.isNotEmpty() && now >= written.rest.second) {
                restTimer?.cancel()
                restTimer = null
                queue.addLast(resting.removeAt(0))
            }
        }
        refused.values.filter { j -> j.kept?.let(written::refusal)?.let { it.code != WHOSE && now - it.triedMs >= DAY_MS } == true }.forEach { again(it) }
        pump()
    }

    /** Is there something refused that is tried once a day? */
    fun daysLeft(): Boolean = refused.values.any { j -> j.kept?.let(written::refusal)?.let { it.code != WHOSE } == true }

    /**
     * After each run of the queue: as long as something kept waits there is a time planned, from what it waits for. None while
     * signed out by the server or with this device stopped: only the person ends that.
     */
    private suspend fun planNext() {
        // a file just taken over starts a run of its own
        if (taking.get() > 0) return
        val now = System.currentTimeMillis()
        val (sending, rests) = mutex.withLock { (queue + listOfNotNull(current)).any { it.kept != null } to resting.any { it.kept != null } }
        if (!sending && !rests || setup.isExpired() || _paused.value) return unplan()
        val longest = longest()
        // a scan came into a long silence: it does not wait for its end
        if (offlineUntil - now > longest) {
            offlineUntil = now + longest
            written.offline = silent to offlineUntil
        }
        val wanted = when {
            sending && network.waitsForWifi() -> 0
            sending && offlineWait?.isActive == true -> offlineUntil - now
            sending && signedOut -> goOnAt - now
            sending -> RETRY_MAX_MS
            else -> written.rest.second - now
        }
        // The app and Android may see the same thing differently (is there a network, does it cost something, can the sign-in
        // be read): without a pause of its own, growing while the jobs achieve nothing, they would start each other for ever.
        plan(maxOf(wanted, (retryMs shl idle.coerceAtMost(20)).coerceAtMost(longest)))
    }

    /** How long a pause while Drive gives no answer may be at most. */
    private suspend fun longest(): Long = mutex.withLock {
        val now = System.currentTimeMillis()
        if ((queue + listOfNotNull(current) + resting).any { it.scan && it.kept != null && now - (it.mtime ?: 0) in 0 until DAY_MS }) SCAN_MAX_MS else REST_MAX_MS
    }

    /** False: too much waits already, another app should not save here now ([DriveWritten.room]). */
    fun roomToSave(): Boolean = written.room()

    /** The person's answer to a taken name: `version`, `rename` (keep both) or null (skip). */
    fun resolve(id: Long, onConflict: String?) {
        scope.launch {
            val job = mutex.withLock { waiting.remove(id) } ?: return@launch
            if (onConflict == null) {
                discard(job)
                set(id) { it.copy(state = State.SKIPPED) }
                return@launch
            }
            set(id) { it.copy(state = State.QUEUED) }
            conflictChoice[id] = onConflict
            mutex.withLock { queue.addFirst(job) }
            pump()
        }
    }

    /** Removes finished rows from the list. */
    fun clearFinished() {
        val left = _uploads.updateAndGet { list -> list.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT } }.map { it.id }.toSet()
        refused.keys.filter { it !in left }.forEach { id -> refused.remove(id)?.let(::discard) }
    }

    private suspend fun pump(rested: Boolean = false) {
        if (rested) mutex.withLock {
            queue.addAll(resting)
            resting.clear()
            restTimer?.cancel()
            restTimer = null
        }
        // one that runs may just be stopping: it looks once more then
        if (mutex.withLock { if (running) { wanted = true; true } else { running = true; wanted = false; false } }) return
        var ended = false
        try {
            while (true) {
                if (_paused.value || signedOut || offlineWait?.isActive == true) break
                if (network.waitsForWifi()) {
                    // every waiting upload says why it waits; the network's change starts the queue again
                    _uploads.update { list -> list.map { if (it.state == State.QUEUED) it.copy(code = WAIT_WIFI) else it } }
                    break
                }
                // empty and ended in one step: what is added right after starts the queue again
                val job = mutex.withLock {
                    queue.removeFirstOrNull().also {
                        current = it
                        if (it == null) {
                            running = false
                            ended = true
                        }
                    }
                } ?: break
                runCatching {
                    val gone = withContext(job.signIn.asContext()) { setup.withSignIn(changed = { true }) { run(job); false } }
                    if (gone) otherwise(job)
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Timber.d("Drive: upload failed (%s)", e.javaClass.simpleName)
                    fail(job, "failed")
                }
                mutex.withLock { current = null }
            }
            ensureRest()
        } finally {
            if (!ended) withContext(NonCancellable) {
                mutex.withLock {
                    running = false
                    // ended in the middle of one: it is the next again
                    current?.takeIf { j -> j.file?.exists() != false && _uploads.value.any { it.id == j.id && it.state == State.RUNNING } }?.let { j ->
                        set(j.id) { it.copy(state = State.QUEUED, sent = 0, code = null) }
                        if (j !in queue) queue.addFirst(j)
                    }
                    current = null
                    if (wanted) scope.launch { pump() }
                }
            }
            withContext(NonCancellable) { planNext() }
        }
    }

    /** [job] did not run (to its end) under the sign-in it began with: whose is it now? Only what is another's goes. */
    private suspend fun otherwise(job: Job) {
        val open = mutex.withLock { job !in queue && job !in resting && job.id !in waiting } && !refused.containsKey(job.id) && job.file?.exists() != false
        val (now, revision) = setup.atOneMoment { readSignIn() to this.revision.value }
        when {
            // nobody knows who is signed in: that is no change
            now == null -> if (open) park(job, null)
            whose(job, now, revision) == DriveWritten.Whose.OTHER -> drop(job)
            !open -> Unit
            whose(job, now, revision) == DriveWritten.Whose.UNCLEAR -> fail(job, WHOSE)
            job.signIn == now -> park(job, null)
            else -> {
                adopt(job, now)
                set(job.id) { it.copy(state = State.QUEUED, sent = 0, code = null) }
                mutex.withLock { queue.addFirst(job) }
            }
        }
    }

    /** The sign-in changed: nothing of [job] goes up any more. */
    private fun drop(job: Job) {
        discard(job)
        _uploads.update { list -> list.filter { it.id != job.id } }
        job.onDone?.invoke(null)
    }

    private suspend fun run(job: Job) {
        set(job.id) { it.copy(state = State.RUNNING, code = null) }
        // 1. copy (once; a conflict keeps the copy)
        var sha: String? = job.sha
        if (job.file == null) {
            val copied = copy(job) ?: run {
                set(job.id) { it.copy(state = State.FAILED, code = "read") }
                return
            }
            job.file = copied.first
            sha = copied.second
            job.sha = sha
            set(job.id) { it.copy(total = copied.first.length()) }
        }
        val file = job.file!!
        // The copy is gone: that is no empty file, and never an empty version of the one in Drive.
        if (!file.exists()) {
            discard(job)
            set(job.id) { it.copy(state = State.FAILED, code = "read") }
            if (job.uri == null) DriveUploadNotice.refused(context, job.kept ?: "upload-${job.id}", job.name, "read", kept = false)
            job.onDone?.invoke(null)
            return
        }
        // An empty file: Drive 1.5+ keeps it without media; else a "save as" without content is dropped as before.
        val empty = file.length() == 0L && live.supports(DMe.FEATURE_EMPTY_FILES)
        if (file.length() == 0L && !empty && job.dropEmpty) {
            discard(job)
            set(job.id) { it.copy(state = State.SKIPPED) }
            job.onDone?.invoke(null)
            return
        }
        // the person's answer, kept for another try; what [Job.onExists] says is looked up anew each time
        val choice = conflictChoice.remove(job.id)
        var onTaken = choice
        // 2. check, unless the person already chose (and it is not there already)
        if (choice == null || job.sent) {
            when (val check = api.uploadCheck(job.folderId, job.name, sha, file.length())) {
                is DResult.Ok -> {
                    if (check.value.same) {
                        return same(job, sha, check.value.node)
                    }
                    if (check.value.exists && job.sent) {
                        // the answer that got lost may have been about a free name next to it
                        when (val n = besides(job, sha, file.length())) {
                            is DResult.Ok -> n.value?.let { return same(job, sha, it) }
                            else -> return again(job, choice, n)
                        }
                    }
                    if (check.value.exists && choice == null && job.onExists != null) {
                        onTaken = job.onExists
                    } else if (check.value.exists && choice == null) {
                        mutex.withLock { waiting[job.id] = job }
                        set(job.id) { it.copy(state = State.CONFLICT) }
                        return
                    }
                }
                is DResult.Failed -> return if (outOf(check)) park(job, choice) else if (later(job, check)) waitForNetwork(job, choice, all = false) else if (check.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, why(check))
                else -> return unanswered(job, choice)
            }
        }
        // 3. upload and commit (an empty file: the commit alone)
        // a change of a file: a new version of the state it was made from, otherwise beside the newer one (Drive decides, in one step)
        val base = job.baseRev
        val onConflict = if (base != null) DriveLogic.ON_CONFLICT_RENAME else onTaken ?: DriveLogic.ON_CONFLICT_RENAME
        // From here on it may be in Drive without us hearing of it, even if the app ends now: the next try looks first.
        fun leaving() {
            job.sent = true
            job.kept?.let { id -> written.update(id) { it.copy(sent = true) } }
        }
        val committed = if (empty) {
            leaving()
            api.commitEmpty(job.folderId, job.name, job.mime, onConflict, base)
        } else {
            val progress = { sent: Long -> set(job.id) { it.copy(sent = sent) } }
            // one that is kept goes on where it stopped, whatever ended it: a cut, the pauses, the end of the app
            val media = if (job.kept != null) api.uploadKept(file, job.mime, if (job.round == 0) job.kept else "${job.kept}-${job.round}", sha, progress) else api.upload(file, job.mime, progress)
            if (media !is DResult.Ok) {
                if (outOf(media)) return park(job, choice)
                if ((media as? DResult.Failed)?.code == "incomplete") stuck(job)
                // it breaks off again and again: that costs the whole file each time, so it rests longer and longer too
                if (later(job, media)) return waitForNetwork(job, choice, all = media == DResult.Offline && ++job.cuts < FEW)
                val code = (media as? DResult.Failed)?.let(::why) ?: "offline"
                return if (code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, code)
            }
            // HEIC / video: the server cannot make a preview — send the phone's own before the commit (best effort)
            job.uri?.let { previews.uploadOwn(media.value, it, job.mime) }
            // Drive 1.7: when a photo or video was taken (EXIF / the video's own date), for the photo timeline
            val takenAt = if (live.supports(DMe.FEATURE_TAKEN_AT)) dates.of(file, job.mime, job.name) else null
            leaving()
            api.commit(media.value, job.folderId, job.name, job.mtime, onConflict, job.text, takenAt, baseRev = base)
        }
        when (val r = committed) {
            is DResult.Ok -> {
                job.uri?.let { local.remember(r.value.first.id, sha, it) }
                discard(job)
                answered()
                val node = r.value.first
                val beside = node.name.takeIf { base != null && !it.equals(job.name, ignoreCase = true) }
                if (beside == null) moveOn(job, node)
                set(job.id) { it.copy(state = State.DONE, sent = it.total, beside = beside) }
                _changed.tryEmit(job.folderId)
                if (job.propose && r.value.second) _committed.tryEmit(Committed(r.value.first, job.scan))
                job.onDone?.invoke(r.value.first)
            }
            is DResult.Failed -> if (outOf(r)) park(job, choice) else if (later(job, r)) waitForNetwork(job, choice, all = false) else if (r.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, why(r))
            else -> unanswered(job, choice)
        }
    }

    /**
     * The server has every byte of [job] and makes no file of it: still at it, or it ended in the middle and would say so for a
     * day. After two tries and some minutes it goes up under another id.
     */
    private fun stuck(job: Job) {
        val now = System.currentTimeMillis()
        if (job.stuckTries++ == 0) job.stuckSince = now
        if (job.stuckTries >= 2 && now - job.stuckSince >= stuckMs) {
            job.round++
            job.stuckTries = 0
        }
        job.kept?.let { id -> written.update(id) { it.copy(round = job.round, stuckTries = job.stuckTries, stuckSince = job.stuckSince) } }
    }

    /** Exactly this is in Drive already. */
    private suspend fun same(job: Job, sha: String?, node: DNode?) {
        node?.let { n -> job.uri?.let { local.remember(n.id, sha, it) } }
        answered()
        if (node != null && job.sent && node.name.equals(job.name, ignoreCase = true)) moveOn(job, node)
        discard(job)
        set(job.id) { it.copy(state = State.SAME, sent = it.total) }
        job.onDone?.invoke(node)
    }

    /** [job]'s content under one of the free names Drive gives ("Brief (2).pdf"); null: not there. */
    private suspend fun besides(job: Job, sha: String?, size: Long): DResult<DNode?> {
        for (n in 2..MAX_BESIDES) {
            when (val r = api.uploadCheck(job.folderId, DriveWritten.numbered(job.name, n), sha, size)) {
                is DResult.Ok -> if (r.value.same) return DResult.Ok(r.value.node) else if (!r.value.exists) return DResult.Ok(null)
                is DResult.Failed -> return r
                DResult.Offline -> return DResult.Offline
                DResult.NotConfigured -> return DResult.NotConfigured
            }
        }
        return DResult.Ok(null)
    }

    /** After a refusal or no answer: whatever fits it. */
    private suspend fun again(job: Job, choice: String?, r: DResult<*>) = when {
        outOf(r) -> park(job, choice)
        r is DResult.Failed && later(job, r) -> waitForNetwork(job, choice, all = false)
        r is DResult.Failed && r.code == DriveJson.DEVICE_LOCKED -> pause(job, choice)
        r is DResult.Failed -> fail(job, why(r))
        else -> unanswered(job, choice)
    }

    /**
     * [job] is now the state [node] of the file it changed. What was saved here after it and from the same state goes on from
     * there; what was saved before it does not ([Job.baseRev] no longer fits: it lands beside).
     */
    private suspend fun moveOn(job: Job, node: DNode) {
        val from = job.baseRev ?: return
        val file = job.nodeId ?: return
        moved[file to from] = node.rev
        val later = mutex.withLock {
            (queue + resting + waiting.values).filter { it.nodeId == file && it.baseRev == from && (it.mtime ?: 0) >= (job.mtime ?: 0) && it !== job }
                .onEach { it.baseRev = node.rev }
        }
        later.forEach { l -> l.kept?.let { id -> written.update(id) { it.copy(baseRev = node.rev) } } }
    }

    /** The revision a file opened at [rev] goes on from: this phone's own saves meanwhile are no other's. */
    private fun own(nodeId: Long, rev: Int): Int {
        var r = rev
        repeat(MAX_BESIDES) { r = moved[nodeId to r] ?: return r }
        return r
    }

    /**
     * Drive stopped this device: [job] goes back to the front of the queue (its copy and the person's [choice] kept)
     * and the queue waits until [DriveLive.locked] is lifted.
     */
    private suspend fun pause(job: Job, choice: String?) {
        Timber.i("Drive: uploads wait, this device is stopped (ransomware protection)")
        if (choice != null) conflictChoice[job.id] = choice
        set(job.id) { it.copy(state = State.QUEUED, sent = 0) }
        // Every waiting upload says why it waits.
        _uploads.update { list -> list.map { if (it.state == State.QUEUED) it.copy(code = DriveJson.DEVICE_LOCKED) else it } }
        mutex.withLock { queue.addFirst(job) }
        // Locked first, then paused: the lift (locked → false) is what resumes the queue.
        live.stopped()
        _paused.value = true
    }

    /** Signed out (by the server): [job] keeps its copy and its place, the queue goes on with the next sign-in of the same person. */
    private suspend fun park(job: Job, choice: String?) {
        if (choice != null) conflictChoice[job.id] = choice
        set(job.id) { it.copy(state = State.QUEUED, sent = 0, code = null) }
        mutex.withLock { queue.addFirst(job) }
        signedOut = true
        // Not signed out for good, only not readable for a moment or a single refusal: it goes on by itself.
        if (setup.isExpired()) return
        val wait = (retryMs shl offlineTries.coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS)
        offlineTries++
        goOnAt = System.currentTimeMillis() + wait
        goOn?.cancel()
        goOn = scope.launch {
            delay(wait)
            while (!setup.isConfigured() && !setup.isExpired()) delay(retryMs)
            if (setup.isExpired()) return@launch
            signedOut = false
            // from here on it is the queue that runs, not the timer: [park] must not cancel it
            goOn = null
            pump()
        }
    }

    /** Nobody is signed in. Signed out while the request was on its way reads as „no network“. */
    private fun outOf(r: DResult<*>): Boolean =
        r == DResult.NotConfigured || (r is DResult.Failed && r.http == 401) || (r == DResult.Offline && setup.isExpired())

    /** Worth another try for a file that is nowhere else: no connection, server trouble. */
    private fun later(job: Job, r: DResult<*>): Boolean =
        job.kept != null && (r == DResult.Offline || (r is DResult.Failed && !full(r) && (r.http >= 500 || r.http == 429 || r.code == MediaScanJson.SCAN_PENDING)))

    /** No room (Drive: `507 quota`, GateControl's own store: `quota_exceeded`): no trouble that passes by itself. */
    private fun full(r: DResult.Failed): Boolean = r.http == 507 || r.code == QUOTA || r.code == "quota_exceeded"

    private fun why(r: DResult.Failed): String = if (full(r)) QUOTA else r.code

    private suspend fun unanswered(job: Job, choice: String?) = when {
        outOf(DResult.Offline) || !setup.isConfigured() -> park(job, choice)
        later(job, DResult.Offline) -> waitForNetwork(job, choice, all = true)
        else -> fail(job, "offline")
    }

    /**
     * [job] is tried again. No connection ([all]): the whole queue waits, without sending anything. One the server stumbles
     * over holds up nobody: it joins [resting], where one timer tries one file at a time, with longer and longer pauses.
     */
    private suspend fun waitForNetwork(job: Job, choice: String?, all: Boolean) {
        if (choice != null) conflictChoice[job.id] = choice
        if (!all) {
            job.kept?.let { id -> written.update(id) { it.copy(stumbled = true) } }
            mutex.withLock {
                resting += job
                // one that fails while a pause runs already does not make it longer
                if (restTimer == null) {
                    restTries = maxOf(restTries, written.rest.first) + 1
                    rest(pause(restTries))
                }
            }
            set(job.id) { it.copy(state = State.QUEUED, sent = 0, code = WAIT_NETWORK) }
            return
        }
        mutex.withLock { queue.addFirst(job) }
        val wait = (retryMs shl offlineTries.coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS)
        // While the app lives it looks again soon. To be brought back for it costs more: there the pause goes on growing, also
        // over a new start, as long as there is a network and Drive does not answer.
        offlineTries++
        if (network.online()) {
            // what an earlier run left counts, also when this comes before [restore]
            silent = maxOf(silent, written.offline.first)
            offlineUntil = System.currentTimeMillis() + (retryMs shl silent.coerceAtMost(20)).coerceAtMost(longest())
            silent++
            written.offline = silent to offlineUntil
        } else {
            offlineUntil = 0
        }
        offlineWait = scope.launch {
            delay(wait)
            offlineWait = null
            pump()
        }
        set(job.id) { it.copy(state = State.QUEUED, sent = 0, code = WAIT_NETWORK) }
    }

    /** The pause before try [n]: doubled each time, at most [REST_MAX_MS]; where data costs money soon only a few a day. */
    private fun pause(n: Int): Long {
        val ms = (retryMs shl (n - 1).coerceIn(0, 20)).coerceAtMost(REST_MAX_MS)
        return if (n >= FEW && !network.unmetered()) REST_MAX_MS else ms
    }

    /** Inside [mutex]: after [ms] the longest waiting of [resting] is tried, alone. */
    private fun rest(ms: Long) {
        written.rest = restTries to System.currentTimeMillis() + ms
        restTimer = scope.launch {
            delay(ms)
            mutex.withLock {
                restTimer = null
                if (resting.isNotEmpty()) queue.addLast(resting.removeAt(0))
            }
            pump()
        }
    }

    /** The queue came to its end: whatever became of the one tried, what still rests has its timer. */
    private suspend fun ensureRest() = mutex.withLock {
        if (resting.isNotEmpty() && restTimer == null) rest(pause(restTries.coerceAtLeast(1)))
    }

    /** Drive took something: the trouble is over, what rests goes up now. */
    private suspend fun answered() {
        offlineTries = 0
        if (idle > 0) anew()
        if (silent > 0) {
            silent = 0
            written.offline = 0 to 0L
        }
        mutex.withLock {
            if (restTries == 0) return@withLock
            restTries = 0
            written.rest = 0 to 0L
            restTimer?.cancel()
            restTimer = null
            queue.addAll(resting)
            resting.clear()
        }
    }

    /**
     * The network is back or costs nothing any more: no reason to wait on. What had no connection goes on, and one of
     * [resting] is tried — at most every [nudgeMs], and where data costs money not after several failures ([pause]).
     */
    private suspend fun nudge(byPerson: Boolean = false) {
        val now = System.nanoTime() / 1_000_000
        val wait = lastNudge?.let { it + nudgeMs - now } ?: 0
        if (wait > 0) {
            if (nudgeLater?.isActive != true) nudgeLater = scope.launch {
                delay(wait)
                nudgeLater = null
                nudge(byPerson)
            }
            return
        }
        lastNudge = now
        anew()
        offlineWait?.cancel()
        offlineWait = null
        mutex.withLock {
            if (resting.isNotEmpty() && (byPerson || few() || network.unmetered())) {
                restTimer?.cancel()
                restTimer = null
                queue.addLast(resting.removeAt(0))
            }
        }
        pump()
    }

    /** Drive is opened in the app: whoever looks wants it to go on, after a 500 or without an answer too ([nudge]). */
    fun opened() {
        scope.launch {
            if (mutex.withLock { resting.isNotEmpty() || queue.isNotEmpty() }) nudge(byPerson = true)
        }
    }

    /** The server stumbled only once or twice: a new upload is a good moment to try the others too. */
    private fun few(): Boolean = restTries < FEW

    /** A new upload: the person is here, so everything waiting is tried now ([pump] with `rested`). */
    private fun tryNow() {
        signedOut = false
        offlineWait?.cancel()
        offlineWait = null
    }

    private suspend fun restore() {
        var wait = 500L
        while (setup.readSignIn() == null) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(RETRY_MS)
        }
        written.tidy()
        val now = setup.signIn()
        val entries = written.all().filter { it.id !in mine }
        if (entries.isEmpty()) return
        // one planned already stays; without any (the app ended in the middle) there is one from now on
        ensurePlan()
        silent = maxOf(silent, written.offline.first)
        val (tries, until) = written.rest
        val clock = System.currentTimeMillis()
        mutex.withLock {
            restTries = maxOf(restTries, tries)
            for (e in entries) {
                // another's goes with the clean-up ([dropFormer])
                val whose = e.whose(now)
                if (whose == DriveWritten.Whose.OTHER) continue
                val id = ids.incrementAndGet()
                val file = written.file(e.id)
                val job = Job(
                    id, null, e.folderId, file = file, name = e.name, mime = e.mime, mtime = e.mtime, sha = runCatching { sha256(file) }.getOrNull(),
                    onExists = e.onExists, text = e.text, dropEmpty = e.dropEmpty, propose = e.scan, scan = e.scan, kept = e.id, signIn = now, owner = e.owner,
                    nodeId = e.nodeId, baseRev = e.baseRev, sent = e.sent, round = e.round, stuckTries = e.stuckTries, stuckSince = e.stuckSince,
                )
                _uploads.update { it + Upload(id, if (whose == DriveWritten.Whose.MINE) e.name else "", e.folderId, file.length()) }
                if (whose == DriveWritten.Whose.UNCLEAR) {
                    fail(job, WHOSE)
                    continue
                }
                adopt(job, now)
                val no = written.refusal(e.id)?.takeIf { it.code != WHOSE }
                when {
                    // a new start is a new try, but the app starts often: not each time, and where data costs money once a day
                    no != null && clock - no.triedMs in 0 until (if (network.unmetered()) AGAIN_MS else DAY_MS) -> keep(job, no.code)
                    e.stumbled && until > clock -> resting += job
                    else -> queue.addLast(job)
                }
            }
            if (resting.isNotEmpty() && restTimer == null) rest((until - clock).coerceIn(0, REST_MAX_MS))
        }
        Timber.i("Drive: %d written file(s) of an earlier run", entries.size)
        pump()
    }

    /** [job] needs its file no more. */
    private fun discard(job: Job) {
        job.file?.delete()
        job.kept?.let {
            written.drop(it)
            DriveUploadNotice.cancel(context, it)
        }
    }

    /**
     * Drive does not take [job]. With a copy of its own it is nowhere else: it stays ([keep]) and the person is told, for the
     * list of uploads may never be seen. Only malware goes at once.
     */
    private fun fail(job: Job, code: String) {
        val id = job.kept
        if (id == null || code == MediaScanJson.INFECTED) {
            discard(job)
            set(job.id) { it.copy(state = State.FAILED, code = code) }
            // what the person picked has its original; anything else is gone now, and that is said
            if (job.uri == null) DriveUploadNotice.refused(context, id ?: "upload-${job.id}", job.name, code, kept = false)
        } else {
            val new = written.refused(id, code)
            keep(job, code)
            if (new) {
                if (code == WHOSE) DriveUploadNotice.whose(context, id, job.mtime ?: 0, job.file?.length() ?: 0)
                else DriveUploadNotice.refused(context, id, job.name, code)
            }
        }
        job.onDone?.invoke(null)
    }

    /** Refused and still here: tried again by hand ([retry]), with a later start and at most once a day; cleared it goes. */
    private fun keep(job: Job, code: String) {
        refused[job.id] = job
        // whoever looks may be somebody else: its name is not theirs to read
        val hide = code == WHOSE
        set(job.id) { it.copy(name = if (hide) "" else job.name, state = State.FAILED, code = code, kept = true, writtenMs = job.mtime.takeIf { hide }) }
        if (code == WHOSE) return
        daily()
        if (dayTimer?.isActive == true) return
        dayTimer = scope.launch {
            delay(DAY_MS)
            dayTimer = null
            refused.values.filter { j -> j.owner.isNotEmpty() && _uploads.value.none { it.id == j.id && it.code == WHOSE } }.forEach { again(it) }
            pump()
        }
    }

    /** The person wants the refused upload [id] sent (again) — one nobody knows the owner of: to the account signed in now. */
    fun retry(id: Long) {
        scope.launch {
            val job = refused[id] ?: return@launch
            val now = setup.readSignIn()?.takeIf { it.complete && setup.isConfigured() } ?: return@launch
            if (job.owner.isNotEmpty() && job.owner != now.owner) return@launch
            adopt(job, now)
            tryNow()
            again(job)
            pump()
        }
    }

    private suspend fun again(job: Job) {
        if (refused.remove(job.id) == null) return
        set(job.id) { it.copy(name = job.name, state = State.QUEUED, sent = 0, code = null, kept = false, writtenMs = null) }
        mutex.withLock { queue.addFirst(job) }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Display name and size of a picked file (0 when unknown). */
    private fun describe(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return (DriveLogic.safeName(name ?: uri.lastPathSegment) ?: "Datei") to size
    }

    /** The picked file in the cache and its SHA-256 (hex); null when it cannot be read. */
    private suspend fun copy(job: Job): Pair<File, String>? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "drive-up").apply { mkdirs() }
        val target = File(dir, "${job.id}.part")
        try {
            val uri = job.uri ?: return@withContext null
            job.mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            job.mtime = lastModified(uri)
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(uri) ?: return@withContext null
            input.use { inp ->
                target.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            target to digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: CancellationException) {
            target.delete()
            throw e
        } catch (e: Exception) {
            Timber.d("Drive: cannot read picked file (%s)", e.javaClass.simpleName)
            target.delete()
            null
        }
    }

    private fun lastModified(uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf("last_modified"), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 } else null
        }
    }.getOrNull()

    // ─── downloads ──────────────────────────────────────────────────

    private val _downloading = MutableStateFlow<Map<Long, Float>>(emptyMap())
    /** Node id → progress 0..1 of the files being fetched for opening. */
    val downloading: StateFlow<Map<Long, Float>> = _downloading.asStateFlow()

    /**
     * The file [node] (or its [versionId]) in the cache, under its own name, ready for the FileProvider
     * (`cache-path drive_open`). Reuses a copy of the same revision. Failed(code) when it cannot be fetched.
     */
    suspend fun fetch(node: DNode, versionId: Long? = null): DResult<File> = withContext(Dispatchers.IO) {
        // Blocked by the virus scan (Drive 1.19): not opened — not even a copy this phone has from before.
        node.scan?.refusalCode?.let { return@withContext DResult.Failed(it, 423) }
        // "Offline verfügbar": the copy on this phone, when it is the version Drive has (an older one loads again soon)
        if (versionId == null) {
            offline.current(node)?.let { kept -> offline.handOut(kept, node.id, "r${node.rev}", DriveLogic.safeName(node.name) ?: "file") }?.let { out ->
                if (DriveOverviewLogic.reportOpen(live.me.value, node, versionId)) scope.launch { api.opened(node.id) }
                return@withContext DResult.Ok(out)
            }
            offline.noticeChanged(node)
        }
        prune()
        val dir = File(File(context.cacheDir, "drive-open"), "${node.id}-${versionId?.let { "v$it" } ?: "r${node.rev}"}")
        val name = DriveLogic.safeName(node.name) ?: "file"
        val target = File(dir, name)
        if (target.isFile && (versionId != null || target.length() == node.size)) {
            target.setLastModified(System.currentTimeMillis())
            // Drive 1.18: "Zuletzt geöffnet" — the copy here loaded nothing from Drive, so it is told (errors stay quiet)
            if (DriveOverviewLogic.reportOpen(live.me.value, node, versionId)) scope.launch { api.opened(node.id) }
            return@withContext DResult.Ok(target)
        }
        _downloading.update { it + (node.id to 0f) }
        // the bar only moves forward: a copy from the home gateway is loaded first, then read here at once
        val progress: (Long, Long) -> Unit = { done, total ->
            if (total > 0) {
                val f = (done.toFloat() / total).coerceIn(0f, 1f)
                _downloading.update { m -> if ((m[node.id] ?: 0f) < f) m + (node.id to f) else m }
            }
        }
        try {
            when (val r = api.download(node.id, versionId, expectedSha256 = node.sha256.takeIf { versionId == null }, onProgress = progress)) {
                is DResult.Ok -> {
                    dir.mkdirs()
                    val part = File(dir, "$name.part")
                    val body = r.value.body() ?: return@withContext DResult.Failed(DriveApi.CODE_INVALID, 0)
                    body.use { b ->
                        val total = b.contentLength().takeIf { it > 0 } ?: node.size
                        b.byteStream().use { inp ->
                            part.outputStream().use { out ->
                                val buf = ByteArray(256 * 1024)
                                var done = 0L
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    progress(done, total)
                                }
                            }
                        }
                    }
                    if (!part.renameTo(target)) {
                        part.delete()
                        return@withContext DResult.Failed("write", 0)
                    }
                    DResult.Ok(target)
                }
                is DResult.Failed -> r
                DResult.Offline -> DResult.Offline
                DResult.NotConfigured -> DResult.NotConfigured
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DResult.Offline
        } finally {
            _downloading.update { it - node.id }
        }
    }

    /** Copies older than a day go. */
    private fun prune() {
        val root = File(context.cacheDir, "drive-open")
        val old = System.currentTimeMillis() - 24 * 3_600_000L
        root.listFiles()?.forEach { d -> if (d.lastModified() < old && (d.listFiles()?.all { it.lastModified() < old } != false)) d.deleteRecursively() }
    }
}
