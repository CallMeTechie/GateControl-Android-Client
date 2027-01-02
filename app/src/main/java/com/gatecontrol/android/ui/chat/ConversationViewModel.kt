package com.gatecontrol.android.ui.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.chat.ChatConversation
import com.gatecontrol.android.chat.ChatGap
import com.gatecontrol.android.chat.ChatJump
import com.gatecontrol.android.chat.ChatLocation
import com.gatecontrol.android.chat.ChatMediaStore
import com.gatecontrol.android.chat.ChatMessage
import com.gatecontrol.android.chat.actions
import com.gatecontrol.android.chat.arrival
import com.gatecontrol.android.chat.events
import com.gatecontrol.android.chat.msgTools
import com.gatecontrol.android.chat.polls
import com.gatecontrol.android.chat.ChatMime
import com.gatecontrol.android.chat.ChatPreview
import com.gatecontrol.android.chat.ChatProfile
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.chat.ChatResult
import com.gatecontrol.android.chat.ChatShareHandover
import com.gatecontrol.android.chat.ChatTimeline
import com.gatecontrol.android.chat.PrepareError
import com.gatecontrol.android.chat.PrepareException
import com.gatecontrol.android.chat.SharePayload
import com.gatecontrol.android.chat.TimelineItem
import com.gatecontrol.android.chat.VoicePlayer
import com.gatecontrol.android.chat.VoiceRecorder
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.familie.FamilieGeocoder
import com.gatecontrol.android.location.DeviceLocator
import com.gatecontrol.android.location.LocateResult
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import kotlin.math.roundToInt

data class ConversationUiState(
    val conversationId: Long? = null,
    val conversation: ChatConversation? = null,
    val items: List<TimelineItem> = emptyList(),
    val profile: ChatProfile? = null,
    /** Users typing now (without the caller). */
    val typing: List<Long> = emptyList(),
    val hasOlder: Boolean = true,
    val loadingOlder: Boolean = false,
    val replyTo: ChatMessage? = null,
    val editing: ChatMessage? = null,
    /** Shared from another app, waiting for "Senden". */
    val shared: SharePayload? = null,
    val busy: Boolean = false,
    val searchResults: List<ChatMessage>? = null,
    val searching: Boolean = false,
    val loaded: Boolean = false,
    /** The conversation is gone for the caller (left, removed). */
    val gone: Boolean = false,
    /** Messenger 1.14, a chat over a bridge: the contacts typing now (null: nobody). */
    val contactTyping: List<String?>? = null,
    /** The services whose "Chat über …" note was read on this device (then only the thin strip shows). */
    val bridgeSeen: Set<String> = emptySet(),
    /** Messenger 1.21: the chat of a person — the cached views of its ways (bubbles, ticks, composer of each way). */
    val ways: Map<Long, ChatConversation> = emptyMap(),
    /** Messenger 1.21: the source chip picked (`gatecontrol`, `whatsapp`; null: „Alle“). */
    val source: String? = null,
) {
    val myId: Long? get() = profile?.user?.userId

    /** Messenger 1.21: the person this chat is (its entry), else null. */
    val person: com.gatecontrol.android.chat.ChatMergedPerson? get() = conversation?.person?.takeIf { it.conversationId == conversation.id }

    /** The conversation of [m]'s way (a person's chat), else this chat. */
    fun conversationOf(m: ChatMessage): ChatConversation? = if (person != null) ways[m.conversationId] ?: conversation else conversation

    /**
     * The conversation the composer writes to: in a person's chat the way of the answer (the server's `person.reply`, an
     * answer to a message its way) as far as its view is cached, else this chat.
     */
    val composer: ChatConversation?
        get() {
            val p = person ?: return conversation
            return ways[com.gatecontrol.android.chat.ChatPeople.sendTo(p, replyTo)] ?: conversation
        }
}

/** One-shot notices of the conversation screen. */
sealed interface ConversationNotice {
    data class Error(val code: String?) : ConversationNotice
    data class PrepareFailed(val error: PrepareError) : ConversationNotice
    data class Location(val result: LocateResult) : ConversationNotice
    data object RecordingFailed : ConversationNotice
    data object Left : ConversationNotice
    /** Messenger 1.14: a message of a bridged chat failed again ([reason] of the bridge). */
    data class NotSent(val reason: String?) : ConversationNotice
    /** Messenger 1.17: "Laden" of a file of the older history was refused ([code]; `invalid`: nothing to fetch any more). */
    data class FetchFailed(val code: String?) : ConversationNotice
    /** Messenger 1.4: a short confirmation (string resource). */
    data class Done(val res: Int, val arg: String? = null) : ConversationNotice
    /** A live arrival was sent: start sharing the position. */
    data class ArrivalStarted(val messageId: Long, val label: String, val conversationId: Long? = null) : ConversationNotice
    /** Messenger 1.11: "In Drive speichern" refused, the virus scan holds the file back ([code] as `heldBack` reads it). */
    data class DriveHeldBack(val code: String, val finding: String?) : ConversationNotice
    /** Messenger 1.20: reacting in channels is off — the bridge ([label]) refused a reaction. */
    data class ReactionsOff(val label: String) : ConversationNotice
}

