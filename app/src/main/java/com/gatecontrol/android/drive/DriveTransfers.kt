package com.gatecontrol.android.drive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.data.dataOwner
import com.gatecontrol.android.data.holds
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.scan.MediaScanJson
import com.gatecontrol.android.support.CrashReports
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
        /** Whoever was signed in when it was picked: it goes up under this sign-in or not at all. */
        val signIn: SignIn,
    )

    /** With what is kept for a later start ([DriveWritten]): a scan Drive refused, one of an earlier run not in the list yet. */
    override suspend fun unsent(): Int {
        val jobs = mutex.withLock { (queue + resting + waiting.values + listOfNotNull(current)).toSet() }
        val listed = jobs.mapNotNull { it.kept }.toSet()
        return jobs.size + withContext(Dispatchers.IO) { written.all().count { it.id !in listed && (it.owner.isEmpty() || setup.holds(it.owner)) } }
    }

    /** Uploads of another sign-in go, with their copies here. */
    override suspend fun dropFormer(owner: String) {
        val gone = mutex.withLock {
            val jobs = (queue + resting + waiting.values).filter { it.signIn.owner != owner }
            queue.removeAll(jobs.toSet())
            resting.removeAll(jobs.toSet())
            waiting.values.removeAll(jobs.toSet())
            jobs
        }
        gone.forEach { discard(it); it.onDone?.invoke(null) }
        refused.values.removeAll { it.signIn.owner != owner }
        withContext(Dispatchers.IO) { written.all().filter { it.owner != owner }.forEach { written.drop(it.id) } }
        val ids = gone.map { it.id }.toSet()
        _uploads.update { list -> list.filter { it.id !in ids } }
    }

    override suspend fun changed() {
        _uploads.update { list -> list.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT } }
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
    /** The server refused the sign-in: nothing goes up until the next one (or the next try of the person). */
    @Volatile private var signedOut = false
    /** No connection: what is kept here waits and is tried again ([waitForNetwork]). */
    @Volatile private var offlineWait: kotlinx.coroutines.Job? = null
    private var offlineTries = 0
    /** Uploads the server stumbled over, until their next try; inside [mutex]. */
    private val resting = mutableListOf<Job>()
    /** Scans Drive refused, still here, by upload id. */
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

    init {
        // "Hochladen nur im WLAN" (Drive 1.11): the queue goes on once WLAN is there (or the setting is off)
        scope.launch {
            network.allowed.collect { ok ->
                if (ok && mutex.withLock { queue.isNotEmpty() }) pump()
            }
        }
        // What an earlier run of the app could not send.
        scope.launch { restore() }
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

    private val _committed = MutableSharedFlow<Committed>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Files the person uploaded here (picked or scanned), once they are in Drive ([DriveFiling]). */
    val committed: SharedFlow<Committed> = _committed.asSharedFlow()

    /** A folder whose content changed through an upload here (reload it). */
    private val _changed = MutableSharedFlow<Long>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changed: SharedFlow<Long> = _changed.asSharedFlow()

    private companion object {
        /** An upload waits for WLAN ("Hochladen nur im WLAN"). */
        const val WAIT_WIFI = "wifi_wait"
        /** A file that is only here waits for a connection. */
        const val WAIT_NETWORK = "network_wait"
        const val RETRY_MS = 30_000L
        const val RETRY_MAX_MS = 15 * 60_000L
    }

    private fun set(id: Long, f: (Upload) -> Upload) = _uploads.update { list -> list.map { if (it.id == id) f(it) else it } }

    /** Queues [uris] for the folder [folderId]. */
    fun upload(uris: List<Uri>, folderId: Long) {
        if (uris.isEmpty()) return
        tryNow()
        val signIn = setup.signIn()
        scope.launch {
            mutex.withLock {
                for (uri in uris) {
                    // Now, while the picker's grant holds: "delete on this device" needs the file later.
                    local.hold(uri)
                    val id = ids.incrementAndGet()
                    val (name, size) = describe(uri)
                    queue.addLast(Job(id, uri, folderId, name = name, propose = true, signIn = signIn))
                    _uploads.update { it + Upload(id, name, folderId, size) }
                }
            }
            pump(rested = true)
        }
    }

    /**
     * A [file] written here (through the Files app, a scan, a share; it is taken over and deleted afterwards): goes up
     * as [name] into [folderId], with a scan's recognised [text]. The same content is skipped; a taken name becomes
     * [onExists] (`version` | `rename`) without asking.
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
        onDone: (DNode?) -> Unit = {},
    ) {
        tryNow()
        val signIn = setup.signIn()
        scope.launch {
            val now = System.currentTimeMillis()
            val entry = DriveWritten.Entry(written.newId(), name, mime, folderId, now, onExists, text, dropEmpty, scan, setup.dataOwner().orEmpty())
            mine += entry.id
            val own = written.take(file, entry)
            val kept = own ?: file
            val sha = runCatching { sha256(kept) }.getOrNull()
            mutex.withLock {
                val id = ids.incrementAndGet()
                queue.addLast(
                    Job(
                        id, null, folderId, file = kept, name = name, mime = mime, mtime = now, sha = sha, kept = entry.id.takeIf { own != null },
                        onExists = onExists, onDone = onDone, text = text, dropEmpty = dropEmpty, propose = scan, scan = scan, signIn = signIn,
                    ),
                )
                _uploads.update { it + Upload(id, name, folderId, kept.length()) }
            }
            pump(rested = true)
        }
    }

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
        if (rested) mutex.withLock { queue.addAll(resting); resting.clear() }
        if (mutex.withLock { if (running) true else { running = true; false } }) return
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
                    withContext(job.signIn.asContext()) { setup.withSignIn(changed = { drop(job) }) { run(job) } }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Timber.d("Drive: upload failed (%s)", e.javaClass.simpleName)
                    fail(job, "failed")
                }
                mutex.withLock { current = null }
            }
        } finally {
            if (!ended) mutex.withLock {
                running = false
                current = null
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
        // An empty file: Drive 1.5+ keeps it without media; else a "save as" without content is dropped as before.
        val empty = file.length() == 0L && live.supports(DMe.FEATURE_EMPTY_FILES)
        if (file.length() == 0L && !empty && job.dropEmpty) {
            discard(job)
            set(job.id) { it.copy(state = State.SKIPPED) }
            job.onDone?.invoke(null)
            return
        }
        var choice = conflictChoice.remove(job.id)
        // 2. check, unless the person already chose
        if (choice == null) {
            when (val check = api.uploadCheck(job.folderId, job.name, sha, file.length())) {
                is DResult.Ok -> {
                    if (check.value.same) {
                        check.value.node?.let { n -> job.uri?.let { local.remember(n.id, sha, it) } }
                        discard(job)
                        set(job.id) { it.copy(state = State.SAME, sent = it.total) }
                        job.onDone?.invoke(check.value.node)
                        return
                    }
                    if (check.value.exists && job.onExists != null) {
                        choice = job.onExists
                    } else if (check.value.exists) {
                        mutex.withLock { waiting[job.id] = job }
                        set(job.id) { it.copy(state = State.CONFLICT) }
                        return
                    }
                }
                is DResult.Failed -> return if (outOf(check)) park(job, choice) else if (later(job, check)) waitForNetwork(job, choice, all = false) else if (check.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, check.code)
                else -> return unanswered(job, choice)
            }
        }
        // 3. upload and commit (an empty file: the commit alone)
        val onConflict = choice ?: DriveLogic.ON_CONFLICT_RENAME
        val committed = if (empty) {
            api.commitEmpty(job.folderId, job.name, job.mime, onConflict)
        } else {
            val media = api.upload(file, job.mime) { sent -> set(job.id) { it.copy(sent = sent) } }
            if (media !is DResult.Ok) {
                if (outOf(media)) return park(job, choice)
                if (later(job, media)) return waitForNetwork(job, choice, all = media == DResult.Offline)
                val code = (media as? DResult.Failed)?.code ?: "offline"
                return if (code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, code)
            }
            // HEIC / video: the server cannot make a preview — send the phone's own before the commit (best effort)
            job.uri?.let { previews.uploadOwn(media.value, it, job.mime) }
            // Drive 1.7: when a photo or video was taken (EXIF / the video's own date), for the photo timeline
            val takenAt = if (live.supports(DMe.FEATURE_TAKEN_AT)) dates.of(file, job.mime, job.name) else null
            api.commit(media.value, job.folderId, job.name, job.mtime, onConflict, job.text, takenAt)
        }
        when (val r = committed) {
            is DResult.Ok -> {
                job.uri?.let { local.remember(r.value.first.id, sha, it) }
                discard(job)
                offlineTries = 0
                set(job.id) { it.copy(state = State.DONE, sent = it.total) }
                _changed.tryEmit(job.folderId)
                if (job.propose && r.value.second) _committed.tryEmit(Committed(r.value.first, job.scan))
                job.onDone?.invoke(r.value.first)
            }
            is DResult.Failed -> if (outOf(r)) park(job, choice) else if (later(job, r)) waitForNetwork(job, choice, all = false) else if (r.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, r.code)
            else -> unanswered(job, choice)
        }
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
    }

    /** Nobody is signed in. Signed out while the request was on its way reads as „no network“. */
    private fun outOf(r: DResult<*>): Boolean =
        r == DResult.NotConfigured || (r is DResult.Failed && r.http == 401) || (r == DResult.Offline && setup.isExpired())

    /** Worth another try for a file that is nowhere else: no connection, server trouble. */
    private fun later(job: Job, r: DResult<*>): Boolean =
        job.kept != null && (r == DResult.Offline || (r is DResult.Failed && (r.http >= 500 || r.http == 429)))

    private suspend fun unanswered(job: Job, choice: String?) = when {
        outOf(DResult.Offline) || !setup.isConfigured() -> park(job, choice)
        later(job, DResult.Offline) -> waitForNetwork(job, choice, all = true)
        else -> fail(job, "offline")
    }

    /**
     * [job] is tried again: after a while (longer each time), with the next upload, with the next start. No connection
     * ([all]) stops the whole queue; one the server stumbles over rests alone and holds up nobody.
     */
    private suspend fun waitForNetwork(job: Job, choice: String?, all: Boolean) {
        if (choice != null) conflictChoice[job.id] = choice
        set(job.id) { it.copy(state = State.QUEUED, sent = 0, code = WAIT_NETWORK) }
        mutex.withLock { if (all) queue.addFirst(job) else resting += job }
        val wait = (RETRY_MS shl offlineTries.coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS)
        offlineTries++
        val timer = scope.launch {
            delay(wait)
            if (all) offlineWait = null
            pump(rested = true)
        }
        if (all) offlineWait = timer
    }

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
        // without an owner: written while nobody knew who is signed in (a change of it dropped them, [dropFormer])
        val entries = written.all().filter { it.id !in mine && (it.owner == now.owner || it.owner.isEmpty()) }
        if (entries.isEmpty()) return
        mutex.withLock {
            for (e in entries) {
                val id = ids.incrementAndGet()
                val file = written.file(e.id)
                queue.addLast(
                    Job(
                        id, null, e.folderId, file = file, name = e.name, mime = e.mime, mtime = e.mtime, sha = runCatching { sha256(file) }.getOrNull(),
                        onExists = e.onExists, text = e.text, dropEmpty = e.dropEmpty, propose = e.scan, scan = e.scan, kept = e.id, signIn = now,
                    ),
                )
                _uploads.update { it + Upload(id, e.name, e.folderId, file.length()) }
            }
        }
        Timber.i("Drive: %d written file(s) of an earlier run go up now", entries.size)
        pump()
    }

    /** [job] needs its file no more. */
    private fun discard(job: Job) {
        job.file?.delete()
        job.kept?.let(written::drop)
    }

    private fun fail(job: Job, code: String) {
        // A scan Drive refuses for now (full, no right) exists nowhere else: it stays, is tried again with the next start and
        // goes when the person clears it from the list or after [DriveWritten.REFUSED_DAYS].
        if (!job.scan || job.kept == null || MediaScanJson.isScanCode(code)) {
            discard(job)
        } else {
            written.refused(job.kept)
            refused[job.id] = job
        }
        set(job.id) { it.copy(state = State.FAILED, code = code) }
        job.onDone?.invoke(null)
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
