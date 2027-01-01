package com.gatecontrol.android.drive.work

import android.net.Uri
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.drive.DArea
import com.gatecontrol.android.drive.DFolder
import com.gatecontrol.android.drive.DMe
import com.gatecontrol.android.drive.DNode
import com.gatecontrol.android.drive.DPhotoSettings
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DReview
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveNodeResolver
import com.gatecontrol.android.drive.DriveOps
import com.gatecontrol.android.drive.backup.DriveCameraUploads
import com.gatecontrol.android.drive.work.DriveWorkLogic.Dest
import com.gatecontrol.android.support.CrashReports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.Instant
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Arbeitsfotos getrennt sichern" (Drive 1.13, feature `photoClasses`; without it the same on this phone only): the work
 * folder and its settings, where a new photo goes ([placeNew], for the photo backup), the review mark, "Arbeit" /
 * "Privat" / "Zum Prüfen markieren" for photos in Drive ([assign], with [undo]), what the AI learns from (all on the
 * phone: [DriveWorkLabeler], [DriveWorkModel]; the places "Firma" and "Zuhause": [DriveWorkPlaces]; the work folder:
 * [learnFromStock]), marked photos sorted again once it is sure ([resort]) and the suggestions of "Aufräumen" ([suggest]).
 */
@Singleton
class DriveWorkPhotos @Inject constructor(
    private val api: DriveApi,
    private val live: DriveLive,
    private val store: DriveWorkStore,
    private val labeler: DriveWorkLabeler,
    private val camera: DriveCameraUploads,
    private val ops: DriveOps,
    private val geoLook: DriveWorkGeo,
    private val resolver: DriveNodeResolver,
    private val setup: SetupRepository? = null,
) {
    /** One sign-in for all steps (a list, then moving what is in it): after a change nothing more is moved or marked. */
    private suspend fun <T> oneSignIn(changed: () -> T, block: suspend () -> T): T = setup?.withSignIn(changed) { block() } ?: block()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)

    val settings: StateFlow<WorkSettings> = store.settings
    val learned: StateFlow<DriveWorkLogic.Learned> = store.learned
    val localReview: StateFlow<Map<Long, Int?>> = store.localReview

    /** The places "Firma" and "Zuhause" learned so far ([placesNow] reads them). */
    val places: StateFlow<List<WorkPlace>> = store.places

    /** Old photos backed up private without the mark (for the hint in the Photos tab). */
    val oldPrivate: StateFlow<Int> = store.oldPrivate

    fun clearOldPrivate() = store.clearOldPrivate()

    /** Drive 1.13 keeps the settings and the marks; without it this phone does. */
    fun serverClasses(me: DMe? = live.me.value): Boolean = me?.has(DMe.FEATURE_PHOTO_CLASSES) == true

    // ─── settings ───────────────────────────────────────────────────

    /** The person's settings from Drive 1.13 (nothing without it); a code when they could not be read. */
    suspend fun refreshSettings(): String? {
        if (!live.supports(DMe.FEATURE_PHOTO_CLASSES)) return null
        return when (val r = api.photoSettings()) {
            is DResult.Ok -> null.also { took(r.value) }
            else -> code(r)
        }
    }

    private suspend fun took(p: DPhotoSettings) {
        val areas = live.current()?.areas.orEmpty()
        store.update {
            it.copy(
                workFolder = p.workFolder,
                folderLabel = p.workFolder?.let { _ -> label(p, areas) ?: it.folderLabel },
                subfolders = p.workSubfolders,
                inMemories = p.workInMemories,
            )
        }
    }

    private fun label(p: DPhotoSettings, areas: List<DArea>): String? {
        val area = areas.firstOrNull { it.id == p.folderAreaId }?.label ?: return null
        val parts = p.folderPath.orEmpty().split('/').filter { it.isNotBlank() }
        return (listOf(area) + parts).joinToString(" › ")
    }

    /** "Arbeitsfotos nach": [folderId] (shown as [label]); null when it was taken, else a code (`invalid:<reason>`). */
    suspend fun chooseWorkFolder(folderId: Long, label: String): String? {
        if (live.supports(DMe.FEATURE_PHOTO_CLASSES)) {
            when (val r = api.putPhotoSettings(workFolder = folderId)) {
                is DResult.Ok -> took(r.value)
                is DResult.Failed -> return r.body?.get("reason")?.takeIf { it.isJsonPrimitive }?.asString?.let { "work_folder:$it" } ?: r.code
                else -> return code(r)
            }
        }
        store.update { it.copy(workFolder = folderId, folderLabel = label) }
        parents.clear()
        return null
    }

    suspend fun clearWorkFolder(): String? {
        if (live.supports(DMe.FEATURE_PHOTO_CLASSES)) {
            val r = api.putPhotoSettings(clearFolder = true)
            if (r !is DResult.Ok) return code(r)
        }
        store.update { it.copy(workFolder = null, folderLabel = null) }
        parents.clear()
        return null
    }

    suspend fun setSubfolders(on: Boolean): String? {
        if (live.supports(DMe.FEATURE_PHOTO_CLASSES)) {
            val r = api.putPhotoSettings(workSubfolders = on)
            if (r !is DResult.Ok) return code(r)
        }
        store.update { it.copy(subfolders = on) }
        return null
    }

    /** "Arbeitsfotos nie in Erinnerungen und Fotorahmen" ([on] = they may show): only Drive 1.13 can. */
    suspend fun setInMemories(on: Boolean): String? {
        val r = api.putPhotoSettings(workInMemories = on)
        if (r !is DResult.Ok) return code(r)
        store.update { it.copy(inMemories = on) }
        return null
    }

    fun setAutoSort(on: Boolean) = store.update { it.copy(autoSort = on) }
    fun setAskNewWifi(on: Boolean) = store.update { it.copy(askNewWifi = on) }
    fun setRemoveAfter(on: Boolean) = store.update { it.copy(removeAfter = on) }
    fun setZone(ssid: String, zone: WifiZone?) = store.setZone(ssid, zone)

    /** "Neu lernen". */
    fun resetLearning() {
        store.resetLearning()
        synchronized(this) { modelOf = null; model = null }
    }

    // ─── the AI ─────────────────────────────────────────────────────

    private var model: DriveWorkModel? = null
    private var modelOf: List<WorkExample>? = null

    /** The model of the examples now (trained again when they changed); null until there are a few of both kinds. */
    private suspend fun model(): DriveWorkModel? = withContext(Dispatchers.Default) {
        val ex = store.examples()
        synchronized(this@DriveWorkPhotos) {
            if (ex !== modelOf) {
                modelOf = ex
                model = if (DriveWorkFeatures.learned(ex).usable) DriveWorkModel.train(ex) else null
            }
            model
        }
    }

    /** What was learned, read from the phone if not yet. */
    suspend fun learnedNow(): DriveWorkLogic.Learned = withContext(Dispatchers.IO) { DriveWorkFeatures.learned(store.examples()) }

    /** The places learned, read from the phone if not yet. */
    suspend fun placesNow(): List<WorkPlace> = withContext(Dispatchers.IO) { store.placeBook(); store.places.value }

    /** The features of a photo in Drive (labeled once, then kept). */
    private suspend fun featuresOf(node: DNode): Map<Int, Float>? {
        val key = key(node)
        store.features(key)?.let { return it }
        val labels = labeler.ofNode(node) ?: return null
        return DriveWorkFeatures.of(labels, takenMs(node)).also { store.putFeatures(key, it) }
    }

    /** The AI's probability "work" of a photo in Drive; null while it cannot tell. */
    suspend fun score(node: DNode): Double? {
        val m = model() ?: return null
        return featuresOf(node)?.let { m.predict(it) }
    }

    /** One example per photo in Drive. */
    private fun key(node: DNode) = "n:${node.id}"

    /** Keys of an assignment taken back while it was still being learned. */
    private val undone = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun learnLater(nodes: List<DNode>, work: Boolean, source: WorkExample.Source) {
        val images = nodes.filter { isImage(it) }
        if (images.isEmpty()) return
        images.forEach { undone.remove(key(it)) }
        // where the person put it teaches the places too (not what "Aufräumen" left, not what a place said itself)
        val teachesPlaces = source != WorkExample.Source.PLACE && (work || source != WorkExample.Source.CLEANUP)
        scope.launch {
            for (n in images) {
                val f = runCatching { featuresOf(n) }.getOrNull()
                if (undone.remove(key(n))) continue
                f?.let { store.learn(WorkExample(key(n), work, source, it, System.currentTimeMillis())) }
                if (teachesPlaces) runCatching { geoOf(n) }.getOrNull()?.let { store.addPoint(PlacePoint(key(n), it, work, System.currentTimeMillis())) }
            }
            // something new learned: the marked photos again, a little later
            resortSoon(LEARNED_GAP_MS)
        }
    }

    /** Where a photo in Drive was taken: noted at the backup or looked up once on the phone ([DriveWorkGeo]). */
    private suspend fun geoOf(node: DNode): GeoPoint? {
        if (store.hasGeo(node.id)) return store.geo(node.id)
        val look = geoLook.of(node)
        if (look.known) store.putGeo(node.id, look.at)
        return look.at
    }

    private fun isImage(n: DNode) = !n.isDir && !n.encrypted && n.mime?.startsWith("image/") == true

    // ─── the photo backup ───────────────────────────────────────────

    /** Where a new photo goes, and what was found to get there ([features] of the photo, the WLAN [ssid], the place [at]). */
    data class NewPhoto(val placement: DriveWorkLogic.Placement, val features: Map<Int, Float>?, val ssid: String?, val at: GeoPoint? = null)

    /**
     * Where the photo [uri] taken at [takenMs] (at [at], its EXIF location) goes; null while no work folder is chosen
     * (all to Kamera-Uploads). The WLAN at the time it was taken first, then the place; else the AI (labels of the
     * phone's thumbnail); a photo older than the setup that nothing can tell goes private without the mark.
     */
    suspend fun placeNew(uri: Uri, takenMs: Long?, video: Boolean, at: GeoPoint? = null): NewPhoto? {
        val s = store.settings.value
        if (!s.active) return null
        val ssid = takenMs?.takeIf { it > 0 }?.let { store.wifiAt(it) }
        val zone = s.zones.zoneOf(ssid)
        val byWifi = zone == WifiZone.WORK || zone == WifiZone.HOME
        val place = if (byWifi || at == null) null else { store.placeBook(); DriveWorkPlaces.zoneAt(store.places.value, at) }
        val features = if (video) null else runCatching { labeler.ofUri(uri) }.getOrNull()?.let { DriveWorkFeatures.of(it, takenMs) }
        val needAi = !byWifi && place == null
        val score = if (needAi && features != null) model()?.predict(features) else null
        store.examples()
        val old = DriveWorkLogic.isOld(takenMs, store.since())
        return NewPhoto(DriveWorkLogic.place(zone, score, store.learned.value.ready, s.autoSort, at = place, old = old), features, ssid, at)
    }

    /** The folder of a work photo: the work folder, by year and month when set ([path] from the backup). */
    suspend fun workFolderFor(path: List<String>): DResult<Long> {
        val s = store.settings.value
        val base = s.workFolder ?: return DResult.Failed("no_folder", 0)
        return camera.under(base, if (s.subfolders) path else emptyList())
    }

    /**
     * After the backup put [node] where [p] said (the photo [mediaStoreId] on the phone): what it teaches the AI, the
     * review mark, and — set so — the work photo waits to go from the phone.
     */
    suspend fun afterBackup(node: DNode?, p: NewPhoto, mediaStoreId: Long, video: Boolean) {
        if (node != null) {
            val why = p.placement.why
            val source = if (why == DriveWorkLogic.Why.PLACE_WORK || why == DriveWorkLogic.Why.PLACE_HOME) WorkExample.Source.PLACE else WorkExample.Source.WIFI
            p.features?.let { f ->
                store.putFeatures(key(node), f)
                p.placement.learn?.let { work -> store.learn(WorkExample(key(node), work, source, f, System.currentTimeMillis())) }
            }
            // the WLAN "Firma" / "Zuhause" teaches the places (a place does not teach itself)
            val now = System.currentTimeMillis()
            if (p.at != null && (why == DriveWorkLogic.Why.WIFI_WORK || why == DriveWorkLogic.Why.WIFI_HOME)) {
                store.addPoint(PlacePoint(key(node), p.at, why == DriveWorkLogic.Why.WIFI_WORK, now))
            }
            if (p.placement.review) {
                // where a marked photo was taken, so it can be sorted again without reading it once more
                if (!video && (p.at != null || geoLook.canLook())) store.putGeo(node.id, p.at)
                mark(listOf(node.id), true, p.placement.hint)
            }
            if (p.placement.dest == Dest.WORK && p.placement.learn == null) store.addAuto(listOf(node.id))
            if (why == DriveWorkLogic.Why.OLD_PRIVATE) store.addOldPrivate()
        }
        if (p.placement.dest == Dest.WORK && store.settings.value.removeAfter) store.addRemoval(mediaStoreId, video)
    }

    /** Sets or clears the review mark: on the server with Drive 1.13 (else, or when it refuses, on this phone). */
    private suspend fun mark(ids: List<Long>, review: Boolean, hint: Int?): Boolean {
        if (ids.isEmpty()) return true
        if (live.supports(DMe.FEATURE_PHOTO_CLASSES)) {
            val r = api.photoReview(ids, review, hint)
            if (r is DResult.Ok) {
                if (!review) store.setLocalReview(ids, false, null)
                return true
            }
            Timber.i("Drive work: review mark not set (%s)", code(r))
            if (review) return false
        }
        store.setLocalReview(ids, review, hint)
        return true
    }

    // ─── assigning photos in Drive ──────────────────────────────────

    /** What an assignment did, to take it back: where each moved photo was, the marks before, what was learned. */
    data class Undo(
        val back: List<Pair<Long, Long>>,
        val marks: Map<Long, DReview?>,
        val learned: List<String>,
    ) {
        /** Both taken back at once. */
        operator fun plus(o: Undo) = Undo(back + o.back, marks + o.marks, learned + o.learned)
    }

    /** Of "Arbeit" / "Privat" / "Zum Prüfen markieren": [count] photos to [to]; [undo] takes it back; [error] a code. */
    data class Assigned(val to: Target, val count: Int, val undo: Undo?, val error: String? = null)

    enum class Target { WORK, PRIVATE, REVIEW }

    private val assignLock = Mutex()

    /**
     * [nodes] are work photos ([Target.WORK]: into the work folder by month, the mark gone), private ([Target.PRIVATE]:
     * out of the work folder into Kamera-Uploads by month, else where they are, the mark gone) or to be reviewed (the
     * mark, with the AI's hint). The AI learns from the first two ([source]; null: nothing — the phone's own sorting).
     */
    suspend fun assign(nodes: List<DNode>, to: Target, source: WorkExample.Source? = WorkExample.Source.ASSIGN): Assigned = oneSignIn({ Assigned(to, 0, null, "offline") }) { assignNow(nodes, to, source) }

    private suspend fun assignNow(nodes: List<DNode>, to: Target, source: WorkExample.Source?): Assigned = assignLock.withLock {
        val list = nodes.filter { !it.isDir && !it.encrypted }.distinctBy { it.id }
        if (list.isEmpty()) return@withLock Assigned(to, 0, null, "invalid")
        val s = store.settings.value
        val local = store.localReview.value
        val marksBefore = list.associate { it.id to (it.review ?: if (it.id in local) DReview(local[it.id]) else null) }
        val back = ArrayList<Pair<Long, Long>>()
        when (to) {
            Target.WORK, Target.PRIVATE -> {
                val dest = if (to == Target.WORK) Dest.WORK else Dest.PRIVATE
                if (dest == Dest.WORK && s.workFolder == null) return@withLock Assigned(to, 0, null, "no_work_folder")
                val underWork = HashMap<Long, Boolean>()
                if (dest == Dest.PRIVATE) {
                    for (n in list) if (!n.work && marksBefore[n.id] != null) underWork[n.id] = n.parentId?.let { isUnderWork(it) } == true
                }
                val moves = DriveWorkLogic.moves(list, dest, s.subfolders) { n -> n.work || underWork[n.id] == true }
                for ((path, group) in moves) {
                    val folder = when (val f = if (dest == Dest.WORK) workFolderFor(path) else camera.folder(path)) {
                        is DResult.Ok -> f.value
                        else -> return@withLock Assigned(to, 0, Undo(back, marksBefore, emptyList()).takeIf { back.isNotEmpty() }, code(f))
                    }
                    val moved = moveAll(group, folder)
                    group.filter { it.id in moved }.forEach { n -> n.parentId?.let { back += n.id to it } }
                    if (moved.size < group.size && moved.isEmpty()) {
                        return@withLock Assigned(to, 0, Undo(back, marksBefore, emptyList()).takeIf { back.isNotEmpty() }, "move_failed")
                    }
                }
                mark(list.filter { marksBefore[it.id] != null }.map { it.id }, false, null)
                // the person's own choice ("Arbeit" / "Privat", "Aufräumen") is a decision; the phone's sorting is not
                if (source == WorkExample.Source.ASSIGN || source == WorkExample.Source.CLEANUP) store.decide(list, work = dest == Dest.WORK)
                if (source != null) learnLater(list, work = dest == Dest.WORK, source = source)
            }
            Target.REVIEW -> {
                val hints = HashMap<Long, Int?>()
                for (n in list) hints[n.id] = runCatching { score(n) }.getOrNull()?.let { DriveWorkLogic.percent(it) } ?: marksBefore[n.id]?.hint
                for ((hint, ids) in hints.entries.groupBy({ it.value }, { it.key })) {
                    if (!mark(ids, true, hint)) return@withLock Assigned(to, 0, null, "review_failed")
                }
            }
        }
        Assigned(to, list.size, Undo(back, marksBefore, if (to == Target.REVIEW || source == null) emptyList() else list.map { key(it) }))
    }

    /** "Rückgängig": the photos back where they were, their marks as before, the examples forgotten. */
    suspend fun undo(u: Undo): String? = oneSignIn({ "offline" }) { undoNow(u) }

    private suspend fun undoNow(u: Undo): String? = assignLock.withLock {
        undone.addAll(u.learned)
        store.forget(u.learned)
        store.forgetDecisions(u.learned.mapNotNull { it.removePrefix("n:").toLongOrNull() })
        var error: String? = null
        for ((parent, ids) in u.back.groupBy({ it.second }, { it.first })) {
            val moved = moveAll(ids.map { id -> stub(id) }, parent)
            if (moved.size < ids.size) error = "move_failed"
        }
        val had = u.marks.filterValues { it != null }
        for ((hint, ids) in had.entries.groupBy({ it.value?.hint }, { it.key })) mark(ids, true, hint)
        mark(u.marks.filterValues { it == null }.keys.toList(), false, null)
        error
    }

    private fun stub(id: Long) = DNode(id, "", null, "", false, 0, null, null, 0, null, null, null)

    /** Moves [nodes] into [folder] (Drive 1.12: one job; else one by one); the ids moved. */
    private suspend fun moveAll(nodes: List<DNode>, folder: Long): Set<Long> {
        val ids = nodes.map { it.id }.filter { id -> nodes.first { it.id == id }.parentId != folder }
        if (ids.isEmpty()) return nodes.map { it.id }.toSet()
        if (live.supports(DMe.FEATURE_BULK)) {
            when (val r = ops.start("move", ids, folder, "rename", nodes.firstOrNull()?.name?.takeIf { it.isNotEmpty() }, null)) {
                is DResult.Ok -> {
                    val job = ops.await(r.value.id)
                    ops.forget(r.value.id)
                    val results = job.op.results
                    if (job.op.state != "done" && (results?.done ?: 0) == 0) return nodes.filter { it.parentId == folder }.map { it.id }.toSet()
                    val failed = results?.failed?.map { it.id }?.toSet().orEmpty()
                    return (nodes.map { it.id }.toSet() - failed)
                }
                else -> Timber.i("Drive work: move job not started (%s)", code(r))
            }
        }
        val done = HashSet<Long>()
        nodes.filter { it.parentId == folder }.forEach { done += it.id }
        for (id in ids) if (api.move(id, folder) is DResult.Ok) done += id
        return done
    }

    // whether a folder lies below the work folder (by its path), kept per folder
    private val parents = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()

    private suspend fun isUnderWork(folderId: Long): Boolean {
        val work = store.settings.value.workFolder ?: return false
        if (folderId == work) return true
        parents[folderId]?.let { return it }
        val f = api.folder(folderId, limit = 1).valueOrNull() ?: return false
        return (f.crumbs.any { it.id == work }).also { parents[folderId] = it }
    }

    /** [f] is the work folder or lies below it. */
    fun isWorkFolder(f: DFolder): Boolean {
        val work = store.settings.value.workFolder ?: return false
        return f.node.id == work || f.crumbs.any { it.id == work }
    }

    /**
     * A move of the normal selection: photos into the work folder ([intoWork] true) or out of it (false) teach the AI
     * as well; null: neither.
     */
    fun learnMove(nodes: List<DNode>, intoWork: Boolean?) {
        if (intoWork == null || nodes.isEmpty() || !store.settings.value.active) return
        store.decide(nodes, work = intoWork)
        learnLater(nodes, intoWork, WorkExample.Source.MOVE)
        if (nodes.any { it.review != null || it.id in store.localReview.value }) scope.launch { mark(nodes.map { it.id }, false, null) }
    }

    /** A move of the normal selection from [from] (null: the photos) into [target]: into or out of the work folder. */
    fun learnMoved(nodes: List<DNode>, from: DFolder?, target: DFolder) {
        if (!store.settings.value.active) return
        if (isWorkFolder(target)) {
            learnMove(nodes.filter { !it.work }, true)
        } else {
            val fromWork = from != null && isWorkFolder(from)
            learnMove(nodes.filter { it.work || fromWork }, false)
        }
    }

    // ─── sorting the marked photos again ────────────────────────────

    /** "N Fotos selbst einsortiert" ([undo]: "Rückgängig"); the Photos tab shows it and clears it. */
    data class AutoSorted(val count: Int, val undo: Undo?, val stamp: Long = System.nanoTime())

    private val _autoSorted = MutableStateFlow<AutoSorted?>(null)
    val autoSorted: StateFlow<AutoSorted?> = _autoSorted.asStateFlow()

    fun autoSortedShown() { _autoSorted.value = null }

    private val resortLock = Mutex()
    @Volatile private var resortedAt = 0L
    private var resortLater: Job? = null
    // when the waiting [resortLater] runs (0: it runs now, or there is none)
    private var resortWaits = 0L

    /**
     * [resort] in the background: at once when the last was [gapMs] ago, else that long after it. One at a time; a
     * sooner one replaces one still waiting.
     */
    fun resortSoon(gapMs: Long = 0L) {
        synchronized(this) {
            val at = maxOf(System.currentTimeMillis(), resortedAt + gapMs)
            val pending = resortLater
            if (pending?.isActive == true) {
                if (resortWaits == 0L || resortWaits <= at) return
                pending.cancel()
            }
            resortWaits = at
            resortLater = scope.launch {
                delay(at - System.currentTimeMillis())
                synchronized(this@DriveWorkPhotos) {
                    if (!isActive) return@launch
                    resortWaits = 0L
                }
                runCatching { resort() }.onFailure { if (it is CancellationException) throw it }
                // the old photos in portions, one after the other
                while (resortMore) {
                    resortMore = false
                    delay(OLD_NEXT_MS)
                    runCatching { resort() }.onFailure { if (it is CancellationException) throw it }
                }
            }
        }
    }

    /**
     * The photos marked "zu prüfen" looked at again ("Selbst einsortieren, wenn sicher" on): the place they were taken
     * at (still on the phone, or noted at the backup), else the AI once it learned and is sure; an old photo (taken
     * before the setup — marked by an earlier version) that neither can tell loses the mark unless the AI thinks it
     * rather work. Sorted through [assign] — work into the work folder, private loses the mark; only a place's sorting
     * is an example, the AI's never. Photos whose sorting the person took back stay. Old photos [OLD_BATCH] a run (the
     * next run follows soon). The number sorted ([autoSorted] then).
     */
    suspend fun resort(): Int = oneSignIn({ 0 }) { resortNow() }

    private suspend fun resortNow(): Int {
        val s = store.settings.value
        if (!s.active || !s.autoSort) return 0
        if (!resortLock.tryLock()) return 0
        var more = false
        try {
            resortedAt = System.currentTimeMillis()
            store.examples()
            val learned = store.learned.value
            val ready = learned.ready
            val places = placesNow()
            // the model as soon as it can tell a little (an old photo's hint), deciding alone only once ready
            val m = if (learned.usable) model() else null
            val held = store.placeBook().held
            val since = store.since()
            val groups = LinkedHashMap<DriveWorkLogic.Resorted, MutableList<DNode>>()
            var old = 0
            forMarked { n, i ->
                if (!isImage(n) || n.id in held) return@forMarked true
                val isOld = DriveWorkLogic.isOld(takenMs(n), since)
                // beyond the newest few only old photos, and only from what is known already (nothing labeled anew)
                if (!isOld && i >= RESORT_LOOK) return@forMarked true
                val cheap = i >= RESORT_LOOK
                val geo = when {
                    places.isEmpty() -> null
                    cheap -> store.geo(n.id)
                    else -> runCatching { geoOf(n) }.getOrNull()
                }
                val at = geo?.let { DriveWorkPlaces.zoneAt(places, it) }
                val score = if (at != null) null else {
                    val f = if (cheap) store.features(key(n)) else runCatching { featuresOf(n) }.getOrNull()
                    f?.let { m?.predict(it) } ?: if (isOld) DriveWorkLogic.hintOf(n, store.localReview.value)?.let { it / 100.0 } else null
                }
                val r = DriveWorkLogic.resort(score, at, ready, autoSort = true, old = isOld)
                if (r != null) {
                    groups.getOrPut(r) { mutableListOf() } += n
                    if (r.old && ++old >= OLD_BATCH) {
                        more = true
                        return@forMarked false
                    }
                }
                true
            }
            var count = 0
            var undo: Undo? = null
            for ((r, nodes) in groups) {
                if (!store.settings.value.autoSort) break
                val a = assign(nodes, if (r.dest == Dest.WORK) Target.WORK else Target.PRIVATE, DriveWorkLogic.learnsFrom(r))
                a.undo?.let { u -> undo = undo?.plus(u) ?: u }
                if (a.error == null) {
                    count += a.count
                    if (r.dest == Dest.WORK) store.addAuto(nodes.map { it.id })
                }
            }
            if (count > 0) {
                Timber.i("Drive work: %d marked photos sorted", count)
                _autoSorted.value = AutoSorted(count, undo)
            }
            if (count == 0) more = false
            return count
        } finally {
            resortLock.unlock()
            // a full batch of old photos: the next one soon
            resortMore = more
        }
    }

    // [resort] stopped after a full batch of old photos
    @Volatile private var resortMore = false

    /**
     * Each photo marked "zu prüfen", the newest first, with its index, until [each] says stop: Drive's (1.13,
     * `class=review`, at most [RESORT_SCAN]), else this phone's marks (the newest [RESORT_LOOK], each fetched).
     */
    private suspend fun forMarked(each: suspend (DNode, Int) -> Boolean) {
        var i = 0
        if (!live.supports(DMe.FEATURE_PHOTO_CLASSES)) {
            for (id in store.localReview.value.keys.toList().takeLast(RESORT_LOOK).reversed()) {
                val n = resolver.resolve(id) ?: continue
                if (!each(n, i++)) return
            }
            return
        }
        var before: String? = null
        while (i < RESORT_SCAN) {
            val page = api.photos(before = before, limit = 120, cls = "review").valueOrNull() ?: return
            for (n in page.items) {
                if (i >= RESORT_SCAN || !each(n, i++)) return
            }
            before = page.next ?: return
        }
    }

    /** "Rückgängig" of [resort]: as [undo]; the photos wait for the person from then on. */
    suspend fun undoAutoSorted(u: Undo): String? = oneSignIn({ "offline" }) { undoAutoSortedNow(u) }

    private suspend fun undoAutoSortedNow(u: Undo): String? {
        store.hold(u.marks.keys)
        return undo(u)
    }

    // ─── learning from the work folder ──────────────────────────────

    /**
     * The newest photos of the work folder (Drive 1.13, `class=work`) are examples of work — also those put there in the
     * portal or on another device; not those this phone put there alone. One per photo, at most [STOCK_LABEL] new ones a
     * time, every [STOCK_EVERY_MS] (or [force]). Their places too, when they are still on the phone.
     */
    suspend fun learnFromStock(force: Boolean = false): Int = oneSignIn({ 0 }) { learnFromStockNow(force) }

    private suspend fun learnFromStockNow(force: Boolean): Int {
        if (!store.settings.value.active || !live.supports(DMe.FEATURE_PHOTO_CLASSES)) return 0
        if (!force && System.currentTimeMillis() - store.stockAt() < STOCK_EVERY_MS) return 0
        if (!stockLock.tryLock()) return 0
        try {
            val seen = ArrayList<DNode>()
            var before: String? = null
            while (seen.size < STOCK_LOOK) {
                val page = api.photos(before = before, limit = 120, cls = "work").valueOrNull() ?: break
                seen += page.items
                before = page.next ?: break
            }
            if (seen.isEmpty()) return 0
            store.setStockAt(System.currentTimeMillis())
            val known = store.examples().map { it.key }.toSet()
            val take = DriveWorkLogic.stockExamples(seen.take(STOCK_LOOK), known, store.placeBook().auto, STOCK_LABEL)
            var learned = 0
            for (n in take) {
                val f = runCatching { featuresOf(n) }.getOrNull() ?: continue
                store.learn(WorkExample(key(n), true, WorkExample.Source.FOLDER, f, System.currentTimeMillis()))
                runCatching { geoOf(n) }.getOrNull()?.let { store.addPoint(PlacePoint(key(n), it, true, System.currentTimeMillis())) }
                learned++
            }
            if (learned > 0) Timber.i("Drive work: learned from %d photos of the work folder", learned)
            return learned
        } finally {
            stockLock.unlock()
        }
    }

    private val stockLock = Mutex()

    /** After a backup run: learn from the work folder (from time to time), then the marked photos again. */
    fun afterRun() {
        if (!store.settings.value.active) return
        scope.launch {
            runCatching { learnFromStock() }.onFailure { if (it is CancellationException) throw it }
            resortSoon(AFTER_RUN_GAP_MS)
        }
    }

    /** "Prüfen" opened: learn from the work folder ([unmetered] only; from time to time), the marked photos at once. */
    fun reviewOpened(unmetered: Boolean) {
        if (!store.settings.value.active) return
        scope.launch {
            if (unmetered) runCatching { learnFromStock() }.onFailure { if (it is CancellationException) throw it }
            resortSoon()
        }
    }

    // ─── Aufräumen ──────────────────────────────────────────────────

    /**
     * The suggestions of "Aufräumen": the newest [limit] private photos (Kamera-Uploads when Drive knows them), each
     * labeled on the phone and scored; [onProgress] hears how far it got. Empty while the AI cannot tell yet.
     */
    suspend fun suggest(limit: Int = 240, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<DriveWorkLogic.Suggestion> {
        val m = model() ?: return emptyList()
        val photos = ArrayList<DNode>()
        val classes = live.supports(DMe.FEATURE_PHOTO_CLASSES)
        val cameraOnly = live.supports(DMe.FEATURE_PHOTOS_FOLDER)
        var before: String? = null
        while (photos.size < limit) {
            val page = api.photos(before = before, limit = 120, camera = cameraOnly, cls = if (classes) "private" else null).valueOrNull() ?: break
            // never again what the person decided (also after a move, a rename or a new upload: [DriveWorkDecisions])
            photos += store.undecided(page.items.filter { isImage(it) && !it.work && it.review == null && it.id !in store.localReview.value })
            before = page.next ?: break
        }
        if (!store.decisionsComplete()) scope.launch { runCatching { completeDecisions() }.onFailure { if (it is CancellationException) throw it } }
        val list = photos.take(limit)
        val scored = ArrayList<Pair<DNode, Double>>()
        for ((i, n) in list.withIndex()) {
            onProgress(i, list.size)
            featuresOf(n)?.let { scored += n to m.predict(it) }
        }
        onProgress(list.size, list.size)
        // the hint in the Photos tab counts what the page shows
        return DriveWorkLogic.suggestions(scored).also { s -> store.setSuggested(s.size) }
    }

    /**
     * "N Fotos nach Arbeit verschieben" (also "Nichts verschieben"): [chosen] are work, [left] stay private — both
     * decided (never suggested again, [DriveWorkStore.decide]), the AI learns both.
     */
    suspend fun cleanup(chosen: List<DNode>, left: List<DNode>): Assigned = oneSignIn({ Assigned(Target.WORK, 0, null, "offline") }) { cleanupNow(chosen, left) }

    private suspend fun cleanupNow(chosen: List<DNode>, left: List<DNode>): Assigned {
        store.decide(left, work = false)
        learnLater(left, work = false, source = WorkExample.Source.CLEANUP)
        val r = if (chosen.isEmpty()) Assigned(Target.WORK, 0, null) else assign(chosen, Target.WORK, WorkExample.Source.CLEANUP)
        if (r.error == null) store.setSuggested(0)
        return r
    }

    private val completeLock = Mutex()

    /**
     * Once: the decisions kept by node id alone (the app up to 1.129, [DriveWorkDecisions.fromExamples]) get the
     * photo's content and size with time, so a later copy of it is known too. Done when every one was looked at (a
     * photo gone counts as looked at); offline it tries again at the next look.
     */
    private suspend fun completeDecisions() {
        if (!completeLock.tryLock()) return
        try {
            val ids = store.decisions().filter { d -> d.keys.all { it.startsWith("n:") } }
                .flatMap { d -> d.keys.mapNotNull { it.substring(2).toLongOrNull() } }.distinct()
            for (part in ids.chunked(COMPLETE_CHUNK)) {
                val nodes = ArrayList<DNode>()
                for (id in part) {
                    when (val r = api.node(id)) {
                        is DResult.Ok -> nodes += r.value
                        is DResult.Failed -> if (r.http != 404 && r.http != 403) return
                        else -> return
                    }
                }
                store.undecided(nodes)
            }
            store.setDecisionsComplete()
        } finally {
            completeLock.unlock()
        }
    }

    /** When "Aufräumen" last looked (ms). */
    fun suggestedAt(): Long = store.suggestedAt()

    /** How many photos it suggested then. */
    val suggested: StateFlow<Int> = store.suggested

    // ─── helpers ────────────────────────────────────────────────────

    private fun takenMs(n: DNode): Long? = (n.takenAt ?: n.mtime)?.let { iso ->
        runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun code(r: DResult<*>): String = when (r) {
        is DResult.Failed -> r.code
        DResult.Offline -> "offline"
        DResult.NotConfigured -> "not_configured"
        is DResult.Ok -> "invalid"
    }

    private companion object {
        /** Marked photos looked at again per run (labeled if need be). */
        const val RESORT_LOOK = 400
        /** Beyond them old photos only, of at most this many marked photos per run. */
        const val RESORT_SCAN = 3000
        /** Old photos unmarked per run at most; the next run follows after [OLD_NEXT_MS]. */
        const val OLD_BATCH = 200
        const val OLD_NEXT_MS = 60L * 1000
        /** After something was learned, not sooner than this after the last look. */
        const val LEARNED_GAP_MS = 5L * 60 * 1000
        /** After a backup run, not sooner than this after the last look. */
        const val AFTER_RUN_GAP_MS = 2L * 60 * 1000
        /** The work folder's newest photos looked at, and labeled at most per time. */
        const val STOCK_LOOK = 300
        const val STOCK_LABEL = 80
        const val STOCK_EVERY_MS = 6L * 60 * 60 * 1000
        /** Decisions completed per write ([completeDecisions]). */
        const val COMPLETE_CHUNK = 50
    }
}
