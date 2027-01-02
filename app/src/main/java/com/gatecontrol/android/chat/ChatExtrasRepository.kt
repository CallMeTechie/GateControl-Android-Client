package com.gatecontrol.android.chat

import android.net.Uri
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.scan.MediaScan
import com.gatecontrol.android.scan.MediaScanJson
import com.gatecontrol.android.scan.ScanRefusal
import com.gatecontrol.android.support.CrashReports
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Messenger 1.4 beyond the messages themselves: status and stories (feed,
 * own status, stories with media), server-side preferences (privacy,
 * notify, chats), blocks, custom lists, home actions, Familie places,
 * reminders and the actions on poll / event / arrival / action messages.
 * Every answer that carries the changed message or conversation is stored
 * in [ChatRepository]'s cache right away; otherwise the change is fetched.
 */
@Singleton
class ChatExtrasRepository @Inject constructor(
    private val repository: ChatRepository,
    private val api: ChatApi,
    private val media: ChatMediaStore,
) : KeepsSignInData {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)

    private val _feed = MutableStateFlow<ChatStatusFeed?>(null)
    /** `GET status/feed` (null until loaded or without `status`/`stories`). */
    val feed: StateFlow<ChatStatusFeed?> = _feed.asStateFlow()

    private val _lists = MutableStateFlow<List<ChatList>>(emptyList())
    val lists: StateFlow<List<ChatList>> = _lists.asStateFlow()

    private val _blocks = MutableStateFlow<List<ChatPerson>?>(null)
    val blocks: StateFlow<List<ChatPerson>?> = _blocks.asStateFlow()

    private val _actions = MutableStateFlow<List<ChatHomeAction>?>(null)
    /** Home actions the caller may run (`GET actions`); null until loaded. */
    val actions: StateFlow<List<ChatHomeAction>?> = _actions.asStateFlow()

    private val _places = MutableStateFlow<List<ChatPlace>?>(null)
    val places: StateFlow<List<ChatPlace>?> = _places.asStateFlow()

    private var feedJob: Job? = null
    @Volatile private var feedAtMs = 0L

    private val features: ChatFeatures? get() = repository.profile.value?.features

    private val _pickPlaces = MutableStateFlow<List<com.gatecontrol.android.places.PlaceOption>?>(null)
    private val cardImages = android.util.LruCache<Long, String>(8)

    init {
        scope.launch {
            repository.statusEvents.collect { refreshFeedSoon() }
        }
        scope.launch {
            repository.accountEvents.collect { e -> if (e.type == "lists.update") refreshLists() }
        }
        // „Meine Orte“ changed (GateControl's control `places`), an Ortsnachricht's place was moved: the choice again
        scope.launch {
            com.gatecontrol.android.places.PlacesSignals.changes.collect { c ->
                if (!c.reconnect && profilePlaces && _pickPlaces.value != null) runCatching { refreshPickPlaces() }
            }
        }
        scope.launch {
            repository.accountEvents.collect { e ->
                if (e.type == ChatPlaceMessages.EVENT && profilePlaces && _pickPlaces.value != null) runCatching { refreshPickPlaces() }
            }
        }
        // Another login: nothing of the old one stays.
        scope.launch {
            repository.available.drop(1).collect { on ->
                if (!on) clear()
            }
        }
    }

    private suspend fun <T> signedIn(block: suspend () -> ChatResult<T>): ChatResult<T> = repository.signedIn(block)

    private fun <T> kept(store: () -> T): T = repository.kept(store)

    override suspend fun dropFormer(owner: String) = clear()

    override suspend fun signedOut() = clear()

    private fun clear() {
        cardImages.evictAll()
        _pickPlaces.value = null
        _feed.value = null
        _lists.value = emptyList()
        _blocks.value = null
        _actions.value = null
        _places.value = null
        feedAtMs = 0L
    }

    // ─── status and stories ─────────────────────────────────────────

    /** The feed again in a moment (several live events at once fetch once). */
    fun refreshFeedSoon(delayMs: Long = 400L) {
        if (feedJob?.isActive == true) return
        feedJob = repository.launchSignedIn(scope) {
            delay(delayMs)
            refreshFeed()
        }
    }

    /** The feed unless it was fetched within [maxAgeMs]. */
    fun refreshFeedIfStale(maxAgeMs: Long = 60_000L) {
        if (System.currentTimeMillis() - feedAtMs > maxAgeMs) refreshFeedSoon(0L)
    }

    suspend fun refreshFeed(): ChatResult<ChatStatusFeed> = signedIn {
        val f = features
        if (f != null && !f.status && !f.stories) return@signedIn ChatResult.Failed("unsupported", 0)
        val r = api.feed()
        if (r is ChatResult.Ok) {
            kept { _feed.value = r.value }
            feedAtMs = System.currentTimeMillis()
            r.value.me?.status?.let { repository.updateOwnStatus(it) }
        }
        r
    }

    /** The caller's own status: from the feed, else from `GET me`. */
    fun ownStatus(): ChatStatus? = _feed.value?.me?.status ?: repository.profile.value?.status

    suspend fun setStatus(status: ChatStatus): ChatResult<ChatStatus?> = signedIn {
        val r = api.putStatus(status)
        if (r is ChatResult.Ok) {
            val s = r.value?.takeIf { it.text != null || it.preset != ChatStatus.PRESET_NONE } ?: status
            repository.updateOwnStatus(s)
            kept { _feed.update { f -> f?.copy(me = (f.me ?: ChatFeedItem(ChatPerson(0, null, null, null, null), null, emptyList(), false)).copy(status = s)) } }
            refreshFeedSoon()
        }
        r
    }

    suspend fun clearStatus(): ChatResult<Unit> = signedIn {
        val r = api.deleteStatus()
        if (r is ChatResult.Ok) {
            repository.updateOwnStatus(null)
            kept { _feed.update { f -> f?.copy(me = f.me?.copy(status = null)) } }
        }
        r
    }

    /** A text story. */
    suspend fun postTextStory(text: String, bg: String, font: String, visibility: String, userIds: List<Long>, eventMessageId: Long?, durationH: Int? = null): ChatResult<ChatStory?> =
        afterStory(api.postStory(ChatJson14.storyBody(ChatStory.KIND_TEXT, text, bg, font, null, null, null, visibility, userIds, eventMessageId, durationH)))

    /** A photo story (scaled like a chat picture, with its preview). */
    suspend fun postImageStory(uri: Uri, caption: String?, visibility: String, userIds: List<Long>, eventMessageId: Long?, durationH: Int? = null): ChatResult<ChatStory?> = signedIn {
        val limits = repository.profile.value?.limits ?: ChatLimits()
        val clientId = repository.newClientId()
        val img = media.prepareImage(uri, clientId, limits.imageMaxSide, limits.thumbMaxBytes) ?: return@signedIn ChatResult.Failed("unreadable", 0)
        try {
            val thumbId = img.thumb?.let { t -> (api.upload(t, "image/webp") as? ChatResult.Ok)?.value }
            val up = api.upload(img.file, img.mime)
            if (up !is ChatResult.Ok) return@signedIn up.asFailure()
            media.prime(up.value, img.file)
            return@signedIn afterStory(api.postStory(ChatJson14.storyBody(ChatStory.KIND_IMAGE, caption, null, null, up.value, thumbId, null, visibility, userIds, eventMessageId, durationH)))
        } finally {
            media.dropOutboxFiles(img.file.path, img.thumb?.path)
        }
    }

    /** A video story (a frame as preview, length and size). */
    suspend fun postVideoStory(uri: Uri, caption: String?, visibility: String, userIds: List<Long>, eventMessageId: Long?, durationH: Int? = null): ChatResult<ChatStory?> = signedIn {
        val profile = repository.profile.value
        val limits = profile?.limits ?: ChatLimits()
        val clientId = repository.newClientId()
        val prepared = media.prepareFile(uri, clientId, limits.maxBytes, limits.types).getOrElse { e ->
            return@signedIn ChatResult.Failed(
                when ((e as? PrepareException)?.error) {
                    is PrepareError.TooLarge -> "too_large"
                    PrepareError.TypeNotAllowed -> "unsupported_type"
                    else -> "unreadable"
                },
                0,
            )
        }
        val file = media.withPreview(prepared, clientId, thumbs = true, videoMeta = true, thumbMax = limits.thumbMaxBytes, maxSide = limits.thumbMaxSide)
        try {
            val thumbId = file.thumb?.let { t -> (api.upload(t, "image/webp") as? ChatResult.Ok)?.value }
            val up = api.upload(file.file, file.mime)
            if (up !is ChatResult.Ok) return@signedIn up.asFailure()
            return@signedIn afterStory(api.postStory(ChatJson14.storyBody(ChatStory.KIND_VIDEO, caption, null, null, up.value, thumbId, file.video, visibility, userIds, eventMessageId, durationH)))
        } finally {
            media.dropOutboxFiles(file.file.path, file.thumb?.path)
        }
    }

    private fun afterStory(r: ChatResult<ChatStory?>): ChatResult<ChatStory?> {
        if (r is ChatResult.Ok) {
            // At once in "Mein Status" (the feed then confirms it).
            r.value?.let { story ->
                _feed.update { f ->
                    val base = f ?: ChatStatusFeed(emptyList(), null)
                    val me = base.me ?: ChatFeedItem(repository.profile.value?.user ?: ChatPerson(0, null, null, null, null), null, emptyList(), false)
                    base.copy(me = me.copy(stories = (me.stories.filter { it.id != story.id } + story)))
                }
            }
            refreshFeedSoon(0L)
        }
        return r
    }

    suspend fun deleteStory(id: String): ChatResult<Unit> = signedIn {
        val r = api.deleteStory(id)
        if (r is ChatResult.Ok) {
            kept { _feed.update { f -> f?.copy(me = f.me?.copy(stories = f.me!!.stories.filter { it.id != id })) } }
            refreshFeedSoon()
        }
        r
    }

    /** Seen: marked here at once, told to the server once (Messenger 1.25: a contact's WhatsApp status by its own route). */
    fun markSeen(userId: Long, story: ChatStory) {
        if (story.seen) return
        kept { _feed.update { f -> f?.let { ChatStatusLogic.markSeen(it, userId, story.id) } } }
        repository.launchSignedIn(scope) { if (ChatBridgedStatus.isBridgedId(userId)) api.bridgedStatusSeen(story.id) else api.storySeen(story.id) }
    }

    /** Messenger 1.25: an answer or a reaction to a contact's WhatsApp status — a message into the WhatsApp chat. */
    suspend fun replyToBridged(story: ChatStory, text: String?, emoji: String?): ChatResult<Unit> = signedIn {
        val r = api.bridgedStatusReply(story.id, repository.newClientId(), text?.trim()?.takeIf { it.isNotEmpty() }, emoji)
        if (r is ChatResult.Ok) kept { _feed.update { f -> f?.let { ChatStatusLogic.markSeenAnywhere(it, story.id) } } }
        r
    }

    suspend fun viewers(storyId: String): ChatResult<List<ChatStoryViewer>> = signedIn { api.storyViewers(storyId) }

    suspend fun react(story: ChatStory, emoji: String): ChatResult<Unit> = signedIn { api.storyReact(story.id, emoji) }

    /** An answer to [story] of [owner]: a direct message with `replyStory` (the chat is opened or created). */
    suspend fun replyToStory(owner: ChatPerson, story: ChatStory, text: String): ChatResult<ChatMessage> = signedIn {
        val conv = repository.openDirect(owner.userId)
        if (conv !is ChatResult.Ok) return@signedIn conv.asFailure()
        val ref = ChatReplyStory(story.id, owner.userId, story.kind, story.text, story.thumbMediaId ?: story.mediaId.takeIf { story.kind == ChatStory.KIND_IMAGE })
        sendStructured(conv.value.id, ChatMessage.KIND_TEXT, "replyStory", ChatJson14.writeReplyStory(ref), text)
    }

    // ─── preferences ────────────────────────────────────────────────

    /** `PUT prefs` with the 1.4 keys (and the 1.0 ones unchanged). */
    suspend fun putPrefs(prefs14: ChatPrefs14): ChatResult<Unit> = signedIn {
        val body = ChatJson14.writePrefs14(JsonObject(), prefs14)
        // Messenger 1.22: „Wer sieht dein Bild?“ lives in the profile — never send the (perhaps stale) mirror back
        if (repository.profile.value?.avatarInProfile == true) body.getAsJsonObject("privacy")?.remove("avatar")
        val r = api.putPrefsBody(body)
        if (r is ChatResult.Ok) repository.updatePrefs(r.value.first, r.value.second)
        if (r is ChatResult.Ok) ChatResult.Ok(Unit) else r.asFailure()
    }

    // ─── blocks, archive, pins, lists ───────────────────────────────

    suspend fun refreshBlocks(): ChatResult<List<ChatPerson>> = signedIn {
        val r = api.blocks()
        if (r is ChatResult.Ok) kept { _blocks.value = r.value }
        r
    }

    suspend fun block(person: ChatPerson): ChatResult<Unit> = signedIn {
        val r = api.block(person.userId)
        if (r is ChatResult.Ok) kept { _blocks.value = r.value ?: (_blocks.value.orEmpty() + person).distinctBy { p -> p.userId } }
        if (r is ChatResult.Ok) ChatResult.Ok(Unit) else r.asFailure()
    }

    suspend fun unblock(userId: Long): ChatResult<Unit> = signedIn {
        val r = api.unblock(userId)
        if (r is ChatResult.Ok) kept { _blocks.value = r.value ?: _blocks.value?.filter { p -> p.userId != userId } }
        if (r is ChatResult.Ok) ChatResult.Ok(Unit) else r.asFailure()
    }

    fun isBlocked(userId: Long): Boolean = _blocks.value?.any { it.userId == userId } == true

    suspend fun archive(conversationId: Long, archived: Boolean): ChatResult<Unit> = signedIn {
        val r = api.archive(conversationId, archived)
        if (r is ChatResult.Ok) {
            val c = r.value ?: repository.cachedConversation(conversationId)?.copy(archived = archived)
            if (c != null) repository.storeConversation(c)
        }
        if (r is ChatResult.Ok) ChatResult.Ok(Unit) else r.asFailure()
    }

    suspend fun pin(conversationId: Long, messageId: Long, pin: Boolean): ChatResult<Unit> = signedIn {
        val r = if (pin) api.pin(conversationId, messageId) else api.unpin(conversationId, messageId)
        if (r is ChatResult.Ok) {
            val c = r.value
            if (c != null) {
                repository.storeConversation(c)
            } else {
                repository.cachedConversation(conversationId)?.let { cached ->
                    val pinned = if (pin) ChatToolsLogic.pinAdd(cached.pinned, messageId) else cached.pinned - messageId
                    repository.storeConversation(cached.copy(pinned = pinned))
                }
                repository.refreshConversation(conversationId)
            }
        }
        if (r is ChatResult.Ok) ChatResult.Ok(Unit) else r.asFailure()
    }

    suspend fun refreshLists(): ChatResult<List<ChatList>> = signedIn {
        val r = api.lists()
        if (r is ChatResult.Ok) kept { _lists.value = r.value }
        r
    }

    suspend fun saveLists(lists: List<ChatList>): ChatResult<List<ChatList>> = signedIn {
        val before = _lists.value
        kept { _lists.value = lists }
        val r = api.putLists(lists)
        if (r is ChatResult.Ok) kept { _lists.value = r.value } else kept { _lists.value = before }
        r
    }

    // ─── message tools ──────────────────────────────────────────────

    suspend fun export(conversationId: Long): ChatResult<ChatExportPart> = signedIn { api.export(conversationId) }

    suspend fun remind(messageId: Long, atIso: String): ChatResult<Unit> = signedIn { api.remind(messageId, atIso) }

    suspend fun reminders(): ChatResult<List<ChatReminder>> = signedIn { api.reminders() }

    suspend fun deleteReminder(id: String): ChatResult<Unit> = signedIn { api.deleteReminder(id) }

    suspend fun suggest(messageId: Long): ChatResult<ChatSuggestion> = signedIn { api.suggest(messageId) }

    suspend fun toList(messageId: Long, items: List<String>): ChatResult<Unit> = signedIn { api.toList(messageId, items) }

    /** „Termin anlegen“ into Familie's calendar with what the person checked in the form. */
    suspend fun toCalendar(messageId: Long, d: ChatSuggestedEventDraft): ChatResult<Unit> =
        api.toCalendar(messageId, d.title.trim(), java.time.Instant.ofEpochMilli(familieStart(d)).toString(), null, d.allDay)

    /** An all-day date goes as its noon: Familie reads the day in the server's time zone, which may not be the device's. */
    private fun familieStart(d: ChatSuggestedEventDraft, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long =
        if (!d.allDay) d.startMs else java.time.Instant.ofEpochMilli(d.startMs).atZone(zone).toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    /**
     * "In Drive speichern" of [message]'s file. Held back by the virus scan (Messenger 1.11, `423`): the cached message
     * shows the state the refusal tells (no Drive action any more) until `message.update` loads it again.
     */
    suspend fun toDrive(message: ChatMessage, folderId: Long?): ChatResult<String> = signedIn {
        val r = api.toDrive(message.id, folderId)
        ChatToolsLogic.driveRefusal(r, message.media)?.let { refusal ->
            val cached = repository.cachedMessage(message.id) ?: message
            ChatToolsLogic.withScan(cached, refusal)?.let { repository.storeMessages(listOf(it)) }
        }
        r
    }

    /**
     * The places of the choice in the Messenger's forms (Ortsnachricht, Ankunft): with Messenger 1.28 `GET places`
     * (Meine Orte + Familie, sorted by use), before that the Familie places as choices. null until loaded.
     */
    val pickPlaces: StateFlow<List<com.gatecontrol.android.places.PlaceOption>?> = _pickPlaces.asStateFlow()

    /** Messenger 1.28: the forms choose from „Meine Orte“ and keep `place.ref`. */
    val profilePlaces: Boolean get() = features?.profilePlaces == true

    suspend fun refreshPickPlaces(): ChatResult<List<com.gatecontrol.android.places.PlaceOption>> = signedIn {
        if (!profilePlaces) {
            val r = refreshPlaces()
            val opts = (r as? ChatResult.Ok)?.value?.let(com.gatecontrol.android.places.PlaceSources::familie)
            if (opts != null) kept { _pickPlaces.value = opts } else if (_pickPlaces.value == null) kept { _pickPlaces.value = emptyList() }
            return@signedIn if (opts != null) ChatResult.Ok(opts) else ChatResult.Ok(_pickPlaces.value.orEmpty())
        }
        val r = api.pickPlaces()
        if (r is ChatResult.Ok) kept { _pickPlaces.value = r.value }
        else if (_pickPlaces.value == null) kept { _pickPlaces.value = emptyList() }
        r
    }

    suspend fun refreshPlaces(): ChatResult<List<ChatPlace>> = signedIn {
        val r = api.places()
        if (r is ChatResult.Ok) kept { _places.value = r.value }
        else if (_places.value == null) kept { _places.value = emptyList() }
        r
    }

    suspend fun refreshActions(): ChatResult<List<ChatHomeAction>> = signedIn {
        if (features?.actions == false) {
            kept { _actions.value = emptyList() }
            return@signedIn ChatResult.Ok(emptyList())
        }
        val r = api.homeActions()
        if (r is ChatResult.Ok) kept { _actions.value = r.value }
        else if (_actions.value == null) kept { _actions.value = emptyList() }
        r
    }

    // ─── sending structured messages ────────────────────────────────

    /**
     * A message with a 1.4 object ([field] = [obj]): sent directly (not
     * through the outbox — it cannot be shown before the server made it),
     * retried once with the same `clientId` when the network drops.
     */
    suspend fun sendStructured(conversationId: Long, kind: String, field: String, obj: JsonObject, text: String? = null): ChatResult<ChatMessage> = signedIn {
        val clientId = repository.newClientId()
        val body = ChatJson.sendBody(clientId, kind, text?.trim()?.takeIf { it.isNotEmpty() }).apply { add(field, obj) }
        var r = api.send(conversationId, body)
        if (r == ChatResult.Offline) {
            delay(1_500)
            r = api.send(conversationId, body)
        }
        if (r is ChatResult.Ok) repository.storeSent(r.value)
        r
    }

    suspend fun sendPoll(conversationId: Long, question: String, options: List<String>, multi: Boolean, anonymous: Boolean, allowAdd: Boolean, closesAt: String?) = signedIn { sendStructured(conversationId, ChatMessage.KIND_POLL, "poll", ChatJson14.pollSendBody(question, options, multi, anonymous, allowAdd, closesAt)) }

    suspend fun sendEvent(conversationId: Long, event: JsonObject) = signedIn { sendStructured(conversationId, ChatMessage.KIND_EVENT, "event", event) }

    suspend fun sendArrival(conversationId: Long, dest: ChatEventPlace, onArriveActionId: String?, onArrivePlugin: String? = null) = signedIn { sendStructured(conversationId, ChatMessage.KIND_ARRIVAL, "arrival", ChatJson14.arrivalSendBody(dest, onArriveActionId, onArrivePlugin)) }

    suspend fun sendAction(conversationId: Long, mode: String, action: ChatHomeAction, grantTo: Long? = null, until: String? = null) = signedIn { sendStructured(conversationId, ChatMessage.KIND_ACTION, "action", ChatJson14.actionSendBody(mode, action.id, grantTo, until, action.plugin)) }

    // ─── actions on messages ────────────────────────────────────────

    /** The changed message stored when the answer carries it; else its change is fetched. */
    private suspend fun afterMessage(conversationId: Long, r: ChatResult<ChatMessage?>): ChatResult<Unit> = signedIn {
        if (r is ChatResult.Ok) {
            val m = r.value
            if (m != null) repository.storeMessages(listOf(m)) else repository.fetchChanged(conversationId)
            return@signedIn ChatResult.Ok(Unit)
        }
        r.asFailure()
    }

    suspend fun vote(m: ChatMessage, optionIds: List<String>) = signedIn { afterMessage(m.conversationId, api.vote(m.id, optionIds)) }

    suspend fun addOption(m: ChatMessage, text: String) = signedIn { afterMessage(m.conversationId, api.addOption(m.id, text)) }

    suspend fun closePoll(m: ChatMessage) = signedIn { afterMessage(m.conversationId, api.closePoll(m.id)) }

    suspend fun nudge(m: ChatMessage) = signedIn { afterMessage(m.conversationId, api.nudge(m.id)) }

    suspend fun rsvp(m: ChatMessage, answer: String?, guests: Int?) = signedIn { afterMessage(m.conversationId, api.rsvp(m.id, answer, guests)) }

    suspend fun checklist(m: ChatMessage, itemId: String, done: Boolean) = signedIn { afterMessage(m.conversationId, api.checklist(m.id, itemId, done)) }

    suspend fun cancelEvent(m: ChatMessage) = signedIn { afterMessage(m.conversationId, api.patchEvent(m.id, JsonObject().apply { addProperty("cancelled", true) })) }

    /** → whether the destination is reached now (then the message is fetched again). */
    suspend fun arrivalPosition(conversationId: Long, messageId: Long, body: JsonObject): ChatResult<Boolean> = signedIn {
        val r = api.arrivalPosition(messageId, body)
        if (r is ChatResult.Ok && r.value) repository.fetchChanged(conversationId)
        r
    }

    suspend fun arrivalStop(conversationId: Long, messageId: Long) = signedIn { afterMessage(conversationId, api.arrivalStop(messageId)) }

    /** A run's answer: the message stored; a run that did not work answers its text ([ChatRunResult.ok] false). */
    private suspend fun afterRun(conversationId: Long, r: ChatResult<ChatRunResult>): ChatResult<ChatRunResult> = signedIn {
        if (r is ChatResult.Ok) {
            val m = r.value.message
            if (m != null) repository.storeMessages(listOf(m)) else repository.fetchChanged(conversationId)
        }
        r
    }

    suspend fun actionRun(m: ChatMessage, actionId: String? = null, plugin: String? = null) = signedIn { afterRun(m.conversationId, api.actionRun(m.id, actionId, plugin)) }

    suspend fun actionApprove(m: ChatMessage) = signedIn { afterRun(m.conversationId, api.actionApprove(m.id)) }

    suspend fun actionDeny(m: ChatMessage) = signedIn { afterRun(m.conversationId, api.actionDeny(m.id)) }

    /** A plugin card's picture (base64), cached in memory. */
    suspend fun cardImage(messageId: Long): String? {
        cardImages.get(messageId)?.let { return it }
        val r = api.cardImage(messageId)
        return (r as? ChatResult.Ok)?.value?.also { cardImages.put(messageId, it) }
    }

    /** The cached message [id] (an arrival being shared). */
    suspend fun message(id: Long): ChatMessage? = repository.cachedMessage(id)

    /** Files of a chat export (text) written for sharing. */
    fun exportFile(dir: File, name: String, text: String): File? = runCatching {
        dir.mkdirs()
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }?.forEach { it.delete() }
        File(dir, ChatMime.safeName(name, "txt")).apply { writeText(text) }
    }.onFailure { Timber.w("Chats: export not written (%s)", it.javaClass.simpleName) }.getOrNull()
}

