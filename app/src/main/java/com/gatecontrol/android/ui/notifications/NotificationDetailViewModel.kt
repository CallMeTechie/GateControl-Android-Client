package com.gatecontrol.android.ui.notifications

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.notify.PushPrefsStore
import com.gatecontrol.android.notify.PushRepository
import com.gatecontrol.android.notify.model.PushAction
import com.gatecontrol.android.notify.model.PushActionType
import com.gatecontrol.android.notify.model.PushMessage
import com.gatecontrol.android.door.DoorPush
import com.gatecontrol.android.push.NotificationQuickActions
import com.gatecontrol.android.push.PortalLinkResolver
import com.gatecontrol.android.quickactions.QuickActionRepository
import com.gatecontrol.android.push.PushNavTarget
import com.gatecontrol.android.push.PushOwnTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class NotificationDetailUiState(
    val loaded: Boolean = false,
    val message: PushMessage? = null,
    /** Server host ("von gc.example.com"). */
    val host: String = "",
    /** Label of a plugin topic from the server. */
    val topicLabel: String? = null,
    val busyAction: String? = null,
    /**
     * „Öffnen“: the screen the message's plugin opens for it (a new mail, a Drive file, the Vault, a task) — null when
     * it has none or one of its own buttons leads there already.
     */
    val open: PushNavTarget? = null,
)

/** One-shot effects of an action (navigation, browser, toast). */
sealed interface DetailEffect {
    data class Navigate(val target: PushNavTarget) : DetailEffect
    data class OpenUrl(val url: String) : DetailEffect
    data object PortalUnavailable : DetailEffect
    data class Muted(val topic: String) : DetailEffect
    data object Done : DetailEffect

    /** A quick_action ran (or was refused): [text] the plugin's message, else a generic one. */
    data class QuickResult(val ok: Boolean, val text: String?, val refusal: NotificationQuickActions.Decision? = null, val pending: Boolean = false) : DetailEffect
}

