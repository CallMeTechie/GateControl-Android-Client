package com.gatecontrol.android.ui.drive

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.drive.DArea
import com.gatecontrol.android.drive.DChanged
import com.gatecontrol.android.drive.DIncident
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DFolder
import com.gatecontrol.android.drive.DLink
import com.gatecontrol.android.drive.DMe
import com.gatecontrol.android.drive.DNode
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVersions
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.drive.DriveLocal
import com.gatecontrol.android.drive.DriveLogic
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.drive.DriveTree
import com.gatecontrol.android.drive.DTreeDir
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import com.gatecontrol.android.drive.DriveScanner
import com.gatecontrol.android.drive.DriveTimeTravel
import java.io.File
import javax.inject.Inject

/** What a screen shows while it loads, when it failed (a Drive code, `offline`) or with its content. */
sealed class DriveLoad<out T> {
    data object Loading : DriveLoad<Nothing>()
    data class Error(val code: String) : DriveLoad<Nothing>()
    data class Ready<T>(val value: T) : DriveLoad<T>()
}

internal fun <T, R> DResult<T>.toLoad(map: (T) -> R): DriveLoad<R> = when (this) {
    is DResult.Ok -> DriveLoad.Ready(map(value))
    is DResult.Failed -> DriveLoad.Error(code)
    DResult.Offline -> DriveLoad.Error("offline")
    DResult.NotConfigured -> DriveLoad.Error("not_configured")
}

internal fun DResult<*>.errorCode(): String? = when (this) {
    is DResult.Ok -> null
    is DResult.Failed -> code
    DResult.Offline -> "offline"
    DResult.NotConfigured -> "not_configured"
}

