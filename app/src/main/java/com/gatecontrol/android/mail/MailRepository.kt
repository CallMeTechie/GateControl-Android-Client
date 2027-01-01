package com.gatecontrol.android.mail

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import com.gatecontrol.android.MailSigninActivity
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.support.CrashReports
import com.google.gson.JsonElement
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** "Gesendet · Rückgängig" after `send`: until [untilElapsed] (elapsed realtime) the send can be stopped. */
data class MUndo(val outboxId: Long, val draftId: Long?, val untilElapsed: Long, val sendAt: Long?, val planned: Boolean)

/**
 * What the Mail screens share: the last `me` (accounts, features, unread) and the folders, the plugin's realtime
 * events (`mail { kind: 'changed' }` → the lists load again) and the send waiting to be undone.
 */
@Singleton
class MailRepository @Inject constructor(
    val api: MailApi,
    val cache: MailCache,
    /** Calendars and contacts (since Mail 1.2.0): their live events and their copy go with Mail's. */
    val pim: MailPimRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)

    private val _me = MutableStateFlow<MMe?>(null)
    val me: StateFlow<MMe?> = _me.asStateFlow()

    private val _folders = MutableStateFlow<Map<Long, List<MFolder>>>(emptyMap())
    val folders: StateFlow<Map<Long, List<MFolder>>> = _folders.asStateFlow()

    /** `me` could not be had: its code (offline, not_allowed, …); null once it came. */
    private val _meError = MutableStateFlow<String?>(null)
    val meError: StateFlow<String?> = _meError.asStateFlow()

    private val _changed = MutableSharedFlow<MChanged>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changed: SharedFlow<MChanged> = _changed.asSharedFlow()

    private val _undo = MutableStateFlow<MUndo?>(null)
    val undo: StateFlow<MUndo?> = _undo.asStateFlow()

    /** The menu's folded accounts (account id → folders shown), kept while the app runs. */
    private val _folds = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val folds: StateFlow<Map<Long, Boolean>> = _folds.asStateFlow()

    /** A tap on an account in the menu: its folders open or close ([MailLogic.toggleFold]). */
    fun toggleFold(accountId: Long, box: MailLogic.Box) {
        _folds.update { MailLogic.toggleFold(it, accountId, box) }
    }

    /** The menu's folded folders (folder id → children shown), kept on the device ([MailCache.putFolderFolds]). */
    private val _folderFolds = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val folderFolds: StateFlow<Map<Long, Boolean>> = _folderFolds.asStateFlow()
    @Volatile private var folderFoldsChanged = false

    /** A tap on a folder's arrow in the menu: its children open or close ([MailLogic.toggleFolder]). */
    fun toggleFolder(accountId: Long, folderId: Long, box: MailLogic.Box) {
        val tree = MailLogic.folderTree(_folders.value[accountId].orEmpty())
        val current = box.folderId.takeIf { box.accountId == accountId }
        setFolderFolds(MailLogic.toggleFolder(tree, _folderFolds.value, folderId, current))
    }

    /** A folder picked or pointed at: the folders above it open ([MailLogic.revealFolder]). */
    fun revealFolder(box: MailLogic.Box) {
        val accountId = box.accountId ?: return
        val folderId = box.folderId ?: return
        val now = _folderFolds.value
        val next = MailLogic.revealFolder(MailLogic.folderTree(_folders.value[accountId].orEmpty()), now, folderId)
        if (next != now) setFolderFolds(next)
    }

    private fun setFolderFolds(folds: Map<Long, Boolean>) {
        folderFoldsChanged = true
        _folderFolds.value = folds
        scope.launch { cache.putFolderFolds(_folderFolds.value) }
    }

    /** "Zuletzt" of the folder picker: the folders moved or copied into last (kept on the device). */
    private val _recentFolders = MutableStateFlow<List<Long>>(emptyList())
    val recentFolders: StateFlow<List<Long>> = _recentFolders.asStateFlow()
    @Volatile private var recentChanged = false

    /** A folder moved or copied into: in front of "Zuletzt". */
    fun useFolder(folderId: Long) {
        recentChanged = true
        _recentFolders.update { MailBulk.recent(it, folderId) }
        scope.launch { cache.putRecentFolders(_recentFolders.value) }
    }

    /**
     * `PUT settings` (only the given fields): at once in [me], back when the server says no. The swipes go as Mail
     * 1.13's `swipe { left, right }` when the server has `swipeV2`, else as the old fields. The failure's code, null when saved.
     */
    suspend fun putSettings(
        threads: Boolean? = null,
        swipeLeft: String? = null,
        swipeRight: String? = null,
        confirmDelete: Boolean? = null,
    ): String? {
        val me = _me.value ?: return "not_configured"
        val v2 = me.has(MMe.FEATURE_SWIPE_V2)
        val s = me.settings
        _me.value = me.copy(
            settings = s.copy(
                threads = threads ?: s.threads,
                swipeLeft = swipeLeft ?: s.swipeLeft,
                swipeRight = swipeRight ?: s.swipeRight,
                confirmDelete = confirmDelete?.takeIf { v2 } ?: s.confirmDelete,
            ),
        )
        return when (val r = api.putSettings(threads, swipeLeft, swipeRight, confirmDelete, v2)) {
            is MResult.Ok -> {
                _me.value?.let { _me.value = it.copy(settings = r.value) }
                null
            }
            else -> {
                _me.value?.let { _me.value = it.copy(settings = s) }
                when (r) {
                    is MResult.Failed -> r.code
                    MResult.Offline -> MailApi.CODE_OFFLINE
                    else -> "not_configured"
                }
            }
        }
    }

    @Volatile private var meAt = 0L
    private var refreshJob: Job? = null

    init {
        scope.launch {
            if (_me.value == null) cache.me()?.let { if (_me.value == null) _me.value = it }
            if (_folders.value.isEmpty()) cache.folders()?.let { if (_folders.value.isEmpty()) _folders.value = it }
            cache.folderFolds()?.let { if (!folderFoldsChanged) _folderFolds.value = it }
            cache.recentFolders()?.let { if (!recentChanged) _recentFolders.value = it }
        }
    }

    /** `GET me` (and the folders) now. */
    suspend fun refresh(): MResult<MMe> = cache.setupRepository.withSignIn(changed = { MResult.Offline }) { load(it) }

    private suspend fun load(signIn: SignIn): MResult<MMe> {
        val r = api.me()
        when (r) {
            is MResult.Ok -> {
                cache.setupRepository.keep(signIn) { _me.value = r.value.first }
                _meError.value = null
                meAt = SystemClock.elapsedRealtime()
                cache.putMe(r.value.second)
                api.folders().valueOrNull()?.let { (f, raw) ->
                    cache.setupRepository.keep(signIn) { _folders.value = f }
                    cache.putFolders(raw)
                }
            }
            is MResult.Failed -> _meError.value = r.code
            MResult.Offline -> _meError.value = MailApi.CODE_OFFLINE
            MResult.NotConfigured -> _meError.value = "not_configured"
        }
        return when (r) {
            is MResult.Ok -> MResult.Ok(r.value.first)
            else -> r.notOk()
        }
    }

    /** On showing the tab: `me` again unless it came a moment ago. */
    fun refreshSoon(maxAgeMs: Long = 20_000L) {
        if (_me.value != null && SystemClock.elapsedRealtime() - meAt < maxAgeMs) return
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { refresh() }
    }

    fun setMe(me: MMe) {
        _me.value = me
    }

    /** `event: plugin` of Mail (`mail { kind: 'changed', accountId, folderId }`): the lists and the counts load again. */
    fun onPluginEvent(type: String, data: JsonElement?) {
        // `calendar` and `contacts` (since Mail 1.2.0) belong to the calendar and the contacts
        if (pim.onPluginEvent(type, data)) return
        val changed = MailJson.changed(data) ?: if (type == "mail" || type == "changed") MChanged(null, null) else return
        _changed.tryEmit(changed)
        if (refreshJob?.isActive != true) {
            refreshJob = scope.launch {
                delay(500)
                refresh()
            }
        }
    }

    /** (Re)connected: what changed meanwhile. */
    fun onStreamOpen() {
        pim.onStreamOpen()
        if (_me.value == null) return
        _changed.tryEmit(MChanged(null, null))
    }

    // ─── undo after sending ─────────────────────────────────────────

    fun startUndo(send: MSend, draftId: Long?, callMs: Long, now: Long = System.currentTimeMillis()) {
        val planned = MailLogic.planned(send.sendAt, now)
        val window = if (planned) PLANNED_UNDO_MS else MailLogic.undoWindow(send.undoUntil, now, callMs)
        _undo.value = MUndo(send.outboxId, draftId, SystemClock.elapsedRealtime() + window, send.sendAt, planned)
    }

    fun clearUndo(outboxId: Long? = null) {
        if (outboxId == null || _undo.value?.outboxId == outboxId) _undo.value = null
    }

    /** "Rückgängig": the send stops, the draft it came from (to open again). */
    suspend fun undo(u: MUndo): MResult<Long?> {
        val r = api.cancel(u.outboxId)
        clearUndo(u.outboxId)
        return r
    }

    /** Everything this device keeps of Mail goes (another login, the plugin gone, the token revoked). */
    suspend fun forget() {
        _me.value = null
        _folders.value = emptyMap()
        _folderFolds.value = emptyMap()
        _recentFolders.value = emptyList()
        _undo.value = null
        pim.forget()
        cache.wipe()
    }

    private companion object {
        /** A planned send: its bar stays a little longer (it can be stopped any time before). */
        const val PLANNED_UNDO_MS = 8_000L
    }
}