@HiltViewModel
class NotificationDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: PushRepository,
    private val portalLinkResolver: PortalLinkResolver,
    private val quickActions: QuickActionRepository,
    setupRepository: SetupRepository,
    store: PushPrefsStore,
) : ViewModel() {

    companion object {
        const val ARG_ID = "id"
    }

    /**
     * The message shown: from the route argument (own screen) or set via
     * [show] (detail pane next to the inbox on wide screens).
     */
    private val selected = MutableStateFlow(
        savedStateHandle.get<Long>(ARG_ID) ?: savedStateHandle.get<String>(ARG_ID)?.toLongOrNull() ?: -1L,
    )
    private val id: Long get() = selected.value
    private val host = runCatching { java.net.URI(setupRepository.getServerUrl()).host }.getOrNull().orEmpty()
    private val loaded = MutableStateFlow(false)
    private val busy = MutableStateFlow<String?>(null)
    private val effects = Channel<DetailEffect>(Channel.BUFFERED)
    val effect: Flow<DetailEffect> = effects.receiveAsFlow()

    val uiState: StateFlow<NotificationDetailUiState> = combine(
        repository.inbox.items, store.topics, loaded, busy, selected,
    ) { items, topics, isLoaded, busyAction, shownId ->
        val m = items.firstOrNull { it.id == shownId }
        NotificationDetailUiState(
            loaded = isLoaded,
            message = m,
            host = host,
            topicLabel = m?.let { msg -> topics.firstOrNull { it.id == msg.topic }?.label },
            busyAction = busyAction,
            open = m?.let { openTarget(it) },
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NotificationDetailUiState())

    init {
        viewModelScope.launch {
            repository.inbox.load()
            loaded.value = true
            // Opening the message marks it read here, on the server and on the person's other devices.
            markReadIfUnread(id)
        }
    }

    /** „Öffnen“: the message's own screen ([NotificationDetailUiState.open]). */
    fun open() {
        val target = uiState.value.open ?: return
        viewModelScope.launch { effects.send(DetailEffect.Navigate(target)) }
    }

    /** Shows another message (detail pane); opening it marks it read. */
    fun show(messageId: Long) {
        if (messageId == selected.value) return
        selected.value = messageId
        if (loaded.value) viewModelScope.launch { markReadIfUnread(messageId) }
    }

    private suspend fun markReadIfUnread(messageId: Long) {
        if (messageId >= 0 && repository.inbox.get(messageId)?.isUnread == true) repository.markRead(listOf(messageId))
    }

    fun runAction(action: PushAction) {
        if (busy.value != null) return
        viewModelScope.launch {
            busy.value = action.id
            try {
                when (action.type) {
                    PushActionType.OPEN_APP_ROUTE -> {
                        repository.markRead(listOf(id), action.id)
                        // Routes without a screen in the app (gateways, plugins) end here, on the message.
                        val message = repository.inbox.get(id)
                        val doorDest = message?.let { DoorPush.destination(it)?.key }
                        // „Liste öffnen“ of a reminder (Notizen & Aufgaben 1.4.0): the shopping list the task carries
                        val list = message?.let { m -> com.gatecontrol.android.notizen.NotizenPush.listButton(com.gatecontrol.android.notizen.NotizenPush.listDestination(m), action.id) }
                        // a route without a screen (the plugin's own `plg-…`): the message's own screen, e.g. the mail
                        val target = list?.let { PushNavTarget.Notizen(it, id) }
                            ?: PushOwnTarget.forAction(action.target, id, doorDest, message?.let { PushOwnTarget.of(it) })
                        if (target != PushNavTarget.Detail(id)) effects.send(DetailEffect.Navigate(target))
                    }
                    PushActionType.OPEN_PORTAL -> {
                        repository.markRead(listOf(id), action.id)
                        // „Datei öffnen“ of the reminder of a deadline in Drive (Notizen & Aufgaben 1.7.0) comes as a
                        // portal link — the app has the file's page
                        val file = repository.inbox.get(id)?.let { m -> com.gatecontrol.android.notizen.NotizenPush.fileButton(com.gatecontrol.android.notizen.NotizenPush.fileDestination(m), action.id) }
                        if (file != null) {
                            effects.send(DetailEffect.Navigate(PushNavTarget.Notizen(file, id)))
                            return@launch
                        }
                        val url = portalLinkResolver.resolve(action.target)
                        effects.send(if (url != null) DetailEffect.OpenUrl(url) else DetailEffect.PortalUnavailable)
                    }
                    PushActionType.QUICK_ACTION -> {
                        // The screen asked (confirm) and checked the device credential (auth) before.
                        val message = repository.inbox.get(id)
                        val decision = NotificationQuickActions.decide(message, action.plugin, action.id, System.currentTimeMillis(), deviceLocked = false)
                        val plugin = action.plugin
                        if (decision != NotificationQuickActions.Decision.RUN || plugin == null) {
                            effects.send(DetailEffect.QuickResult(false, null, decision))
                        } else {
                            val result = quickActions.runFromNotification(plugin, action.id)
                            if (result.ok) repository.markRead(listOf(id), action.id)
                            effects.send(DetailEffect.QuickResult(result.ok, result.message, pending = result.pending))
                        }
                    }
                    PushActionType.MUTE_1H -> {
                        val topic = repository.inbox.get(id)?.topic
                        repository.runAction(id, action)
                        if (topic != null) effects.send(DetailEffect.Muted(topic))
                    }
                    else -> {
                        repository.runAction(id, action)
                        effects.send(DetailEffect.Done)
                    }
                }
            } finally {
                busy.value = null
            }
        }
    }

    /** "1 Stunde stumm schalten" for messages without their own mute action. */
    fun muteTopic() {
        runAction(PushAction(PushActionType.MUTE_1H, PushActionType.MUTE_1H, PushActionType.MUTE_1H))
    }

    /** The message's own screen, unless one of its `open_app_route` buttons leads there already. */
    private fun openTarget(message: PushMessage): PushNavTarget? {
        val own = PushOwnTarget.of(message) ?: return null
        val doorDest = DoorPush.destination(message)?.key
        // („Liste öffnen“ of a reminder leads to its shopping list, not to the task)
        val listDest = com.gatecontrol.android.notizen.NotizenPush.listDestination(message)
        val byButton = message.actions.any { action ->
            action.type == PushActionType.OPEN_APP_ROUTE &&
                com.gatecontrol.android.notizen.NotizenPush.listButton(listDest, action.id) == null &&
                PushOwnTarget.forAction(action.target, message.id, doorDest, own) == own
        }
        return own.takeUnless { byButton }
    }
}