/** Pure helpers of the message tools. Unit-tested. */
object ChatToolsLogic {
    const val MAX_PINS = 3

    /**
     * "In Drive speichern" (`to-drive`) refused because the virus scan holds the file back (Messenger 1.11): `423
     * quarantined | scan_pending | scan_blocked` (the host's `ERR_MEDIA_*` of the hand-over arrive as the same codes)
     * — the refusal, with the find the message already knows ([media]); null for any other result.
     */
    fun driveRefusal(r: ChatResult<*>, media: ChatMedia?): ScanRefusal? {
        val f = r as? ChatResult.Failed ?: return null
        val code = MediaScanJson.heldBack(f.code) ?: return null
        val finding = media?.scan?.takeIf { code == MediaScanJson.QUARANTINED && it.state == MediaScan.INFECTED }?.finding
        return ScanRefusal(code, f.http, finding = finding)
    }

    /** [m] with the state [refusal] tells about its file (blocked: no preview); null when there is nothing to change. */
    fun withScan(m: ChatMessage, refusal: ScanRefusal): ChatMessage? {
        val media = m.media ?: return null
        val scan = MediaScanJson.scanOf(refusal)?.let { s -> s.copy(finding = s.finding ?: media.scan?.takeIf { it.state == s.state }?.finding) } ?: return null
        if (media.scan == scan) return null
        return m.copy(media = media.copy(scan = scan, thumbId = media.thumbId.takeIf { !scan.blocked }))
    }

