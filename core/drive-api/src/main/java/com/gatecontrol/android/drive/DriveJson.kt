package com.gatecontrol.android.drive

import com.gatecontrol.android.scan.MediaScanJson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure parsers of the Drive plugin's answers (README "API"). Every parser returns null for an answer that does not
 * have the shape it needs; fields that may be missing get sensible defaults. Names and ids are taken as they come,
 * but bounded, so a broken server cannot blow up the UI.
 */
object DriveJson {

    private val SHA256 = Regex("^[0-9a-f]{64}$")
    /** The server keeps at most this much recognised text of a file. */
    const val TEXT_MAX = 100_000
    private val MEDIA_ID = Regex("^[A-Za-z0-9_-]{6,100}$")
    private val AREA_ID = Regex("^[A-Za-z0-9:_-]{1,80}$")
    private val TOKEN = Regex("^[A-Za-z0-9_-]{6,200}$")

    fun isRefusal(o: JsonObject?): Boolean = o != null && o.has("ok") && runCatching { !o.get("ok").asBoolean }.getOrDefault(false)

    fun errorCode(o: JsonObject?): String? = o?.str("code")?.take(60)

    fun mediaId(v: String?): String? = v?.takeIf { MEDIA_ID.matches(it) }

    fun areaId(v: String?): String? = v?.takeIf { AREA_ID.matches(it) }

    // ─── values ─────────────────────────────────────────────────────

    fun me(o: JsonObject): DMe? {
        val me = o.obj("me") ?: return null
        val licence = o.obj("licence")
        return DMe(
            userId = me.int("id"),
            name = me.str("name")?.take(200),
            seat = me.str("seat")?.takeIf { it == "family" || it == "business" },
            licenceValid = licence?.bool("valid") ?: false,
            tier = licence?.str("tier")?.take(20),
            areas = o.arr("areas")?.mapNotNull { (it as? JsonObject)?.let(::area) }.orEmpty(),
            latest = o.long("latest") ?: 0L,
            trashDays = o.obj("settings")?.int("trashDays"),
            maxBytes = o.obj("limits")?.long("maxBytes"),
            people = o.arr("people")?.mapNotNull { p ->
                val po = p as? JsonObject ?: return@mapNotNull null
                val id = po.int("id") ?: return@mapNotNull null
                id to (po.str("name")?.take(200) ?: return@mapNotNull null)
            }?.toMap().orEmpty(),
            wipes = o.int("wipes")?.coerceAtLeast(0) ?: 0,
            scanFormat = if (o.obj("settings")?.str("scanFormat") == "image") "image" else "pdf",
            scanKeepOriginal = o.obj("settings")?.bool("scanKeepOriginal"),
            admin = me.bool("admin") ?: false,
            deviceId = me.str("deviceId")?.takeIf { DEVICE_ID.matches(it) },
        ).let { base ->
            val features = features(o.get("features") ?: me.get("features"))
            base.copy(
                features = features,
                links = if (DMe.FEATURE_LINKS in features) portalLinks(o.obj("links") ?: me.obj("links")) else null,
                guard = if (DMe.FEATURE_GUARD in features) guard(o.obj("guard") ?: me.obj("guard")) else null,
                incidents = if (DMe.FEATURE_GUARD in features) {
                    (o.arr("incidents") ?: me.arr("incidents"))?.mapNotNull { incident(it as? JsonObject) }?.take(20).orEmpty()
                } else {
                    emptyList()
                },
            )
        }
    }

    private val FEATURE = Regex("^[A-Za-z][A-Za-z0-9_.-]{0,39}$")
    /** A device id as Drive takes it (`device=` of a delete later). */
    val DEVICE_ID = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    private val INCIDENT_ID = Regex("^[A-Za-z0-9_-]{1,80}$")

