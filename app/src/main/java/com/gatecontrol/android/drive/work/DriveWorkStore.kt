package com.gatecontrol.android.drive.work

import android.content.Context
import androidx.core.content.edit
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.drive.DNode
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Settings of "Arbeitsfotos getrennt sichern". [workFolder] … [inMemories] are the person's (Drive 1.13 keeps them on
 * the server for every device; without it only here); the rest is this phone's.
 */
data class WorkSettings(
    /** "Arbeitsfotos nach"; null: not chosen — every photo goes to Kamera-Uploads as before. */
    val workFolder: Long? = null,
    /** The folder's path as shown ("Meine Dateien › Arbeit"). */
    val folderLabel: String? = null,
    val subfolders: Boolean = true,
    val inMemories: Boolean = false,
    /** "Selbst einsortieren, wenn sicher". */
    val autoSort: Boolean = true,
    /** "Bei neuen WLANs fragen". */
    val askNewWifi: Boolean = true,
    /** "Arbeitsfotos nach der Sicherung vom Handy entfernen". */
    val removeAfter: Boolean = false,
    val zones: WifiZones = WifiZones(),
) {
    /** Photos are sorted at all: a work folder is chosen. */
    val active: Boolean get() = workFolder != null
}

/**
 * Everything of the work photos that stays on this phone: the settings ([WorkSettings]), the WLAN timeline, what the
 * AI learned and the places (all in `noBackupFilesDir`, never in a backup), the review marks of a Drive without 1.13, the work photos
 * waiting to be removed from the phone.
 */
@Singleton
class DriveWorkStore @Inject constructor(@ApplicationContext private val context: Context) : KeepsSignInData {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val dir: File get() = context.noBackupFilesDir
    private val lock = Any()

    /** This process' session of the WLAN timeline ([WifiSeen.session]). */
    val session: String = UUID.randomUUID().toString().take(12)

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<WorkSettings> = _settings.asStateFlow()

    private val _examples = MutableStateFlow<List<WorkExample>>(emptyList())
    private var examplesRead = false

    private val _learned = MutableStateFlow(DriveWorkLogic.Learned())
    /** What the AI learned so far (read at app start, [examples]). */
    val learned: StateFlow<DriveWorkLogic.Learned> = _learned.asStateFlow()

    private val _localReview = MutableStateFlow(readLocalReview())
    /** Without Drive 1.13: the photos marked "zu prüfen" on this phone (node id → hint). */
    val localReview: StateFlow<Map<Long, Int?>> = _localReview.asStateFlow()

    private val _ask = MutableStateFlow(prefs.getString(KEY_ASK, null))
    /** A new WLAN to ask about ("Wo bist du gerade?"); null: none. */
    val ask: StateFlow<String?> = _ask.asStateFlow()

    private val _removals = MutableStateFlow(readRemovals())
    /** Work photos backed up that may go from the phone (media store ids; the person confirms). */
    val removals: StateFlow<List<Long>> = _removals.asStateFlow()

    private val _suggested = MutableStateFlow(prefs.getInt(KEY_SUGGESTED, 0))
    /** How many photos "Aufräumen" suggested the last time it looked (for the hint in the Photos tab). */
    val suggested: StateFlow<Int> = _suggested.asStateFlow()