/**
 * Mail's duties outside its screens, started with the app: the Microsoft redirect (`msauth://…`) is only handled
 * while the server offers Mail, and the offline copy goes when Mail is gone, the login changes or the token is
 * revoked (contract D "beim Fernlöschen mit löschen"). Without the plugin nothing else happens.
 */
@Singleton
class MailStartup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pluginDirectory: PluginDirectory,
    private val setupRepository: SetupRepository,
    private val cache: MailCache,
    private val api: MailApi,
    private val repository: dagger.Lazy<MailRepository>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private var started = false

    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            pluginDirectory.state.map { it.mail }.distinctUntilChanged().collect { on ->
                setSigninEnabled(context, on)
                if (!on && cache.hasData()) repository.get().forget()
            }
        }
        scope.launch {
            // the same sign-in saved again keeps its copy
            var before = setupRepository.readSignIn()?.owner
            setupRepository.revision.drop(1).collect {
                val now = setupRepository.readSignIn()?.owner ?: return@collect
                // also when the server signed the app out: there is nothing unsent in this copy
                if ((now != before || setupRepository.isExpired()) && cache.hasData()) repository.get().forget()
                before = now
            }
        }
        scope.launch {
            api.unauthorized.collect { if (cache.hasData()) repository.get().forget() }
        }
    }

    private fun setSigninEnabled(context: Context, enabled: Boolean) {
        runCatching {
            val component = ComponentName(context, MailSigninActivity::class.java)
            val want = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (context.packageManager.getComponentEnabledSetting(component) != want) {
                context.packageManager.setComponentEnabledSetting(component, want, PackageManager.DONT_KILL_APP)
            }
        }.onFailure { Timber.w("Mail: sign-in redirect not switched (%s)", it.javaClass.simpleName) }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MailEntryPoint {
    fun mailStartup(): MailStartup
    fun mailAvatars(): MailAvatars
    fun mailPim(): MailPimRepository
}