    /** `features`: a list of names (`["links","guard"]`) or an object of flags (`{ links: true }`). */
    fun features(e: JsonElement?): Set<String> = when {
        e == null -> emptySet()
        e.isJsonArray -> e.asJsonArray.mapNotNull { f -> f.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() } }
        e.isJsonObject -> e.asJsonObject.entrySet().filter { (_, v) -> v.isJsonPrimitive && runCatching { v.asBoolean }.getOrDefault(false) }.map { it.key }
        else -> emptyList()
    }.filter { FEATURE.matches(it) }.take(64).toSet()

    /** A portal address as the server gives it: https (http only for a local test server), bounded. */
    private fun webUrl(v: String?): String? =
        v?.trim()?.takeIf { (it.startsWith("https://") || it.startsWith("http://")) && it.length <= 2000 && it.none(Char::isWhitespace) }

    fun portalLinks(o: JsonObject?): DPortalLinks? {
        if (o == null) return null
        val node = webUrl(o.str("node"))?.takeIf { it.contains("{id}") }
        val drive = webUrl(o.str("drive"))
        return if (node == null && drive == null) null else DPortalLinks(node, drive)
    }

    /** An id the server may send as a number or a string. */
    private fun JsonObject.idString(key: String): String? = prim(key)?.let { p ->
        runCatching { if (p.asJsonPrimitive.isNumber) p.asNumber.toLong().toString() else p.asString }.getOrNull()
    }

    fun incident(o: JsonObject?): DIncident? {
        if (o == null) return null
        val id = o.idString("id")?.takeIf { INCIDENT_ID.matches(it) } ?: return null
        return DIncident(
            id = id,
            at = o.str("at")?.take(40),
            device = o.idString("device")?.take(100),
            deviceName = o.str("deviceName")?.trim()?.take(100)?.ifEmpty { null },
            files = o.int("files")?.coerceAtLeast(0) ?: 0,
            sample = o.arr("sample")?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }?.take(255) }
                ?.filter { it.isNotBlank() }?.take(5).orEmpty(),
            state = (o.str("state") ?: o.str("status"))?.take(20),
        )
    }

    fun guard(o: JsonObject?): DGuard? = o?.let { DGuard(locked = it.bool("locked") ?: false, incident = incident(it.obj("incident"))) }

    /** `POST guard/incidents/<id>/undo|release` → `{ incident, restored, trashed }`. */
    fun guardResult(o: JsonObject): DGuardResult =
        DGuardResult(incident(o.obj("incident")), restored = o.int("restored")?.coerceAtLeast(0) ?: 0, trashed = o.int("trashed")?.coerceAtLeast(0) ?: 0)

    /** Push event `changed { areas, seq }`; without areas it stands for all of them. */
    fun changedEvent(data: JsonElement?): DChanged {
        val o = data?.takeIf { it.isJsonObject }?.asJsonObject ?: return DChanged(emptySet(), null)
        val areas = o.arr("areas")?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.let { areaId(runCatching { it.asString }.getOrNull()) } }
        return DChanged(areas?.take(100)?.toSet().orEmpty(), o.long("seq"))
    }

    /**
     * The code of a refused call: the body's `code`, else from the status — `423` is Drive's ransomware protection
     * (this device's writes are stopped).
     */
    fun failureCode(http: Int, body: JsonObject?): String = errorCode(body) ?: if (http == 423) DEVICE_LOCKED else "http_$http"

    const val DEVICE_LOCKED = "device_locked"

    fun areas(o: JsonObject): List<DArea>? = o.arr("areas")?.mapNotNull { (it as? JsonObject)?.let(::area) }

    fun area(o: JsonObject): DArea? {
        val id = areaId(o.str("id")) ?: return null
        val root = o.long("rootId") ?: return null
        val st = o.obj("storage")
        return DArea(
            id = id,
            kind = o.str("kind")?.take(20) ?: "mine",
            label = o.str("label")?.take(200) ?: id,
            role = o.str("role")?.takeIf { it in setOf("read", "write", "manage") } ?: "read",
            via = o.str("via")?.take(20),
            rootId = root,
            archived = o.bool("archived") ?: false,
            docAi = o.bool("docAi"),
            deadlinesToCalendar = o.bool("deadlinesToCalendar"),
            storage = st?.let {
                DStorage(
                    bytes = it.long("bytes"), quota = it.long("quota"), form = it.str("form")?.take(20),
                    target = it.targetLabel(), state = it.str("state")?.take(40),
                )
            },
        )
    }

    /** `target` may be a label or `{ kind, label }`. */
    private fun JsonObject.targetLabel(): String? {
        val t = get("target") ?: return null
        return when {
            t.isJsonPrimitive -> runCatching { t.asString }.getOrNull()?.take(100)
            t.isJsonObject -> t.asJsonObject.let { it.str("label") ?: it.str("kind") }?.take(100)
            else -> null
        }
    }

    fun node(o: JsonObject?): DNode? {
        if (o == null) return null
        val id = o.long("id") ?: return null
        val area = areaId(o.str("areaId")) ?: return null
        val name = o.str("name")?.take(255) ?: return null
        return DNode(
            id = id,
            areaId = area,
            parentId = o.long("parentId"),
            name = name,
            isDir = o.bool("isDir") ?: false,
            size = o.long("size") ?: 0L,
            mime = o.str("mime")?.take(100),
            mediaId = mediaId(o.str("mediaId")),
            rev = o.int("rev") ?: 0,
            mtime = o.str("mtime")?.take(40),
            updatedAt = o.str("updatedAt")?.take(40),
            updatedBy = o.int("updatedBy"),
            path = o.str("path")?.take(2000),
            from = o.str("from")?.take(2000),
            files = o.int("files"),
            deletedAt = o.str("deletedAt")?.take(40),
            // an object `{ url, largeUrl }` in node answers, a plain `true` in the photo lists (Drive 1.7)
            preview = o.obj("preview") != null || o.bool("preview") == true,
            sha256 = sha256(o.str("sha256")),
            snippet = o.str("snippet")?.takeIf { o.str("match") == "text" }?.take(300),
            takenAt = o.str("takenAt")?.take(40),
            deleteAt = o.str("deleteAt")?.take(40),
            insight = o.obj("insight")?.let(::insightShort),
            review = o.obj("review")?.let { DReview(it.int("hint")?.coerceIn(0, 100)) },
            work = o.bool("work") == true,
            labeled = o.bool("labeled"),
            geo = DrivePlacesJson.geo(o.obj("geo")),
            located = o.bool("located"),
            durationMs = o.long("durationMs")?.takeIf { it in 1..DURATION_MAX_MS },
            people = o.arr("people")?.mapNotNull { e -> runCatching { e.asLong }.getOrNull() }?.distinct()?.take(50),
            scan = MediaScanJson.of(o),
            // Drive 1.24: the previews from the home gateway (`preview.lan` / `largeLan` of a node, `previewLan` /
            // `largeLan` of a photo item); a hint that is not right is simply not used
            previewLan = com.gatecontrol.android.network.HomeCache.parse(o.obj("preview")?.get("lan") ?: o.get("previewLan")),
            largeLan = com.gatecontrol.android.network.HomeCache.parse(o.obj("preview")?.get("largeLan") ?: o.get("largeLan")),
        ).let { n ->
            // a node of a vault (Drive 1.9): its name is opaque, the encrypted one comes as nameCipher
            val vault = vaultId(o.str("vaultId"))
            if (vault == null && o.bool("encrypted") != true) n
            else n.copy(
                vaultId = vault ?: INVALID_VAULT, nameCipher = nameCipher(o.str("nameCipher")), keyVersion = o.int("keyVersion")?.takeIf { it > 0 },
                preview = false, insight = null, previewLan = null, largeLan = null,
                // Drive 1.32: a folder of a vault that is a placeholder ("Nur auf diesem Gerät")
                local = if (n.isDir && vault != null) vaultLocal(o.obj("local"))?.takeIf { it.vaultId == vault && it.nodeId == id } else null,
            )
        }
    }

    fun nodeAnswer(o: JsonObject): DNode? = node(o.obj("node"))

    fun sha256(v: String?): String? = v?.lowercase()?.takeIf { SHA256.matches(it) }

    /** `GET wipes` → the files this device still has to remove. */
    fun wipes(o: JsonObject): List<DWipe>? = o.arr("wipes")?.mapNotNull { e ->
        val w = e as? JsonObject ?: return@mapNotNull null
        DWipe(
            id = w.long("id") ?: return@mapNotNull null,
            nodeId = w.long("nodeId"),
            name = w.str("name")?.take(255) ?: "",
            sha256 = sha256(w.str("sha256")),
            size = w.long("size") ?: -1L,
            mime = w.str("mime")?.take(100),
        )
    }

    fun wipesDoneBody(ids: List<Long>) = JsonObject().apply {
        add("ids", com.google.gson.JsonArray().apply { ids.forEach { add(it) } })
    }

    /** `GET nodes/<id>` + `GET nodes/<id>/children` → the folder. */
    fun folder(nodeAnswer: JsonObject, childrenAnswer: JsonObject): DFolder? {
        val n = nodeAnswer.obj("node") ?: return null
        val own = node(n) ?: return null
        // Drive 1.32: the children's answer of a placeholder names it as well (`local` at the top)
        val node = if (own.local == null && own.isDir && own.vaultId != null) {
            own.copy(local = vaultLocal(childrenAnswer.obj("local"))?.takeIf { it.vaultId == own.vaultId && it.nodeId == own.id })
        } else own
        val items = childrenAnswer.arr("items")?.mapNotNull { (it as? JsonObject)?.let(::node) } ?: return null
        return DFolder(
            node = node,
            crumbs = n.arr("crumbs")?.mapNotNull { c ->
                val co = c as? JsonObject ?: return@mapNotNull null
                DCrumb(co.long("id") ?: return@mapNotNull null, co.str("name")?.take(255) ?: return@mapNotNull null)
            }.orEmpty(),
            role = (childrenAnswer.str("role") ?: n.str("role"))?.takeIf { it in setOf("read", "write", "manage") } ?: "read",
            items = items,
            total = childrenAnswer.int("total") ?: items.size,
            next = childrenAnswer.int("next"),
        )
    }

    fun items(o: JsonObject): List<DNode>? = o.arr("items")?.mapNotNull { (it as? JsonObject)?.let(::node) }

    /** `GET nodes/<id>/children[?dirs=1]` → the folders for the menu's tree (`hasDirs` from Drive 1.11 on). */
    fun treeDirs(o: JsonObject): List<DTreeDir>? {
        val arr = o.arr("items") ?: return null
        val nodes = ArrayList<DNode>()
        val hasDirs = HashMap<Long, Boolean>()
        for (e in arr) {
            val item = e as? JsonObject ?: continue
            val n = node(item) ?: continue
            nodes += n
            item.bool("hasDirs")?.let { hasDirs[n.id] = it }
        }
        return DriveTree.dirsOf(nodes, hasDirs)
    }

    /**
     * `GET nodes/<id>/content` → the media id to download (the call also tells a child that a parent looked), or
     * [EMPTY_CONTENT] for an empty file: Drive 1.5 keeps those without media (`empty: true`, `size: 0`).
     */
    fun contentMediaId(o: JsonObject): String? {
        mediaId(o.str("mediaId"))?.let { return it }
        val empty = o.get("empty")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true
        return if (empty || o.long("size") == 0L) EMPTY_CONTENT else null
    }

    /** Stands for "no media, the file is empty" in [contentMediaId]; never a real media id. */
    const val EMPTY_CONTENT = ""

    /**
     * `GET nodes/<id>/content` → the media id ([contentMediaId]), its size and — Drive 1.20 with GateControl's home
     * cache, for an app at home — the `lan` hint to load it from the home gateway ([HomeCache.parse]; a hint that is not
     * right is dropped).
     */
    fun content(o: JsonObject): DContent? {
        val media = contentMediaId(o) ?: return null
        return DContent(
            mediaId = media,
            size = o.long("size")?.takeIf { it >= 0 },
            lan = if (media == EMPTY_CONTENT) null else com.gatecontrol.android.network.HomeCache.parse(o.get("lan")),
        )
    }

    fun versions(o: JsonObject): DVersions? {
        val current = node(o.obj("current")) ?: return null
        return DVersions(
            current = current,
            versions = o.arr("versions")?.mapNotNull { v ->
                val vo = v as? JsonObject ?: return@mapNotNull null
                DVersion(
                    id = vo.long("id") ?: return@mapNotNull null,
                    rev = vo.int("rev") ?: 0,
                    size = vo.long("size") ?: 0L,
                    at = vo.str("at")?.take(40),
                    by = vo.int("by"),
                )
            }.orEmpty(),
        )
    }

    fun uploadCheck(o: JsonObject): DUploadCheck? {
        if (!o.has("exists")) return null
        return DUploadCheck(exists = o.bool("exists") ?: false, same = o.bool("same") ?: false, node = node(o.obj("node")))
    }

    /** `POST uploads/commit` → `{ node, created }`. */
    fun commit(o: JsonObject): Pair<DNode, Boolean>? = node(o.obj("node"))?.let { it to (o.bool("created") ?: true) }

    fun changes(o: JsonObject): DChanges? {
        val list = o.arr("changes") ?: return null
        return DChanges(
            changes = list.mapNotNull { c ->
                val co = c as? JsonObject ?: return@mapNotNull null
                DChange(
                    seq = co.long("seq") ?: return@mapNotNull null,
                    op = co.str("op")?.take(20) ?: return@mapNotNull null,
                    areaId = areaId(co.str("areaId")),
                    nodeId = co.long("nodeId"),
                    at = co.str("at")?.take(40),
                    node = node(co.obj("node")),
                )
            },
            next = o.long("next") ?: 0L,
            more = o.bool("more") ?: false,
        )
    }

    fun link(o: JsonObject?): DLink? {
        if (o == null) return null
        val token = o.str("token")?.takeIf { TOKEN.matches(it) } ?: return null
        return DLink(
            token = token,
            url = o.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.take(2000),
            nodeId = o.long("nodeId"),
            kind = o.str("kind")?.take(20),
            mode = o.str("mode")?.take(20),
            name = o.str("name")?.take(255),
            active = o.bool("active") ?: false,
            expiresAt = o.str("expiresAt")?.take(40),
            pin = o.bool("pin") ?: false,
            opens = o.int("opens") ?: 0,
            downloads = o.int("downloads") ?: 0,
        )
    }

    fun linkAnswer(o: JsonObject): DLink? = link(o.obj("link"))

    fun links(o: JsonObject): DLinks? {
        val list = o.arr("links") ?: return null
        return DLinks(list.mapNotNull { link(it as? JsonObject) }, enabled = o.bool("enabled") ?: true)
    }

    fun uploadedMediaId(o: JsonObject): String? = mediaId(o.str("mediaId"))

    data class UploadPart(val complete: Boolean?, val offset: Long?, val mediaId: String?, val code: String?)

    /** One part of a resumable upload: `{ complete, offset }` or, at the end, `{ mediaId }`. */
    fun uploadPart(o: JsonObject?): UploadPart {
        if (o == null) return UploadPart(null, null, null, null)
        val media = mediaId(o.str("mediaId"))
        val complete = o.bool("complete") ?: if (media != null) true else null
        return UploadPart(complete, o.long("offset"), media, errorCode(o))
    }

    fun uploadOffset(o: JsonObject): Long? = o.long("offset")

    // ─── bodies ─────────────────────────────────────────────────────

    fun mkdirBody(parentId: Long, name: String, rename: Boolean = true) = JsonObject().apply {
        addProperty("parentId", parentId)
        addProperty("name", name)
        if (rename) addProperty("rename", true)
    }

    fun patchBody(name: String?, parentId: Long?) = JsonObject().apply {
        if (name != null) addProperty("name", name)
        if (parentId != null) addProperty("parentId", parentId)
    }

    fun checkBody(parentId: Long, name: String, sha256: String?, size: Long?) = JsonObject().apply {
        addProperty("parentId", parentId)
        addProperty("name", name)
        if (sha256 != null) addProperty("sha256", sha256)
        if (size != null) addProperty("size", size)
    }

    fun commitBody(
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
    ) = JsonObject().apply {
        addProperty("mediaId", mediaId)
        addProperty("parentId", parentId)
        addProperty("name", name)
        if (mtimeMs != null && mtimeMs > 0) addProperty("mtime", mtimeMs)
        addProperty("onConflict", onConflict)
        if (baseRev != null) addProperty("baseRev", baseRev)
        // The recognised text of a scan (Drive 1.3+ makes it searchable; older ones ignore it).
        if (!text.isNullOrBlank()) addProperty("text", text.take(TEXT_MAX))
        // When a photo was taken (only sent when the server has `takenAt`).
        if (!takenAt.isNullOrBlank()) addProperty("takenAt", takenAt.take(40))
        // Where it was taken (Drive 1.16, only sent with `photoPlaces` and `keepGeo`).
        DrivePlacesJson.geoBody(geo)?.let { add("geo", it) }
        // How long a video runs (Drive 1.25, only sent with `mediaFilter`).
        if (durationMs != null && durationMs in 1..DURATION_MAX_MS) addProperty("durationMs", durationMs)
    }

    /** An empty file (feature `emptyFiles`): no media, just its place, name and size 0. */
    fun emptyCommitBody(parentId: Long, name: String, mime: String?, onConflict: String, baseRev: Int? = null) = JsonObject().apply {
        addProperty("parentId", parentId)
        addProperty("name", name)
        addProperty("size", 0)
        mime?.takeIf { it.isNotBlank() && it.length <= 100 }?.let { addProperty("mime", it) }
        addProperty("onConflict", onConflict)
        if (baseRev != null) addProperty("baseRev", baseRev)
    }

    fun linkBody(nodeId: Long, mode: String, expires: String, pin: String?) = JsonObject().apply {
        addProperty("nodeId", nodeId)
        addProperty("mode", mode)
        addProperty("expires", expires)
        if (!pin.isNullOrBlank()) addProperty("pin", pin)
    }

    // ─── Drive 1.7: photos, albums, time travel, storage ────────────

    private val ALBUM_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
    private val MONTH = Regex("^[0-9]{4}-[0-9]{2}$")

    fun albumId(v: String?): String? = v?.takeIf { ALBUM_ID.matches(it) }

    /** A cursor of a photo list (an ISO time or a number); null at the end. */
    private fun JsonObject.cursor(key: String): String? = idString(key)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 }

    private fun nodes(o: JsonObject, key: String = "items"): List<DNode> = o.arr(key)?.mapNotNull { node(it as? JsonObject) }.orEmpty()

    /** `GET photos` → `{ items, next }`. */
    fun photos(o: JsonObject): DPhotos? {
        if (o.arr("items") == null) return null
        return DPhotos(nodes(o), o.cursor("next"), o.int("total")?.takeIf { it >= 0 }, terms(o), DrivePlacesJson.marks(o.obj("search")), DrivePlacesJson.districts(o))
    }

    /** `GET photos/months` → `{ months: [{ month, count }] }`. */
    fun months(o: JsonObject): List<DMonth>? = o.arr("months")?.mapNotNull { e ->
        val m = e as? JsonObject ?: return@mapNotNull null
        val month = m.str("month")?.takeIf { MONTH.matches(it) } ?: return@mapNotNull null
        DMonth(month, m.int("count")?.coerceAtLeast(0) ?: 0)
    }

    /** `GET|POST photos/camera` → `{ folder: { id, path, areaId } }` (Drive 1.10); null without a valid folder. */
    fun cameraFolder(o: JsonObject): DCameraFolder? {
        val f = o.obj("folder") ?: return null
        val id = f.long("id")?.takeIf { it > 0 } ?: return null
        return DCameraFolder(id, f.str("path")?.take(1000), areaId(f.str("areaId")) ?: return null)
    }

    /**
     * The query of `GET photos`, `photos/months` and `photos/memories`: [area] (else every area), the page's [before],
     * [limit] (1–200), the day of the memories ([date]) — and `camera=1` for only the camera uploads (Drive 1.10,
     * feature `photosFolder`). Null for an invalid area.
     */
    fun photosQuery(
        area: String? = null,
        before: String? = null,
        limit: Int? = null,
        camera: Boolean = false,
        date: String? = null,
        cls: String? = null,
        q: String? = null,
        unlabeled: Boolean = false,
        filter: DPhotoFilter = DPhotoFilter(),
    ): Map<String, String>? =
        buildMap {
            if (area != null) put("area", areaId(area) ?: return null)
            if (before != null) put("before", before)
            if (limit != null) put("limit", limit.coerceIn(1, 200).toString())
            if (date != null) put("date", date)
            if (camera) put("camera", "1")
            if (cls != null) put("class", cls.takeIf { it in PHOTO_CLASSES } ?: return null)
            if (q != null) q.trim().take(PHOTO_Q_MAX).takeIf { it.isNotEmpty() }?.let { put("q", it) }
            if (unlabeled) put("unlabeled", "1")
            putAll(DrivePlacesJson.filterQuery(filter) ?: return null)
        }

    /** The values of `media` (Drive 1.25, `mediaFilter`). */
    val MEDIA_KINDS = setOf("image", "video")

    /** The longest video length taken from the server (7 days, as it keeps them). */
    const val DURATION_MAX_MS = 7L * 24 * 3600 * 1000

    /** The values of `class` (Drive 1.13). */
    val PHOTO_CLASSES = setOf("work", "private", "review")

    /** `GET|PUT photos/settings` → the work folder and its switches (Drive 1.13); null without the switches. */
    fun photoSettings(o: JsonObject): DPhotoSettings? {
        if (!o.has("workFolder") && !o.has("workSubfolders") && !o.has("keepGeo") && !o.has("people")) return null
        val folder = o.obj("folder")
        val id = o.long("workFolder")?.takeIf { it > 0 }
        return DPhotoSettings(
            workFolder = id,
            workSubfolders = o.bool("workSubfolders") ?: true,
            workInMemories = o.bool("workInMemories") ?: false,
            folderPath = folder?.takeIf { id != null }?.str("path")?.take(2000),
            folderAreaId = folder?.takeIf { id != null }?.let { areaId(it.str("areaId")) },
            keepGeo = o.bool("keepGeo"),
            stripGeoOnShare = o.bool("stripGeoOnShare"),
            people = o.bool("people"),
            peopleKids = o.bool("peopleKids"),
        )
    }

    /** `PUT photos/settings`: only the fields given ([clearFolder] sends `workFolder: null`). */
    fun photoSettingsBody(workFolder: Long? = null, clearFolder: Boolean = false, workSubfolders: Boolean? = null, workInMemories: Boolean? = null) =
        JsonObject().apply {
            if (clearFolder) add("workFolder", JsonNull.INSTANCE) else if (workFolder != null) addProperty("workFolder", workFolder)
            if (workSubfolders != null) addProperty("workSubfolders", workSubfolders)
            if (workInMemories != null) addProperty("workInMemories", workInMemories)
        }

    /** `POST photos/review { ids, review, hint? }` (1 … 500 ids; [hint] 0 … 100). */
    fun reviewBody(ids: List<Long>, review: Boolean, hint: Int?) = JsonObject().apply {
        add("ids", idsArray(ids))
        addProperty("review", review)
        if (review && hint != null) addProperty("hint", hint.coerceIn(0, 100))
    }

    /** `POST photos/review` → each node's mark now (null: none); null without `items`. */
    fun reviewAnswer(o: JsonObject): Map<Long, DReview?>? = o.arr("items")?.mapNotNull { e ->
        val i = e as? JsonObject ?: return@mapNotNull null
        val id = i.long("id") ?: return@mapNotNull null
        id to i.obj("review")?.let { DReview(it.int("hint")?.coerceIn(0, 100)) }
    }?.toMap()

    /** `GET photos/classes` → `{ work, private, review }`; null when one is missing. */
    fun photoClasses(o: JsonObject): DPhotoClasses? = DPhotoClasses(
        work = o.int("work")?.coerceAtLeast(0) ?: return null,
        private = o.int("private")?.coerceAtLeast(0) ?: return null,
        review = o.int("review")?.coerceAtLeast(0) ?: return null,
    )

    /** `GET photos/memories` → `{ groups: [{ yearsAgo, date, items }] }`; groups without photos are left out. */
    fun memories(o: JsonObject): List<DMemories>? = o.arr("groups")?.mapNotNull { e ->
        val g = e as? JsonObject ?: return@mapNotNull null
        val items = nodes(g).take(MEMORIES_MAX)
        if (items.isEmpty()) return@mapNotNull null
        DMemories(g.int("yearsAgo")?.coerceAtLeast(0) ?: 0, g.str("date")?.take(40), items)
    }?.sortedBy { it.yearsAgo }

    private const val MEMORIES_MAX = 30

    fun album(o: JsonObject?): DAlbum? {
        if (o == null) return null
        val id = albumId(o.idString("id")) ?: return null
        return DAlbum(
            id = id,
            name = o.str("name")?.take(200) ?: return null,
            areaId = areaId(o.str("areaId")),
            count = o.int("count")?.coerceAtLeast(0) ?: 0,
            coverId = o.long("coverId"),
            frame = o.bool("frame") ?: false,
            updatedAt = o.str("updatedAt")?.take(40),
            canEdit = o.bool("canEdit") ?: false,
            canFrame = o.bool("canFrame") ?: false,
            household = o.bool("household") ?: false,
            householdBy = o.long("householdBy")?.takeIf { it > 0 },
            canHousehold = o.bool("canHousehold") ?: false,
        )
    }

    fun albums(o: JsonObject): List<DAlbum>? = o.arr("albums")?.mapNotNull { album(it as? JsonObject) }

    fun albumAnswer(o: JsonObject): DAlbum? = album(o.obj("album"))

    /** `GET albums/<id>` → `{ album, items, next }`. */
    fun albumPage(o: JsonObject): DAlbumPage? {
        val album = album(o.obj("album")) ?: return null
        return DAlbumPage(album, nodes(o), o.cursor("next"))
    }

    fun albumBody(name: String?, areaId: String?) = JsonObject().apply {
        if (name != null) addProperty("name", name)
        if (areaId != null) addProperty("areaId", areaId)
    }

    /**
     * `PATCH albums/<id>`. [household] (Drive 1.34) goes alone — with name, cover or frame the server asks for the
     * right to change the album, for `household` read access is enough.
     */
    fun albumPatchBody(name: String? = null, coverId: Long? = null, frame: Boolean? = null, household: Boolean? = null) = JsonObject().apply {
        if (household != null) {
            addProperty("household", household)
            return@apply
        }
        if (name != null) addProperty("name", name)
        if (coverId != null) addProperty("coverId", coverId)
        if (frame != null) addProperty("frame", frame)
    }

    /**
     * `GET|POST|DELETE frame/photos` (Drive 1.31) → `{ ok, album, ids, count, added?, removed?, skipped? }`; null without
     * `ids`.
     */
    fun framePhotos(o: JsonObject): DFramePhotos? {
        val ids = ids(o.arr("ids"), FRAME_IDS_MAX) ?: return null
        return DFramePhotos(
            ids = ids,
            count = o.int("count")?.coerceAtLeast(0) ?: ids.size,
            added = o.int("added")?.coerceAtLeast(0) ?: 0,
            removed = o.int("removed")?.coerceAtLeast(0) ?: 0,
            skipped = o.arr("skipped")?.mapNotNull { e ->
                val s = e as? JsonObject ?: return@mapNotNull null
                val id = s.long("id")?.takeIf { it > 0 } ?: return@mapNotNull null
                DFrameSkip(id, s.str("reason")?.take(40) ?: "failed")
            }?.take(FRAME_IDS_MAX).orEmpty(),
        )
    }

    /** At most this many ids of the photo frame are kept from one answer. */
    private const val FRAME_IDS_MAX = 100_000

    fun idsBody(ids: List<Long>) = JsonObject().apply {
        add("ids", JsonArray().apply { ids.forEach { add(it) } })
    }

    private fun JsonObject.count(key: String): Int = when (val e = get(key)) {
        null -> 0
        else -> when {
            e.isJsonArray -> e.asJsonArray.size()
            e.isJsonPrimitive -> runCatching { e.asNumber.toInt() }.getOrDefault(0)
            else -> 0
        }
    }.coerceAtLeast(0)

    /** `GET nodes/<id>/timetravel?at=` → what it would do. */
    fun timeTravelPreview(o: JsonObject): DTimeTravelPreview? {
        if (!o.has("restore") && !o.has("revert") && !o.has("trash") && !o.has("move")) return null
        return DTimeTravelPreview(
            at = o.str("at")?.take(40),
            historySince = o.str("historySince")?.take(40),
            restore = o.count("restore"),
            revert = o.count("revert"),
            trash = o.count("trash"),
            move = o.count("move"),
            sample = o.arr("sample")?.mapNotNull { e ->
                val s = e as? JsonObject ?: return@mapNotNull null
                DTimeTravelSample(s.str("op")?.take(20) ?: return@mapNotNull null, s.str("name")?.take(255) ?: return@mapNotNull null, s.str("path")?.take(2000))
            }?.take(20).orEmpty(),
            limited = o.bool("limited") ?: false,
            lost = o.count("lost"),
            forGood = o.bool("forGood") ?: false,
        )
    }

    /** `POST nodes/<id>/timetravel` → what it did. */
    fun timeTravelResult(o: JsonObject): DTimeTravelResult? {
        if (!o.has("restored") && !o.has("reverted") && !o.has("trashed") && !o.has("moved") && !o.has("before")) return null
        return DTimeTravelResult(
            at = o.str("at")?.take(40),
            before = o.str("before")?.take(40),
            restored = o.count("restored"),
            reverted = o.count("reverted"),
            trashed = o.count("trashed"),
            moved = o.count("moved"),
            failed = o.count("failed"),
            lost = o.count("lost"),
        )
    }

    fun timeTravelBody(at: String) = JsonObject().apply { addProperty("at", at) }

    private fun use(o: JsonObject) = DStorageUse(
        bytes = o.long("bytes")?.coerceAtLeast(0) ?: 0L,
        files = o.int("files")?.coerceAtLeast(0) ?: 0,
        versionsBytes = o.long("versionsBytes")?.coerceAtLeast(0) ?: 0L,
        trashBytes = o.long("trashBytes")?.coerceAtLeast(0) ?: 0L,
    )

    private fun storageFile(o: JsonObject?): DStorageFile? {
        if (o == null) return null
        return DStorageFile(
            id = o.long("id") ?: return null,
            name = o.str("name")?.take(255) ?: return null,
            size = o.long("size")?.coerceAtLeast(0) ?: 0L,
            areaId = areaId(o.str("areaId")),
            parentId = o.long("parentId"),
            path = o.str("path")?.take(2000),
            updatedAt = o.str("updatedAt")?.take(40),
            // the largest files have no `canDelete`: the delete itself checks the right
            canDelete = o.bool("canDelete") ?: true,
        )
    }

    /** `GET storage[?all=1]` → the overview. */
    fun storage(o: JsonObject): DStorageReport? {
        val total = o.obj("total") ?: return null
        return DStorageReport(
            total = use(total),
            maxBytes = o.obj("limit")?.long("maxBytes")?.takeIf { it > 0 },
            areas = o.arr("areas")?.mapNotNull { e ->
                val a = e as? JsonObject ?: return@mapNotNull null
                val id = areaId(a.str("id")) ?: return@mapNotNull null
                DStorageArea(id, a.str("label")?.take(200) ?: id, a.str("kind")?.take(20) ?: "mine", use(a), a.long("quota")?.takeIf { it > 0 })
            }.orEmpty(),
            people = o.arr("people")?.mapNotNull { e ->
                val p = e as? JsonObject ?: return@mapNotNull null
                DStoragePerson(p.int("user"), p.str("name")?.take(200) ?: return@mapNotNull null, p.long("bytes")?.coerceAtLeast(0) ?: 0L, p.int("files")?.coerceAtLeast(0) ?: 0)
            }.orEmpty(),
            largest = o.arr("largest")?.mapNotNull { storageFile(it as? JsonObject) }?.take(100).orEmpty(),
            duplicates = o.arr("duplicates")?.mapNotNull { e ->
                val d = e as? JsonObject ?: return@mapNotNull null
                val items = d.arr("items")?.mapNotNull { storageFile(it as? JsonObject) }.orEmpty()
                if (items.size < 2) return@mapNotNull null
                DDuplicates(
                    sha256 = sha256(d.str("sha256")) ?: return@mapNotNull null,
                    size = d.long("size")?.coerceAtLeast(0) ?: 0L,
                    count = d.int("count") ?: items.size,
                    wasted = d.long("wasted")?.coerceAtLeast(0) ?: 0L,
                    items = items,
                )
            }?.take(100).orEmpty(),
        )
    }

    /** `DELETE nodes/<id>?after=` → `{ marked, deleteAt }`. */
    fun mark(o: JsonObject): DMark = DMark(o.str("deleteAt")?.take(40) ?: node(o.obj("node"))?.deleteAt)

    /** `PATCH nodes/<id> { deleteAt: null }`: the mark of a delete later ends (the null must be sent). */
    const val UNMARK_BODY = "{\"deleteAt\":null}"

    // ─── Drive 1.8: AI for documents ────────────────────────────────

    private val DATE = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
    private val INSIGHT_STATUS = setOf("none", "pending", "ready", "failed", "off")
    val DOC_KINDS = setOf("invoice", "contract", "notice", "medical", "certificate", "statement", "insurance", "warranty", "other")
    /** Drive 1.14 adds `warranty` (end of the warranty) and `renewal` (last day to cancel before a contract renews). */
    val DEADLINE_KINDS = setOf("payment", "cancellation", "objection", "warranty", "renewal")

    fun insightShort(o: JsonObject): DInsightShort? {
        val status = o.str("status")?.takeIf { it in INSIGHT_STATUS } ?: return null
        return DInsightShort(status, o.str("kind")?.takeIf { status == "ready" && it in DOC_KINDS })
    }

    /** `GET|POST nodes/<id>/insight` → the flat answer. */
    fun insight(o: JsonObject): DInsight? {
        val status = o.str("status")?.takeIf { it in INSIGHT_STATUS } ?: return null
        val s = o.obj("suggestion")
        return DInsight(
            status = status,
            kind = o.str("kind")?.takeIf { it in DOC_KINDS },
            title = o.str("title")?.trim()?.take(200)?.ifEmpty { null },
            date = o.str("date")?.takeIf { DATE.matches(it) },
            sender = o.str("sender")?.trim()?.take(200)?.ifEmpty { null },
            amount = o.prim("amount")?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() },
            currency = o.str("currency")?.trim()?.uppercase()?.takeIf { Regex("^[A-Z]{3}$").matches(it) },
            error = o.str("error")?.take(60),
            at = o.str("at")?.take(40),
            suggestion = s?.let {
                val folderId = it.long("folderId")
                val name = it.str("name")?.trim()?.take(255)?.ifEmpty { null }
                if (folderId == null && name == null) null else DSuggestion(folderId, it.str("folderPath")?.take(2000), name)
            },
            deadlines = o.arr("deadlines")?.mapNotNull { deadline(it as? JsonObject) }?.take(20).orEmpty(),
        )
    }

    fun deadline(o: JsonObject?): DDeadline? {
        if (o == null) return null
        val r = o.obj("reminder")
        return DDeadline(
            id = o.long("id") ?: return null,
            kind = o.str("kind")?.takeIf { it in DEADLINE_KINDS } ?: return null,
            date = o.str("date")?.takeIf { DATE.matches(it) } ?: return null,
            label = o.str("label")?.trim()?.take(200)?.ifEmpty { null },
            // Drive 1.30.0: `by` — 'notizen' while „Notizen & Aufgaben“ rings it; missing (an older Drive) or anything else: Drive
            reminder = r?.let { DReminder(it.str("at")?.take(40), it.int("daysBefore")?.coerceIn(0, 90) ?: 0, it.bool("sent") ?: false, if (it.str("by") == DReminder.BY_HUB) DReminder.BY_HUB else DReminder.BY_DRIVE) },
            node = node(o.obj("node")),
            calendar = o.obj("calendar")?.let { c -> DCalendarEntry(c.idString("eventId")?.take(200), c.str("at")?.take(40), deadlineTarget(c.obj("target"))) },
            nodeId = o.long("nodeId")?.takeIf { it > 0 },
        )
    }

    /** `POST|DELETE deadlines/<id>/remind`, `POST deadlines/<id>/calendar` → `{ deadline }`. */
    fun deadlineAnswer(o: JsonObject): DDeadline? = deadline(o.obj("deadline"))

    /** `GET deadlines` → `{ deadlines }`. */
    fun deadlines(o: JsonObject): List<DDeadline>? = o.arr("deadlines")?.mapNotNull { deadline(it as? JsonObject) }

    /** `POST nodes/<id>/insight/apply` → `{ node, insight }`. */
    fun insightApplied(o: JsonObject): DInsightApplied? {
        val node = node(o.obj("node")) ?: return null
        return DInsightApplied(node, o.obj("insight")?.let(::insight))
    }

    fun applyBody(name: Boolean, folder: Boolean) = JsonObject().apply {
        if (name) addProperty("name", true)
        if (folder) addProperty("folder", true)
    }

    fun remindBody(daysBefore: Int) = JsonObject().apply { addProperty("daysBefore", daysBefore.coerceIn(0, 90)) }

    // ─── Drive 1.9: office ──────────────────────────────────────────

    /** `POST nodes/<id>/office` → `{ url, mode, expiresAt }`. */
    fun office(o: JsonObject): DOffice? {
        val url = webUrl(o.str("url")) ?: return null
        return DOffice(url, if (o.str("mode") == "edit") "edit" else "view", o.str("expiresAt")?.take(40))
    }

    // ─── Drive 1.9: vault folders ───────────────────────────────────

    private val VAULT_ID = Regex("^[A-Za-z0-9_-]{22}$")
    private val B64URL = Regex("^[A-Za-z0-9_-]+$")
    /** Stands for "encrypted, but the vault id is not readable" (never a real vault id: too short). */
    const val INVALID_VAULT = "-"

    fun vaultId(v: String?): String? = v?.takeIf { VAULT_ID.matches(it) }

    fun nameCipher(v: String?): String? = v?.takeIf { it.length in 80..2000 && B64URL.matches(it) }

    private fun pub(v: String?): String? = v?.takeIf { it.length == 43 && B64URL.matches(it) }

    private fun wrap(v: String?): String? = v?.takeIf { it.length == 108 && B64URL.matches(it) }

    fun vault(o: JsonObject?): DVault? {
        if (o == null) return null
        return DVault(
            id = vaultId(o.str("id")) ?: return null,
            nodeId = o.long("nodeId") ?: return null,
            areaId = areaId(o.str("areaId")),
            parentId = o.long("parentId"),
            nameCipher = nameCipher(o.str("nameCipher")),
            keyVersion = o.int("keyVersion")?.takeIf { it > 0 } ?: return null,
            recoveryPub = pub(o.str("recoveryPub")),
            needsRotation = o.bool("needsRotation") ?: false,
            myDevices = o.arr("myDevices")?.mapNotNull { e ->
                val d = e as? JsonObject ?: return@mapNotNull null
                DVaultMyDevice(vaultId(d.str("deviceId")) ?: return@mapNotNull null, d.str("state")?.take(20) ?: "pending", d.str("name")?.take(80))
            }.orEmpty(),
            pending = o.int("pending")?.coerceAtLeast(0) ?: 0,
        )
    }

    fun vaults(o: JsonObject): List<DVault>? = o.arr("vaults")?.mapNotNull { vault(it as? JsonObject) }

    fun vaultAnswer(o: JsonObject): DVault? = vault(o.obj("vault"))

    fun vaultCreated(o: JsonObject): DVaultCreated? = vault(o.obj("vault"))?.let { DVaultCreated(it, node(o.obj("node"))) }

    fun vaultDevice(o: JsonObject?): DVaultDevice? {
        if (o == null) return null
        return DVaultDevice(
            deviceId = vaultId(o.str("deviceId")) ?: return null,
            userId = o.int("userId"),
            name = o.str("name")?.trim()?.take(80)?.ifEmpty { null },
            platform = o.str("platform")?.take(16),
            publicKey = pub(o.str("publicKey")) ?: return null,
            state = o.str("state")?.takeIf { it in setOf("pending", "approved", "revoked") } ?: return null,
            createdAt = o.str("createdAt")?.take(40),
        )
    }

    fun vaultDevices(o: JsonObject): List<DVaultDevice>? = o.arr("devices")?.mapNotNull { vaultDevice(it as? JsonObject) }

    fun vaultDeviceAnswer(o: JsonObject): DVaultDevice? = vaultDevice(o.obj("device"))

    private fun wraps(o: JsonObject): List<DVaultWrap> = o.arr("keys")?.mapNotNull { e ->
        val w = e as? JsonObject ?: return@mapNotNull null
        DVaultWrap(w.int("keyVersion")?.takeIf { it > 0 } ?: return@mapNotNull null, wrap(w.str("wrap")) ?: return@mapNotNull null)
    }.orEmpty()

    fun vaultKeys(o: JsonObject): DVaultKeys? = DVaultKeys(
        deviceId = vaultId(o.str("deviceId")) ?: return null,
        state = o.str("state")?.take(20) ?: return null,
        keyVersion = o.int("keyVersion")?.takeIf { it > 0 },
        keys = wraps(o),
    )

    // ─── Drive 1.32: "Nur auf diesem Gerät" (feature `vaultLocal`) ─────

    private val LOCAL_STATES = setOf(DVaultLocal.STATE_MOVING, DVaultLocal.STATE_LOCAL, DVaultLocal.STATE_RETURNING)

    /** The field `local` of a placeholder; null when it is none (or not readable). */
    fun vaultLocal(o: JsonObject?): DVaultLocal? {
        if (o == null) return null
        return DVaultLocal(
            nodeId = o.long("nodeId") ?: return null,
            vaultId = vaultId(o.str("vaultId")) ?: return null,
            deviceId = vaultId(o.str("deviceId")) ?: return null,
            deviceName = o.str("deviceName")?.trim()?.take(80)?.ifEmpty { null },
            platform = o.str("platform")?.take(16),
            deviceState = o.str("deviceState")?.takeIf { it in setOf("pending", "approved", "revoked") },
            state = o.str("state")?.takeIf { it in LOCAL_STATES } ?: return null,
            since = o.str("since")?.take(40),
            mine = o.bool("mine") == true,
            thisDevice = o.bool("thisDevice"),
            leaseUntil = o.str("leaseUntil")?.take(40),
            purgeAt = o.str("purgeAt")?.take(40),
            undo = o.bool("undo"),
        )
    }

    /** `{ local }` (`GET vaults/<id>/local/<nodeId>`, lease, return) → the placeholder; an answer `local: null` is none. */
    fun vaultLocalAnswer(o: JsonObject): DVaultLocalState? =
        if (o.has("local") && (o.get("local").isJsonNull || o.obj("local") != null)) DVaultLocalState(vaultLocal(o.obj("local"))) else null

    /** `GET vaults/<id>/local` → the placeholders of the vault. */
    fun vaultLocals(o: JsonObject): List<DVaultLocal>? = o.arr("items")?.mapNotNull { vaultLocal(it as? JsonObject) }

    fun vaultLocalItem(o: JsonObject?): DVaultLocalItem? {
        if (o == null) return null
        val dir = o.bool("isDir") ?: return null
        return DVaultLocalItem(
            id = o.long("id") ?: return null,
            parentId = o.long("parentId"),
            isDir = dir,
            nameCipher = nameCipher(o.str("nameCipher")),
            keyVersion = o.int("keyVersion")?.takeIf { it > 0 },
            rev = o.int("rev") ?: 0,
            sha256 = sha256(o.str("sha256")),
            size = o.long("size")?.coerceAtLeast(0) ?: 0,
            mtime = o.str("mtime")?.take(40),
        )
    }

    private fun localItems(a: JsonArray?): List<DVaultLocalItem> = a?.mapNotNull { vaultLocalItem(it as? JsonObject) }.orEmpty()

    /** `POST vaults/<id>/local` → the manifest and the numbers for the confirmation. */
    fun vaultLocalStart(o: JsonObject): DVaultLocalStart? {
        val m = o.obj("manifest") ?: return null
        val items = localItems(m.arr("items") ?: return null)
        val v = o.obj("versions")
        val t = o.obj("trash")
        return DVaultLocalStart(
            local = vaultLocal(o.obj("local")),
            items = items,
            files = m.int("files") ?: items.count { !it.isDir },
            folders = m.int("folders") ?: items.count { it.isDir },
            bytes = m.long("bytes") ?: items.filter { !it.isDir }.sumOf { it.size },
            versions = v?.int("count")?.coerceAtLeast(0) ?: 0,
            versionBytes = v?.long("bytes")?.coerceAtLeast(0) ?: 0,
            trashEntries = t?.int("entries")?.coerceAtLeast(0) ?: 0,
            trashFiles = t?.int("files")?.coerceAtLeast(0) ?: 0,
            trashBytes = t?.long("bytes")?.coerceAtLeast(0) ?: 0,
        )
    }

    /** `POST …/challenge` → the sealed challenge (base64url). */
    fun vaultLocalChallenge(o: JsonObject): String? = o.str("challenge")?.takeIf { it.length in 100..120 && B64URL.matches(it) }

    /** The body of a 409 `conflict { reason: 'changed' }` of a commit; null for another conflict. */
    fun vaultLocalChanged(body: JsonObject?): DVaultLocalChanged? {
        if (body == null || body.str("reason") != "changed") return null
        return DVaultLocalChanged(
            changed = localItems(body.arr("changed")),
            added = localItems(body.arr("added")),
            removed = body.arr("removed")?.mapNotNull { e -> runCatching { e.asLong }.getOrNull() }.orEmpty(),
        )
    }

    // ─── Drive 1.35: "Tresor löschen" (feature `vaultDelete`) ───────

    private val BLOCKING_STATES = setOf(DVaultLocal.STATE_MOVING, DVaultLocal.STATE_LOCAL, DVaultLocal.STATE_RETURNING)
    private val DELETE_WAYS = setOf(DVaultSummary.WAY_DEVICE, DVaultSummary.WAY_RECOVERY, DVaultSummary.WAY_MANAGE, DVaultSummary.WAY_MEMBER)

    /** A folder of "Nur auf diesem Gerät" in the way of the delete; null when it is not readable. */
    fun vaultBlocking(o: JsonObject?): DVaultBlocking? {
        if (o == null) return null
        return DVaultBlocking(
            nodeId = o.long("nodeId") ?: return null,
            parentId = o.long("parentId"),
            nameCipher = nameCipher(o.str("nameCipher")),
            keyVersion = o.int("keyVersion"),
            deviceId = vaultId(o.str("deviceId")),
            deviceName = o.str("deviceName")?.trim()?.take(80)?.ifEmpty { null },
            platform = o.str("platform")?.take(16),
            state = o.str("state")?.takeIf { it in BLOCKING_STATES } ?: DVaultLocal.STATE_LOCAL,
        )
    }

    private fun blockings(a: JsonArray?): List<DVaultBlocking> = a?.mapNotNull { vaultBlocking(it as? JsonObject) }?.take(200).orEmpty()

    /** `GET vaults/<id>/summary` → `{ summary }`. */
    fun vaultSummary(o: JsonObject): DVaultSummary? {
        val s = o.obj("summary") ?: return null
        return DVaultSummary(
            vaultId = vaultId(s.str("vaultId")) ?: return null,
            nodeId = s.long("nodeId") ?: return null,
            areaId = areaId(s.str("areaId")),
            scope = s.str("scope")?.take(20) ?: "mine",
            files = s.int("files")?.coerceAtLeast(0) ?: 0,
            folders = s.int("folders")?.coerceAtLeast(0) ?: 0,
            bytes = s.long("bytes")?.coerceAtLeast(0) ?: 0,
            people = s.int("people")?.coerceAtLeast(0) ?: 0,
            devices = s.int("devices")?.coerceAtLeast(0) ?: 0,
            keyless = s.bool("keyless") == true,
            canDelete = s.bool("canDelete") == true,
            ways = s.arr("ways")?.mapNotNull { e -> runCatching { e.asString }.getOrNull()?.takeIf { it in DELETE_WAYS } }?.toSet().orEmpty(),
            local = blockings(s.arr("local")),
        )
    }

    /** The folders of a `409 local_only { reason: 'vault_delete', folders }`; null for another refusal. */
    fun vaultDeleteBlocked(body: JsonObject?): List<DVaultBlocking>? {
        if (body == null || errorCode(body) != "local_only") return null
        return blockings(body.arr("folders"))
    }

    /** `POST vaults/<id>/challenge` → the sealed challenge (the same shape as the one of "Nur auf diesem Gerät"). */
    fun vaultChallenge(o: JsonObject): String? = vaultLocalChallenge(o)

    /** `{ deleted: true, vaultId, nodeId, files, folders, bytes, via }`; null when the answer does not say it went. */
    fun vaultDeleted(o: JsonObject): DVaultDeleted? {
        if (o.bool("deleted") != true) return null
        return DVaultDeleted(
            vaultId = vaultId(o.str("vaultId")) ?: return null,
            nodeId = o.long("nodeId"),
            files = o.int("files")?.coerceAtLeast(0) ?: 0,
            folders = o.int("folders")?.coerceAtLeast(0) ?: 0,
            bytes = o.long("bytes")?.coerceAtLeast(0) ?: 0,
            via = o.str("via")?.takeIf { it in DELETE_WAYS },
        )
    }

    /**
     * The body of the delete: `confirm: 'DELETE'` (the same word in every language — the app asks for the name or
     * „LÖSCHEN“ itself) and one way: the device's [proof], the recovery key's [recoveryAuth], or neither (a manager of a
     * vault without an approved device).
     */
    fun vaultDeleteBody(deviceId: String? = null, proof: String? = null, recoveryAuth: String? = null) = JsonObject().apply {
        addProperty("confirm", VAULT_DELETE_CONFIRM)
        if (deviceId != null && proof != null) {
            addProperty("deviceId", deviceId)
            addProperty("proof", proof)
        }
        recoveryAuth?.let { addProperty("recoveryAuth", it) }
    }

    const val VAULT_DELETE_CONFIRM = "DELETE"

    /** `reason` of a 409 `conflict` (`changed`, `state`, `purged`, `not_empty`, `count`, `purge_pending`). */
    fun conflictReason(body: JsonObject?): String? = body?.str("reason")?.take(40)

    fun deviceIdBody(deviceId: String) = JsonObject().apply { addProperty("deviceId", deviceId) }

    fun vaultLocalStartBody(nodeId: Long, deviceId: String) = deviceIdBody(deviceId).apply { addProperty("nodeId", nodeId) }

    /** The commit: [proof] and every live node below — folders `{ id }`, files `{ id, rev, sha256 }`. */
    fun vaultLocalCommitBody(deviceId: String, proof: String, manifest: List<DVaultLocalItem>) = deviceIdBody(deviceId).apply {
        addProperty("proof", proof)
        add("manifest", JsonArray().apply {
            manifest.forEach { i ->
                add(JsonObject().apply {
                    addProperty("id", i.id)
                    if (!i.isDir) {
                        addProperty("rev", i.rev)
                        if (i.sha256 != null) addProperty("sha256", i.sha256) else add("sha256", JsonNull.INSTANCE)
                    }
                })
            }
        })
    }

    fun vaultLocalReturnBody(deviceId: String, proof: String, count: Int) = deviceIdBody(deviceId).apply {
        addProperty("proof", proof)
        addProperty("count", count)
    }

    /** `forget`: from the device with the copy with its [proof]; from another device of mine without one. */
    fun vaultLocalForgetBody(deviceId: String, proof: String?) = deviceIdBody(deviceId).apply { proof?.let { addProperty("proof", it) } }

    fun vaultRecovery(o: JsonObject): DVaultRecovery = DVaultRecovery(pub(o.str("recoveryPub")), o.int("keyVersion")?.takeIf { it > 0 }, wraps(o))

    fun deviceBody(publicKey: String, name: String?, platform: String) = JsonObject().apply {
        addProperty("publicKey", publicKey)
        name?.trim()?.take(80)?.ifEmpty { null }?.let { addProperty("name", it) }
        addProperty("platform", platform)
    }

    fun vaultBody(
        id: String,
        parentId: Long,
        nameCipher: String,
        recoveryPub: String,
        recoveryAuth: String,
        recoveryWrap: String,
        device: JsonObject,
        wrap: String,
    ) = JsonObject().apply {
        addProperty("id", id)
        addProperty("parentId", parentId)
        addProperty("nameCipher", nameCipher)
        addProperty("recoveryPub", recoveryPub)
        addProperty("recoveryAuth", recoveryAuth)
        addProperty("recoveryWrap", recoveryWrap)
        add("device", device)
        addProperty("wrap", wrap)
    }

    /** `POST vaults/<id>/devices/<did>/approve`: the keys wrapped for that device; [recoveryAuth] for `via: recovery`. */
    fun approveBody(wraps: List<DVaultWrap>, recoveryAuth: String? = null) = JsonObject().apply {
        add("wraps", JsonArray().apply {
            wraps.forEach { w -> add(JsonObject().apply { addProperty("keyVersion", w.keyVersion); addProperty("wrap", w.wrap) }) }
        })
        if (recoveryAuth != null) {
            addProperty("via", "recovery")
            addProperty("recoveryAuth", recoveryAuth)
        }
    }

    /** A folder in a vault: `{ parentId, encrypted, nameCipher, keyVersion }`. */
    fun vaultFolderBody(parentId: Long, nameCipher: String, keyVersion: Int) = JsonObject().apply {
        addProperty("parentId", parentId)
        addProperty("encrypted", true)
        addProperty("nameCipher", nameCipher)
        addProperty("keyVersion", keyVersion)
    }

    /** A file of a vault: its ciphertext [mediaId]; [opaqueName] makes a new version of that file. */
    fun vaultCommitBody(mediaId: String, parentId: Long, nameCipher: String?, keyVersion: Int, mtimeMs: Long?, opaqueName: String?) = JsonObject().apply {
        addProperty("mediaId", mediaId)
        addProperty("parentId", parentId)
        addProperty("encrypted", true)
        if (nameCipher != null) addProperty("nameCipher", nameCipher)
        addProperty("keyVersion", keyVersion)
        if (mtimeMs != null && mtimeMs > 0) addProperty("mtime", mtimeMs)
        if (opaqueName != null) {
            addProperty("name", opaqueName)
            addProperty("onConflict", "version")
        }
    }

    fun nameCipherPatchBody(nameCipher: String) = JsonObject().apply { addProperty("nameCipher", nameCipher) }

    /** A new recovery key: its public key, its proof and the wraps of every key version (`recovery` of a rotation, `PUT …/recovery`). */
    data class RecoveryPart(val pub: String, val auth: String, val wraps: List<DVaultWrap>)

    private fun wrapsArray(wraps: List<DVaultWrap>) = JsonArray().apply {
        wraps.sortedBy { it.keyVersion }.forEach { w -> add(JsonObject().apply { addProperty("keyVersion", w.keyVersion); addProperty("wrap", w.wrap) }) }
    }

    /**
     * `POST vaults/<id>/rotate`: the new [keyVersion], its wraps for exactly every approved device (`deviceId` → wrap),
     * and either the wrap for the recovery key there is ([recoveryWrap]) or a new recovery key ([recovery]).
     */
    fun rotateBody(keyVersion: Int, wraps: List<Pair<String, String>>, recoveryWrap: String?, recovery: RecoveryPart?) = JsonObject().apply {
        addProperty("keyVersion", keyVersion)
        add("wraps", JsonArray().apply {
            wraps.forEach { (device, wrap) -> add(JsonObject().apply { addProperty("deviceId", device); addProperty("wrap", wrap) }) }
        })
        if (recovery != null) {
            add("recovery", JsonObject().apply {
                addProperty("pub", recovery.pub)
                addProperty("auth", recovery.auth)
                add("wraps", wrapsArray(recovery.wraps))
            })
        } else if (recoveryWrap != null) {
            addProperty("recoveryWrap", recoveryWrap)
        }
    }

    /** `PUT vaults/<id>/recovery { pub, auth, wraps }`. */
    fun recoveryBody(recovery: RecoveryPart) = JsonObject().apply {
        addProperty("pub", recovery.pub)
        addProperty("auth", recovery.auth)
        add("wraps", wrapsArray(recovery.wraps))
    }

    /** A rotation refused with `409 { devices }`: the devices the server wants a wrap for (else null). */
    fun rotateDevices(body: JsonObject?): List<String>? =
        body?.arr("devices")?.mapNotNull { e -> runCatching { e.asString }.getOrNull()?.let(::vaultId) }

    /** A rotation refused with `409 { reason: 'recovery_required' }`: a new recovery key is needed. */
    fun recoveryRequired(body: JsonObject?): Boolean = body?.str("reason") == "recovery_required"

    /** `PATCH areas/<id> { docAi }`. */
    fun docAiBody(on: Boolean) = JsonObject().apply { addProperty("docAi", on) }

    /** `PATCH areas/<id>` → `{ area: { id, docAi } }`: the area's setting now. */
    fun areaDocAi(o: JsonObject): Boolean? = o.obj("area")?.bool("docAi")

    fun vaultEvent(data: JsonElement?): DVaultEvent? {
        val o = data?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return DVaultEvent(vaultId(o.str("vault")) ?: return null, o.str("event")?.take(20) ?: return null, vaultId(o.str("device")), o.int("keyVersion"))
    }

    /** `409 { reason: 'stale_key', keyVersion }`: the vault has a newer key. */
    fun staleKey(body: JsonObject?): Boolean = body?.str("reason") == "stale_key"

    /** The vault's key version of a `stale_key` refusal. */
    fun staleKeyVersion(body: JsonObject?): Int? = body?.int("keyVersion")?.takeIf { it > 0 }

    /** The `reason` of a refusal (`no_text`, `media_disabled`, `stale_key`, …). */
    fun reason(body: JsonObject?): String? = body?.str("reason")?.take(40)

    // ─── Drive 1.12: several items at once ──────────────────────────

    private val OP_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
    val OP_KINDS = setOf("move", "copy", "trash", "restore", "purge")
    private val OP_STATES = setOf("running", "done", "failed", "cancelled")
    /** At most this many ids in one job (the server expands folders and has its own limit). */
    const val OP_IDS_MAX = 10_000

    fun opId(v: String?): String? = v?.takeIf { OP_ID.matches(it) }

    private fun blocked(e: JsonElement?): DOpBlocked? {
        val o = e as? JsonObject ?: return null
        return DOpBlocked(o.long("id") ?: return null, o.str("reason")?.take(40) ?: "failed", o.str("name")?.take(255))
    }

    private fun ids(a: JsonArray?, max: Int): List<Long>? = a?.mapNotNull { e ->
        e.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }?.takeIf { it > 0 }
    }?.take(max)

    /**
     * `POST ops/check` → `{ items, files, folders, bytes, conflicts, conflictsMore, merges, blocked, quota, tooMany }`.
     */
    fun opCheck(o: JsonObject): DOpCheck? {
        val c = o.obj("check") ?: o
        if (!c.has("files") && !c.has("conflicts") && !c.has("blocked") && !c.has("items")) return null
        val quota = c.obj("quota")
        return DOpCheck(
            files = c.int("files")?.coerceAtLeast(0) ?: 0,
            folders = c.int("folders")?.coerceAtLeast(0) ?: 0,
            bytes = c.long("bytes")?.coerceAtLeast(0) ?: 0L,
            conflicts = c.arr("conflicts")?.mapNotNull { e ->
                val x = e as? JsonObject ?: return@mapNotNull null
                val existing = x.obj("existing")
                DOpConflict(
                    id = x.long("id") ?: return@mapNotNull null,
                    name = x.str("name")?.take(255) ?: return@mapNotNull null,
                    existingId = existing?.long("id"),
                    existingSize = existing?.long("size")?.coerceAtLeast(0),
                    existingMtime = existing?.str("mtime")?.take(40),
                    same = x.bool("same") ?: false,
                    path = x.str("path")?.take(2000)?.ifEmpty { null },
                    isDir = x.bool("isDir") ?: false,
                    size = x.long("size")?.coerceAtLeast(0),
                    mtime = x.str("mtime")?.take(40),
                    existingIsDir = existing?.bool("isDir") ?: false,
                )
            }?.take(OP_IDS_MAX).orEmpty(),
            blocked = c.arr("blocked")?.mapNotNull(::blocked)?.take(OP_IDS_MAX).orEmpty(),
            items = ids(c.arr("items"), OP_IDS_MAX),
            conflictsMore = c.int("conflictsMore")?.coerceAtLeast(0) ?: 0,
            merges = c.int("merges")?.coerceAtLeast(0) ?: 0,
            quotaNeeded = quota?.long("needed")?.coerceAtLeast(0),
            quotaFree = quota?.long("free")?.coerceAtLeast(0),
            tooMany = c.bool("tooMany") ?: false,
        )
    }

    /** A job (`{ id, kind, state, items, total, done, bytes…, label, target…, transfer…, results, undoUntil, error }`). */
    fun op(o: JsonObject?): DOp? {
        if (o == null) return null
        val r = o.obj("results")
        val failed = r?.arr("failed")?.mapNotNull(::blocked)?.take(1000).orEmpty()
        return DOp(
            id = opId(o.idString("id")) ?: return null,
            kind = o.str("kind")?.takeIf { it in OP_KINDS || it == "undo" } ?: return null,
            state = o.str("state")?.takeIf { it in OP_STATES } ?: return null,
            total = o.int("total")?.coerceAtLeast(0) ?: 0,
            done = o.int("done")?.coerceAtLeast(0) ?: 0,
            bytesTotal = o.long("bytesTotal")?.coerceAtLeast(0) ?: 0L,
            bytesDone = o.long("bytesDone")?.coerceAtLeast(0) ?: 0L,
            targetId = (o.long("targetId") ?: o.long("target"))?.takeIf { it > 0 },
            targetPath = o.str("targetPath")?.take(2000),
            results = r?.let {
                DOpResults(
                    done = it.int("done")?.coerceAtLeast(0) ?: 0,
                    skipped = it.int("skipped")?.coerceAtLeast(0) ?: 0,
                    failed = failed,
                    failedCount = it.int("failedCount")?.coerceAtLeast(failed.size) ?: failed.size,
                    resultIds = ids(it.arr("resultIds"), 500).orEmpty(),
                )
            },
            undoUntil = o.str("undoUntil")?.take(40),
            items = o.int("items")?.coerceAtLeast(0) ?: 0,
            label = o.str("label")?.take(255),
            targetName = o.str("targetName")?.take(255),
            transfer = o.str("transfer")?.takeIf { it == "client" || it == "server" },
            transfersLeft = o.int("transfersLeft")?.coerceAtLeast(0) ?: 0,
            error = o.str("error")?.take(40),
            files = o.arr("files")?.mapNotNull { opFile(it as? JsonObject) }?.take(OP_FILES_MAX),
            filesMore = o.int("filesMore")?.coerceAtLeast(0) ?: 0,
        )
    }

    private val OP_FILE_STATES = setOf("waiting", "running", "done", "skipped", "failed")
    const val OP_FILES_MAX = 1000

    /** An item of a job (`{ seq, nodeId, name, size, isDir, state, reason?, bytesDone?, encrypted? }`, Drive 1.12.1). */
    private fun opFile(o: JsonObject?): DOpFile? {
        if (o == null) return null
        val size = o.long("size")?.coerceAtLeast(0) ?: 0L
        return DOpFile(
            seq = o.int("seq")?.takeIf { it > 0 } ?: return null,
            nodeId = o.long("nodeId")?.takeIf { it > 0 },
            name = o.str("name")?.take(255)?.ifEmpty { null },
            size = size,
            isDir = o.bool("isDir") ?: false,
            state = o.str("state")?.takeIf { it in OP_FILE_STATES } ?: return null,
            reason = o.str("reason")?.take(40),
            bytesDone = o.long("bytesDone")?.coerceIn(0, size.coerceAtLeast(0)),
            encrypted = o.bool("encrypted") ?: false,
        )
    }

    /** `POST ops`, `GET ops/<id>`, `DELETE ops/<id>`, `POST ops/<id>/undo` → `{ op }`. */
    fun opAnswer(o: JsonObject): DOp? = op(o.obj("op"))

    /** `GET ops?state=running` → `{ ops: [...] }`. */
    fun ops(o: JsonObject): List<DOp>? = o.arr("ops")?.mapNotNull { op(it as? JsonObject) }?.take(50)

    /** Live event `op`: the job as it is now (`{ op }` or the job itself). */
    fun opEvent(data: JsonElement?): DOp? {
        val o = data?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return op(o.obj("op") ?: o)
    }

    private fun idsArray(ids: List<Long>) = JsonArray().apply { ids.distinct().take(OP_IDS_MAX).forEach { add(it) } }

    /** `POST ops/check { op, ids, target? }`. */
    fun opCheckBody(kind: String, ids: List<Long>, target: Long?) = JsonObject().apply {
        addProperty("op", kind)
        add("ids", idsArray(ids))
        if (target != null) addProperty("target", target)
    }

    /** `POST ops { op, ids, target?, onConflict? }` ([onConflict] `version` | `rename` | `skip`). */
    fun opBody(kind: String, ids: List<Long>, target: Long?, onConflict: String?) = JsonObject().apply {
        addProperty("op", kind)
        add("ids", idsArray(ids))
        if (target != null) addProperty("target", target)
        if (onConflict != null && onConflict in setOf("version", "rename", "skip")) addProperty("onConflict", onConflict)
    }

    /** `POST zip { ids }`. */
    fun zipBody(ids: List<Long>) = JsonObject().apply { add("ids", idsArray(ids)) }

    /** `POST zip` → `{ url | path | mediaId, name, expiresAt }` (null without any of the three). */
    fun zip(o: JsonObject): DZip? {
        val z = o.obj("zip") ?: o
        val url = webUrl(z.str("url"))
        val path = z.str("path")?.takeIf { it.startsWith("/") && it.length <= 2000 && it.none(Char::isWhitespace) && !it.contains("..") }
            ?: z.str("url")?.takeIf { url == null && it.startsWith("/") && it.length <= 2000 && it.none(Char::isWhitespace) && !it.contains("..") }
        val media = mediaId(z.str("mediaId"))
        if (url == null && path == null && media == null) return null
        val name = DriveLogic.safeName(z.str("name"))?.let { if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip" } ?: "Drive.zip"
        val blocked = (z.arr("skipped") ?: o.arr("skipped"))?.count { (it as? JsonObject)?.str("reason") == "blocked" } ?: 0
        return DZip(url, path, media, name, z.str("expiresAt")?.take(40), blocked)
    }

    /** How a ZIP is fetched: [url] in full, [auth] with the app's credentials (only for the server's own relative address). */
    data class ZipFetch(val url: String, val auth: Boolean)

    /**
     * Where to fetch a ZIP from: a relative address goes to the configured server [base] (below its path, if it has
     * one) with the app's credentials; an absolute one — GateControl's public bearer address, often another host than
     * the configured one — only over https (http only on the server's own host), and then without any credentials.
     * Null for anything else.
     */
    fun zipFetch(base: String, url: String): ZipFetch? {
        val b = base.trim().toHttpUrlOrNull() ?: return null
        val u = url.trim()
        if (u.isEmpty() || u.any(Char::isWhitespace) || u.length > 4000) return null
        if (u.startsWith("/") && !u.startsWith("//")) {
            if (u.split('?').first().split('/').any { it == ".." }) return null
            val full = b.toString().trimEnd('/') + u
            return full.toHttpUrlOrNull()?.let { ZipFetch(it.toString(), auth = true) }
        }
        val a = u.toHttpUrlOrNull() ?: return null
        if (!u.startsWith("https://", ignoreCase = true) && !u.startsWith("http://", ignoreCase = true)) return null
        if (!a.isHttps && !a.host.equals(b.host, ignoreCase = true)) return null
        return ZipFetch(a.toString(), auth = false)
    }

    /** One link for several files (Drive 1.12 `multiLink`): `POST links { nodeIds, mode, expires, pin? }`. */
    fun multiLinkBody(ids: List<Long>, mode: String, expires: String, pin: String?) = JsonObject().apply {
        add("nodeIds", idsArray(ids))
        addProperty("mode", mode)
        addProperty("expires", expires)
        if (!pin.isNullOrBlank()) addProperty("pin", pin)
    }

    // ─── helpers ────────────────────────────────────────────────────

    // ─── Drive 1.14: AI in Drive ────────────────────────────────────

    /** How long a photo search may be. */
    const val PHOTO_Q_MAX = 100
    val SCAN_KINDS = setOf("printed", "handwriting", "table", "whiteboard", "other")
    val SCAN_TARGETS = setOf("pdf", "docx", "xlsx")
    /** At most this many labels of a photo, each at most [LABEL_MAX] characters (`PUT nodes/<id>/labels`). */
    const val LABELS_MAX = 20
    const val LABEL_MAX = 40
    private const val TERMS_MAX = 20

    /**
     * Words of an answer: `terms` (or `chips`, `labels`) as strings or `{ term | label | name | text }`, trimmed, without
     * repeats, at most [TERMS_MAX].
     */
    fun terms(o: JsonObject): List<String> {
        val a = o.arr("terms") ?: o.arr("chips") ?: o.arr("labels") ?: return emptyList()
        return a.mapNotNull { e ->
            when {
                e.isJsonPrimitive -> runCatching { e.asString }.getOrNull()
                e.isJsonObject -> e.asJsonObject.let { it.str("term") ?: it.str("label") ?: it.str("name") ?: it.str("text") }
                else -> null
            }?.trim()?.take(60)?.ifEmpty { null }
        }.distinctBy { it.lowercase() }.take(TERMS_MAX)
    }

    fun askBody(q: String, area: String?) = JsonObject().apply {
        addProperty("q", q.trim().take(ASK_MAX))
        if (area != null) addProperty("area", area)
    }

    /** How long a question may be (3 … 300 characters). */
    const val ASK_MIN = 3
    const val ASK_MAX = 300

    /** `POST ask` → `{ status, answer, sources, terms }`. */
    fun answer(o: JsonObject): DAnswer? {
        val status = o.str("status")?.takeIf { it == DAnswer.STATUS_ANSWERED || it == DAnswer.STATUS_NOT_FOUND } ?: return null
        val sources = o.arr("sources")?.mapNotNull { e ->
            val s = e as? JsonObject ?: return@mapNotNull null
            DSource(
                nodeId = s.long("nodeId")?.takeIf { it > 0 } ?: return@mapNotNull null,
                name = s.str("name")?.trim()?.take(255)?.ifEmpty { null } ?: return@mapNotNull null,
                path = s.str("path")?.trim()?.take(2000)?.ifEmpty { null },
                page = s.int("page")?.takeIf { it > 0 },
                quote = s.str("quote")?.trim()?.take(600)?.ifEmpty { null },
            )
        }.orEmpty().distinctBy { it.nodeId to it.page }.take(8)
        return DAnswer(
            status,
            o.str("answer")?.trim()?.take(4000)?.ifEmpty { null },
            sources,
            terms(o),
            areas = o.arr("areas")?.mapNotNull { e -> runCatching { e.asString }.getOrNull()?.trim()?.take(200)?.ifEmpty { null } }?.take(20).orEmpty(),
            deadline = deadline(o.obj("deadline")),
        )
    }

    fun classifyBody(mediaIds: List<String>, text: String?) = JsonObject().apply {
        add("mediaIds", JsonArray().apply { mediaIds.forEach { add(it) } })
        if (!text.isNullOrBlank()) addProperty("text", text.take(TEXT_MAX))
    }

    /** `POST scans/classify` → `{ kind, confidence, summary }` (an unknown kind is `other`). */
    fun scanKind(o: JsonObject): DScanKind? {
        val kind = o.str("kind") ?: return null
        return DScanKind(
            kind = kind.takeIf { it in SCAN_KINDS } ?: "other",
            confidence = o.prim("confidence")?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0),
            summary = o.str("summary")?.trim()?.take(200)?.ifEmpty { null },
        )
    }

    /** At most this many pages go to `scans/classify` and `scans/convert`. */
    const val SCAN_MEDIA_MAX = 8
    /** The pictures of `scans/convert` (`images`) together at most this many bytes (else `413 too_large`). */
    const val SCAN_IMAGES_MAX = 600 * 1024

    fun convertBody(mediaIds: List<String>, target: String, kind: String, folderId: Long?, name: String?, text: String?, images: List<String>) = JsonObject().apply {
        add("mediaIds", JsonArray().apply { mediaIds.forEach { add(it) } })
        addProperty("target", target)
        addProperty("kind", kind)
        if (folderId != null) addProperty("folderId", folderId)
        if (!name.isNullOrBlank()) addProperty("name", name.take(255))
        if (!text.isNullOrBlank()) addProperty("text", text.take(TEXT_MAX))
        if (images.isNotEmpty()) add("images", JsonArray().apply { images.forEach { add(it) } })
    }

    /** `POST scans/convert` → `{ kind, target, title, name, folderId, text, file { name, mime, data } | null, … }`. */
    fun conversion(o: JsonObject): DConversion? {
        val target = o.str("target")?.takeIf { it in SCAN_TARGETS } ?: return null
        val f = o.obj("file")
        val file = f?.let {
            val data = it.str("data")?.let { d -> runCatching { java.util.Base64.getMimeDecoder().decode(d.substringAfter("base64,")) }.getOrNull() }
            val name = it.str("name")?.trim()?.take(255)?.ifEmpty { null }
            if (data == null || data.isEmpty() || name == null) null else DConvertedFile(name, it.str("mime")?.take(200) ?: "application/octet-stream", data)
        }
        // a file announced but unreadable is no answer
        if (f != null && file == null) return null
        return DConversion(
            kind = o.str("kind")?.takeIf { it in SCAN_KINDS } ?: "other",
            target = target,
            title = o.str("title")?.trim()?.take(200)?.ifEmpty { null },
            name = o.str("name")?.trim()?.take(255)?.ifEmpty { null },
            folderId = o.long("folderId"),
            text = o.str("text")?.take(TEXT_MAX)?.ifBlank { null },
            file = file,
        )
    }

    fun saveScanBody(mediaId: String, folderId: Long, name: String, text: String?) = JsonObject().apply {
        addProperty("mediaId", mediaId)
        addProperty("folderId", folderId)
        addProperty("name", name.take(255))
        if (!text.isNullOrBlank()) addProperty("text", text.take(TEXT_MAX))
    }

    /** `POST scans/save` → `{ node, original }`. */
    fun saved(o: JsonObject): DSaved? {
        val node = node(o.obj("node")) ?: return null
        return DSaved(node, node(o.obj("original")))
    }

    fun deadlinesToCalendarBody(on: Boolean) = JsonObject().apply { addProperty("deadlinesToCalendar", on) }

    /** `PATCH areas/<id>` → `{ area { deadlinesToCalendar } }`. */
    fun areaDeadlinesToCalendar(o: JsonObject): Boolean? = o.obj("area")?.bool("deadlinesToCalendar")

    // ─── Drive 1.17: deadlines into a mail calendar (feature `deadlineMailCalendar`) ──

    /** `{ kind: 'family' }` | `{ kind: 'mail', calendarId, label }`; anything else (and `null`) is no target. */
    fun deadlineTarget(o: JsonObject?): DDeadlineTarget? {
        if (o == null) return null
        val label = o.str("label")?.trim()?.take(200)?.ifEmpty { null }
        return when (o.str("kind")) {
            DDeadlineTarget.KIND_FAMILY -> DDeadlineTarget(DDeadlineTarget.KIND_FAMILY, label = label)
            DDeadlineTarget.KIND_MAIL -> o.idString("calendarId")?.take(200)?.ifEmpty { null }?.let { DDeadlineTarget(DDeadlineTarget.KIND_MAIL, it, label) }
                // the entry of a deadline names only kind and label
                ?: DDeadlineTarget(DDeadlineTarget.KIND_MAIL, label = label)
            else -> null
        }
    }

    /** A target as the server takes it (`null`: off); a mail target needs its calendar. */
    fun deadlineTargetJson(t: DDeadlineTarget?): JsonElement = when {
        t == null -> JsonNull.INSTANCE
        t.mail -> JsonObject().apply {
            addProperty("kind", DDeadlineTarget.KIND_MAIL)
            addProperty("calendarId", t.calendarId)
            t.label?.let { addProperty("label", it.take(200)) }
        }
        else -> JsonObject().apply { addProperty("kind", DDeadlineTarget.KIND_FAMILY) }
    }

    /** `GET deadlines/calendars` → `{ family, mail: [{ id, name, account: { id, label, kind }, color }] }`. */
    fun deadlineCalendars(o: JsonObject): DDeadlineCalendars? {
        val family = o.bool("family") ?: false
        val mail = o.arr("mail")?.mapNotNull { e ->
            val c = e as? JsonObject ?: return@mapNotNull null
            val id = c.idString("id")?.trim()?.take(200)?.ifEmpty { null } ?: return@mapNotNull null
            val a = c.obj("account")
            val accountId = a?.idString("id")?.take(200) ?: ""
            DMailCalendar(
                id = id,
                name = c.str("name")?.trim()?.take(200)?.ifEmpty { null } ?: id,
                account = DMailAccount(accountId, a?.str("label")?.trim()?.take(200).orEmpty(), a?.str("kind")?.take(40)),
                color = c.str("color")?.takeIf { COLOR.matches(it) },
            )
        }?.distinctBy { it.id }?.take(200).orEmpty()
        return DDeadlineCalendars(family, mail)
    }

    /** `GET|PUT deadlines/targets` → `{ targets: [{ areaId, label, target }] }`. */
    fun deadlineTargets(o: JsonObject): List<DDeadlineTargetRow>? = o.arr("targets")?.mapNotNull { e ->
        val r = e as? JsonObject ?: return@mapNotNull null
        val area = areaId(r.str("areaId")) ?: return@mapNotNull null
        DDeadlineTargetRow(area, r.str("label")?.take(200) ?: area, deadlineTarget(r.obj("target")))
    }?.distinctBy { it.areaId }

    /** `PUT deadlines/targets { targets: [{ areaId, target }] }`: my target of area [areaId]. */
    fun deadlineTargetsBody(areaId: String, target: DDeadlineTarget?) = JsonObject().apply {
        add(
            "targets",
            JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("areaId", areaId)
                        add("target", deadlineTargetJson(target))
                    },
                )
            },
        )
    }

    /** `POST deadlines/<id>/calendar { target? }`: without a target (or the family's) as before into the family calendar. */
    fun deadlineCalendarBody(target: DDeadlineTarget?) = JsonObject().apply {
        if (target?.mail == true) add("target", deadlineTargetJson(target))
    }

    private val COLOR = Regex("^#[0-9a-fA-F]{6}$")

    /** `PUT nodes/<id>/labels { labels, source: 'device' }`: at most [LABELS_MAX] labels of at most [LABEL_MAX] characters. */
    fun labelsBody(labels: List<String>) = JsonObject().apply {
        add(
            "labels",
            JsonArray().apply {
                labels.map { it.trim().take(LABEL_MAX) }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(LABELS_MAX).forEach { add(it) }
            },
        )
        addProperty("source", "device")
    }

    private fun JsonObject.prim(key: String): JsonElement? = get(key)?.takeIf { it.isJsonPrimitive }
    fun JsonObject.str(key: String): String? = prim(key)?.let { runCatching { it.asString }.getOrNull() }
    fun JsonObject.long(key: String): Long? = prim(key)?.let { runCatching { it.asNumber.toLong() }.getOrNull() }
    fun JsonObject.int(key: String): Int? = prim(key)?.let { runCatching { it.asNumber.toInt() }.getOrNull() }
    fun JsonObject.bool(key: String): Boolean? = prim(key)?.let { runCatching { it.asBoolean }.getOrNull() }
    fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    fun JsonObject.arr(key: String): JsonArray? = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
}