    /** Another sign-in: the work folder, where this person was and what was learned from their photos go. */
    override suspend fun changed() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            prefs.edit { clear() }
            dir.listFiles { f -> f.name.removeSuffix(".tmp") in FILES }?.forEach { it.delete() }
            examplesRead = false
            _settings.value = readSettings()
            _examples.value = emptyList()
            _learned.value = DriveWorkLogic.Learned()
            _localReview.value = emptyMap()
            _ask.value = null
            _removals.value = emptyList()
            _suggested.value = 0
            _oldPrivate.value = 0
            _places.value = emptyList()
            timeline = null
            book = null
            decisions = null
            featuresRead = false
            features.clear()
        }
    }

    override suspend fun dropFormer(owner: String) = Unit

    // ─── settings ───────────────────────────────────────────────────

    private fun readSettings() = WorkSettings(
        workFolder = prefs.getLong(KEY_FOLDER, 0L).takeIf { it > 0 },
        folderLabel = prefs.getString(KEY_FOLDER_LABEL, null),
        subfolders = prefs.getBoolean(KEY_SUBFOLDERS, true),
        inMemories = prefs.getBoolean(KEY_IN_MEMORIES, false),
        autoSort = prefs.getBoolean(KEY_AUTO, true),
        askNewWifi = prefs.getBoolean(KEY_ASK_NEW, true),
        removeAfter = prefs.getBoolean(KEY_REMOVE, false),
        zones = WifiZones(
            work = prefs.getStringSet(KEY_ZONE_WORK, emptySet()).orEmpty().toSet(),
            home = prefs.getStringSet(KEY_ZONE_HOME, emptySet()).orEmpty().toSet(),
            neither = prefs.getStringSet(KEY_ZONE_NEITHER, emptySet()).orEmpty().toSet(),
        ),
    )

    fun update(f: (WorkSettings) -> WorkSettings) = synchronized(lock) {
        val next = f(_settings.value)
        prefs.edit {
            // the moment it was set up: photos taken before are "old" (no WLAN timeline tells where)
            if (next.active && !_settings.value.active && !prefs.contains(KEY_SINCE)) putLong(KEY_SINCE, System.currentTimeMillis())
            if (next.workFolder != null) putLong(KEY_FOLDER, next.workFolder) else remove(KEY_FOLDER)
            if (next.folderLabel != null) putString(KEY_FOLDER_LABEL, next.folderLabel) else remove(KEY_FOLDER_LABEL)
            putBoolean(KEY_SUBFOLDERS, next.subfolders)
            putBoolean(KEY_IN_MEMORIES, next.inMemories)
            putBoolean(KEY_AUTO, next.autoSort)
            putBoolean(KEY_ASK_NEW, next.askNewWifi)
            putBoolean(KEY_REMOVE, next.removeAfter)
            putStringSet(KEY_ZONE_WORK, next.zones.work)
            putStringSet(KEY_ZONE_HOME, next.zones.home)
            putStringSet(KEY_ZONE_NEITHER, next.zones.neither)
        }
        _settings.value = next
    }

    fun setZone(ssid: String, zone: WifiZone?) {
        update { it.copy(zones = it.zones.with(ssid, zone)) }
        if (_ask.value == ssid) setAsk(null)
    }

    fun setAsk(ssid: String?) {
        prefs.edit { if (ssid != null) putString(KEY_ASK, ssid) else remove(KEY_ASK) }
        _ask.value = ssid
    }

    // ─── the WLAN timeline ──────────────────────────────────────────

    private var timeline: List<WifiSeen>? = null

    fun timeline(): List<WifiSeen> = synchronized(lock) {
        timeline ?: DriveWifiTimeline.decode(read(FILE_WIFI)).also { timeline = it }
    }

    /** A look at the WLAN now ([ssid] null: none, or its name unknown). */
    fun seen(ssid: String?, at: Long = System.currentTimeMillis()) = synchronized(lock) {
        val before = timeline()
        val next = DriveWifiTimeline.add(before, WifiSeen(at, ssid, session))
        if (next !== before) {
            timeline = next
            write(FILE_WIFI, DriveWifiTimeline.encode(next))
        }
    }

    /** The WLAN at [t] (ms). */
    fun wifiAt(t: Long): String? = DriveWifiTimeline.wifiAt(timeline(), t, session)

    /**
     * Since when the work photos are set up on this phone (ms; [DriveWorkLogic.isOld]). Set up before this was kept:
     * the start of the WLAN timeline (else now), kept from then on.
     */
    fun since(): Long = synchronized(lock) {
        if (prefs.contains(KEY_SINCE)) return@synchronized prefs.getLong(KEY_SINCE, 0L)
        val t = timeline().firstOrNull()?.at ?: System.currentTimeMillis()
        prefs.edit { putLong(KEY_SINCE, t) }
        t
    }

    private val _oldPrivate = MutableStateFlow(prefs.getInt(KEY_OLD_PRIVATE, 0))
    /** Old photos backed up private without the mark (nothing could tell where they were taken), for the hint. */
    val oldPrivate: StateFlow<Int> = _oldPrivate.asStateFlow()

    fun addOldPrivate() = _oldPrivate.update { (it + 1).also { n -> prefs.edit { putInt(KEY_OLD_PRIVATE, n) } } }

    fun clearOldPrivate() {
        prefs.edit { remove(KEY_OLD_PRIVATE) }
        _oldPrivate.value = 0
    }

    // ─── the places ─────────────────────────────────────────────────

    private var book: PlaceBook? = null

    private val _places = MutableStateFlow<List<WorkPlace>>(emptyList())
    /** The places "Firma" and "Zuhause" learned so far (read at the first look, [placeBook]). */
    val places: StateFlow<List<WorkPlace>> = _places.asStateFlow()

    fun placeBook(): PlaceBook = synchronized(lock) {
        book ?: DriveWorkPlaces.decode(read(FILE_PLACES)).also {
            book = it
            _places.value = DriveWorkPlaces.cluster(it.points)
        }
    }

    private fun setBook(f: (PlaceBook) -> PlaceBook) = synchronized(lock) {
        val before = placeBook()
        val next = f(before)
        if (next == before) return@synchronized
        book = next
        if (next.points !== before.points) _places.value = DriveWorkPlaces.cluster(next.points)
        write(FILE_PLACES, DriveWorkPlaces.encode(next))
    }

    fun addPoint(p: PlacePoint) = setBook { it.copy(points = DriveWorkPlaces.add(it.points, p)) }

    /** Where photo [id] in Drive was taken, if looked up ([hasGeo]). */
    fun geo(id: Long): GeoPoint? = placeBook().geo[id]

    fun hasGeo(id: Long): Boolean = id in placeBook().geo

    fun putGeo(id: Long, at: GeoPoint?) = setBook {
        val next = LinkedHashMap(it.geo).apply { remove(id); put(id, at) }
        while (next.size > DriveWorkPlaces.MAX_GEO) next.remove(next.keys.first())
        it.copy(geo = next)
    }

    /** Photos this phone sorted into the work folder alone (the AI or a place): never examples of "Bestand". */
    fun addAuto(ids: Collection<Long>) {
        if (ids.isNotEmpty()) setBook { it.copy(auto = (it.auto + ids).toList().takeLast(DriveWorkPlaces.MAX_IDS).toSet()) }
    }

    /** Photos whose sorting alone the person took back: they wait for the person. */
    fun hold(ids: Collection<Long>) {
        if (ids.isNotEmpty()) setBook { it.copy(held = (it.held + ids).toList().takeLast(DriveWorkPlaces.MAX_IDS).toSet()) }
    }

    /** When "Bestand" was last learned from (ms). */
    fun stockAt(): Long = prefs.getLong(KEY_STOCK_AT, 0L)

    fun setStockAt(t: Long) = prefs.edit { putLong(KEY_STOCK_AT, t) }

    // ─── what the AI learned ────────────────────────────────────────

    fun examples(): List<WorkExample> = synchronized(lock) {
        if (!examplesRead) {
            examplesRead = true
            _examples.value = DriveWorkFeatures.decode(read(FILE_AI))
            _learned.value = DriveWorkFeatures.learned(_examples.value)
        }
        _examples.value
    }

    fun learn(e: WorkExample) = setExamples(DriveWorkFeatures.add(examples(), e))

    /** Takes back what was learned of [keys] (an undone assignment): the examples and the places' photos. */
    fun forget(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val set = keys.toSet()
        setExamples(examples().filter { it.key !in set })
        setBook { b -> b.copy(points = b.points.filter { it.key !in set }) }
    }

    /** "Neu lernen": every example goes, the places too. */
    fun resetLearning() {
        setExamples(emptyList())
        setBook { it.copy(points = emptyList()) }
        prefs.edit { remove(KEY_STOCK_AT) }
        synchronized(lock) {
            features.clear()
            File(dir, FILE_FEATURES).delete()
        }
    }

    private fun setExamples(list: List<WorkExample>) = synchronized(lock) {
        _examples.value = list
        _learned.value = DriveWorkFeatures.learned(list)
        write(FILE_AI, DriveWorkFeatures.encode(list))
    }

    // ─── what the person decided ────────────────────────────────────

    private var decisions: List<WorkDecision>? = null

    /**
     * The decisions about photos in Drive ([DriveWorkDecisions]). Kept before this file existed (the app up to 1.129):
     * read once from the examples the person gave, then kept here.
     */
    fun decisions(): List<WorkDecision> = synchronized(lock) {
        decisions?.let { return@synchronized it }
        val kept = DriveWorkDecisions.decode(read(FILE_DECIDED))
        val list = kept ?: DriveWorkDecisions.fromExamples(examples()).also { write(FILE_DECIDED, DriveWorkDecisions.encode(it)) }
        decisions = list
        list
    }

    private fun setDecisions(f: (List<WorkDecision>) -> List<WorkDecision>) = synchronized(lock) {
        val before = decisions()
        val next = f(before)
        if (next === before) return@synchronized
        decisions = next
        write(FILE_DECIDED, DriveWorkDecisions.encode(next))
    }

    /** [nodes] are work ([work]) or private: decided by the person, never suggested again. */
    fun decide(nodes: List<DNode>, work: Boolean) =
        setDecisions { DriveWorkDecisions.decide(it, nodes, work, System.currentTimeMillis()) }

    /** The decisions of [ids] go (an assignment taken back). */
    fun forgetDecisions(ids: Collection<Long>) = setDecisions { DriveWorkDecisions.forget(it, ids) }

    /** Of [nodes], those nobody decided about (the decided ones' new keys kept: [DriveWorkDecisions.undecided]). */
    fun undecided(nodes: List<DNode>): List<DNode> = synchronized(lock) {
        var open = nodes
        setDecisions { list -> DriveWorkDecisions.undecided(list, nodes).let { (o, next) -> open = o; next } }
        open
    }

    /** The decisions kept by node id alone (read from the examples) got their other keys ([DriveWorkPhotos]). */
    fun decisionsComplete(): Boolean = prefs.getBoolean(KEY_DECIDED_COMPLETE, false)

    fun setDecisionsComplete() = prefs.edit { putBoolean(KEY_DECIDED_COMPLETE, true) }

    // the labels found per photo, so a photo is labeled once
    private val features = LinkedHashMap<String, Map<Int, Float>>(16, 0.75f, true)
    private var featuresRead = false

    fun features(key: String): Map<Int, Float>? = synchronized(lock) {
        readFeatures()
        features[key]
    }

    fun putFeatures(key: String, f: Map<Int, Float>) = synchronized(lock) {
        readFeatures()
        features[key] = f
        while (features.size > MAX_FEATURES) features.remove(features.keys.first())
        val o = JsonObject()
        features.forEach { (k, v) -> o.add(k, JsonObject().apply { v.forEach { (i, x) -> addProperty(i.toString(), x) } }) }
        write(FILE_FEATURES, o.toString())
    }

    private fun readFeatures() {
        if (featuresRead) return
        featuresRead = true
        runCatching {
            val text = read(FILE_FEATURES) ?: return
            JsonParser.parseString(text).asJsonObject.entrySet().forEach { (k, v) ->
                features[k] = v.asJsonObject.entrySet().mapNotNull { (i, x) -> i.toIntOrNull()?.let { it to x.asFloat } }.toMap()
            }
        }
    }

    // ─── review marks without Drive 1.13 ────────────────────────────

    private fun readLocalReview(): Map<Long, Int?> = runCatching {
        val text = prefs.getString(KEY_LOCAL_REVIEW, null) ?: return emptyMap()
        JsonParser.parseString(text).asJsonObject.entrySet().mapNotNull { (k, v) ->
            k.toLongOrNull()?.let { id -> id to v.takeIf { it.isJsonPrimitive }?.asInt?.coerceIn(0, 100) }
        }.toMap()
    }.getOrDefault(emptyMap())

    fun setLocalReview(ids: Collection<Long>, review: Boolean, hint: Int?) {
        _localReview.update { cur ->
            val next = if (review) cur + ids.associateWith { id -> hint ?: cur[id] } else cur - ids.toSet()
            val o = JsonObject()
            next.entries.toList().takeLast(MAX_LOCAL_REVIEW).forEach { (id, h) -> if (h != null) o.addProperty(id.toString(), h) else o.add(id.toString(), com.google.gson.JsonNull.INSTANCE) }
            prefs.edit { putString(KEY_LOCAL_REVIEW, o.toString()) }
            next
        }
    }

    // ─── removing work photos from the phone ────────────────────────

    private fun readRemovals(): List<Long> =
        prefs.getString(KEY_REMOVALS, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    /** A work photo of the phone to remove ([video]: from the videos; kept as a negative id). */
    fun addRemoval(mediaId: Long, video: Boolean) = addRemoval(if (video) -mediaId else mediaId)

    private fun addRemoval(mediaId: Long) = _removals.update { cur ->
        (cur + mediaId).distinct().takeLast(MAX_REMOVALS).also { prefs.edit { putString(KEY_REMOVALS, it.joinToString(",")) } }
    }

    fun clearRemovals(ids: Collection<Long>) = _removals.update { cur ->
        (cur - ids.toSet()).also { prefs.edit { putString(KEY_REMOVALS, it.joinToString(",")) } }
    }

    fun setSuggested(n: Int) {
        prefs.edit { putInt(KEY_SUGGESTED, n); putLong(KEY_SUGGESTED_AT, System.currentTimeMillis()) }
        _suggested.value = n
    }

    /** When "Aufräumen" last looked (ms; 0: never). */
    fun suggestedAt(): Long = prefs.getLong(KEY_SUGGESTED_AT, 0L)

    // ─── files ──────────────────────────────────────────────────────

    private fun read(name: String): String? = runCatching { File(dir, name).takeIf { it.isFile }?.readText() }.getOrNull()

    private fun write(name: String, text: String) {
        try {
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(File(dir, name))) tmp.delete()
        } catch (e: Exception) {
            Timber.w("Drive work: not saved (%s)", e.javaClass.simpleName)
        }
    }

    private companion object {
        const val PREFS = "drive_work"
        const val FILE_WIFI = "drive-work-wifi.json"
        const val FILE_AI = "drive-work-ai.json"
        const val FILE_FEATURES = "drive-work-features.json"
        const val FILE_PLACES = "drive-work-places.json"
        const val FILE_DECIDED = "drive-work-decided.json"
        val FILES = setOf(FILE_WIFI, FILE_AI, FILE_FEATURES, FILE_PLACES, FILE_DECIDED)
        const val KEY_SINCE = "since"
        const val KEY_OLD_PRIVATE = "old_private"
        const val KEY_STOCK_AT = "stock_at"
        const val KEY_FOLDER = "folder"
        const val KEY_FOLDER_LABEL = "folder_label"
        const val KEY_SUBFOLDERS = "subfolders"
        const val KEY_IN_MEMORIES = "in_memories"
        const val KEY_AUTO = "auto"
        const val KEY_ASK_NEW = "ask_new"
        const val KEY_REMOVE = "remove"
        const val KEY_ZONE_WORK = "zone_work"
        const val KEY_ZONE_HOME = "zone_home"
        const val KEY_ZONE_NEITHER = "zone_neither"
        const val KEY_ASK = "ask"
        const val KEY_LOCAL_REVIEW = "local_review"
        const val KEY_REMOVALS = "removals"
        const val KEY_SUGGESTED = "suggested"
        const val KEY_SUGGESTED_AT = "suggested_at"
        const val KEY_DECIDED_COMPLETE = "decided_complete"
        const val MAX_FEATURES = 3000
        const val MAX_LOCAL_REVIEW = 5000
        const val MAX_REMOVALS = 2000
    }
}