/** The Drive tab: my areas (with their storage) and the newest files. */
@HiltViewModel
class DriveHomeViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val api: DriveApi,
    val transfers: DriveTransfers,
    private val local: DriveLocal,
    val live: DriveLive,
    private val portalLinks: com.gatecontrol.android.push.PortalLinkResolver,
    private val setup: com.gatecontrol.android.data.SetupRepository,
    private val vaultSession: com.gatecontrol.android.drive.vault.DriveVaultSession,
    private val vaultLocal: com.gatecontrol.android.drive.vault.DriveVaultLocalStore,
    private val vaultDelete: com.gatecontrol.android.drive.vault.DriveVaultDelete,
) : ViewModel() {

    /** The folders of "Nur auf diesem Gerät" on this phone (the vault's sheet offers "Sicherung exportieren"). */
    val localVaultFolders: StateFlow<Map<Long, com.gatecontrol.android.drive.vault.DriveVaultLocalFolder>> = vaultLocal.folders

    /**
     * "Aus Google Drive / OneDrive importieren" (Drive 1.8): the portal's direct link `/portal?drive=import#plg-…` on
     * the portal of Drive's own direct links (else the portal GateControl named at setup); null without a portal.
     */
    fun importUrl(): String? {
        val base = DriveLogic.portalDriveUrl(live.me.value) ?: setup.getPortalUrl()?.takeIf { it.startsWith("https://") } ?: return null
        return portalLinks.withPath(base, DriveLogic.IMPORT_PORTAL_PATH).takeIf { it.contains("drive=import") }
    }

    data class Home(val me: DMe, val areas: List<DArea>)

    /** Files deleted "everywhere" on another device that are still in this phone's gallery (the user confirms). */
    private val _wipes = MutableStateFlow<DriveLocal.PendingWipes?>(null)
    val wipes: StateFlow<DriveLocal.PendingWipes?> = _wipes.asStateFlow()

    fun trashRequest(w: DriveLocal.PendingWipes) = local.trashRequest(w.gallery)

    /** The system moved the gallery copies to the trash (or there was nothing to ask): done on this device. */
    fun wipesDone(w: DriveLocal.PendingWipes) {
        _wipes.value = null
        viewModelScope.launch { local.wipesDone(w.ids) }
    }

    private val _state = MutableStateFlow<DriveLoad<Home>>(DriveLoad.Loading)
    val state: StateFlow<DriveLoad<Home>> = _state.asStateFlow()

    private val prefs = context.getSharedPreferences("drive_ui", Context.MODE_PRIVATE)
    private val _selected = MutableStateFlow(prefs.getString(KEY_AREA, null))

    /** The area shown on the tab (menu top left): the last one chosen, else Meine Dateien. */
    val selected: StateFlow<String?> = _selected.asStateFlow()

    fun select(area: DArea) {
        _selected.value = area.id
        prefs.edit().putString(KEY_AREA, area.id).apply()
    }

    /** The area to show of [areas]: the chosen one while it exists, else Meine Dateien, else the first. */
    fun current(areas: List<DArea>): DArea? =
        areas.firstOrNull { it.id == _selected.value } ?: areas.firstOrNull { it.kind == "mine" } ?: areas.firstOrNull()

    private var job: Job? = null

    init {
        refresh()
        viewModelScope.launch { transfers.changed.collect { refresh(quiet = true) } }
    }

    private var shown = false

    /** The tab is shown again (back from another tab or from the background): load quietly. */
    fun onResume() {
        if (shown) refresh(quiet = true)
        shown = true
    }

    fun refresh(quiet: Boolean = false) {
        job?.cancel()
        job = viewModelScope.launch {
            if (!quiet || _state.value !is DriveLoad.Ready) _state.value = DriveLoad.Loading
            val me = live.refresh()
            if (me !is DResult.Ok) {
                _state.value = me.toLoad { error("unreachable") }
                return@launch
            }
            val m = me.value
            if (!m.licenceValid || m.seat == null) {
                _state.value = DriveLoad.Ready(Home(m, emptyList()))
                return@launch
            }
            // The storage of each area comes with GET areas; without it the list of GET me is enough.
            val areas = api.areas().valueOrNull() ?: m.areas
            _state.value = DriveLoad.Ready(Home(m, DriveLogic.sortAreas(areas)))
            // Deleted everywhere on another device: copies only in the cache go at once, gallery ones ask.
            if (m.wipes > 0) _wipes.value = local.pendingWipes()
        }
    }

    // ─── ransomware protection (feature `guard`) ────────────────────

    /** A short message after undo / release: a Drive code, `guard_released`, or `guard_undone:<restored>`. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _guardBusy = MutableStateFlow<String?>(null)
    /** The incident an action runs for. */
    val guardBusy: StateFlow<String?> = _guardBusy.asStateFlow()

    fun clearMessage() { _message.value = null }

    /** Puts back what [incident] changed. */
    fun guardUndo(incident: DIncident) = guard(incident, undo = true)

    /** "That was me": the device may write again. */
    fun guardRelease(incident: DIncident) = guard(incident, undo = false)

    private fun guard(incident: DIncident, undo: Boolean) {
        if (_guardBusy.value != null) return
        _guardBusy.value = incident.id
        viewModelScope.launch {
            val r = if (undo) api.guardUndo(incident.id) else api.guardRelease(incident.id)
            _message.value = when (r) {
                is DResult.Ok -> if (undo) "guard_undone:${r.value.restored}" else "guard_released"
                else -> r.errorCode()
            }
            // The protection's state now (a lifted stop lets the uploads and the photo backup go on).
            live.refresh()
            _guardBusy.value = null
        }
    }

    // ─── the menu's folder tree (Drive 1.11) ────────────────────────

    private val _expanded = MutableStateFlow(DriveTree.decode(prefs.getStringSet(KEY_TREE, null)))
    /** The opened folders of the menu's tree (kept on the device). */
    val expanded: StateFlow<Set<Long>> = _expanded.asStateFlow()

    private val _children = MutableStateFlow<Map<Long, List<DTreeDir>>>(emptyMap())
    /** The loaded subfolders by folder. */
    val children: StateFlow<Map<Long, List<DTreeDir>>> = _children.asStateFlow()
    private val loadingDirs = java.util.Collections.synchronizedSet(HashSet<Long>())

    /** The arrow of [id]: opened or closed; opening loads its subfolders (once). */
    fun toggle(id: Long) {
        val next = DriveTree.toggle(_expanded.value, id)
        _expanded.value = next
        prefs.edit().putStringSet(KEY_TREE, DriveTree.encode(next)).apply()
        if (id in next) loadDirs(id)
    }

    /** The subfolders of [id] (again: [force]). A folder that is gone closes. */
    fun loadDirs(id: Long, force: Boolean = false) {
        if (!force && _children.value.containsKey(id)) return
        if (!loadingDirs.add(id)) return
        viewModelScope.launch {
            try {
                val apart = live.me.value?.has(DMe.FEATURE_VAULTS_APART) == true
                when (val r = api.dirs(id, apart)) {
                    is DResult.Ok -> _children.update { it + (id to r.value) }
                    // gone or no longer readable: closed for good
                    is DResult.Failed -> if (r.http == 404 || com.gatecontrol.android.network.ServerAnswers.refused(r.http, r.code)) {
                        _children.update { it + (id to emptyList()) }
                        _expanded.update { it - id }
                        prefs.edit().putStringSet(KEY_TREE, DriveTree.encode(_expanded.value)).apply()
                    } else {
                        _expanded.update { it - id }
                    }
                    // offline: closed for now (the arrow opens it again)
                    else -> if (!_children.value.containsKey(id)) _expanded.update { it - id }
                }
            } finally {
                loadingDirs.remove(id)
            }
        }
    }

    /** The menu opens: the opened folders load again quietly (the tree stays as it is meanwhile). */
    fun refreshTree() {
        val open = _expanded.value
        _children.value.keys.filter { it in open }.forEach { loadDirs(it, force = true) }
    }

    // ─── vaults in the menu (Drive 1.9, feature `vault`; Drive 1.11: only there) ─

    /** A vault of the menu: its name (decrypted while open, else remembered on this phone) and where this device stands. */
    data class VaultEntry(val vault: com.gatecontrol.android.drive.DVault, val name: String?, val state: VaultState)

    /** [OPEN]: its keys are in memory; [LOCKED]: approved, opens after the confirmation; [PENDING]: asked; [NEW]: not yet. */
    enum class VaultState { OPEN, LOCKED, PENDING, NEW }

    private val _vaults = MutableStateFlow<List<VaultEntry>>(emptyList())
    /** Every vault the person may use (their areas), for the menu. */
    val vaults: StateFlow<List<VaultEntry>> = _vaults.asStateFlow()
    private var vaultJob: Job? = null

    init {
        // locked (time without use, the app in the background): the menu says so
        viewModelScope.launch { vaultSession.locks.collect { loadVaults() } }
        // Drive 1.35: a vault deleted (here or elsewhere) leaves the menu at once
        viewModelScope.launch {
            vaultDelete.gone.collect { id ->
                _vaults.value = _vaults.value.filter { it.vault.id != id }
                vaultJob?.cancel()
                loadVaults()
            }
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { vaultLocal.load() } }
    }

    /** Loads the vaults (the menu opens). Nothing is opened here: that asks for the person's confirmation first. */
    fun loadVaults() {
        if (live.me.value?.has(DMe.FEATURE_VAULT) != true) {
            _vaults.value = emptyList()
            return
        }
        if (vaultJob?.isActive == true) return
        vaultJob = viewModelScope.launch {
            val list = api.vaults().valueOrNull() ?: return@launch
            _vaults.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vaultSession.keepNames(list.map { it.id }.toSet())
                val me = runCatching { vaultSession.deviceId() }.getOrNull()
                list.map { v ->
                    val state = when {
                        vaultSession.unlocked(v.id) -> VaultState.OPEN
                        vaultSession.approved(v) -> VaultState.LOCKED
                        v.myDevices.any { it.deviceId == me && it.state == "pending" } -> VaultState.PENDING
                        else -> VaultState.NEW
                    }
                    VaultEntry(v, vaultSession.label(v), state)
                }
            }
        }
    }

    private companion object {
        const val KEY_AREA = "area"
        const val KEY_TREE = "tree_open"
    }
}

