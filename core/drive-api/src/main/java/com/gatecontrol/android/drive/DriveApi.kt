package com.gatecontrol.android.drive

import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.scan.MediaScanHttp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import okio.buffer
import okio.source
import retrofit2.Response
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Drive plugin's app API (plugin README "API") through the core's plugin bridge
 * (`/api/v1/client/plugins/gatecontrol-drive/api/…`) and GateControl's media routes (`…/media`, resumable).
 * The only place that knows the routes: one method per route, answers parsed by [DriveJson]. Works over the
 * server's public address — no VPN needed. Never throws (except cancellation).
 */
@Singleton
class DriveApi @Inject constructor(
    private val setupRepository: SetupRepository,
    private val apiClientProvider: ApiClientProvider,
    private val settingsRepository: SettingsRepository,
    private val homeCache: com.gatecontrol.android.homecache.HomeCacheLan,
) {
    companion object {
        const val CODE_INVALID = "invalid_answer"
        /** At most this many ids per album call (plugin README). */
        private const val ALBUM_IDS_MAX = 500
        /** At most this many ids per `POST|DELETE frame/photos` (Drive 1.31). */
        private const val FRAME_IDS_MAX = 500
        /** At most this many ids in one `GET frame/photos?ids=` (the address stays short). */
        private const val FRAME_QUERY_MAX = 100
        /** At most this many ids per `photos/review` (Drive 1.13). */
        private const val REVIEW_IDS_MAX = 500
        private const val TIMEOUT_MS = 25_000L
        /** The AI takes its time: a question, what a scan is. */
        private const val AI_TIMEOUT_MS = 60_000L
        /** A scan read by the AI and written as Word or Excel. */
        private const val CONVERT_TIMEOUT_MS = 180_000L
        /** Small files go in one piece. */
        private const val RESUMABLE_FROM = 8L * 1024 * 1024
        /** Part size of a resumable upload: a multiple of 64 KiB. */
        private const val PART_BYTES = 8L * 1024 * 1024
        private const val PART_TIMEOUT_MS = 15 * 60_000L
        private const val PLAIN_TIMEOUT_MS = 60 * 60_000L
        private const val RESUME_TRIES = 5
        private const val DEFAULT_MIME = "application/octet-stream"
        private val random = SecureRandom()
        private val HEX_SHA = Regex("^[0-9a-fA-F]{64}$")
    }

    private suspend fun lang(): Map<String, String> =
        runCatching { settingsRepository.getLocale().first() }.getOrNull()?.takeIf { it == "de" || it == "en" }
            ?.let { mapOf("lang" to it) } ?: emptyMap()

    private suspend fun <T> call(
        timeoutMs: Long = TIMEOUT_MS,
        media: Boolean = false,
        request: suspend ApiClient.() -> Response<JsonObject>,
        parse: (JsonObject) -> T?,
    ): DResult<T> {
        val url = setupRepository.getServerUrl()
        if (url.isBlank() || !setupRepository.isConfigured()) return DResult.NotConfigured
        return try {
            val client = if (media) apiClientProvider.mediaClient(url) else apiClientProvider.getClient(url)
            val response = withTimeoutOrNull(timeoutMs) { client.request() } ?: return DResult.Offline
            if (response.isSuccessful) {
                val body = response.body() ?: JsonObject()
                if (DriveJson.isRefusal(body)) return DResult.Failed(DriveJson.errorCode(body) ?: "failed", response.code(), body).also(::seen)
                parse(body)?.let { DResult.Ok(it) } ?: DResult.Failed(CODE_INVALID, response.code())
            } else {
                val err = errorJson(response)
                DResult.Failed(DriveJson.failureCode(response.code(), err), response.code(), err).also(::seen)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DResult.Offline
        } catch (e: Exception) {
            Timber.d("Drive: call failed (%s)", e.javaClass.simpleName)
            DResult.Failed(CODE_INVALID, 0)
        }
    }

    private val _locked = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** A write was refused with `423 device_locked`: Drive stopped this device (ransomware protection, Drive 1.6). */
    val locked: SharedFlow<Unit> = _locked.asSharedFlow()

    private fun seen(f: DResult.Failed) {
        if (f.code == DriveJson.DEVICE_LOCKED) _locked.tryEmit(Unit)
    }

    private fun errorJson(response: Response<*>): JsonObject? = runCatching {
        response.errorBody()?.use { b -> b.string().takeIf { it.length < 65_536 } }
            ?.let { JsonParser.parseString(it).takeIf { e -> e.isJsonObject }?.asJsonObject }
    }.getOrNull()

    private val unit: (JsonObject) -> Unit = { }

    private suspend fun <T> get(path: String, query: Map<String, String> = emptyMap(), parse: (JsonObject) -> T?): DResult<T> {
        // Drive 1.24 (`homeCachePreviews`): at home the lists carry the device's LAN addresses as well, so their previews
        // may come with hints for the home gateway — only when "at home" is known already (a list never waits for it)
        val local = if (homePreviewsOn) homeCache.localHeaderIfKnown() else null
        return if (local == null) call(request = { pluginGet(DRIVE_PLUGIN, path, query + lang()) }, parse = parse)
        else call(request = { pluginGetWithLocal(DRIVE_PLUGIN, path, query + lang(), local) }, parse = parse)
    }

    private suspend fun <T> post(path: String, body: JsonObject, parse: (JsonObject) -> T?) =
        call(request = { pluginPost(DRIVE_PLUGIN, path, body, lang()) }, parse = parse)

    private suspend fun <T> put(path: String, body: JsonObject, parse: (JsonObject) -> T?) =
        call(request = { pluginPut(DRIVE_PLUGIN, path, body, lang()) }, parse = parse)

    private suspend fun <T> patch(path: String, body: JsonObject, parse: (JsonObject) -> T?) =
        call(request = { pluginPatch(DRIVE_PLUGIN, path, body, lang()) }, parse = parse)

    private suspend fun <T> del(path: String, parse: (JsonObject) -> T?, query: Map<String, String> = emptyMap()) =
        call(request = { pluginDelete(DRIVE_PLUGIN, path, query + lang()) }, parse = parse)

    private suspend fun <T> delWithBody(path: String, body: JsonObject, parse: (JsonObject) -> T?) =
        call(request = { pluginDeleteWithBody(DRIVE_PLUGIN, path, body, lang()) }, parse = parse)

    private fun bad(): DResult<Nothing> = DResult.Failed(CODE_INVALID, 0)

    // ─── who, where ─────────────────────────────────────────────────

    suspend fun me(): DResult<DMe> = get("me", parse = DriveJson::me).also { r ->
        if (r is DResult.Ok) {
            homeCacheOn = r.value.has(DMe.FEATURE_HOME_CACHE)
            homePreviewsOn = homeCacheOn && r.value.has(DMe.FEATURE_HOME_CACHE_PREVIEWS)
        }
    }

    /** The last `GET me` named `homeCache` (Drive 1.20 on GateControl 1.231+): downloads may come from the home gateway. */
    @Volatile
    private var homeCacheOn = false

    /** The last `GET me` named `homeCachePreviews` (Drive 1.24 on GateControl 1.249+): previews may come from the home gateway. */
    @Volatile
    private var homePreviewsOn = false

    suspend fun areas(): DResult<List<DArea>> = get("areas", parse = DriveJson::areas)

    // ─── the tree ───────────────────────────────────────────────────

    suspend fun node(id: Long): DResult<DNode> = get("nodes/$id", parse = DriveJson::nodeAnswer)

    /** The folder [id]: its place (crumbs) and its content, folders first. */
    suspend fun folder(
        id: Long,
        sort: String = "name",
        order: String = "asc",
        offset: Int = 0,
        limit: Int = 500,
        /** Drive 1.32: this phone's vault device — a placeholder then says whether the copy is here (`thisDevice`). */
        vaultDevice: String? = null,
    ): DResult<DFolder> {
        val device = vaultDevice?.let(DriveJson::vaultId)?.let { mapOf("deviceId" to it) }.orEmpty()
        val head = call(request = { pluginGet(DRIVE_PLUGIN, "nodes/$id", device + lang()) }, parse = { it })
        if (head !is DResult.Ok) return head.notOk()
        val q = mapOf("sort" to sort, "order" to order, "offset" to offset.toString(), "limit" to limit.toString()) + device
        // Drive 1.11: a vault folder is opened from the menu only, never from a list (an older Drive still lists them)
        return get("nodes/$id/children", q) { DriveJson.folder(head.value, it)?.let(DriveLogic::withoutVaults) }
    }

    /**
     * The subfolders of [id] for the menu's tree, by name, never a vault folder. With [apart] (Drive 1.11
     * `vaultsApart`) the server sends folders only, each with `hasDirs`; else the folders of the usual list.
     */
    suspend fun dirs(id: Long, apart: Boolean, limit: Int = 500): DResult<List<DTreeDir>> {
        val q = buildMap {
            put("sort", "name")
            put("order", "asc")
            put("limit", limit.toString())
            if (apart) put("dirs", "1")
        }
        return get("nodes/$id/children", q, DriveJson::treeDirs)
    }

    /** A new folder; a taken name gets a free one ([rename]) or `409 exists`. */
    suspend fun createFolder(parentId: Long, name: String, rename: Boolean = true): DResult<DNode> =
        post("nodes", DriveJson.mkdirBody(parentId, name, rename), DriveJson::nodeAnswer)

    suspend fun rename(id: Long, name: String): DResult<DNode> = patch("nodes/$id", DriveJson.patchBody(name, null), DriveJson::nodeAnswer)

    suspend fun move(id: Long, parentId: Long): DResult<DNode> = patch("nodes/$id", DriveJson.patchBody(null, parentId), DriveJson::nodeAnswer)

    /** Moved under another name (keep both, without Drive 1.12). */
    suspend fun renameAndMove(id: Long, name: String, parentId: Long): DResult<DNode> =
        patch("nodes/$id", DriveJson.patchBody(name, parentId), DriveJson::nodeAnswer)

    /** Into the trash. */
    /**
     * To the trash. [everywhere]: the user's other devices also remove their copies when next online (Drive 1.2+;
     * an older Drive ignores it and just trashes).
     */
    suspend fun delete(id: Long, everywhere: Boolean = false): DResult<Unit> =
        del("nodes/$id", unit, if (everywhere) mapOf("everywhere" to "1") else emptyMap())

    /**
     * "Deleted on this device" (Drive 1.5 `deleteAfter`): the file goes into the trash in [seconds], unless it comes
     * back before ([unmark]). A node marked already keeps its earlier time. [device] names the asking device.
     */
    suspend fun deleteAfter(id: Long, seconds: Long, device: String?): DResult<DMark> {
        val q = buildMap {
            put("after", seconds.coerceIn(1, 365L * 86_400).toString())
            device?.takeIf { DriveJson.DEVICE_ID.matches(it) }?.let { put("device", it) }
        }
        return del("nodes/$id", DriveJson::mark, q)
    }

    /** Ends the mark of [deleteAfter]: the file stays (`PATCH nodes/<id> { deleteAt: null }`). */
    suspend fun unmark(id: Long): DResult<Unit> {
        val body = DriveJson.UNMARK_BODY.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
        return call(request = { pluginPatchRaw(DRIVE_PLUGIN, "nodes/$id", body, lang()) }, parse = unit)
    }

    /** Files deleted "everywhere" on another device that this one still has to remove (Drive 1.2+). */
    suspend fun wipes(): DResult<List<DWipe>> = get("wipes", parse = DriveJson::wipes)

    /** This device has removed (or never had) these files. */
    suspend fun wipesDone(ids: List<Long>): DResult<Unit> = post("wipes/done", DriveJson.wipesDoneBody(ids), unit)

    /** [media] `image` | `video` (Drive 1.25, `mediaFilter`): only those; [q] may then be empty (the newest of them). */
    suspend fun search(q: String, area: String? = null, media: String? = null): DResult<List<DNode>> {
        val query = buildMap {
            put("q", q)
            if (area != null) put("area", DriveJson.areaId(area) ?: return bad())
            if (media != null) put("media", media.takeIf { it in DriveJson.MEDIA_KINDS } ?: return bad())
        }
        return get("search", query) { o -> DriveJson.items(o)?.let(DriveLogic::withoutVaults) }
    }

    suspend fun changes(since: Long, limit: Int = 500): DResult<DChanges> =
        get("changes", mapOf("since" to since.toString(), "limit" to limit.toString()), DriveJson::changes)

    // ─── versions, trash ────────────────────────────────────────────

    suspend fun versions(id: Long): DResult<DVersions> = get("nodes/$id/versions", parse = DriveJson::versions)

    suspend fun restoreVersion(id: Long, versionId: Long): DResult<DNode> = post("nodes/$id/versions/$versionId/restore", JsonObject(), DriveJson::nodeAnswer)

    suspend fun deleteVersion(id: Long, versionId: Long): DResult<Unit> = del("nodes/$id/versions/$versionId", unit)

    // ─── "Offline verfügbar" (Drive 1.20, feature `offline`) ─────────

    /** The files and folders I marked, newest first (only ones I may still read, not in the trash). */
    suspend fun offline(): DResult<List<DNode>> = get("offline", parse = DriveJson::items)

    /** Marks [id] (a file, or a folder with everything below it); at most 500 a person (`invalid { field: offline }`). */
    suspend fun markOffline(id: Long): DResult<DNode> = put("nodes/$id/offline", JsonObject(), DriveJson::nodeAnswer)

    /** Takes the mark off [id] (fine for a node that is gone too). */
    suspend fun unmarkOffline(id: Long): DResult<Unit> = del("nodes/$id/offline", unit)

    suspend fun trash(area: String? = null): DResult<List<DNode>> {
        val q = if (area == null) emptyMap() else mapOf("area" to (DriveJson.areaId(area) ?: return bad()))
        return get("trash", q, DriveJson::items)
    }

    suspend fun restoreFromTrash(id: Long): DResult<DNode> = post("trash/$id/restore", JsonObject(), DriveJson::nodeAnswer)

    /** Gone for good. */
    suspend fun purge(id: Long): DResult<Unit> = del("trash/$id", unit)

    // ─── time travel (Drive 1.7, feature `timeTravel`) ──────────────

    /** What the folder [folderId] back at [at] (ISO 8601) would mean; changes nothing. */
    suspend fun timeTravelPreview(folderId: Long, at: String): DResult<DTimeTravelPreview> =
        get("nodes/$folderId/timetravel", mapOf("at" to at), DriveJson::timeTravelPreview)

    /** The folder [folderId] back at [at]: nothing is deleted for good, new files go into the trash. */
    suspend fun timeTravel(folderId: Long, at: String): DResult<DTimeTravelResult> =
        post("nodes/$folderId/timetravel", DriveJson.timeTravelBody(at), DriveJson::timeTravelResult)

    // ─── photos and albums (Drive 1.7, features `photos`, `albums`, `frame`) ──

    /**
     * Photos and videos, newest first; [before] is the cursor of the page before. Without [area]: all I can read.
     * [camera]: only the camera uploads (Drive 1.10, feature `photosFolder`).
     */
    suspend fun photos(
        area: String? = null,
        before: String? = null,
        limit: Int = 120,
        camera: Boolean = false,
        cls: String? = null,
        q: String? = null,
        unlabeled: Boolean = false,
        filter: DPhotoFilter = DPhotoFilter(),
    ): DResult<DPhotos> =
        get("photos", DriveJson.photosQuery(area, before, limit, camera, cls = cls, q = q, unlabeled = unlabeled, filter = filter) ?: return bad()) { o -> DriveJson.photos(o)?.let { it.copy(items = DriveLogic.withoutVaults(it.items)) } }

    suspend fun photoMonths(area: String? = null, camera: Boolean = false, cls: String? = null, q: String? = null, filter: DPhotoFilter = DPhotoFilter()): DResult<List<DMonth>> =
        get("photos/months", DriveJson.photosQuery(area, camera = camera, cls = cls, q = q, filter = filter) ?: return bad(), DriveJson::months)

    // ─── places and people (Drive 1.16, features `photoPlaces`, `photoPeople`) ──

    /** The places of the photos, most photos first (the same filters as `photos`). */
    suspend fun photoPlaces(camera: Boolean = false, cls: String? = null, q: String? = null, filter: DPhotoFilter = DPhotoFilter()): DResult<List<DPlaceSummary>> =
        get("photos/places", DriveJson.photosQuery(camera = camera, cls = cls, q = q, filter = filter.copy(bbox = null)) ?: return bad(), DrivePlacesJson::places)

    /** Bundles of photos in [bbox] at [zoom] (0 … 19), at most 200. */
    suspend fun photoMap(bbox: DBbox, zoom: Int, camera: Boolean = false, cls: String? = null, q: String? = null, filter: DPhotoFilter = DPhotoFilter()): DResult<List<DCluster>> {
        val query = DriveJson.photosQuery(camera = camera, cls = cls, q = q, filter = filter.copy(bbox = bbox)) ?: return bad()
        return get("photos/map", query + ("zoom" to zoom.coerceIn(0, 19).toString()), DrivePlacesJson::clusters)
    }

    /** Where photo [id] was taken (null [at]: looked at, it has no position). */
    suspend fun putGeo(id: Long, at: com.gatecontrol.android.drive.work.GeoPoint?): DResult<Unit> =
        put("nodes/$id/geo", if (at == null) DrivePlacesJson.noGeoBody() else DrivePlacesJson.geoBody(at) ?: return bad(), unit)

    /** The places of every photo this person uploaded go → how many. */
    suspend fun deleteGeo(): DResult<Int> = del("photos/geo", DrivePlacesJson::deleted)

    /** The switches of places and people in `photos/settings`. */
    suspend fun putPlacesSettings(keepGeo: Boolean? = null, stripGeoOnShare: Boolean? = null, people: Boolean? = null, peopleKids: Boolean? = null): DResult<DPhotoSettings> =
        put("photos/settings", DrivePlacesJson.settingsBody(keepGeo, stripGeoOnShare, people, peopleKids), DriveJson::photoSettings)

    /** What this phone found on photo [id] for [model] (`[]`: looked at, no faces). */
    suspend fun putFaces(id: Long, model: String, faces: List<DFaceUpload>): DResult<Unit> =
        put("nodes/$id/faces", DrivePlacesJson.facesBody(model, faces), unit)

    suspend fun people(): DResult<DPeople> = get("people", parse = DrivePlacesJson::people)

    suspend fun person(id: Long): DResult<DPersonDetail> = get("people/$id", parse = DrivePlacesJson::personDetail)

    suspend fun patchPerson(id: Long, name: String? = null, hidden: Boolean? = null, contact: DPersonContact? = null, clearContact: Boolean = false): DResult<DPersonPatched> =
        patch("people/$id", DrivePlacesJson.personPatchBody(name, hidden, contact, clearContact), DrivePlacesJson::patched)

    suspend fun mergePerson(id: Long, into: Long): DResult<DPerson> = post("people/$id/merge", DrivePlacesJson.mergeBody(into), DrivePlacesJson::personAnswer)

    suspend fun similarPeople(id: Long): DResult<List<DSimilar>> = get("people/$id/similar", parse = DrivePlacesJson::similar)

    suspend fun uncertainFaces(id: Long, limit: Int = 40): DResult<List<DFaceRef>> =
        get("people/$id/uncertain", mapOf("limit" to limit.coerceIn(1, 200).toString()), DrivePlacesJson::uncertain)

    /** The unsure faces are this person ([yes]) or never again suggested. */
    suspend fun confirmFaces(id: Long, faceIds: List<Long>, yes: Boolean): DResult<Unit> {
        if (faceIds.isEmpty()) return bad()
        return post("people/$id/confirm", DrivePlacesJson.confirmBody(faceIds, yes), unit)
    }

    /** One face: "Nicht diese Person" (null) or "Zu … verschieben". */
    suspend fun moveFace(faceId: Long, person: Long?): DResult<Unit> = post("faces/$faceId/move", DrivePlacesJson.moveBody(person), unit)

    /** What the typed words may mean (people, places, what is in the photos). */
    suspend fun photoSuggest(q: String): DResult<DSuggest> {
        val t = q.trim().take(DriveJson.PHOTO_Q_MAX).ifEmpty { return bad() }
        return get("photos/suggest", mapOf("q" to t), DrivePlacesJson::suggest)
    }

    // ─── work photos (Drive 1.13, feature `photoClasses`) ───────────

    /** Where my work photos go, for every device and the portal. */
    suspend fun photoSettings(): DResult<DPhotoSettings> = get("photos/settings", parse = DriveJson::photoSettings)

    /** Changes only what is given; [clearFolder]: no work folder any more. */
    suspend fun putPhotoSettings(workFolder: Long? = null, clearFolder: Boolean = false, workSubfolders: Boolean? = null, workInMemories: Boolean? = null): DResult<DPhotoSettings> =
        put("photos/settings", DriveJson.photoSettingsBody(workFolder, clearFolder, workSubfolders, workInMemories), DriveJson::photoSettings)

    /** Sets or clears the review mark of [ids] (at most 500 a call, so in parts); [hint] the AI's "work" in percent. */
    suspend fun photoReview(ids: List<Long>, review: Boolean, hint: Int? = null): DResult<Map<Long, DReview?>> {
        if (ids.isEmpty()) return bad()
        val out = HashMap<Long, DReview?>()
        for (part in ids.distinct().chunked(REVIEW_IDS_MAX)) {
            when (val r = post("photos/review", DriveJson.reviewBody(part, review, hint), DriveJson::reviewAnswer)) {
                is DResult.Ok -> out.putAll(r.value)
                else -> return r.notOk()
            }
        }
        return DResult.Ok(out)
    }

    /** How many photos are work, private, to be reviewed (the chips' counts). */
    /** [media] `image` | `video` (Drive 1.25): the counts of only those. */
    suspend fun photoClasses(camera: Boolean = false, media: String? = null): DResult<DPhotoClasses> =
        get("photos/classes", DriveJson.photosQuery(camera = camera, filter = DPhotoFilter(media = media)) ?: return bad(), DriveJson::photoClasses)

    /** Photos of this calendar day ([date] `YYYY-MM-DD`, else the server's today) in earlier years. */
    suspend fun memories(date: String? = null, camera: Boolean = false): DResult<List<DMemories>> =
        get("photos/memories", DriveJson.photosQuery(camera = camera, date = date) ?: return bad()) { o ->
            DriveJson.memories(o)?.map { it.copy(items = DriveLogic.withoutVaults(it.items)) }
        }

    /** The page „Erinnerungen“ (Drive 1.26, `memoryCollections`): the collections of the private photos. */
    suspend fun memoryCollections(date: String? = null): DResult<DMemoryList> =
        get("memories", if (date != null) mapOf("date" to date) else emptyMap(), DriveMemoriesJson::list)

    /** The photos of one collection of [memoryCollections] ([id]), page by page like [photos]. */
    suspend fun memoryPhotos(id: String, before: String? = null, limit: Int = 120): DResult<DPhotos> =
        get("memories/photos", buildMap { put("id", id); put("limit", limit.toString()); if (before != null) put("before", before) }) { o ->
            DriveJson.photos(o)?.let { it.copy(items = DriveLogic.withoutVaults(it.items)) }
        }

    /**
     * The camera uploads' folder ("Meine Dateien › Bilder › Kamera-Uploads"), made when it is missing (`POST photos/camera`,
     * Drive 1.10, feature `photosFolder`).
     */
    suspend fun cameraFolder(): DResult<DCameraFolder> = post("photos/camera", JsonObject(), DriveJson::cameraFolder)

    suspend fun albums(): DResult<List<DAlbum>> = get("albums", parse = DriveJson::albums)

    suspend fun createAlbum(name: String, areaId: String? = null): DResult<DAlbum> =
        post("albums", DriveJson.albumBody(name, areaId?.let { DriveJson.areaId(it) ?: return bad() }), DriveJson::albumAnswer)

    suspend fun album(id: String, before: String? = null, limit: Int = 120): DResult<DAlbumPage> {
        val album = DriveJson.albumId(id) ?: return bad()
        val q = buildMap {
            if (before != null) put("before", before)
            put("limit", limit.coerceIn(1, 200).toString())
        }
        return get("albums/$album", q) { o -> DriveJson.albumPage(o)?.let { it.copy(items = DriveLogic.withoutVaults(it.items)) } }
    }

    suspend fun updateAlbum(id: String, name: String? = null, coverId: Long? = null, frame: Boolean? = null): DResult<DAlbum> {
        val album = DriveJson.albumId(id) ?: return bad()
        return patch("albums/$album", DriveJson.albumPatchBody(name, coverId, frame), DriveJson::albumAnswer)
    }

    /**
     * Drive 1.34: show the family album on the household TV without a sign-in, or not (`household` alone, read access
     * is enough). 403 `forbidden` with `field: household`: not allowed.
     */
    suspend fun patchAlbum(id: String, household: Boolean): DResult<DAlbum> {
        val album = DriveJson.albumId(id) ?: return bad()
        return patch("albums/$album", DriveJson.albumPatchBody(household = household), DriveJson::albumAnswer)
    }

    /** The album goes, its photos stay. */
    suspend fun deleteAlbum(id: String): DResult<Unit> {
        val album = DriveJson.albumId(id) ?: return bad()
        return del("albums/$album", unit)
    }

    /** Puts [ids] into the album (at most 500 a call, so in parts). */
    suspend fun addToAlbum(id: String, ids: List<Long>): DResult<DAlbum> = albumItems(id, ids, add = true)

    suspend fun removeFromAlbum(id: String, ids: List<Long>): DResult<DAlbum> = albumItems(id, ids, add = false)

    private suspend fun albumItems(id: String, ids: List<Long>, add: Boolean): DResult<DAlbum> {
        val album = DriveJson.albumId(id) ?: return bad()
        if (ids.isEmpty()) return bad()
        var last: DResult<DAlbum> = bad()
        for (part in ids.distinct().chunked(ALBUM_IDS_MAX)) {
            val body = DriveJson.idsBody(part)
            last = if (add) post("albums/$album/items", body, DriveJson::albumAnswer) else delWithBody("albums/$album/items", body, DriveJson::albumAnswer)
            if (last !is DResult.Ok) return last
        }
        return last
    }

    // ─── photos for the photo frame (Drive 1.31, feature `framePhotos`) ─

    /** Which of [ids] are shared for the photo frame (`GET frame/photos?ids=`, in parts). */
    suspend fun framePhotoState(ids: List<Long>): DResult<Set<Long>> {
        if (ids.isEmpty()) return DResult.Ok(emptySet())
        val out = HashSet<Long>()
        for (part in ids.distinct().chunked(FRAME_QUERY_MAX)) {
            when (val r = get("frame/photos", mapOf("ids" to part.joinToString(",")), DriveJson::framePhotos)) {
                is DResult.Ok -> r.value.ids.filterTo(out) { it in part }
                else -> return r.notOk()
            }
        }
        return DResult.Ok(out)
    }

    /** Shares [ids] for the photo frame (at most 500 a call, so in parts); the answers summed up. */
    suspend fun shareFramePhotos(ids: List<Long>): DResult<DFramePhotos> = framePhotos(ids, add = true)

    /** Takes [ids] out of the photo frame (the photos stay). */
    suspend fun unshareFramePhotos(ids: List<Long>): DResult<DFramePhotos> = framePhotos(ids, add = false)

    private suspend fun framePhotos(ids: List<Long>, add: Boolean): DResult<DFramePhotos> {
        if (ids.isEmpty()) return bad()
        var sum: DFramePhotos? = null
        for (part in ids.distinct().chunked(FRAME_IDS_MAX)) {
            val body = DriveJson.idsBody(part)
            val r = if (add) post("frame/photos", body, DriveJson::framePhotos) else delWithBody("frame/photos", body, DriveJson::framePhotos)
            if (r !is DResult.Ok) return r
            val v = r.value
            sum = sum?.let { s -> v.copy(added = s.added + v.added, removed = s.removed + v.removed, skipped = s.skipped + v.skipped) } ?: v
        }
        return sum?.let { DResult.Ok(it) } ?: bad()
    }

    // ─── storage (Drive 1.7, feature `storage`) ─────────────────────

    /** How much is used and by what; [all] (administrators): everything, not only the areas I can read. */
    suspend fun storage(all: Boolean = false): DResult<DStorageReport> =
        get("storage", if (all) mapOf("all" to "1") else emptyMap(), DriveJson::storage)

    // ─── ransomware protection (Drive 1.6, feature `guard`) ─────────

    /** Puts back what the incident changed (restores the files, the new ones go to the trash). */
    suspend fun guardUndo(incidentId: String): DResult<DGuardResult> = guardAction(incidentId, "undo")

    /** "That was me": the device may write again, the changes stay. */
    suspend fun guardRelease(incidentId: String): DResult<DGuardResult> = guardAction(incidentId, "release")

    private suspend fun guardAction(incidentId: String, action: String): DResult<DGuardResult> {
        if (!Regex("^[A-Za-z0-9_-]{1,80}$").matches(incidentId)) return bad()
        return post("guard/incidents/$incidentId/$action", JsonObject(), DriveJson::guardResult)
    }

    // ─── AI for documents (Drive 1.8, feature `docAi`) ──────────────

    /** What the AI read in file [id], its suggestion and the file's deadlines. */
    suspend fun insight(id: Long): DResult<DInsight> = get("nodes/$id/insight", parse = DriveJson::insight)

    /** Recognise again (write right); nothing readable: `422 unsupported` with `reason` `no_text` | `media_disabled`. */
    suspend fun insightAgain(id: Long): DResult<DInsight> = post("nodes/$id/insight", JsonObject(), DriveJson::insight)

    /** Takes the suggestion: renamed ([name]) and / or moved ([folder]). */
    suspend fun insightApply(id: Long, name: Boolean, folder: Boolean): DResult<DInsightApplied> =
        post("nodes/$id/insight/apply", DriveJson.applyBody(name, folder), DriveJson::insightApplied)

    /**
     * Drive 1.18 (`overview`): a file opened from this phone's cache, without `content` (for "Zuletzt geöffnet";
     * `POST nodes/<id>/opened` → 204).
     */
    suspend fun opened(id: Long): DResult<Unit> = post("nodes/$id/opened", JsonObject(), unit)

    /** Drive 1.18 (`overview`): everything the overview shows, in one call. */
    suspend fun overview(): DResult<DOverview> = get("overview", parse = DriveOverviewJson::overview)

    /** The deadlines of the files I read, [from]..[to] (`YYYY-MM-DD`; default today to a year on). */
    suspend fun deadlines(from: String? = null, to: String? = null): DResult<List<DDeadline>> {
        val q = buildMap {
            from?.let { put("from", it) }
            to?.let { put("to", it) }
        }
        return get("deadlines", q, DriveJson::deadlines)
    }

    /** My reminder of deadline [id], [daysBefore] (0…90) days before. */
    suspend fun remind(id: Long, daysBefore: Int): DResult<DDeadline> = post("deadlines/$id/remind", DriveJson.remindBody(daysBefore), DriveJson::deadlineAnswer)

    suspend fun unremind(id: Long): DResult<DDeadline> = del("deadlines/$id/remind", DriveJson::deadlineAnswer)

    /**
     * Deadline [id] into the family calendar (Drive 1.14, feature `deadlineCalendar`) → the deadline with `calendar`;
     * no Familie or it refuses: `familie_unavailable`.
     */
    suspend fun deadlineToCalendar(id: Long): DResult<DDeadline> = post("deadlines/$id/calendar", JsonObject(), DriveJson::deadlineAnswer)

    /**
     * Deadline [id] into [target] (Drive 1.17, feature `deadlineMailCalendar`): a mail calendar, else the family
     * calendar → the deadline with `calendar`; the mail calendar not reachable: `mail_unavailable`.
     */
    suspend fun deadlineToCalendar(id: Long, target: DDeadlineTarget?): DResult<DDeadline> =
        post("deadlines/$id/calendar", DriveJson.deadlineCalendarBody(target), DriveJson::deadlineAnswer)

    /** The calendars a deadline can go to (Drive 1.17): the family calendar, and my mail calendars. */
    suspend fun deadlineCalendars(): DResult<DDeadlineCalendars> = get("deadlines/calendars", parse = DriveJson::deadlineCalendars)

    /** My target per area for new deadlines (Drive 1.17; the areas with AI for documents). */
    suspend fun deadlineTargets(): DResult<List<DDeadlineTargetRow>> = get("deadlines/targets", parse = DriveJson::deadlineTargets)

    /** My target of area [id] for new deadlines (null: off) → my targets now. */
    suspend fun setDeadlineTarget(id: String, target: DDeadlineTarget?): DResult<List<DDeadlineTargetRow>> {
        val area = DriveJson.areaId(id) ?: return bad()
        if (target?.mail == true && target.calendarId.isNullOrEmpty()) return bad()
        return put("deadlines/targets", DriveJson.deadlineTargetsBody(area, target), DriveJson::deadlineTargets)
    }

    /** AI for documents in area [id] on or off (`PATCH areas/<id> { docAi }`, the write right) → the setting now. */
    suspend fun setAreaDocAi(id: String, on: Boolean): DResult<Boolean> {
        val area = DriveJson.areaId(id) ?: return bad()
        return patch("areas/$area", DriveJson.docAiBody(on), DriveJson::areaDocAi)
    }

    // ─── AI in Drive (Drive 1.14) ────────────────────────────────────

    /**
     * A question to my documents (feature `docAsk`), answered only from the files I may read (never a vault); [area]
     * narrows it. 30 an hour: `rate_limited`.
     */
    suspend fun ask(q: String, area: String? = null): DResult<DAnswer> {
        val a = area?.let { DriveJson.areaId(it) ?: return bad() }
        if (q.trim().length < DriveJson.ASK_MIN) return bad()
        return call(timeoutMs = AI_TIMEOUT_MS, media = true, request = { pluginPost(DRIVE_PLUGIN, "ask", DriveJson.askBody(q, a), lang()) }, parse = DriveJson::answer)
    }

    /** What the scanned pages [mediaIds] are (feature `scanDocs`); the [text] recognised on the phone goes first. */
    suspend fun classifyScan(mediaIds: List<String>, text: String?): DResult<DScanKind> {
        if (mediaIds.isEmpty() || mediaIds.size > DriveJson.SCAN_MEDIA_MAX || mediaIds.any { DriveJson.mediaId(it) == null }) return bad()
        return call(timeoutMs = AI_TIMEOUT_MS, media = true, request = { pluginPost(DRIVE_PLUGIN, "scans/classify", DriveJson.classifyBody(mediaIds, text), lang()) }, parse = DriveJson::scanKind)
    }

    /**
     * The scanned pages [mediaIds] (at most 8) as a document [target] (`docx` | `xlsx`) of [kind], named [name] for
     * [folderId]; [text] what the phone read, [images] small JPEGs (base64, ≤ 600 KB together: a whiteboard's photo on
     * top, handwriting as the last page). The answer carries the file's bytes: upload them and [saveScan] them.
     */
    suspend fun convertScan(mediaIds: List<String>, target: String, kind: String, folderId: Long?, name: String?, text: String?, images: List<String> = emptyList()): DResult<DConversion> {
        if (mediaIds.isEmpty() || mediaIds.size > DriveJson.SCAN_MEDIA_MAX || mediaIds.any { DriveJson.mediaId(it) == null } || target !in DriveJson.SCAN_TARGETS) return bad()
        val body = DriveJson.convertBody(mediaIds, target, kind.takeIf { it in DriveJson.SCAN_KINDS } ?: "other", folderId, name, text, images)
        return call(timeoutMs = CONVERT_TIMEOUT_MS, media = true, request = { pluginPost(DRIVE_PLUGIN, "scans/convert", body, lang()) }, parse = DriveJson::conversion)
    }

    /** The uploaded document [mediaId] filed as [name] in [folderId] (a free name), with [text] as its recognised text. */
    suspend fun saveScan(mediaId: String, folderId: Long, name: String, text: String?): DResult<DSaved> {
        if (DriveJson.mediaId(mediaId) == null) return bad()
        return post("scans/save", DriveJson.saveScanBody(mediaId, folderId, name, text), DriveJson::saved)
    }

    /** New deadlines of area [id] into the family calendar on their own (Drive 1.14, write right) → the setting now. */
    suspend fun setAreaDeadlinesToCalendar(id: String, on: Boolean): DResult<Boolean> {
        val area = DriveJson.areaId(id) ?: return bad()
        return patch("areas/$area", DriveJson.deadlinesToCalendarBody(on), DriveJson::areaDeadlinesToCalendar)
    }

    /** What is in photo [id], found on this phone (feature `photoSearch`). */
    suspend fun putLabels(id: Long, labels: List<String>): DResult<Unit> = put("nodes/$id/labels", DriveJson.labelsBody(labels), unit)

    // ─── office in the browser (Drive 1.9, feature `office`) ────────

    /** The address of file [id] in the office (edit with the write right, else view). */
    suspend fun office(id: Long): DResult<DOffice> = post("nodes/$id/office", JsonObject(), DriveJson::office)

    // ─── vault folders (Drive 1.9, feature `vault`) ─────────────────

    private fun vaultPath(id: String): String? = DriveJson.vaultId(id)?.let { "vaults/$it" }

    suspend fun vaults(): DResult<List<DVault>> = get("vaults", parse = DriveJson::vaults)

    suspend fun vault(id: String): DResult<DVault> = get(vaultPath(id) ?: return bad(), parse = DriveJson::vaultAnswer)

    suspend fun createVault(body: JsonObject): DResult<DVaultCreated> = post("vaults", body, DriveJson::vaultCreated)

    /** My device's keys of the vault (only one of my own devices; none while it waits). */
    suspend fun vaultKeys(id: String, deviceId: String): DResult<DVaultKeys> =
        get((vaultPath(id) ?: return bad()) + "/keys", mapOf("deviceId" to deviceId), DriveJson::vaultKeys)

    suspend fun vaultRecovery(id: String): DResult<DVaultRecovery> = get((vaultPath(id) ?: return bad()) + "/recovery", parse = DriveJson::vaultRecovery)

    suspend fun vaultDevices(id: String): DResult<List<DVaultDevice>> = get((vaultPath(id) ?: return bad()) + "/devices", parse = DriveJson::vaultDevices)

    /** This device asks for the vault (pending; an approved one stays approved). */
    suspend fun vaultAsk(id: String, device: JsonObject): DResult<DVaultDevice> =
        post((vaultPath(id) ?: return bad()) + "/devices", device, DriveJson::vaultDeviceAnswer)

    suspend fun vaultApprove(id: String, deviceId: String, wraps: List<DVaultWrap>, recoveryAuth: String? = null): DResult<DVaultDevice> {
        val did = DriveJson.vaultId(deviceId) ?: return bad()
        return post((vaultPath(id) ?: return bad()) + "/devices/$did/approve", DriveJson.approveBody(wraps, recoveryAuth), DriveJson::vaultDeviceAnswer)
    }

    /** A request declined (or a device removed). */
    suspend fun vaultRevoke(id: String, deviceId: String): DResult<DVaultDevice> {
        val did = DriveJson.vaultId(deviceId) ?: return bad()
        return del((vaultPath(id) ?: return bad()) + "/devices/$did", DriveJson::vaultDeviceAnswer)
    }

    suspend fun createVaultFolder(parentId: Long, nameCipher: String, keyVersion: Int): DResult<DNode> =
        post("nodes", DriveJson.vaultFolderBody(parentId, nameCipher, keyVersion), DriveJson::nodeAnswer)

    /** The uploaded ciphertext [mediaId] becomes a file of the vault (a new version of [opaqueName] when given). */
    suspend fun commitVault(mediaId: String, parentId: Long, nameCipher: String?, keyVersion: Int, mtimeMs: Long?, opaqueName: String? = null): DResult<Pair<DNode, Boolean>> =
        post("uploads/commit", DriveJson.vaultCommitBody(mediaId, parentId, nameCipher, keyVersion, mtimeMs, opaqueName), DriveJson::commit)

    /**
     * A new vault key (`POST vaults/<id>/rotate`, [DriveJson.rotateBody]); `409 { devices }` names the approved devices,
     * `409 { reason: recovery_required }` asks for a new recovery key.
     */
    suspend fun vaultRotate(id: String, body: JsonObject): DResult<DVault> = post((vaultPath(id) ?: return bad()) + "/rotate", body, DriveJson::vaultAnswer)

    /** A new recovery key (`PUT vaults/<id>/recovery`, [DriveJson.recoveryBody]). */
    suspend fun vaultSetRecovery(id: String, body: JsonObject): DResult<DVault> {
        val path = (vaultPath(id) ?: return bad()) + "/recovery"
        return call(request = { pluginPut(DRIVE_PLUGIN, path, body, lang()) }, parse = DriveJson::vaultAnswer)
    }

    // ─── Drive 1.32: "Nur auf diesem Gerät" (feature `vaultLocal`) ─────

    private fun localPath(vaultId: String, nodeId: Long? = null, tail: String = ""): String? =
        vaultPath(vaultId)?.let { p -> "$p/local" + (nodeId?.let { "/$it" } ?: "") + tail }

    private fun deviceQuery(deviceId: String): Map<String, String>? = DriveJson.vaultId(deviceId)?.let { mapOf("deviceId" to it) }

    /** The placeholders of the vault (`thisDevice` for [deviceId]). */
    suspend fun vaultLocals(vaultId: String, deviceId: String): DResult<List<DVaultLocal>> =
        get(localPath(vaultId) ?: return bad(), deviceQuery(deviceId) ?: return bad(), DriveJson::vaultLocals)

    /** One placeholder (also after an answer that got lost); `not_found` when it is none (any more). */
    suspend fun vaultLocal(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalState> =
        get(localPath(vaultId, nodeId) ?: return bad(), deviceQuery(deviceId) ?: return bad(), DriveJson::vaultLocalAnswer)

    /** A challenge sealed to this device's key (60 s, once): opened, it is the proof of commit, return and forget. */
    suspend fun vaultLocalChallenge(vaultId: String, deviceId: String): DResult<String> =
        post(localPath(vaultId, tail = "/challenge") ?: return bad(), DriveJson.deviceIdBody(deviceId), DriveJson::vaultLocalChallenge)

    /** The move of folder [nodeId] begins (or goes on): the manifest, the numbers, a lease of 30 minutes. */
    suspend fun vaultLocalStart(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalStart> =
        post(localPath(vaultId) ?: return bad(), DriveJson.vaultLocalStartBody(nodeId, deviceId), DriveJson::vaultLocalStart)

    /** 30 more minutes for a move or a return (every 5 minutes while it runs). */
    suspend fun vaultLocalLease(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalState> =
        post(localPath(vaultId, nodeId, "/lease") ?: return bad(), DriveJson.deviceIdBody(deviceId), DriveJson::vaultLocalAnswer)

    /** The move called off (nothing was deleted). */
    suspend fun vaultLocalCancel(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalState> =
        del(localPath(vaultId, nodeId) ?: return bad(), DriveJson::vaultLocalAnswer, deviceQuery(deviceId) ?: return bad())

    /** The end of a move: the content leaves the server (hidden 24 h, then for good). 409 `conflict { reason: changed }`. */
    suspend fun vaultLocalCommit(vaultId: String, nodeId: Long, deviceId: String, proof: String, manifest: List<DVaultLocalItem>): DResult<DVaultLocalState> =
        post(localPath(vaultId, nodeId, "/commit") ?: return bad(), DriveJson.vaultLocalCommitBody(deviceId, proof, manifest), DriveJson::vaultLocalAnswer)

    /** "Rückgängig" within the 24 hours: the content as it was on the server. */
    suspend fun vaultLocalUndo(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalState> =
        post(localPath(vaultId, nodeId, "/undo") ?: return bad(), DriveJson.deviceIdBody(deviceId), DriveJson::vaultLocalAnswer)

    /** The way back begins: only this app (its device token) may upload into the placeholder now. */
    suspend fun vaultLocalReturn(vaultId: String, nodeId: Long, deviceId: String): DResult<DVaultLocalState> =
        post(localPath(vaultId, nodeId, "/return") ?: return bad(), DriveJson.deviceIdBody(deviceId), DriveJson::vaultLocalAnswer)

    /** Back on the server: [count] the files uploaded below the folder (409 `conflict { reason: count, files }`). */
    suspend fun vaultLocalReturnCommit(vaultId: String, nodeId: Long, deviceId: String, proof: String, count: Int): DResult<DVaultLocalState> =
        post(localPath(vaultId, nodeId, "/return/commit") ?: return bad(), DriveJson.vaultLocalReturnBody(deviceId, proof, count), DriveJson::vaultLocalAnswer)

    /** "Platzhalter entfernen": by the device with the copy ([proof]) or another device of mine (none, after 24 h). */
    suspend fun vaultLocalForget(vaultId: String, nodeId: Long, deviceId: String, proof: String?): DResult<Unit> =
        post(localPath(vaultId, nodeId, "/forget") ?: return bad(), DriveJson.vaultLocalForgetBody(deviceId, proof), unit)

    // ─── Drive 1.35: "Tresor löschen" (feature `vaultDelete`) ───────

    /** What deleting the vault takes along, whom it touches and which ways the person may use (read right). */
    suspend fun vaultSummary(vaultId: String): DResult<DVaultSummary> =
        get((vaultPath(vaultId) ?: return bad()) + "/summary", parse = DriveJson::vaultSummary)

    /** The challenge for the device's proof of the delete (60 seconds, once; `403 { reason: 'device' }` without an approved device). */
    suspend fun vaultChallenge(vaultId: String, deviceId: String): DResult<String> =
        post((vaultPath(vaultId) ?: return bad()) + "/challenge", DriveJson.deviceIdBody(deviceId), DriveJson::vaultChallenge)

    /**
     * Deletes the vault at once and for good (`POST vaults/<id>/delete`, the same as `DELETE vaults/<id>` with a body);
     * [body] from [DriveJson.vaultDeleteBody]. `409 local_only { folders }` while a folder lies on one device only.
     */
    suspend fun vaultDelete(vaultId: String, body: JsonObject): DResult<DVaultDeleted> =
        post((vaultPath(vaultId) ?: return bad()) + "/delete", body, DriveJson::vaultDeleted)

    /** A vault node's new encrypted name. */
    suspend fun renameVault(id: Long, nameCipher: String): DResult<DNode> = patch("nodes/$id", DriveJson.nameCipherPatchBody(nameCipher), DriveJson::nodeAnswer)

    // ─── links ──────────────────────────────────────────────────────

    /** [mode] `view` | `download` | `upload` (folders), [expires] `1d` | `7d` | `30d` | `never`. */
    suspend fun createLink(nodeId: Long, mode: String, expires: String, pin: String?): DResult<DLink> =
        post("links", DriveJson.linkBody(nodeId, mode, expires, pin), DriveJson::linkAnswer)

    suspend fun links(nodeId: Long? = null): DResult<DLinks> =
        get("links", if (nodeId == null) emptyMap() else mapOf("nodeId" to nodeId.toString()), DriveJson::links)

    suspend fun endLink(token: String): DResult<Unit> {
        if (!Regex("^[A-Za-z0-9_-]{6,200}$").matches(token)) return bad()
        return del("links/$token", unit)
    }

    // ─── several items at once (Drive 1.12, features `bulk`, `zip`, `multiLink`) ─

    /** What a job would do: how much, the names taken at [target], what cannot go (changes nothing). */
    suspend fun opCheck(kind: String, ids: List<Long>, target: Long?): DResult<DOpCheck> {
        if (kind !in DriveJson.OP_KINDS || ids.isEmpty()) return bad()
        return post("ops/check", DriveJson.opCheckBody(kind, ids, target), DriveJson::opCheck)
    }

    /** Starts a job on the server (small ones come back `done` at once); [onConflict] `version` | `rename` | `skip`. */
    suspend fun startOp(kind: String, ids: List<Long>, target: Long?, onConflict: String?): DResult<DOp> {
        if (kind !in DriveJson.OP_KINDS || ids.isEmpty()) return bad()
        return post("ops", DriveJson.opBody(kind, ids, target, onConflict), DriveJson::opAnswer)
    }

    /** The job [id] with its items one by one (Drive 1.12.1; an older server leaves them out). */
    suspend fun op(id: String): DResult<DOp> = get("ops/" + (DriveJson.opId(id) ?: return bad()), mapOf("files" to "1"), DriveJson::opAnswer)

    /** My jobs still running (after the app was closed, they go on on the server). */
    suspend fun runningOps(): DResult<List<DOp>> = get("ops", mapOf("state" to "running", "files" to "1"), DriveJson::ops)

    /** Stops a job: what is done stays done. */
    suspend fun cancelOp(id: String): DResult<DOp> = del("ops/" + (DriveJson.opId(id) ?: return bad()), DriveJson::opAnswer)

    /** "Rückgängig" (until `undoUntil`): a move goes back, a trash is restored, copies go into the trash. */
    suspend fun undoOp(id: String): DResult<DOp> = post("ops/" + (DriveJson.opId(id) ?: return bad()) + "/undo", JsonObject(), DriveJson::opAnswer)

    /** A ZIP of [ids] (folders with their content; never a vault's content), for a short time. */
    suspend fun zip(ids: List<Long>): DResult<DZip> {
        if (ids.isEmpty()) return bad()
        return post("zip", DriveJson.zipBody(ids), DriveJson::zip)
    }

    /**
     * The ZIP of [zip] as a stream (the caller closes it): its media, the server's own relative address with the app's
     * credentials, or GateControl's public bearer address without any ([DriveJson.zipFetch]).
     */
    suspend fun zipStream(zip: DZip): DResult<ResponseBody> {
        val base = setupRepository.getServerUrl()
        if (base.isBlank() || !setupRepository.isConfigured()) return DResult.NotConfigured
        val fetch = if (zip.mediaId != null) null else DriveJson.zipFetch(base, zip.url ?: zip.path ?: return bad()) ?: return bad()
        return try {
            if (fetch == null || fetch.auth) {
                val client = apiClientProvider.mediaClient(base)
                val r = withTimeoutOrNull(TIMEOUT_MS) {
                    if (fetch == null) client.pluginMediaGet(DRIVE_PLUGIN, zip.mediaId!!) else client.getRaw(fetch.url)
                } ?: return DResult.Offline
                val body = r.body()
                if (r.isSuccessful && body != null) DResult.Ok(body) else {
                    r.errorBody()?.close()
                    DResult.Failed("http_${r.code()}", r.code())
                }
            } else {
                // a bearer address: no token, no cookies, no device headers — and never on to plain http
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    plainHttp.newCall(okhttp3.Request.Builder().url(fetch.url).get().build()).execute()
                }
                val body = r.body
                if (r.isSuccessful) DResult.Ok(body) else {
                    r.close()
                    DResult.Failed("http_${r.code}", r.code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DResult.Offline
        } catch (e: Exception) {
            Timber.d("Drive: zip failed (%s)", e.javaClass.simpleName)
            DResult.Failed(CODE_INVALID, 0)
        }
    }

    /** A client without the app's credentials, cookies or interceptors (public bearer addresses only). */
    private val plainHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }

    /** One link for several files (feature `multiLink`); folders mixed in: `400 invalid { reason: mixed }`. */
    suspend fun createMultiLink(ids: List<Long>, mode: String, expires: String, pin: String?): DResult<DLink> {
        if (ids.isEmpty()) return bad()
        return post("links", DriveJson.multiLinkBody(ids, mode, expires, pin), DriveJson::linkAnswer)
    }

    // ─── files ──────────────────────────────────────────────────────

    suspend fun uploadCheck(parentId: Long, name: String, sha256: String?, size: Long?): DResult<DUploadCheck> =
        post("uploads/check", DriveJson.checkBody(parentId, name, sha256, size), DriveJson::uploadCheck)

    /**
     * Makes the uploaded [mediaId] a file `name` in folder [parentId]; [onConflict] `rename` | `version`; [takenAt] when
     * a photo was taken (ISO 8601, only for a Drive with `takenAt`). [baseRev]: the revision this is a change of — still the
     * one in Drive: a new version; otherwise [onConflict] counts (`rename`: both stay).
     */
    suspend fun commit(
        mediaId: String,
        parentId: Long,
        name: String,
        mtimeMs: Long?,
        onConflict: String,
        text: String? = null,
        takenAt: String? = null,
        geo: com.gatecontrol.android.drive.work.GeoPoint? = null,
        durationMs: Long? = null,
        baseRev: Int? = null,
    ): DResult<Pair<DNode, Boolean>> =
        post("uploads/commit", DriveJson.commitBody(mediaId, parentId, name, mtimeMs, onConflict, text, takenAt, geo, durationMs, baseRev), DriveJson::commit)

    /** An empty file `name` in [parentId] without media (feature `emptyFiles`, Drive 1.5+). */
    suspend fun commitEmpty(parentId: Long, name: String, mime: String?, onConflict: String, baseRev: Int? = null): DResult<Pair<DNode, Boolean>> =
        post("uploads/commit", DriveJson.emptyCommitBody(parentId, name, mime, onConflict, baseRev), DriveJson::commit)

    /**
     * The file [nodeId] (or one of its [versionId]s) as a stream. `GET …/content` comes first: it names the media and
     * tells a child that a parent looked into its folder. The caller closes the body; null when unreachable or refused.
     *
     * Drive 1.20 with GateControl's home cache (`homeCache`): at home the content request carries the device's LAN
     * addresses (`X-GC-Local`) and may answer a `lan` hint — then the file comes from the home gateway (pinned
     * certificate, checked against [expectedSha256] and the hint's hash, [onProgress] while it loads) and the body
     * reads that copy; any error there takes the normal download, without a word.
     */
    suspend fun download(
        nodeId: Long,
        versionId: Long? = null,
        expectedSha256: String? = null,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): DResult<Response<ResponseBody>> {
        val path = if (versionId == null) "nodes/$nodeId/content" else "nodes/$nodeId/versions/$versionId/content"
        // only the current content can come with a hint; the addresses go only while the server says "at home"
        val local = if (versionId == null && homeCacheOn) homeCache.localHeader() else null
        val content = if (local == null) {
            get(path, parse = DriveJson::content)
        } else {
            call(request = { pluginGetWithLocal(DRIVE_PLUGIN, path, lang(), local) }, parse = DriveJson::content)
        }
        if (content !is DResult.Ok) return content.notOk()
        val media = content.value
        // An empty file has no media to fetch: hand back an empty body.
        if (media.mediaId == DriveJson.EMPTY_CONTENT) return DResult.Ok(Response.success(ByteArray(0).toResponseBody(null)))
        media.lan?.let { hint ->
            homeCache.fetch(hint, expectedSha256, media.size, onProgress)?.let { file -> return DResult.Ok(Response.success(fileBody(file))) }
        }
        val url = setupRepository.getServerUrl()
        if (url.isBlank() || !setupRepository.isConfigured()) return DResult.NotConfigured
        return try {
            // `423 scan_pending`: the file is still being checked — asked again after `Retry-After` (a few times)
            val a = MediaScanHttp.get { withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.mediaClient(url).pluginMediaGet(DRIVE_PLUGIN, media.mediaId) } }
                ?: return DResult.Offline
            val r = a.response
            if (r.isSuccessful && r.body() != null) DResult.Ok(r) else {
                r.errorBody()?.close()
                DResult.Failed(a.code, r.code())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DResult.Offline
        } catch (e: Exception) {
            Timber.d("Drive: download failed (%s)", e.javaClass.simpleName)
            DResult.Failed(CODE_INVALID, 0)
        }
    }

    /**
     * Where the viewer's player streams the video [node] from (Drive 1.21): `GET …/content` first — the rights, the note
     * to a child that a parent looked, "Zuletzt geöffnet" and the virus scan (`423 scan_pending | quarantined |
     * scan_blocked` → Failed) —, then the app's media route of the own server, which answers Range (only what plays is
     * loaded). The home gateway's copy is not used here: it is checked whole against its hash, a stream cannot be.
     */
    suspend fun stream(node: DNode): DResult<DriveStream> {
        node.scan?.refusalCode?.let { return DResult.Failed(it, 423) }
        val content = get("nodes/${node.id}/content", parse = DriveJson::content)
        if (content !is DResult.Ok) return content.notOk()
        val c = content.value
        if (c.mediaId == DriveJson.EMPTY_CONTENT) return DResult.Failed("empty", 0)
        val server = setupRepository.getServerUrl()
        if (server.isBlank() || !setupRepository.isConfigured()) return DResult.NotConfigured
        val url = DriveMediaLogic.mediaUrl(server, c.mediaId) ?: return DResult.Failed(CODE_INVALID, 0)
        return DResult.Ok(DriveStream(url, node.mime, c.size))
    }

    /**
     * Data sources for the viewer's player: OkHttp of the client API (the token, the client headers, VPN-safe DNS),
     * every address checked first — only a Drive file of the own server ([DriveMediaLogic.allowed]); null while no
     * server is set up.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun streamSourceFactory(): androidx.media3.datasource.DataSource.Factory? {
        val server = setupRepository.getServerUrl().takeIf { it.isNotBlank() && setupRepository.isConfigured() } ?: return null
        val upstream = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(apiClientProvider.mediaStreamClient(server))
        return androidx.media3.datasource.ResolvingDataSource.Factory(upstream) { spec ->
            if (!DriveMediaLogic.allowed(server, spec.uri.toString())) throw IOException("drive media address refused")
            spec
        }
    }

    /** A body reading [file] (a copy from the home gateway), which goes when the body is closed. */
    private fun fileBody(file: File): ResponseBody = object : ResponseBody() {
        private val source by lazy {
            object : okio.ForwardingSource(file.source()) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        file.delete()
                    }
                }
            }.buffer()
        }

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = file.length()

        // closing the body closes the source (also when nothing was read): the copy goes
        override fun source(): okio.BufferedSource = source
    }

    /**
     * Uploads [file] as [mime] → its media id. Files above [RESUMABLE_FROM] go resumable: parts of [PART_BYTES] as
     * `PUT …/media?uploadId&offset` with `Content-Range`; after an interruption or a 409 the upload continues at the
     * server's offset. [onProgress] gets the bytes sent so far.
     */
    suspend fun upload(file: File, mime: String?, onProgress: (Long) -> Unit = {}): DResult<String> =
        upload(DriveSource.of(file), mime, onProgress)

    /**
     * As [upload], for a file that is tried again later, also after the app ended: under the same [uploadId] (8 to 64 of
     * `A-Za-z0-9_-`, its own for each file) a large one goes on where the server has it. The server forgets a part after 24 h.
     * [sha256] (hex, of the whole file): the server compares it at the end, so parts of different contents never become a file.
     */
    suspend fun uploadKept(file: File, mime: String?, uploadId: String, sha256: String?, onProgress: (Long) -> Unit = {}): DResult<String> =
        send(DriveSource.of(file), mime, uploadId, sha256, onProgress)

    /** Uploads [source] (a file, or a photo straight from the media store) as [mime] → its media id. */
    suspend fun upload(source: DriveSource, mime: String?, onProgress: (Long) -> Unit = {}): DResult<String> = send(source, mime, null, null, onProgress)

    /** [known]: an upload id used before, perhaps; null: a new one. */
    private suspend fun send(source: DriveSource, mime: String?, known: String?, sha256: String?, onProgress: (Long) -> Unit): DResult<String> {
        val digest = sha256?.takeIf { HEX_SHA.matches(it) }?.let { h -> "sha-256=:" + Base64.getEncoder().encodeToString(ByteArray(32) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }) + ":" }
        // one that is tried again later: what the server says about parts is its trouble, never a refusal of the file
        fun trouble(code: String?, http: Int) = DResult.Failed(code ?: "http_$http", if (known != null) 503 else http)
        val type = mime?.toMediaTypeOrNull() ?: DEFAULT_MIME.toMediaTypeOrNull()!!
        val length = source.length
        if (length <= RESUMABLE_FROM) {
            return call(PLAIN_TIMEOUT_MS, media = true, request = { pluginMediaUpload(DRIVE_PLUGIN, body(source, type, 0, length, onProgress), digest) }, parse = DriveJson::uploadedMediaId)
        }
        val url = setupRepository.getServerUrl()
        if (url.isBlank() || !setupRepository.isConfigured()) return DResult.NotConfigured
        val client = apiClientProvider.mediaClient(url)
        val uploadId = known ?: newUploadId()
        var offset = known?.let { uploadOffset(it) }?.takeIf { it in 0 until length } ?: 0L
        if (offset > 0) onProgress(offset)
        var failures = 0
        while (true) {
            val part = minOf(PART_BYTES, length - offset)
            // all of it is there and no id came: the server is still at it, or ended in the middle and forgets it after a day
            if (part <= 0) return trouble("incomplete", 0)
            val end = offset + part - 1
            val query = mapOf("uploadId" to uploadId, "offset" to offset.toString())
            val response = try {
                withTimeoutOrNull(PART_TIMEOUT_MS) {
                    client.pluginMediaUploadPart(DRIVE_PLUGIN, query, "bytes $offset-$end/$length", body(source, type, offset, part, onProgress), digest)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                null
            }
            if (response == null) {
                if (++failures > RESUME_TRIES) return DResult.Offline
                delay(minOf(30_000L, 1_000L shl failures))
                offset = uploadOffset(uploadId)?.takeIf { it in 0..length } ?: offset
                continue
            }
            val answer = DriveJson.uploadPart(if (response.isSuccessful) response.body() else errorJson(response))
            when {
                response.isSuccessful && answer.complete == true ->
                    return answer.mediaId?.let { DResult.Ok(it) } ?: DResult.Failed(CODE_INVALID, response.code())
                response.isSuccessful && answer.complete == false -> {
                    failures = 0
                    offset = answer.offset?.takeIf { it in (offset + 1)..length } ?: (end + 1)
                }
                response.isSuccessful -> return DResult.Failed(CODE_INVALID, response.code())
                response.code() == 409 -> {
                    if (++failures > RESUME_TRIES) return trouble(answer.code, 409)
                    if (answer.code == "busy") delay(2_000)
                    offset = answer.offset?.takeIf { it in 0..length } ?: uploadOffset(uploadId) ?: offset
                }
                response.code() >= 500 || response.code() == 429 -> {
                    if (++failures > RESUME_TRIES) return DResult.Failed(answer.code ?: "http_${response.code()}", response.code())
                    delay(minOf(30_000L, 1_000L shl failures))
                    offset = uploadOffset(uploadId)?.takeIf { it in 0..length } ?: offset
                }
                // the server threw the parts away: from the beginning the next time
                answer.code == "digest_mismatch" -> return trouble(answer.code, response.code())
                else -> return DResult.Failed(answer.code ?: DriveJson.failureCode(response.code(), null), response.code()).also(::seen)
            }
        }
    }

    private fun newUploadId(): String {
        val b = ByteArray(16).also { random.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    /** How far a resumable upload got (`HEAD …/media/uploads/<uploadId>`: `Upload-Offset`); null when unknown or forgotten. */
    private suspend fun uploadOffset(uploadId: String): Long? {
        val url = setupRepository.getServerUrl()
        if (url.isBlank()) return null
        return try {
            val client = apiClientProvider.getClient(url)
            withTimeoutOrNull(TIMEOUT_MS) { client.pluginMediaUploadHead(DRIVE_PLUGIN, uploadId) }
                ?.takeIf { it.isSuccessful }?.headers()?.get("Upload-Offset")?.trim()?.toLongOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** [length] bytes of [source] from [offset], streamed; [onProgress] gets the position in the file. */
    private fun body(source: DriveSource, type: MediaType, offset: Long, length: Long, onProgress: (Long) -> Unit): RequestBody =
        object : RequestBody() {
            override fun contentType() = type
            override fun contentLength(): Long = length
            override fun writeTo(sink: BufferedSink) {
                source.open(offset).use { input ->
                    input.source().use { src ->
                        var sent = 0L
                        val buffer = okio.Buffer()
                        while (sent < length) {
                            val n = src.read(buffer, minOf(256 * 1024L, length - sent))
                            if (n < 0) throw IOException("file shorter than announced")
                            sink.write(buffer, n)
                            sent += n
                            onProgress(offset + sent)
                        }
                    }
                }
            }
        }
}