/**
 * One conversation: its messages (cache + outbox) with day separators and
 * ticks, catching up when it opens, sending (text, pictures, files, voice,
 * location — all through the outbox), replies, edits, deletions,
 * reactions, read marks, "schreibt …", `active` while visible and search.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ConversationViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ChatRepository,
    private val media: ChatMediaStore,
    private val extras: com.gatecontrol.android.chat.ChatExtrasRepository,
    private val device: com.gatecontrol.android.chat.ChatDeviceSettings,
    private val bridgeHints: com.gatecontrol.android.chat.ChatBridgeHints,
    private val calendars: com.gatecontrol.android.chat.ChatCalendarTargets,
) : ViewModel() {
    /** Everything done here — a picture still being prepared, a message — belongs to the sign-in the chat was opened under. */
    private val signIn = repository.signInNow().asContext()


    /** Messenger 1.4: home actions, Familie places and this device's chat settings. */
    val homeActions: StateFlow<List<com.gatecontrol.android.chat.ChatHomeAction>?> = extras.actions
    val places: StateFlow<List<com.gatecontrol.android.chat.ChatPlace>?> = extras.places
    /** Messenger 1.28: the places of the shared choice (Meine Orte + Familie); used only with [profilePlaces]. */
    val pickPlaces: StateFlow<List<com.gatecontrol.android.places.PlaceOption>?> = extras.pickPlaces
    val profilePlaces: Boolean get() = extras.profilePlaces
    val deviceConfig: StateFlow<com.gatecontrol.android.chat.ChatDeviceConfig> = device.config
    val wallpaperFile: File get() = device.wallpaperFile
    private val _richBusy = MutableStateFlow(false)
    /** A poll, event, arrival or action is being sent (its editor waits). */
    val richBusy: StateFlow<Boolean> = _richBusy

    private val id = MutableStateFlow<Long?>(null)
    private val hasOlder = MutableStateFlow(true)
    private val loadingOlder = MutableStateFlow(false)
    private val replyTo = MutableStateFlow<ChatMessage?>(null)
    private val editing = MutableStateFlow<ChatMessage?>(null)
    private val shared = MutableStateFlow<SharePayload?>(null)
    private val busy = MutableStateFlow(false)
    private val search = MutableStateFlow<List<ChatMessage>?>(null)
    private val searching = MutableStateFlow(false)
    private val loaded = MutableStateFlow(false)
    private val now = MutableStateFlow(System.currentTimeMillis())

    private val notices = Channel<ConversationNotice>(Channel.BUFFERED)
    val notice: Flow<ConversationNotice> = notices.receiveAsFlow()

    val recorder = VoiceRecorder(context)
    val player = VoicePlayer()

    private val conversation = id.filterNotNull().flatMapLatest { repository.conversation(it) }
    private val conversationNow = conversation.stateInNull()

    /** Messenger 1.21: the ways of the person this chat is (null: a chat of its own). */
    private val wayIds: Flow<List<Long>?> = conversationNow
        .map { c -> c?.person?.takeIf { it.conversationId == c.id }?.wayIds?.sorted() }
        .distinctUntilChanged()
    private val older = MutableStateFlow<Set<Long>>(emptySet())
    private val source = MutableStateFlow<String?>(null)

    /** Where this chat is a way of a person with another lead: that lead (the screen shows the person instead). */
    private val _redirect = MutableStateFlow<Long?>(null)
    val redirect: StateFlow<Long?> = _redirect

    private val messages = combine(id, wayIds) { i, w -> i to w }.distinctUntilChanged().flatMapLatest { (i, w) ->
        when {
            i == null -> flowOf(emptyList())
            w != null -> repository.personMessages(w)
            else -> repository.messages(i)
        }
    }
    private val outbox = combine(id, wayIds) { i, w -> i to w }.distinctUntilChanged().flatMapLatest { (i, w) ->
        when {
            i == null -> flowOf(emptyList())
            w != null -> repository.personOutbox(w)
            else -> repository.outbox(i)
        }
    }
    private val ways = wayIds.flatMapLatest { w -> if (w == null) flowOf(emptyMap()) else repository.wayConversations(w) }
    private val gaps = combine(id, wayIds) { i, w -> i to w }.distinctUntilChanged().flatMapLatest { (i, w) -> if (i == null || w != null) flowOf(emptyList()) else repository.gaps(i) }
    private val fillingGap = MutableStateFlow<ChatGap?>(null)

    private data class Ui(val replyTo: ChatMessage?, val editing: ChatMessage?, val shared: SharePayload?, val busy: Boolean, val bridgeSeen: Set<String>)
    private data class People(val ways: Map<Long, ChatConversation>, val older: Set<Long>, val source: String?)
    private data class Live(val profile: ChatProfile?, val typing: Map<Long, Map<Long, Long>>, val contactTyping: Map<Long, com.gatecontrol.android.chat.ChatContactTyping>, val nowMs: Long)
    private data class Paging(val hasOlder: Boolean, val loadingOlder: Boolean, val loaded: Boolean)

    private val ui = combine(replyTo, editing, shared, busy, bridgeHints.seen) { r, e, s, b, seen -> Ui(r, e, s, b, seen) }
    private val paging = combine(hasOlder, loadingOlder, loaded) { h, l, d -> Paging(h, l, d) }
    private val searchState = combine(search, searching) { r, s -> r to s }

    val uiState: StateFlow<ConversationUiState> = combine(
        combine(id, conversationNow, messages, outbox, gaps) { i, c, m, o, g -> Quad(i, c, m, o, g) },
        combine(repository.profile, repository.typing, repository.contactTyping, now) { p, t, ct, n -> Live(p, t, ct, n) },
        ui,
        combine(paging, combine(ways, older, source) { w, o, s -> People(w, o, s) }) { pg, pp -> pg to pp },
        combine(searchState, repository.dropped) { s, d -> s to d },
    ) { (cid, c, msgs, pend, gapList), (profile, typing, contactTyping, nowMs), u, (pg, people), (search, dropped) ->
        val (results, isSearching) = search
        // Messenger 1.21: the chat of a person — the ways mixed by time, the source chip, each way's ticks and typing
        val person = c?.person?.takeIf { it.conversationId == c.id }
        val only = person?.let { com.gatecontrol.android.chat.ChatPeople.waysOf(it, people.source) }
        val shown = if (person != null) com.gatecontrol.android.chat.ChatPeople.timeline(msgs, people.older, only) else msgs
        val waiting = if (only != null) pend.filter { it.conversationId in only } else pend
        val typingIds = person?.wayIds ?: listOfNotNull(cid)
        ConversationUiState(
            conversationId = cid,
            conversation = c,
            items = ChatTimeline.build(shown, waiting, c, gaps = gapList, byTime = person != null, ways = people.ways),
            profile = profile,
            typing = typingIds.flatMap { ChatTimeline.typingNow(typing, it, profile?.user?.userId, nowMs) }.distinct(),
            hasOlder = if (person != null) (if (only != null) people.older.intersect(only) else people.older).isNotEmpty() else pg.hasOlder,
            loadingOlder = pg.loadingOlder,
            replyTo = u.replyTo,
            editing = u.editing,
            shared = u.shared,
            busy = u.busy,
            searchResults = results,
            searching = isSearching,
            loaded = pg.loaded || msgs.isNotEmpty(),
            gone = cid != null && cid in dropped,
            contactTyping = typingIds.firstNotNullOfOrNull { ChatTimeline.contactsTypingNow(contactTyping, it, nowMs) },
            bridgeSeen = u.bridgeSeen,
            ways = people.ways,
            source = people.source,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConversationUiState())

    private data class Quad(
        val id: Long?,
        val c: ChatConversation?,
        val m: List<ChatMessage>,
        val o: List<com.gatecontrol.android.chat.ChatPending>,
        val g: List<ChatGap>,
    )

    private fun Flow<ChatConversation?>.stateInNull(): StateFlow<ChatConversation?> = stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @Volatile private var visible = false

    init {
        viewModelScope.launch(signIn) {
            while (isActive) {
                delay(1_000)
                now.value = System.currentTimeMillis()
            }
        }
        // Messenger 1.21: this chat is a person (now): each way catches up, which of them have older messages
        viewModelScope.launch(signIn) {
            wayIds.collect { w ->
                if (w == null) {
                    older.value = emptySet()
                    return@collect
                }
                older.value = repository.olderWays(w)
                conversationNow.value?.let { repository.openPerson(it) }
                older.value = repository.olderWays(w)
                loaded.value = true
                if (visible) setVisible(true)
            }
        }
    }

    /** Messenger 1.21: a source chip — only the messages of one kind of way (null: „Alle“). */
    fun setSource(way: String?) {
        source.value = way
    }

    /** Shows conversation [conversationId] (idempotent); [share] takes what was shared from another app. */
    fun bind(conversationId: Long, share: Boolean = false) {
        if (share) ChatShareHandover.take()?.let { shared.value = it }
        if (id.value == conversationId) return
        id.value = conversationId
        replyTo.value = null
        editing.value = null
        search.value = null
        loaded.value = false
        viewModelScope.launch(signIn) {
            hasOlder.value = repository.hasOlder(conversationId)
            val cached = repository.cachedConversation(conversationId)
            when {
                cached == null -> repository.refreshConversation(conversationId)
                // a bridged chat stored with a link that was not well (abgemeldet, nicht erreichbar, …): asked again, so
                // the bar does not hold on to a state that is long gone
                com.gatecontrol.android.chat.ChatBridgeChat.recheck(cached) ->
                    cached.person?.let { repository.refreshPerson(it.id) } ?: repository.refreshConversation(conversationId)
            }
            if (repository.profile.value == null) repository.refreshProfile()
            // Messenger 1.21: a way of a person (a push, a shortcut) — the person opens
            if (com.gatecontrol.android.chat.ChatPeople.on(repository.profile.value?.features)) {
                repository.personLeadOf(conversationId)?.takeIf { it != conversationId }?.let {
                    _redirect.value = it
                    return@launch
                }
            }
            // a person's chat catches up per way ([wayIds])
            if (repository.cachedConversation(conversationId)?.person?.conversationId == conversationId) return@launch
            repository.openConversation(conversationId)
            hasOlder.value = repository.hasOlder(conversationId)
            loaded.value = true
        }
    }

    /** Visible on screen (resumed): `active` pings, no notifications for it. */
    fun setVisible(visible: Boolean) {
        this.visible = visible
        val cid = id.value ?: return
        if (_redirect.value != null) return
        val p = uiState.value.person ?: conversationNow.value?.person?.takeIf { it.conversationId == cid }
        if (visible) {
            repository.opened(cid)
            if (p != null) repository.setActivePerson(cid, p.wayIds) else repository.setActive(cid)
            viewModelScope.launch(signIn) { if (p != null) markPersonRead() else repository.markRead(cid) }
        } else if (repository.activeConversation.value == cid) {
            repository.setActive(null)
        }
    }

    /** Messenger 1.21: everything up to the newest message shown is read — on every way (only in „Alle“). */
    private suspend fun markPersonRead() {
        val c = conversationNow.value ?: return
        if (source.value != null) return
        val newest = uiState.value.items.lastOrNull { it is TimelineItem.Message }?.let { (it as TimelineItem.Message).message.id } ?: return
        repository.markPersonRead(c, newest)
    }

    /** The newest message is on screen: read. */
    fun onNewestVisible() {
        val cid = id.value ?: return
        if (repository.activeConversation.value != cid) return
        val c = uiState.value.conversation ?: return
        if (c.unread > 0) viewModelScope.launch(signIn) { if (uiState.value.person != null) markPersonRead() else repository.markRead(cid) }
    }

    fun loadOlder() {
        val cid = id.value ?: return
        if (loadingOlder.value || !uiState.value.hasOlder) return
        val st = uiState.value
        val p = st.person
        loadingOlder.value = true
        viewModelScope.launch(signIn) {
            if (p != null) {
                // Messenger 1.21: the way whose oldest cached message is the newest loads its older page
                val only = com.gatecontrol.android.chat.ChatPeople.waysOf(p, st.source)
                val cand = if (only != null) older.value.intersect(only) else older.value
                val msgs = st.items.mapNotNull { (it as? TimelineItem.Message)?.message }
                val way = com.gatecontrol.android.chat.ChatPeople.nextOlder(msgs, cand)
                if (way != null) {
                    val r = repository.loadOlder(way)
                    if (r is ChatResult.Ok && !r.value) older.value = older.value - way
                }
            } else {
                when (val r = repository.loadOlder(cid)) {
                    is ChatResult.Ok -> hasOlder.value = r.value
                    else -> Unit
                }
            }
            loadingOlder.value = false
        }
    }

    /** Messages of [gap] (scrolled to after a jump far back); one load at a time. */
    fun fillGap(gap: ChatGap) {
        val cid = id.value ?: return
        if (fillingGap.value != null) return
        fillingGap.value = gap
        viewModelScope.launch(signIn) {
            try {
                val r = repository.fillGap(cid, gap)
                if (r !is ChatResult.Ok) notices.trySend(ConversationNotice.Error(codeOf(r)))
            } finally {
                fillingGap.value = null
            }
        }
    }

    /** A gap is loading (its row shows progress). */
    val gapLoading: StateFlow<ChatGap?> = fillingGap

    /**
     * Brings message [messageId] (search result, quoted message) into the
     * conversation, loading it with its neighbours when it is not cached.
     */
    suspend fun jumpTo(messageId: Long): ChatResult<ChatJump> {
        val cid = id.value ?: return ChatResult.NotConfigured
        // Messenger 1.21: the mixed history has no holes — a message further back loads by scrolling up
        if (uiState.value.person != null) {
            val shown = uiState.value.items.any { it is TimelineItem.Message && it.message.id == messageId }
            return ChatResult.Ok(if (shown) ChatJump.Found else ChatJump.Unsupported)
        }
        val r = repository.jumpTo(cid, messageId)
        if (r is ChatResult.Ok) hasOlder.value = repository.hasOlder(cid)
        return r
    }

    /**
     * The conversation a message goes to: this chat — or, in a person's chat (Messenger 1.21), the way the server names
     * for the answer (`person.reply`), an answer to a message back over that message's way.
     */
    private fun target(reply: ChatMessage? = replyTo.value): Long? {
        val cid = id.value ?: return null
        val p = uiState.value.person ?: return cid
        return com.gatecontrol.android.chat.ChatPeople.sendTo(p, reply)
    }

    fun onTyping(text: String) {
        val cid = target() ?: return
        if (text.isBlank()) repository.typingStop(cid) else repository.typingPing(cid)
    }

    fun startReply(m: ChatMessage) {
        editing.value = null
        replyTo.value = m
    }

    fun cancelReply() {
        replyTo.value = null
    }

    fun startEdit(m: ChatMessage) {
        replyTo.value = null
        editing.value = m
    }

    fun cancelEdit() {
        editing.value = null
    }

    /** Sends [text] (or saves the edit). Returns true when the composer may be cleared. */
    fun send(text: String): Boolean {
        val cid = id.value ?: return false
        val edit = editing.value
        if (edit != null) {
            if (text.isBlank() && edit.kind == ChatMessage.KIND_TEXT) return false
            editing.value = null
            viewModelScope.launch(signIn) {
                val r = repository.edit(edit, text)
                if (r !is ChatResult.Ok) notices.trySend(ConversationNotice.Error(codeOf(r)))
            }
            return true
        }
        if (text.isBlank()) return false
        val to = target() ?: cid
        val reply = replyTo.value?.id
        replyTo.value = null
        viewModelScope.launch(signIn) { repository.sendText(to, text, reply) }
        return true
    }

    /**
     * Pictures and videos from the photo picker: pictures scaled with a
     * preview, videos as files (with frame, length and size when the
     * server takes them).
     */
    fun sendImages(uris: List<Uri>, caption: String?) {
        val (videos, pictures) = uris.partition { ChatPreview.isVideo(runCatching { context.contentResolver.getType(it) }.getOrNull()) }
        if (videos.isNotEmpty()) sendFiles(videos, if (pictures.isEmpty()) caption else null)
        if (pictures.isNotEmpty()) sendPictures(pictures, caption)
    }

    private fun sendPictures(uris: List<Uri>, caption: String?) {
        val cid = target() ?: return
        // Messenger 1.4 settings: "Original" sends pictures unchanged as files.
        val side = com.gatecontrol.android.chat.ChatQuality.maxSide(device.config.value.sendQuality, uiState.value.profile?.limits?.imageMaxSide ?: 2048)
        if (side == null && uiState.value.profile?.features?.files != false) {
            sendFiles(uris, caption)
            return
        }
        // Messenger 1.15: a chat over a bridge takes pictures only where the service does (they go as WebP, which
        // WhatsApp takes); refused here instead of by the server's `409 bridge_media_type`
        if (!bridgeTakes(ChatMessage.KIND_IMAGE, com.gatecontrol.android.chat.PREPARED_IMAGE_MIME)) {
            notices.trySend(ConversationNotice.Error(com.gatecontrol.android.chat.ChatBridgeChat.MEDIA_TYPE))
            return
        }
        val limits = uiState.value.profile?.limits?.let { l -> side?.let { l.copy(imageMaxSide = it) } ?: l }
        val reply = replyTo.value?.id
        replyTo.value = null
        viewModelScope.launch(signIn) {
            busy.value = true
            uris.forEachIndexed { i, uri ->
                val clientId = repository.newClientId()
                val img = media.prepareImage(uri, clientId, limits?.imageMaxSide ?: 2048, limits?.thumbMaxBytes ?: 65_536)
                if (img == null) {
                    notices.trySend(ConversationNotice.PrepareFailed(PrepareError.Unreadable))
                } else {
                    val max = limits?.maxBytes
                    if (max != null && img.file.length() > max) {
                        media.dropOutboxFiles(img.file.path, img.thumb?.path)
                        notices.trySend(ConversationNotice.PrepareFailed(PrepareError.TooLarge(max)))
                    } else {
                        repository.sendImage(cid, img, if (i == 0) caption else null, if (i == 0) reply else null, clientId)
                    }
                }
            }
            busy.value = false
        }
    }

    /** A photo taken with the camera app ([path] in `cache/camera`): scaled and sent like a picked one. */
    fun sendCameraPhoto(path: String, caption: String?) {
        val cid = target() ?: return
        val file = media.cameraFile(path) ?: run {
            notices.trySend(ConversationNotice.PrepareFailed(PrepareError.Unreadable))
            return
        }
        val limits = uiState.value.profile?.limits
        if (!bridgeTakes(ChatMessage.KIND_IMAGE, com.gatecontrol.android.chat.PREPARED_IMAGE_MIME)) {
            file.delete()
            notices.trySend(ConversationNotice.Error(com.gatecontrol.android.chat.ChatBridgeChat.MEDIA_TYPE))
            return
        }
        val reply = replyTo.value?.id
        replyTo.value = null
        viewModelScope.launch(signIn) {
            busy.value = true
            try {
                val clientId = repository.newClientId()
                val img = media.prepareImage(Uri.fromFile(file), clientId, limits?.imageMaxSide ?: 2048, limits?.thumbMaxBytes ?: 65_536)
                val max = limits?.maxBytes
                when {
                    img == null -> notices.trySend(ConversationNotice.PrepareFailed(PrepareError.Unreadable))
                    max != null && img.file.length() > max -> {
                        media.dropOutboxFiles(img.file.path, img.thumb?.path)
                        notices.trySend(ConversationNotice.PrepareFailed(PrepareError.TooLarge(max)))
                    }
                    else -> repository.sendImage(cid, img, caption, reply, clientId)
                }
            } finally {
                // The full-size original is not kept: the scaled copy is in the outbox.
                file.delete()
                busy.value = false
            }
        }
    }

    /** A new target file for the camera app and its content URI. */
    fun newCameraTarget(): Pair<File, Uri>? = runCatching { media.newCameraTarget() }.getOrNull()

    /**
     * Any file (SAF, videos of the photo picker, shared files); pictures
     * picked as files are sent as files. Videos get a frame, their length
     * and size, PDFs their first page as preview — only for servers that
     * take them (`file_thumbs`, `video_meta`; older ones get the file alone).
     */
    fun sendFiles(uris: List<Uri>, caption: String? = null) {
        val cid = target() ?: return
        val profile = uiState.value.profile
        val limits = profile?.limits
        val features = profile?.features
        val reply = replyTo.value?.id
        replyTo.value = null
        viewModelScope.launch(signIn) {
            busy.value = true
            uris.forEachIndexed { i, uri ->
                val clientId = repository.newClientId()
                media.prepareFile(uri, clientId, limits?.maxBytes, limits?.types.orEmpty())
                    .onSuccess { f ->
                        // Messenger 1.15, a chat over a bridge: only a type the service takes (e.g. a video only as MP4)
                        if (!bridgeTakes(ChatMessage.KIND_FILE, f.mime)) {
                            media.dropOutboxFiles(f.file.path, f.thumb?.path)
                            notices.trySend(ConversationNotice.Error(com.gatecontrol.android.chat.ChatBridgeChat.MEDIA_TYPE))
                            return@onSuccess
                        }
                        val file = media.withPreview(
                            f, clientId,
                            thumbs = ChatPreview.wantsThumb(f.mime, features),
                            videoMeta = features?.videoMeta == true,
                            thumbMax = limits?.thumbMaxBytes ?: 65_536,
                            maxSide = limits?.thumbMaxSide ?: ChatPreview.THUMB_MAX_SIDE,
                        )
                        repository.sendFile(cid, file, if (i == 0) caption else null, if (i == 0) reply else null, clientId)
                    }
                    .onFailure { e -> notices.trySend(ConversationNotice.PrepareFailed((e as? PrepareException)?.error ?: PrepareError.Unreadable)) }
            }
            busy.value = false
        }
    }

    /** What was shared from another app: pictures as pictures, the rest as files, the text into the composer. */
    fun sendShared() {
        val payload = shared.value ?: return
        shared.value = null
        val files = payload.files
        val (images, others) = files.partition { ChatMime.kindOf(it.mime) == ChatMessage.KIND_IMAGE }
        if (images.isNotEmpty()) sendPictures(images.map { Uri.fromFile(File(it.path)) }, null)
        if (others.isNotEmpty()) sendFiles(others.map { Uri.fromFile(File(it.path)) })
    }

    fun dropShared() {
        shared.value?.files?.forEach { File(it.path).delete() }
        shared.value = null
    }

    // ─── voice ──────────────────────────────────────────────────────

    private var voiceClientId: String? = null

    fun startRecording(): Boolean {
        if (id.value == null) return false
        val clientId = repository.newClientId()
        voiceClientId = clientId
        val maxMs = ((uiState.value.profile?.limits?.maxVoiceS ?: 120) * 1000L)
        val ok = recorder.start(File(media.outboxDir, "$clientId.m4a"), maxMs) { finishRecording() }
        if (!ok) notices.trySend(ConversationNotice.RecordingFailed)
        return ok
    }

    fun finishRecording() {
        val cid = target() ?: return
        val take = recorder.finish() ?: return
        val clientId = voiceClientId ?: return
        voiceClientId = null
        if (!bridgeTakes(ChatMessage.KIND_VOICE, take.mime)) {
            take.file.delete()
            notices.trySend(ConversationNotice.Error(com.gatecontrol.android.chat.ChatBridgeChat.MEDIA_TYPE))
            return
        }
        val reply = replyTo.value?.id
        replyTo.value = null
        viewModelScope.launch(signIn) { repository.sendVoice(cid, take.file, take.mime, take.durationMs, take.waveform, reply, clientId) }
    }

    /** A file of [kind] and [mime] may go into this chat (a chat over a bridge: what the service takes, Messenger 1.15). */
    private fun bridgeTakes(kind: String, mime: String?): Boolean =
        com.gatecontrol.android.chat.ChatBridgeChat.mediaOk(uiState.value.composer, kind, mime)

    fun cancelRecording() {
        recorder.cancel()
        voiceClientId = null
    }

    /** Plays (or pauses) the voice message [m]. */
    fun togglePlay(m: ChatMessage) {
        val mediaId = m.media?.takeIf { !it.blocked }?.id ?: return
        viewModelScope.launch(signIn) {
            val f = media.file(mediaId)
            if (f == null) notices.trySend(ConversationNotice.Error("offline")) else player.toggle("m:${m.id}", f)
        }
    }

    fun togglePlayLocal(clientId: String, path: String) {
        player.toggle("c:$clientId", File(path))
    }

    // ─── location ───────────────────────────────────────────────────

    /** One-off position as a message (after the permission was granted). */
    /** [to]: Messenger 1.27 — the GateControl way when the way of the text takes no location (null: the way of the text). */
    fun sendLocation(to: Long? = null) {
        val cid = to ?: target() ?: return
        val reply = replyTo.value?.id
        viewModelScope.launch(signIn) {
            busy.value = true
            when (val r = DeviceLocator.locate(context)) {
                is LocateResult.Fix -> {
                    replyTo.value = null
                    val loc = r.location
                    val label = runCatching { FamilieGeocoder.address(context, loc.latitude, loc.longitude) }.getOrNull()
                    repository.sendLocation(
                        cid,
                        ChatLocation(loc.latitude, loc.longitude, label, if (loc.hasAccuracy()) loc.accuracy.roundToInt() else null),
                        reply,
                    )
                }
                else -> notices.trySend(ConversationNotice.Location(r))
            }
            busy.value = false
        }
    }

    // ─── message actions ────────────────────────────────────────────

    fun react(m: ChatMessage, emoji: String) {
        val mine = m.reactions.firstOrNull { r -> uiState.value.myId?.let { it in r.userIds } == true }?.emoji
        viewModelScope.launch(signIn) {
            val r = repository.react(m, if (mine == emoji) null else emoji)
            when {
                r is ChatResult.Ok -> Unit
                // Messenger 1.20: the bridge refused a reaction in a channel before — reacting there is off
                r is ChatResult.Failed && r.code == com.gatecontrol.android.chat.ChatBridgeChat.READ_ONLY && r.reason == com.gatecontrol.android.chat.ChatBridgeChat.READ_ONLY_REACTIONS ->
                    notices.trySend(ConversationNotice.ReactionsOff(repository.cachedConversation(m.conversationId)?.bridge?.label ?: "WhatsApp"))
                else -> notices.trySend(ConversationNotice.Error(codeOf(r)))
            }
        }
    }

    fun delete(m: ChatMessage, forAll: Boolean) {
        viewModelScope.launch(signIn) {
            val r = repository.delete(m, forAll)
            if (r !is ChatResult.Ok) notices.trySend(ConversationNotice.Error(codeOf(r)))
        }
    }

    /**
     * Messenger 1.14: an own message of a bridged chat that did not go out, again. A refusal (the bridge away, the
     * account signed out) and a message that failed again both say why.
     */
    fun resend(m: ChatMessage) {
        if (!resending.add(m.id)) return
        viewModelScope.launch(signIn) {
            try {
                when (val r = repository.resend(m)) {
                    is ChatResult.Ok -> r.value.bridge?.takeIf { it.failed }?.let { notices.trySend(ConversationNotice.NotSent(it.reason)) }
                    else -> notices.trySend(ConversationNotice.Error(codeOf(r)))
                }
            } finally {
                resending.remove(m.id)
            }
        }
    }

    private val resending = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * Messenger 1.17: "Laden" of a file of the older history (placeholder `on_request`) — asked for once; the line then
     * says "wird geladen …" and the file follows like any other over the bridge. [done] when the answer is there.
     */
    fun fetchOld(m: ChatMessage, done: () -> Unit = {}) {
        // Messenger 1.19: also „Erneut versuchen“ of a file that failed with `retry`
        val ph = m.bridge?.placeholder
        if ((ph?.onRequest != true && ph?.retryable != true) || !fetching.add(m.id)) return done()
        viewModelScope.launch(signIn) {
            try {
                val r = repository.fetchBridged(m)
                if (r !is ChatResult.Ok) notices.trySend(ConversationNotice.FetchFailed(codeOf(r)))
            } finally {
                fetching.remove(m.id)
                done()
            }
        }
    }

    private val fetching = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * Messenger 1.20: the bell of a channel — its posts as a push ([on]: `notify: "all"`) or not (`"none"`); a
     * channel starts without.
     */
    fun setChannelPush(on: Boolean) {
        val cid = id.value ?: return
        viewModelScope.launch(signIn) {
            val r = repository.patch(cid, com.gatecontrol.android.chat.ChatPatches.notify(on))
            if (r !is ChatResult.Ok) notices.trySend(ConversationNotice.Error(codeOf(r)))
        }
    }

    /** The "Chat über …" note of [network] was read ([seen] false: "Mehr" shows it again). */
    fun setBridgeSeen(network: String, seen: Boolean) = bridgeHints.setSeen(network, seen)

    fun retry(clientId: String) = repository.retry(clientId)

    fun discard(clientId: String) = repository.discard(clientId)

    /** The file of [m], downloaded (for opening, sharing, the picture viewer). */
    suspend fun file(m: ChatMessage): File? = m.media?.takeIf { !it.blocked }?.id?.let { media.file(it) }

    /** The caller left this conversation on this device (no "no longer available" notice). */
    fun leftHere(): Boolean = id.value?.let { repository.leftHere(it) } == true

    fun canEdit(m: ChatMessage): Boolean {
        val p = uiState.value.profile ?: return false
        // a bridged chat (Messenger 1.14): only what is at the other side and was written here
        return p.features.edit && ChatTimeline.canEdit(m, p.limits.editWindowS, System.currentTimeMillis()) && com.gatecontrol.android.chat.ChatBridgeChat.editable(m)
    }

    fun canDeleteForAll(m: ChatMessage): Boolean {
        val p = uiState.value.profile ?: return false
        return ChatTimeline.withinWindow(m, p.limits.editWindowS, System.currentTimeMillis())
    }

    // ─── search ─────────────────────────────────────────────────────

    fun search(q: String) {
        val cid = id.value ?: return
        val query = q.trim()
        if (query.length < 2) {
            search.value = null
            return
        }
        searching.value = true
        val p = uiState.value.person
        viewModelScope.launch(signIn) {
            // Messenger 1.21: a person's chat searches all its ways
            when (val r = if (p != null) repository.searchPerson(p.id, query) else repository.search(cid, query)) {
                is ChatResult.Ok -> search.value = r.value.results
                else -> {
                    search.value = emptyList()
                    notices.trySend(ConversationNotice.Error(codeOf(r)))
                }
            }
            searching.value = false
        }
    }

    fun closeSearch() {
        search.value = null
    }

    // ─── Messenger 1.4 ──────────────────────────────────────────────

    fun loadExtras() {
        viewModelScope.launch(signIn) { if (uiState.value.profile?.features?.actions == true) extras.refreshActions() }
        // Familie places only when Familie offers them (`integrations.familie.places`).
        viewModelScope.launch(signIn) { if (uiState.value.profile?.familie?.places != false) extras.refreshPlaces() }
        // Messenger 1.28: „Meine Orte“ for the arrival's choice
        viewModelScope.launch(signIn) { if (extras.profilePlaces) extras.refreshPickPlaces() }
    }

    private fun after(r: ChatResult<*>, done: Int? = null) {
        if (r is ChatResult.Ok) done?.let { notices.trySend(ConversationNotice.Done(it)) }
        else notices.trySend(ConversationNotice.Error(codeOf(r)))
    }

    private fun richSend(block: suspend () -> ChatResult<ChatMessage>, onOk: (ChatMessage) -> Unit = {}) {
        if (_richBusy.value) return
        _richBusy.value = true
        viewModelScope.launch(signIn) {
            try {
                val r = block()
                if (r is ChatResult.Ok) onOk(r.value) else notices.trySend(ConversationNotice.Error(codeOf(r)))
            } finally {
                _richBusy.value = false
            }
        }
    }

    // Messenger 1.27: what only GateControl can goes to the person's GateControl way ([to]; null: this chat).

    fun sendPoll(question: String, options: List<String>, multi: Boolean, anonymous: Boolean, allowAdd: Boolean, closesAtMs: Long?, to: Long? = null, onDone: () -> Unit) {
        val cid = to ?: id.value ?: return
        richSend({ extras.sendPoll(cid, question, options, multi, anonymous, allowAdd, closesAtMs?.let { java.time.Instant.ofEpochMilli(it).toString() }) }) { onDone() }
    }

    fun sendEvent(d: EventDraft, to: Long? = null, onDone: () -> Unit) {
        val cid = to ?: id.value ?: return
        val body = com.gatecontrol.android.chat.ChatJson14.eventSendBody(
            d.title, java.time.Instant.ofEpochMilli(d.startsAtMs).toString(), d.endsAtMs?.let { java.time.Instant.ofEpochMilli(it).toString() },
            d.allDay, d.place, d.description, d.checklist, d.rsvp, d.guests, d.reminderMin, d.familyCalendar, d.departureHint,
        )
        richSend({ extras.sendEvent(cid, body) }) { onDone() }
    }

    fun sendArrival(dest: com.gatecontrol.android.chat.ChatEventPlace, onArrive: com.gatecontrol.android.chat.ChatHomeAction?, to: Long? = null, onDone: () -> Unit) {
        val cid = to ?: id.value ?: return
        richSend({ extras.sendArrival(cid, dest, onArrive?.id, onArrive?.plugin) }) { m ->
            onDone()
            notices.trySend(ConversationNotice.ArrivalStarted(m.id, dest.label, cid))
        }
    }

    fun sendAction(mode: String, action: com.gatecontrol.android.chat.ChatHomeAction, grantTo: Long?, untilMs: Long?, to: Long? = null, onDone: () -> Unit) {
        val cid = to ?: id.value ?: return
        richSend({ extras.sendAction(cid, mode, action, grantTo, untilMs?.let { java.time.Instant.ofEpochMilli(it).toString() }) }) { onDone() }
    }

    fun vote(m: ChatMessage, optionIds: List<String>) = viewModelScope.launch(signIn) { after(extras.vote(m, optionIds)) }
    fun addOption(m: ChatMessage, text: String) = viewModelScope.launch(signIn) { after(extras.addOption(m, text)) }
    fun closePoll(m: ChatMessage) = viewModelScope.launch(signIn) { after(extras.closePoll(m)) }
    fun nudge(m: ChatMessage) = viewModelScope.launch(signIn) { after(extras.nudge(m), com.gatecontrol.android.R.string.chat_poll_nudged) }
    fun rsvp(m: ChatMessage, answer: String?, guests: Int?) = viewModelScope.launch(signIn) { after(extras.rsvp(m, answer, guests)) }
    fun checklist(m: ChatMessage, itemId: String, done: Boolean) = viewModelScope.launch(signIn) { after(extras.checklist(m, itemId, done)) }
    fun cancelEvent(m: ChatMessage) = viewModelScope.launch(signIn) { after(extras.cancelEvent(m)) }
    fun stopArrival(m: ChatMessage) = viewModelScope.launch(signIn) { after(extras.arrivalStop(m.conversationId, m.id)) }
    /** A run that answered `result.ok: false` shows the target's message. */
    private fun afterRun(r: ChatResult<com.gatecontrol.android.chat.ChatRunResult>) {
        if (r is ChatResult.Ok) {
            if (r.value.ok == false) notices.trySend(ConversationNotice.Done(com.gatecontrol.android.R.string.chat_action_failed, r.value.text ?: "–"))
        } else {
            notices.trySend(ConversationNotice.Error(codeOf(r)))
        }
    }

    fun actionRun(m: ChatMessage) = viewModelScope.launch(signIn) { afterRun(extras.actionRun(m)) }
    fun actionApprove(m: ChatMessage) = viewModelScope.launch(signIn) { afterRun(extras.actionApprove(m)) }
    fun actionDeny(m: ChatMessage) = viewModelScope.launch(signIn) { afterRun(extras.actionDeny(m)) }
    fun cardButton(m: ChatMessage, b: com.gatecontrol.android.chat.ChatCardButton) = viewModelScope.launch(signIn) { afterRun(extras.actionRun(m, b.actionId, b.plugin)) }

    /** A plugin card's picture. */
    suspend fun cardImage(m: ChatMessage): String? = extras.cardImage(m.id)

    fun pin(m: ChatMessage, pin: Boolean) = viewModelScope.launch(signIn) { after(extras.pin(m.conversationId, m.id, pin)) }

    fun remind(m: ChatMessage, atMs: Long) = viewModelScope.launch(signIn) {
        after(extras.remind(m.id, java.time.Instant.ofEpochMilli(atMs).toString()), com.gatecontrol.android.R.string.chat_remind_done)
    }

    suspend fun suggest(m: ChatMessage): com.gatecontrol.android.chat.ChatSuggestion? = (extras.suggest(m.id) as? ChatResult.Ok)?.value

    fun toList(m: ChatMessage, items: List<String>) = viewModelScope.launch(signIn) { after(extras.toList(m.id, items), com.gatecontrol.android.R.string.chat_suggest_list_done) }

    /** Whether the Mail plugin is there: its calendars are offered by „Termin anlegen“. */
    val mailCalendars: Boolean get() = calendars.mailAvailable

    /**
     * „Termin anlegen“: the calendars of the form — the Mail plugin's writable ones, then Familie's ([familie]: its
     * calendar is on) — and the one it starts with (picked last, else Mail, else Familie).
     */
    suspend fun calendarTargets(familie: Boolean): Pair<List<com.gatecontrol.android.chat.ChatCalendarTarget>, String?> {
        val list = com.gatecontrol.android.chat.ChatCalendarChoice.targets(
            calendars.mailCalendars(), familie, context.getString(com.gatecontrol.android.R.string.chat_suggest_calendar_familie),
        )
        return list to com.gatecontrol.android.chat.ChatCalendarChoice.default(list, calendars.last)?.key
    }

    /** Saves what the person checked in the form „Termin anlegen“ into [target]; [onDone] true: saved. */
    fun saveSuggestedEvent(
        m: ChatMessage,
        d: com.gatecontrol.android.chat.ChatSuggestedEventDraft,
        target: com.gatecontrol.android.chat.ChatCalendarTarget,
        onDone: (Boolean) -> Unit,
    ) = viewModelScope.launch(signIn) {
        val mailId = target.mailCalendarId
        val code: String? = if (mailId != null) {
            when (val r = calendars.saveMail(d, mailId)) {
                is com.gatecontrol.android.mail.MResult.Ok -> null
                is com.gatecontrol.android.mail.MResult.Failed -> r.code
                com.gatecontrol.android.mail.MResult.Offline -> "offline"
                com.gatecontrol.android.mail.MResult.NotConfigured -> "not_configured"
            }
        } else {
            when (val r = extras.toCalendar(m.id, d)) {
                is ChatResult.Ok -> null
                else -> codeOf(r) ?: "failed"
            }
        }
        if (code == null) {
            calendars.remember(target.key)
            notices.trySend(ConversationNotice.Done(com.gatecontrol.android.R.string.chat_suggest_calendar_saved, target.name))
        } else {
            notices.trySend(ConversationNotice.Error(code))
        }
        onDone(code == null)
    }

    /**
     * Messenger 1.10: the file of [m] into the person's Drive folder [folderId]; the notice names where it went — or,
     * held back by the virus scan (1.11), why not ("Nicht in Drive gespeichert: Gesperrt – Schadsoftware").
     */
    fun toDrive(m: ChatMessage, folderId: Long) = viewModelScope.launch(signIn) {
        val r = extras.toDrive(m, folderId)
        val refusal = com.gatecontrol.android.chat.ChatToolsLogic.driveRefusal(r, m.media)
        when {
            r is ChatResult.Ok -> notices.trySend(ConversationNotice.Done(com.gatecontrol.android.R.string.chat_drive_done, r.value))
            refusal != null -> notices.trySend(ConversationNotice.DriveHeldBack(refusal.code, refusal.finding))
            else -> notices.trySend(ConversationNotice.Error(codeOf(r)))
        }
    }

    /** Whether the device is on WLAN now (automatic downloads). */
    fun unmetered(): Boolean = device.unmetered()

    /** Loads a file ahead (automatic download "Alle Medien"). */
    fun prefetch(mediaId: String) {
        if (media.cached(mediaId) != null) return
        viewModelScope.launch(signIn) { media.file(mediaId) }
    }

    /** Sounds in the open chat (this device's setting). */
    fun soundsOn(): Boolean = device.config.value.sounds

    private fun codeOf(r: ChatResult<*>): String? = when (r) {
        is ChatResult.Failed -> r.code
        ChatResult.Offline -> "offline"
        else -> null
    }

    override fun onCleared() {
        recorder.cancel()
        player.stop()
        id.value?.let { if (repository.activeConversation.value == it) repository.setActive(null) }
    }
}