/** A folder: its content and what can be done with it and with each item. */
@HiltViewModel
class DriveFolderViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    private val api: DriveApi,
    val transfers: DriveTransfers,
    val local: DriveLocal,
    val scanner: DriveScanner,
    val live: DriveLive,
    private val vaults: com.gatecontrol.android.drive.vault.DriveVaultSession,
    private val vaultLock: com.gatecontrol.android.drive.vault.DriveVaultLock,
    private val settings: com.gatecontrol.android.drive.DriveSettings,
    val ops: com.gatecontrol.android.drive.DriveOps,
    private val workPhotos: com.gatecontrol.android.drive.work.DriveWorkPhotos,
    private val filing: com.gatecontrol.android.drive.DriveFiling,
    /** "Offline verfügbar" (Drive 1.20): the marks of the rows and the menu's entry. */
    val offline: com.gatecontrol.android.drive.DriveOffline,
) : ViewModel() {

    /** The route's `id` (a string argument, see Screen.DriveFolder); on the Drive tab the chosen area's top ([open]). */
    var folderId: Long = savedStateHandle.get<String>("id")?.toLongOrNull() ?: 0L
        private set

    private val _state = MutableStateFlow<DriveLoad<DFolder>>(DriveLoad.Loading)
    val state: StateFlow<DriveLoad<DFolder>> = _state.asStateFlow()

    /** A short message after an action (a Drive code or `done_*`); the screen shows and clears it. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _sort = MutableStateFlow(DriveViewPref.sort(context))
    /** How the folder is sorted (kept on the device, the same for every folder). */
    internal val sort: StateFlow<DriveLogic.FolderSort> = _sort.asStateFlow()
    private var job: Job? = null

    /** The selection and what is done with several items at once (Drive 1.12). */
    internal val bulk = DriveBulkActions(
        context = context,
        scope = viewModelScope,
        api = api,
        ops = ops,
        transfers = transfers,
        live = live,
        items = { (_state.value as? DriveLoad.Ready)?.value?.items.orEmpty() },
        here = { (_state.value as? DriveLoad.Ready)?.value },
        changed = { refresh(quiet = true) },
        // into or out of the work folder: the work photos' AI learns from it (Drive 1.13)
        onMoved = { nodes, from, target -> workPhotos.learnMoved(nodes, from, target) },
    )

    private var visible = false
    private var lastLive = 0L
    /** The folder's area: its label names the top folder, `via` tells whether a child is told. */
    private val _area = MutableStateFlow<DArea?>(null)

    private var liveJob: Job? = null

    init {
        if (folderId > 0) refresh()
        // jobs that still run on the server (the app was closed meanwhile) show their cards again
        ops.restore()
        viewModelScope.launch { transfers.changed.collect { if (it == folderId) refresh(quiet = true) } }
        viewModelScope.launch { live.changed.collect(::onChanged) }
        // Portal links and features for the menu (usually known from the Drive tab already).
        if (live.me.value == null) viewModelScope.launch { live.current() }
    }

    private var shown = false

    /** On screen again (back from another tab, a page on top or the background): load quietly. */
    fun onResume() {
        visible = true
        // the sort may have changed in the Drive settings meanwhile
        val pref = DriveViewPref.sort(context)
        if (pref != _sort.value) _sort.value = pref
        if (shown) refresh(quiet = true)
        shown = true
        viewModelScope.launch { offline.refresh(live.me.value ?: live.current()) }
    }

    /** "Offline verfügbar" on or off for [node] (Drive 1.20). */
    fun setOffline(node: DNode, on: Boolean) {
        viewModelScope.launch { _message.value = offline.set(node, on) ?: if (on) "done_offline_on" else "done_offline_off" }
    }

    fun onPause() {
        visible = false
    }

    /**
     * Something changed on the server: the folder loads again while it is on screen — at most every
     * [DriveLogic.LIVE_GAP_MS], keeping its place (the list stays while it loads). Hidden, [onResume] loads it.
     */
    private fun onChanged(e: DChanged) {
        if (!visible || folderId <= 0) return
        val here = (_state.value as? DriveLoad.Ready)?.value ?: return
        if (!DriveLogic.affects(e, here.node.areaId)) return
        if (liveJob?.isActive == true) return
        liveJob = viewModelScope.launch {
            val wait = DriveLogic.liveDelay(lastLive, android.os.SystemClock.elapsedRealtime())
            if (wait > 0) delay(wait)
            lastLive = android.os.SystemClock.elapsedRealtime()
            if (visible) refresh(quiet = true)
        }
    }

    /** A new folder in a folder picker ([FolderPickerDialog]). */
    suspend fun createFolderIn(parentId: Long, name: String): DResult<DNode> = api.createFolder(parentId, name.trim())

    /** Shows the folder [id] (the Drive tab when another area is chosen). */
    fun open(id: Long) {
        if (id == folderId && _state.value !is DriveLoad.Error) return
        folderId = id
        _area.value = null
        bulk.clear()
        refresh()
    }

    fun clearMessage() { _message.value = null }

    /** Sorts by [key] (`name`, `mtime`, `size`, `type`) in its usual direction. */
    fun setSort(key: String) {
        if (key == _sort.value.key) return
        applySort(DriveLogic.sortOf(key, null))
    }

    /** Up (A–Z, oldest, smallest) or down. */
    fun setSortDesc(desc: Boolean) {
        if (desc == _sort.value.desc) return
        applySort(_sort.value.copy(desc = desc))
    }

    private fun applySort(value: DriveLogic.FolderSort) {
        _sort.value = value
        DriveViewPref.setSort(context, value)
        refresh(quiet = true)
    }

    val area: StateFlow<DArea?> = _area.asStateFlow()

    fun refresh(quiet: Boolean = false) {
        if (folderId <= 0) return
        job?.cancel()
        job = viewModelScope.launch {
            if (!quiet || _state.value !is DriveLoad.Ready) _state.value = DriveLoad.Loading
            val sort = _sort.value
            val r = api.folder(folderId, sort = DriveLogic.serverSort(sort.key), order = if (sort.desc) "desc" else "asc")
            _state.value = r.toLoad { it.copy(items = DriveLogic.ordered(it.items, sort)) }
            bulk.keepPresent()
            val areaId = (r as? DResult.Ok)?.value?.node?.areaId
            if (areaId != null && _area.value?.id != areaId) {
                _area.value = api.areas().valueOrNull()?.firstOrNull { it.id == areaId }
            }
        }
    }

    private fun act(done: String, block: suspend () -> DResult<*>) {
        viewModelScope.launch {
            _busy.value = true
            val r = block()
            _busy.value = false
            _message.value = r.errorCode() ?: done
            if (r is DResult.Ok) refresh(quiet = true)
        }
    }

    fun upload(uris: List<Uri>) = transfers.upload(uris, folderId)

    fun createFolder(name: String) = act("done_folder") { api.createFolder(folderId, name.trim()) }

    fun rename(node: DNode, name: String) = act("done_rename") { api.rename(node.id, name.trim()) }

    fun move(node: DNode, target: Long) = act("done_move") { api.move(node.id, target) }

    /** In Drive's trash; [everywhere]: the user's other devices remove their copies too, this phone's go at once. */
    fun delete(node: DNode, everywhere: Boolean = false, copies: DriveLocal.Copies? = null) = act("done_trash") {
        val r = api.delete(node.id, everywhere)
        if (r is DResult.Ok && copies != null) local.dropCache(copies)
        r
    }

    /**
     * This phone's copies of a file: picked files go directly; returns the gallery entries (and picked ones that would
     * not go) for the system's "move to trash" dialog. Nothing left: done.
     */
    suspend fun deleteLocal(copies: DriveLocal.Copies): List<Uri> {
        val left = local.deleteDocs(copies.docs).mapNotNull { local.mediaUri(it) }
        val ask = copies.gallery + left
        if (ask.isEmpty()) deletedLocally(copies)
        return ask
    }

    /** After the gallery copies went to the phone's trash (the system asked): only on this device. */
    fun deletedLocally(copies: DriveLocal.Copies) {
        local.dropCache(copies)
        _message.value = "done_local"
    }

    suspend fun fetch(node: DNode, versionId: Long? = null): DResult<File> = transfers.fetch(node, versionId)

    // ─── versions ───────────────────────────────────────────────────

    private val _versions = MutableStateFlow<DriveLoad<DVersions>?>(null)
    val versions: StateFlow<DriveLoad<DVersions>?> = _versions.asStateFlow()

    fun openVersions(node: DNode) {
        _versions.value = DriveLoad.Loading
        viewModelScope.launch { _versions.value = api.versions(node.id).toLoad { it } }
    }

    fun closeVersions() { _versions.value = null }

    fun restoreVersion(node: DNode, versionId: Long) {
        viewModelScope.launch {
            val r = api.restoreVersion(node.id, versionId)
            _message.value = r.errorCode() ?: "done_version"
            if (r is DResult.Ok) {
                openVersions(r.value)
                refresh(quiet = true)
            }
        }
    }

    fun deleteVersion(node: DNode, versionId: Long) {
        viewModelScope.launch {
            val r = api.deleteVersion(node.id, versionId)
            _message.value = r.errorCode()
            if (r is DResult.Ok) openVersions(node)
        }
    }

    // ─── links ──────────────────────────────────────────────────────

    data class LinkSheet(val node: DNode, val links: DriveLoad<List<DLink>>, val enabled: Boolean = true, val created: DLink? = null, val error: String? = null)

    private val _linkSheet = MutableStateFlow<LinkSheet?>(null)
    val linkSheet: StateFlow<LinkSheet?> = _linkSheet.asStateFlow()

    fun openLinks(node: DNode) {
        _linkSheet.value = LinkSheet(node, DriveLoad.Loading)
        viewModelScope.launch {
            val r = api.links(node.id)
            _linkSheet.value = _linkSheet.value?.copy(
                links = r.toLoad { l -> l.links.filter { it.active } },
                enabled = (r as? DResult.Ok)?.value?.enabled ?: true,
            )
        }
    }

    fun closeLinks() { _linkSheet.value = null }

    fun createLink(mode: String, expires: String, pin: String?) {
        val sheet = _linkSheet.value ?: return
        viewModelScope.launch {
            when (val r = api.createLink(sheet.node.id, mode, expires, pin?.takeIf { it.isNotBlank() })) {
                is DResult.Ok -> {
                    _linkSheet.value = sheet.copy(created = r.value, error = null)
                    val list = api.links(sheet.node.id)
                    _linkSheet.value = _linkSheet.value?.copy(links = list.toLoad { l -> l.links.filter { it.active } })
                }
                else -> _linkSheet.value = sheet.copy(error = r.errorCode())
            }
        }
    }

    fun endLink(token: String) {
        val sheet = _linkSheet.value ?: return
        viewModelScope.launch {
            val r = api.endLink(token)
            if (r !is DResult.Ok) {
                _linkSheet.value = sheet.copy(error = r.errorCode())
                return@launch
            }
            val list = api.links(sheet.node.id)
            _linkSheet.value = _linkSheet.value?.copy(links = list.toLoad { l -> l.links.filter { it.active } }, created = null)
        }
    }

    // ─── move: a folder picker ──────────────────────────────────────

    /** Choosing a folder: to move [node] there, or (null) where a scan goes. */
    data class Picker(val node: DNode?, val areas: List<DArea>, val folder: DriveLoad<DFolder>?)

    private val _picker = MutableStateFlow<Picker?>(null)
    val picker: StateFlow<Picker?> = _picker.asStateFlow()

    /** Starts moving [node]: the areas the person writes to, then folders below. */
    fun startMove(node: DNode) {
        viewModelScope.launch {
            val areas = api.areas().valueOrNull().orEmpty().filter { it.writable }
            _picker.value = Picker(node, DriveLogic.sortAreas(areas), null)
            val here = (_state.value as? DriveLoad.Ready)?.value?.node
            if (here != null) browse(here.id)
        }
    }

    fun browse(folderId: Long?) {
        val p = _picker.value ?: return
        if (folderId == null) {
            _picker.value = p.copy(folder = null)
            return
        }
        _picker.value = p.copy(folder = DriveLoad.Loading)
        viewModelScope.launch { _picker.value = _picker.value?.copy(folder = api.folder(folderId).toLoad { it }) }
    }

    fun closePicker() { _picker.value = null }

    fun moveHere() {
        val p = _picker.value ?: return
        val folder = (p.folder as? DriveLoad.Ready)?.value ?: return
        _picker.value = null
        if (p.node == null) {
            val area = p.areas.firstOrNull { it.id == folder.node.areaId }?.label
            _scan.update { it?.copy(folderId = folder.node.id, folderLabel = label(folder, area)) }
        } else {
            move(p.node, folder.node.id)
        }
    }

    // ─── scanning ───────────────────────────────────────────────────

    /**
     * A scan waiting to be saved: its pages, their recognised text (null while that runs), PDF or pictures (the
     * server's "Scans speichern als" until the person picks), and the folder it goes to (this one at first).
     *
     * Drive 1.14 (`scanDocs`, D5): "Scan prüfen" instead ([review]) — the phone reads the pages with where the text
     * stands ([reads]), the pages go up as media and Drive's AI says what the scan is ([kind]; null while it runs,
     * [classified] once it answered or failed); the person picks PDF (searchable, made here), Word, Excel or the picture.
     */
    data class ScanDraft(
        val scan: DriveScanner.Pages,
        val texts: List<String?>? = null,
        val pdf: Boolean = true,
        val formatPicked: Boolean = false,
        val folderId: Long,
        val folderLabel: String,
        val review: Boolean = false,
        val reads: List<DriveScanner.Read?>? = null,
        /** The AI may be asked (the folder's area has AI for documents). */
        val ai: Boolean = false,
        val kind: com.gatecontrol.android.drive.DScanKind? = null,
        val classified: Boolean = false,
        val mediaIds: List<String>? = null,
        val format: com.gatecontrol.android.drive.DriveKi.Format? = null,
        /** The name typed ("Ändern"), without extension; null: the suggested one. */
        val name: String? = null,
        val keepOriginal: Boolean = true,
        val saving: Boolean = false,
        val scanFormat: String? = null,
    ) {
        /** What the AI said the scan is (`other` while it has not, or could not). */
        val kindNow: String get() = kind?.kind ?: com.gatecontrol.android.drive.DriveKi.KIND_OTHER
        /** Word and Excel only once the AI said what it is and its pages are in Drive. */
        val aiReady: Boolean get() = ai && kind != null && !mediaIds.isNullOrEmpty()
        val formats: List<com.gatecontrol.android.drive.DriveKi.Format> get() = com.gatecontrol.android.drive.DriveKi.formats(kindNow, aiReady)
        val formatNow: com.gatecontrol.android.drive.DriveKi.Format
            get() = format?.takeIf { it in formats } ?: com.gatecontrol.android.drive.DriveKi.defaultFormat(kindNow, aiReady, scanFormat)
        val lines: List<String> get() = reads.orEmpty().flatMap { r -> r?.lines.orEmpty().map { it.text } }
        val text: String? get() = DriveLogic.scanText(texts ?: reads?.map { it?.text }.orEmpty())
    }

    private val _scan = MutableStateFlow<ScanDraft?>(null)
    val scan: StateFlow<ScanDraft?> = _scan.asStateFlow()
    private var recognizing: Deferred<List<String?>>? = null
    private var reading: Deferred<List<DriveScanner.Read?>>? = null

    /** The scanner is back with [pages]: the save sheet opens, the text is recognised meanwhile. */
    fun scanned(pages: DriveScanner.Pages) {
        val here = (_state.value as? DriveLoad.Ready)?.value ?: return
        if (pages.pages.isEmpty()) return
        val review = live.me.value?.has(com.gatecontrol.android.drive.DMe.FEATURE_SCAN_DOCS) == true
        // Word and Excel: at most 8 pages go to Drive's AI
        val ai = review && _area.value?.docAi != false && pages.pages.size <= com.gatecontrol.android.drive.DriveJson.SCAN_MEDIA_MAX
        val keep = DriveViewPref.keepOriginal(context) ?: live.me.value?.scanKeepOriginal ?: true
        _scan.value = ScanDraft(pages, folderId = here.node.id, folderLabel = label(here, _area.value?.label), review = review, ai = ai, keepOriginal = keep)
        viewModelScope.launch {
            val format = api.me().valueOrNull()?.scanFormat
            _scan.update { d -> if (d != null && d.scan == pages && !d.formatPicked && format != null) d.copy(pdf = format != "image", scanFormat = format) else d }
        }
        if (!review) {
            val job = viewModelScope.async { scanner.recognize(pages.pages) }
            recognizing = job
            viewModelScope.launch {
                val texts = job.await()
                _scan.update { d -> if (d?.scan == pages) d.copy(texts = texts) else d }
            }
            return
        }
        val read = viewModelScope.async { scanner.read(pages.pages) }
        reading = read
        recognizing = viewModelScope.async { read.await().map { it?.text } }
        viewModelScope.launch {
            val reads = read.await()
            _scan.update { d -> if (d?.scan == pages) d.copy(reads = reads, texts = reads.map { it?.text }) else d }
            if (!ai) {
                _scan.update { d -> if (d?.scan == pages) d.copy(classified = true) else d }
                return@launch
            }
            // text first: the pages go up as media (Word and Excel are made from them), the AI gets the text
            val media = scanner.uploadPages(pages, api)
            val ids = media.valueOrNull()
            if (ids == null) {
                _scan.update { d -> if (d?.scan == pages) d.copy(classified = true) else d }
                return@launch
            }
            _scan.update { d -> if (d?.scan == pages) d.copy(mediaIds = ids) else d }
            val kind = api.classifyScan(ids, DriveLogic.scanText(reads.map { it?.text }))
            _scan.update { d -> if (d?.scan == pages) d.copy(kind = kind.valueOrNull(), classified = true) else d }
        }
    }

    fun setScanPdf(pdf: Boolean) = _scan.update { it?.copy(pdf = pdf, formatPicked = true) }

    /** "Scan prüfen": the chip [format]. */
    fun setScanFormat(format: com.gatecontrol.android.drive.DriveKi.Format) = _scan.update { it?.copy(format = format, formatPicked = true) }

    /** "Scan prüfen": the name typed ("Ändern"). */
    fun setScanName(name: String) = _scan.update { it?.copy(name = com.gatecontrol.android.drive.DriveKi.cleanName(name)) }

    /** "Original-Scan behalten" (kept on this phone for the next scan). */
    fun setKeepOriginal(on: Boolean) {
        DriveViewPref.setKeepOriginal(context, on)
        _scan.update { it?.copy(keepOriginal = on) }
    }

    /** Another folder for the scan: the folder picker, starting here. */
    fun pickScanFolder() {
        val d = _scan.value ?: return
        viewModelScope.launch {
            val areas = api.areas().valueOrNull().orEmpty().filter { it.writable }
            _picker.value = Picker(null, DriveLogic.sortAreas(areas), null)
            browse(d.folderId)
        }
    }

    fun closeScan() {
        _scan.value = null
    }

    /** Saves the scan as [typedName] ([fallback] when empty), with its text (waits for it if still running). */
    fun saveScan(typedName: String, fallback: String) {
        val d = _scan.value ?: return
        if (d.saving) return
        val job = recognizing
        viewModelScope.launch {
            _scan.update { it?.copy(saving = true) }
            val texts = d.texts ?: job?.await().orEmpty()
            scanEnds(scanner.save(d.scan, texts, DriveLogic.scanBase(typedName, fallback), d.pdf, d.folderId))
        }
    }

    /** The scan is taken over ([code] null), or it stays open and the reason is said: it is nowhere else. */
    private fun scanEnds(code: String?) {
        if (code == null) {
            _scan.value = null
        } else {
            _scan.update { it?.copy(saving = false) }
            _message.value = code
        }
    }

    /**
     * "Scan prüfen" saves as [base] (the shown name, without extension): the searchable PDF made here, the pictures,
     * or Word / Excel made by Drive (`scans/convert`); the dialog stays open on a refusal.
     */
    fun saveReviewed(base: String) {
        val d = _scan.value ?: return
        if (d.saving) return
        val format = d.formatNow
        val name = com.gatecontrol.android.drive.DriveKi.fileName(base, format)
        viewModelScope.launch {
            _scan.update { it?.copy(saving = true) }
            val reads = d.reads ?: reading?.await()
            val text = DriveLogic.scanText(reads?.map { it?.text } ?: recognizing?.await().orEmpty())
            when (format) {
                com.gatecontrol.android.drive.DriveKi.Format.IMAGE -> {
                    scanEnds(scanner.savePictures(d.scan, reads?.map { it?.text } ?: recognizing?.await().orEmpty(), base, d.folderId))
                }
                com.gatecontrol.android.drive.DriveKi.Format.PDF -> {
                    val pdf = scanner.searchablePdf(d.scan, reads.orEmpty())
                    if (pdf == null) {
                        // no JPEG pages: the scanner's own PDF as before
                        scanEnds(scanner.save(d.scan, reads?.map { it?.text }.orEmpty(), base, true, d.folderId))
                    } else {
                        scanEnds(scanner.uploadMade(pdf, name, format.mime, d.folderId, text))
                    }
                }
                else -> {
                    val ids = d.mediaIds
                    val target = format.target
                    if (ids.isNullOrEmpty() || target == null) {
                        _scan.update { it?.copy(saving = false) }
                        _message.value = "failed"
                        return@launch
                    }
                    val code = convertScan(d, ids, target, name, base, text, reads)
                    if (code == null) {
                        _scan.value = null
                        _message.value = scanDone(originalLost)
                    } else {
                        _scan.update { it?.copy(saving = false) }
                        _message.value = code
                    }
                }
            }
        }
    }

    /**
     * Word / Excel (Drive 1.14 `scans/convert`): Drive reads the pages and sends the document's bytes back; they go up as
     * media and are filed with `scans/save`. A whiteboard's photo and handwritten pages go along as small pictures (too
     * large: once more without). "Original-Scan behalten": the scan goes next to it as a searchable PDF. Null when done.
     */
    /** Why „Original-Scan behalten“ did not work for the document just made; null: it did, or nobody asked for it. */
    private var originalLost: String? = null

    private suspend fun convertScan(
        d: ScanDraft,
        ids: List<String>,
        target: String,
        name: String,
        base: String,
        text: String?,
        reads: List<DriveScanner.Read?>?,
    ): String? {
        originalLost = null
        val kind = d.kindNow
        val pictures = when (kind) {
            com.gatecontrol.android.drive.DriveKi.KIND_WHITEBOARD -> listOf(0)
            com.gatecontrol.android.drive.DriveKi.KIND_HANDWRITING -> d.scan.pages.indices.take(com.gatecontrol.android.drive.DriveJson.SCAN_MEDIA_MAX).toList()
            else -> emptyList()
        }
        val images = if (pictures.isEmpty()) emptyList() else scanner.smallJpegs(d.scan, pictures)
        var r = api.convertScan(ids, target, kind, d.folderId, name, text, images)
        if (images.isNotEmpty() && r is DResult.Failed && (r.code == "too_large" || r.http == 413)) {
            r = api.convertScan(ids, target, kind, d.folderId, name, text)
        }
        val c = when (r) {
            is DResult.Ok -> r.value
            else -> return r.errorCode() ?: "failed"
        }
        val file = c.file ?: return "invalid_answer"
        val media = scanner.uploadBytes(file.data, file.mime, api)
        val mediaId = media.valueOrNull() ?: return media.errorCode() ?: "failed"
        val saved = when (val s = api.saveScan(mediaId, c.folderId ?: d.folderId, c.name ?: file.name, c.text ?: text)) {
            is DResult.Ok -> s.value
            else -> return s.errorCode() ?: "failed"
        }
        if (saved.node.parentId == folderId) refresh(quiet = true)
        filing.watch(saved.node, scan = true)
        // the scan's pages are fresh uploads here, not a file of Drive: kept, they go next to it as a PDF
        if (d.keepOriginal) {
            val pdf = scanner.searchablePdf(d.scan, reads.orEmpty())
            val stem = com.gatecontrol.android.drive.DriveKi.cleanName(saved.node.name.substringBeforeLast('.')) ?: base
            originalLost = if (pdf != null) {
                scanner.uploadMade(pdf, com.gatecontrol.android.drive.DriveKi.fileName("$stem (Scan)", com.gatecontrol.android.drive.DriveKi.Format.PDF), "application/pdf", saved.node.parentId ?: d.folderId, text, propose = false)
            } else {
                scanner.savePictures(d.scan, reads?.map { it?.text }.orEmpty(), "$stem (Scan)", saved.node.parentId ?: d.folderId)
            }
        }
        return null
    }

    // ─── filing right after the upload (Drive 1.14, D4) ─────────────

    /** The bar "Vorschlag · Ablegen als … in …" of a file just uploaded here. */
    val filingProposal: StateFlow<com.gatecontrol.android.drive.DriveFiling.Proposal?> get() = filing.proposal

    fun dismissFiling() = filing.dismiss()

    /** "Übernehmen" ([folder] true) or "Anderer Ordner" (the name now, then the folder picker). */
    fun acceptFiling(folder: Boolean, remind: Boolean) {
        val p = filing.proposal.value ?: return
        viewModelScope.launch {
            val (node, code) = filing.accept(p, folder, remind)
            _message.value = code ?: if (folder) "done_insight" else null
            refresh(quiet = true)
            if (!folder && node != null) startMove(node)
        }
    }

    // ─── time travel (Drive 1.7, feature `timeTravel`) ──────────────

    private val _timeTravel = MutableStateFlow<DriveTimeTravel?>(null)
    /** "Auf früheren Stand zurücksetzen…" of a folder, while it is open. */
    val timeTravel: StateFlow<DriveTimeTravel?> = _timeTravel.asStateFlow()

    fun startTimeTravel(folder: DNode) {
        if (folder.isDir) _timeTravel.value = DriveTimeTravel(folder)
    }

    fun closeTimeTravel() {
        _timeTravel.value = null
    }

    /** Back to choosing the time (from the preview). */
    fun timeTravelRepick() = _timeTravel.update { it?.copy(step = DriveTimeTravel.Step.PICK, error = null) }

    /** The time is chosen: the preview is fetched. */
    fun timeTravelAt(ms: Long) {
        val t = _timeTravel.value?.pick(ms, System.currentTimeMillis()) ?: return
        _timeTravel.value = t
        val at = t.atIso ?: return
        if (t.step != DriveTimeTravel.Step.PREVIEWING) return
        viewModelScope.launch {
            val r = api.timeTravelPreview(t.folder.id, at)
            _timeTravel.update { cur -> if (cur != null && cur.atMs == t.atMs) cur.previewed(r) else cur }
        }
    }

    fun timeTravelRun() {
        val t = _timeTravel.value?.takeIf { it.canRun } ?: return
        val at = t.atIso ?: return
        _timeTravel.value = t.running()
        viewModelScope.launch {
            val r = api.timeTravel(t.folder.id, at)
            _timeTravel.update { it?.ran(r) }
            if (r is DResult.Ok) refresh(quiet = true)
        }
    }

    /** "Rückgängig": a time travel to the moment just before the last one. */
    fun timeTravelUndo() {
        val t = _timeTravel.value?.takeIf { it.canUndo } ?: return
        val before = t.result?.before ?: return
        _timeTravel.value = t.undoing()
        viewModelScope.launch {
            val r = api.timeTravel(t.folder.id, before)
            _timeTravel.update { it?.undid(r) }
            refresh(quiet = true)
        }
    }

    // ─── office, vaults (Drive 1.9) ─────────────────────────────────

    /** The office's address of [node] ("Im Browser bearbeiten / ansehen"). */
    suspend fun office(node: DNode): DResult<com.gatecontrol.android.drive.DOffice> = api.office(node.id)

    /**
     * "Neuer Tresor" (Drive 1.11: only from the plus menu): the areas it can go to ([DriveLogic.vaultAreas], null while
     * they load), busy while it is made, then the recovery key to show once.
     */
    data class NewVault(
        val areas: List<DArea>? = null,
        val busy: Boolean = false,
        val recoveryKey: String? = null,
        val vaultId: String? = null,
        val nodeId: Long? = null,
        /** Minutes until an open vault locks (the hint of the dialog). */
        val lockMinutes: Int = com.gatecontrol.android.drive.DriveSettingsLogic.DEFAULT_AUTO_LOCK,
    )

    private val _newVault = MutableStateFlow<NewVault?>(null)
    val newVault: StateFlow<NewVault?> = _newVault.asStateFlow()

    fun startVault() {
        val start = NewVault(lockMinutes = settings.current.autoLockMinutes)
        _newVault.value = start
        viewModelScope.launch {
            val seat = live.me.value?.seat ?: api.me().valueOrNull()?.seat
            val areas = api.areas().valueOrNull()
            _newVault.update { v -> if (v === start) v.copy(areas = DriveLogic.vaultAreas(DriveLogic.sortAreas(areas.orEmpty()), seat)) else v }
            if (areas == null) {
                _newVault.value = null
                _message.value = "offline"
            }
        }
    }

    fun closeVault() { _newVault.value = null }

    /**
     * A new vault [name] for [area]: it always lies in the area's top folder (wherever the plus was pressed; the
     * server of Drive 1.11 puts it there too). Encrypted here, the recovery key comes back to be written down.
     */
    fun createVault(name: String, area: DArea) {
        val v = _newVault.value ?: return
        if (v.busy) return
        _newVault.value = v.copy(busy = true)
        viewModelScope.launch {
            when (val r = vaults.create(area.rootId, name)) {
                is DResult.Ok -> {
                    vaultLock.touch()
                    _newVault.value = v.copy(busy = false, recoveryKey = r.value.recoveryKey, vaultId = r.value.vault.id, nodeId = r.value.vault.nodeId)
                    refresh(quiet = true)
                }
                else -> {
                    _newVault.value = null
                    _message.value = r.errorCode()
                }
            }
        }
    }

    /** "Familie › Dokumente › Ausweise": the area, then the folders down to [f]. */
    private fun label(f: DFolder, area: String?): String =
        (listOf(area ?: "…") + f.crumbs.drop(1).map { it.name } + listOfNotNull(f.node.name.takeIf { f.node.parentId != null && it.isNotEmpty() }))
            .joinToString(" › ")
}

