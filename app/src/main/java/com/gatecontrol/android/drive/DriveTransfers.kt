package com.gatecontrol.android.drive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.support.CrashReports
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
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
        /** Whoever was signed in when it was picked: it goes up under this sign-in or not at all. */
        val signIn: SignIn,
    )

    override suspend fun unsent(): Int = mutex.withLock { queue.size + waiting.size } + _uploads.value.count { it.state == State.RUNNING }

    /** Uploads of another sign-in go, with their copies here. */
    override suspend fun dropFormer(owner: String) {
        val gone = mutex.withLock {
            val jobs = (queue + waiting.values).filter { it.signIn.owner != owner }
            queue.removeAll(jobs.toSet())
            waiting.values.removeAll(jobs.toSet())
            jobs
        }
        gone.forEach { it.file?.delete(); it.onDone?.invoke(null) }
        val ids = gone.map { it.id }.toSet()
        _uploads.update { list -> list.filter { it.id !in ids } }
    }

    override suspend fun changed() {
        _uploads.update { list -> list.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT } }
    }

    /** A file this device uploaded that may get the filing suggestion (D4): the person chose it, or a scan. */
    data class Committed(val node: DNode, val scan: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private val mutex = Mutex()
    private val ids = AtomicLong(0)
    private val queue = ArrayDeque<Job>()
    private val waiting = HashMap<Long, Job>()
    @Volatile private var running = false
    /** The server refused the sign-in: nothing goes up until the next one (or the next try of the person). */
    @Volatile private var signedOut = false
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
        // Signed in again: what waited goes on (another person's was dropped first, [dropFormer]).
        scope.launch {
            setup.revision.drop(1).collect {
                if (setup.isConfigured()) {
                    signedOut = false
                    pump()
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
    }

    private fun set(id: Long, f: (Upload) -> Upload) = _uploads.update { list -> list.map { if (it.id == id) f(it) else it } }

    /** Queues [uris] for the folder [folderId]. */
    fun upload(uris: List<Uri>, folderId: Long) {
        if (uris.isEmpty()) return
        signedOut = false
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
            pump()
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
        val signIn = setup.signIn()
        scope.launch {
            val sha = runCatching { sha256(file) }.getOrNull()
            mutex.withLock {
                val id = ids.incrementAndGet()
                queue.addLast(
                    Job(
                        id, null, folderId, file = file, name = name, mime = mime, mtime = System.currentTimeMillis(), sha = sha,
                        onExists = onExists, onDone = onDone, text = text, dropEmpty = dropEmpty, propose = scan, scan = scan, signIn = signIn,
                    ),
                )
                _uploads.update { it + Upload(id, name, folderId, file.length()) }
            }
            pump()
        }
    }

    /** The person's answer to a taken name: `version`, `rename` (keep both) or null (skip). */
    fun resolve(id: Long, onConflict: String?) {
        scope.launch {
            val job = mutex.withLock { waiting.remove(id) } ?: return@launch
            if (onConflict == null) {
                job.file?.delete()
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
    fun clearFinished() = _uploads.update { list -> list.filter { it.state == State.QUEUED || it.state == State.RUNNING || it.state == State.CONFLICT } }

    private suspend fun pump() {
        if (mutex.withLock { if (running) true else { running = true; false } }) return
        try {
            while (true) {
                if (_paused.value || signedOut) break
                if (network.waitsForWifi()) {
                    // every waiting upload says why it waits; the network's change starts the queue again
                    _uploads.update { list -> list.map { if (it.state == State.QUEUED) it.copy(code = WAIT_WIFI) else it } }
                    break
                }
                val job = mutex.withLock { queue.removeFirstOrNull() } ?: break
                runCatching {
                    withContext(job.signIn.asContext()) { setup.withSignIn(changed = { drop(job) }) { run(job) } }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Timber.d("Drive: upload failed (%s)", e.javaClass.simpleName)
                    job.file?.delete()
                    set(job.id) { it.copy(state = State.FAILED, code = "failed") }
                    job.onDone?.invoke(null)
                }
            }
        } finally {
            mutex.withLock { running = false }
        }
    }

    /** The sign-in changed: nothing of [job] goes up any more. */
    private fun drop(job: Job) {
        job.file?.delete()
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
            file.delete()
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
                        file.delete()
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
                is DResult.Failed -> return if (outOf(check)) park(job, choice) else if (check.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, check.code)
                DResult.Offline -> return fail(job, "offline")
                DResult.NotConfigured -> return park(job, choice)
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
                file.delete()
                set(job.id) { it.copy(state = State.DONE, sent = it.total) }
                _changed.tryEmit(job.folderId)
                if (job.propose && r.value.second) _committed.tryEmit(Committed(r.value.first, job.scan))
                job.onDone?.invoke(r.value.first)
            }
            is DResult.Failed -> if (outOf(r)) park(job, choice) else if (r.code == DriveJson.DEVICE_LOCKED) pause(job, choice) else fail(job, r.code)
            DResult.NotConfigured -> park(job, choice)
            else -> fail(job, "offline")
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

    private fun outOf(r: DResult<*>): Boolean = r == DResult.NotConfigured || (r is DResult.Failed && r.http == 401)

    private fun fail(job: Job, code: String) {
        job.file?.delete()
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