    /** [messageId] pinned: at the end, the oldest dropped beyond [MAX_PINS]. */
    fun pinAdd(pinned: List<Long>, messageId: Long): List<Long> = (pinned - messageId + messageId).takeLast(MAX_PINS)

    /** Conversations of the list [listId] among [conversations] (null list id: all). */
    fun inList(conversations: List<ChatConversation>, lists: List<ChatList>, listId: String?): List<ChatConversation> {
        if (listId == null) return conversations
        val ids = lists.firstOrNull { it.id == listId }?.conversationIds?.toSet() ?: return emptyList()
        return conversations.filter { it.id in ids }
    }

    /** [list] with [conversationId] added or removed. */
    fun toggle(list: ChatList, conversationId: Long): ChatList =
        list.copy(conversationIds = if (conversationId in list.conversationIds) list.conversationIds - conversationId else list.conversationIds + conversationId)

    /** A new list id (not in [existing]). */
    fun newListId(existing: List<ChatList>, nowMs: Long): String {
        var n = nowMs % 1_000_000_000L
        val ids = existing.map { it.id }.toSet()
        while ("l$n" in ids) n++
        return "l$n"
    }

    /** File name of a chat export: "Chat-Anna-2026-10-18.txt". */
    fun exportName(title: String, date: java.time.LocalDate): String {
        val safe = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-').take(40).ifEmpty { "Chat" }
        return "Chat-$safe-$date.txt"
    }
}