/** The trash of the areas the person writes to. */
@HiltViewModel
class DriveTrashViewModel @Inject constructor(private val api: DriveApi) : ViewModel() {
    private val _state = MutableStateFlow<DriveLoad<List<DNode>>>(DriveLoad.Loading)
    val state: StateFlow<DriveLoad<List<DNode>>> = _state.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch { _state.value = api.trash().toLoad { it } }
    }

    fun clearMessage() { _message.value = null }

    fun restore(node: DNode) {
        viewModelScope.launch {
            val r = api.restoreFromTrash(node.id)
            _message.value = r.errorCode() ?: "done_restore"
            refresh()
        }
    }

    fun purge(node: DNode) {
        viewModelScope.launch {
            val r = api.purge(node.id)
            _message.value = r.errorCode() ?: "done_purge"
            refresh()
        }
    }
}

/**
 * "Offline verfügbar" (Drive 1.20): what the person marked, to open or to take off the list, with the state of the
 * copies on this phone ([DriveOfflineStore]). Without a connection the list is the copies here ([noConnection]).
 */
@HiltViewModel
class DriveOfflineViewModel @Inject constructor(
    private val offline: com.gatecontrol.android.drive.DriveOffline,
    private val transfers: DriveTransfers,
    val store: com.gatecontrol.android.drive.DriveOfflineStore,
    private val settings: com.gatecontrol.android.drive.DriveSettings,
    val live: DriveLive,
) : ViewModel() {
    private val _state = MutableStateFlow<DriveLoad<List<DNode>>>(DriveLoad.Loading)
    val state: StateFlow<DriveLoad<List<DNode>>> = _state.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _noConnection = MutableStateFlow(false)
    /** Drive could not be reached: the screen lists the copies on this phone. */
    val noConnection: StateFlow<Boolean> = _noConnection.asStateFlow()
    val values: StateFlow<com.gatecontrol.android.drive.DriveSettingsValues> = settings.values

    init {
        refresh()
        if (live.me.value == null) viewModelScope.launch { live.current() }
    }

    fun refresh() {
        viewModelScope.launch {
            val r = offline.list()
            _noConnection.value = r == DResult.Offline && store.copies.value.isNotEmpty()
            _state.value = if (_noConnection.value) DriveLoad.Ready(emptyList()) else r.toLoad { it }
            // the copies follow the marks (a run in the background, "nur im WLAN" as set)
            if (r is DResult.Ok) store.request()
        }
    }

    fun clearMessage() { _message.value = null }

    fun unmark(node: DNode) {
        viewModelScope.launch {
            val code = offline.set(node, false)
            _message.value = code ?: "done_offline_off"
            if (code == null) _state.update { s -> if (s is DriveLoad.Ready) DriveLoad.Ready(s.value.filterNot { it.id == node.id }) else s }
        }
    }

    /** The copy here first (also an older one without a connection), else the normal way. */
    suspend fun fetch(node: DNode): DResult<File> =
        if (_noConnection.value) store.stored(node.id)?.let { DResult.Ok(it) } ?: DResult.Offline else transfers.fetch(node)
}

/** Search by name across the areas; the hits can be ticked and handled together (Drive 1.12). */
@HiltViewModel
class DriveSearchViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val api: DriveApi,
    private val transfers: DriveTransfers,
    val live: DriveLive,
    val ops: com.gatecontrol.android.drive.DriveOps,
    /** "Offline verfügbar" (Drive 1.20). */
    val offline: com.gatecontrol.android.drive.DriveOffline,
) : ViewModel() {
    private val _state = MutableStateFlow<DriveLoad<List<DNode>>?>(null)
    val state: StateFlow<DriveLoad<List<DNode>>?> = _state.asStateFlow()
    private var job: Job? = null
    private var term = ""

    private val _areas = MutableStateFlow<List<DArea>>(emptyList())
    /** The areas with the person's role in each (what may be changed among the hits). */
    val areas: StateFlow<List<DArea>> = _areas.asStateFlow()

    /** A short message after an action (a Drive code or `done_*`); the screen shows and clears it. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun clearMessage() { _message.value = null }

    internal val bulk = DriveBulkActions(
        context = context,
        scope = viewModelScope,
        api = api,
        ops = ops,
        transfers = transfers,
        live = live,
        items = { (_state.value as? DriveLoad.Ready)?.value.orEmpty() },
        changed = { again() },
    )

    init {
        viewModelScope.launch { _areas.value = api.areas().valueOrNull() ?: live.current()?.areas.orEmpty() }
    }

    private val _media = MutableStateFlow<String?>(null)
    /** The chip "Fotos" / "Videos" (Drive 1.25, `mediaFilter`): `image` | `video`, null: every hit. */
    val media: StateFlow<String?> = _media.asStateFlow()

    /** What is sent: the chip only while Drive knows it. */
    private fun media(): String? = DriveLogic.mediaFilter(_media.value, live.me.value)

    /** The chip on or off ([m] null): the search again — with a chip an empty field lists the newest of them. */
    fun setMedia(m: String?, q: String) {
        _media.value = m
        search(q)
    }

    fun search(q: String) {
        job?.cancel()
        val t = q.trim()
        term = t
        bulk.clear()
        val media = media()
        if (!DriveLogic.searchable(t, media)) {
            _state.value = null
            return
        }
        job = viewModelScope.launch {
            delay(300)
            _state.value = DriveLoad.Loading
            _state.value = api.search(t.take(100), media = media).toLoad { it }
        }
    }

    /** The same search again (after a job changed the hits), quietly. */
    private fun again() {
        if (!DriveLogic.searchable(term, media())) return
        viewModelScope.launch {
            val r = api.search(term.take(100), media = media())
            if (r is DResult.Ok) _state.value = DriveLoad.Ready(r.value)
            bulk.keepPresent()
        }
    }

    fun rename(node: DNode, name: String) {
        viewModelScope.launch {
            val r = api.rename(node.id, name.trim())
            _message.value = r.errorCode() ?: "done_rename"
            if (r is DResult.Ok) again()
        }
    }

    /** "Offline verfügbar" on or off for [node] (Drive 1.20). */
    fun setOffline(node: DNode, on: Boolean) {
        viewModelScope.launch { _message.value = offline.set(node, on) ?: if (on) "done_offline_on" else "done_offline_off" }
    }

    suspend fun office(node: DNode): DResult<com.gatecontrol.android.drive.DOffice> = api.office(node.id)

    suspend fun fetch(node: DNode): DResult<File> = transfers.fetch(node)

    // ─── questions to the documents (Drive 1.14, feature `docAsk`) ──

    /** A question and its answer; [deadline]: a recognised deadline of a source that the answer names. */
    data class Asked(val q: String, val answer: DriveLoad<com.gatecontrol.android.drive.DAnswer>, val deadline: com.gatecontrol.android.drive.DDeadline? = null)

    private val _asked = MutableStateFlow<Asked?>(null)
    val asked: StateFlow<Asked?> = _asked.asStateFlow()
    private var askJob: Job? = null

    private val _calendarBusy = MutableStateFlow(false)
    val calendarBusy: StateFlow<Boolean> = _calendarBusy.asStateFlow()

    /** Asks Drive [q] (only from my files, never a vault). */
    fun ask(q: String) {
        val t = q.trim()
        if (t.length < com.gatecontrol.android.drive.DriveJson.ASK_MIN) return
        if ((_asked.value?.answer is DriveLoad.Loading) && _asked.value?.q == t) return
        askJob?.cancel()
        job?.cancel()
        _state.value = null
        askJob = viewModelScope.launch {
            _asked.value = Asked(t, DriveLoad.Loading)
            val r = api.ask(t.take(com.gatecontrol.android.drive.DriveJson.ASK_MAX))
            // the deadline of a source the answer names comes with it
            _asked.value = Asked(t, r.toLoad { it }, r.valueOrNull()?.takeIf { it.answered }?.deadline)
        }
    }

    /** Back to the file search: the answer goes. */
    fun clearAsk() {
        askJob?.cancel()
        _asked.value = null
    }

    fun calendar(d: com.gatecontrol.android.drive.DDeadline) {
        if (_calendarBusy.value) return
        viewModelScope.launch {
            _calendarBusy.value = true
            val r = api.deadlineToCalendar(d.id)
            _calendarBusy.value = false
            if (r is DResult.Ok) {
                _asked.update { it?.copy(deadline = r.value.copy(nodeId = d.nodeId, node = r.value.node ?: d.node)) }
                _message.value = "done_calendar"
            } else {
                _message.value = r.errorCode()
            }
        }
    }

    /** A source of the answer, to open it. */
    suspend fun node(id: Long): DResult<DNode> = api.node(id)
}

/** What is said once the document made of a scan is in Drive: also that the original is not ([lost]: why). */
internal fun scanDone(lost: String?): String = if (lost == null) "done_scan_doc" else "done_scan_original_lost"
