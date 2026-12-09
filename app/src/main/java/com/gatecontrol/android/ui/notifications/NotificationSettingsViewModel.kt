package com.gatecontrol.android.ui.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.notify.PushClient
import com.gatecontrol.android.notify.PushMode
import com.gatecontrol.android.notify.PushPlatform
import com.gatecontrol.android.notify.PushPrefsStore
import com.gatecontrol.android.notify.PushRepository
import com.gatecontrol.android.notify.PushStatus
import com.gatecontrol.android.notify.model.EmailChannel
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.QuietInfo
import com.gatecontrol.android.push.PortalLinkResolver
import com.gatecontrol.android.push.PushController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/**
 * One topic row: switch on = messages of this topic are wanted on this device.
 * [email]: „Auch per E-Mail“ of a plugin topic (per person, core 1.225.0+); null: the topic has no e-mail channel.
 */
data class TopicRow(val id: String, val label: String?, val muted: Boolean, val locked: Boolean, val email: Boolean? = null)

/** What the „Auch per E-Mail“ boxes under the topics show (the same switches as in the portal). */
data class EmailDisplay(
    /** The account address the mails go to; null: none in the account. */
    val to: String? = null,
    /** GateControl has an SMTP server. */
    val ready: Boolean = false,
    /** A switch is being saved (all boxes wait). */
    val saving: String? = null,
    /** The last change was not saved (the box is back as before). */
    val failed: Boolean = false,
) {
    val usable: Boolean get() = ready && !to.isNullOrBlank()
}

enum class TestState { Idle, Sending, Sent, Failed }

/** Quiet hours as the settings screen shows them (read only; changed in the portal). */
sealed interface QuietDisplay {
    /** The server never said (older server, or not reached yet): only the hint is shown. */
    data object Unknown : QuietDisplay

    /** No quiet hours set: "keine". */
    data object None : QuietDisplay

    /** [from]–[to]; [zone] only when it differs from the device's time zone. */
    data class Window(val from: String, val to: String, val zone: String?, val criticalBypass: Boolean) : QuietDisplay

    companion object {
        fun from(info: QuietInfo, deviceZone: String): QuietDisplay {
            if (!info.known) return Unknown
            val h = info.hours ?: return None
            return Window(h.from, h.to, h.tz?.takeIf { it != deviceZone }, h.criticalBypass)
        }
    }
}

data class NotificationSettingsUiState(
    val enabled: Boolean = false,
    val mode: PushMode = PushMode.ALWAYS,
    val status: PushStatus = PushStatus.Off,
    val host: String = "",
    val topics: List<TopicRow> = emptyList(),
    /** Battery optimisation restricts the app (card "GateControl ausnehmen"). */
    val batteryRestricted: Boolean = false,
    /** Android lets the app post notifications (POST_NOTIFICATIONS and app switch). */
    val notificationsAllowed: Boolean = true,
    /** First switch-on: propose the mode ("Immer, auch ohne VPN" recommended). */
    val modeDialogVisible: Boolean = false,
    val testState: TestState = TestState.Idle,
    val portalAvailable: Boolean = false,
    val quiet: QuietDisplay = QuietDisplay.Unknown,
    val email: EmailDisplay = EmailDisplay(),
    /** The server offers the topic „Hausalarm“: the section „Alarm“ is shown. */
    val alarmAvailable: Boolean = false,
    /** „„Nicht stören“ durchbrechen“ (alarm „hoch“). */
    val alarmBypass: Boolean = true,
    /** Android lets the alarm channel through „Nicht stören“ (DND access or the channel set by hand). */
    val alarmDndAllowed: Boolean = true,
)

/** One-shot requests to the screen (permissions, system dialogs, browser). */
sealed interface SettingsEffect {
    /** Ask for POST_NOTIFICATIONS (just switched on). */
    data object RequestNotificationPermission : SettingsEffect

    /** Ask to be exempted from battery optimisation (mode "always" just chosen). */
    data object RequestBatteryExemption : SettingsEffect
    data class OpenUrl(val url: String) : SettingsEffect
    data object PortalUnavailable : SettingsEffect
}

/** Settings → "Benachrichtigungen". */
@HiltViewModel
class NotificationSettingsViewModel @Inject constructor(
    private val store: PushPrefsStore,
    private val repository: PushRepository,
    private val controller: PushController,
    private val platform: PushPlatform,
    private val portalLinkResolver: PortalLinkResolver,
    private val setupRepository: SetupRepository,
    client: PushClient,
) : ViewModel() {

    private data class Local(
        val batteryRestricted: Boolean = false,
        val notificationsAllowed: Boolean = true,
        val modeDialogVisible: Boolean = false,
        val testState: TestState = TestState.Idle,
        /** „Auch per E-Mail“: the topic being saved, whether the last change failed. */
        val emailSaving: String? = null,
        val emailFailed: Boolean = false,
        val alarmDndAllowed: Boolean = true,
    )

    private val local = MutableStateFlow(Local(batteryRestricted = platform.isBatteryRestricted()))
    private val effects = Channel<SettingsEffect>(Channel.BUFFERED)

    // Switch and mode dialog run one after the other: a switch-on still reading the
    // store must not reopen the dialog the user has just confirmed.
    private val switchLock = Mutex()
    val effect: Flow<SettingsEffect> = effects.receiveAsFlow()

    private val host: String = runCatching { java.net.URI(setupRepository.getServerUrl()).host }.getOrNull().orEmpty()

    private val deviceZone: String = runCatching { java.time.ZoneId.systemDefault().id }.getOrDefault("")

    val uiState: StateFlow<NotificationSettingsUiState> = combine(
        store.settings, store.topics, client.status, local, combine(store.quiet, repository.email, ::Pair),
    ) { s, topics, status, l, (quiet, email) ->
        NotificationSettingsUiState(
            enabled = s.enabled,
            mode = s.mode,
            status = status,
            host = host,
            topics = topicRows(topics, s.mutedTopics, email),
            batteryRestricted = l.batteryRestricted,
            notificationsAllowed = l.notificationsAllowed,
            modeDialogVisible = l.modeDialogVisible,
            testState = l.testState,
            portalAvailable = setupRepository.getPortalUrl()?.startsWith("https://") == true,
            quiet = QuietDisplay.from(quiet, deviceZone),
            email = EmailDisplay(email.to, email.ready, l.emailSaving, l.emailFailed),
            alarmAvailable = topics.any { it.id == PushTopic.ALARM },
            alarmBypass = s.alarmBypass,
            alarmDndAllowed = l.alarmDndAllowed,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NotificationSettingsUiState())

    init {
        // Current quiet hours (also when the stream is not open); hello.quiet updates them too.
        viewModelScope.launch { repository.refreshQuiet() }
    }

    private fun topicRows(topics: List<PushTopic>, muted: Set<String>, email: EmailChannel): List<TopicRow> =
        topics.map {
            TopicRow(
                it.id,
                if (it.isPlugin) it.label else null,
                it.id in muted && !it.isLocked,
                it.isLocked,
                email = if (email.known) email.topics[it.id] else null,
            )
        }

    /**
     * Screen resumed: Android state may have changed in the system settings. [alarmDndAllowed]: the Hausalarm
     * channel may break through „Nicht stören“.
     */
    fun refreshSystemState(notificationsAllowed: Boolean, alarmDndAllowed: Boolean = true) {
        val restricted = platform.isBatteryRestricted()
        local.update {
            it.copy(batteryRestricted = restricted, notificationsAllowed = notificationsAllowed, alarmDndAllowed = alarmDndAllowed)
        }
        controller.onForeground()
    }

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch {
            switchLock.withLock {
                if (enabled && !store.current().modeChosen) {
                    // Decision 2: on the first switch-on "Immer, auch ohne VPN" is proposed.
                    local.update { it.copy(modeDialogVisible = true) }
                    return@launch
                }
                store.setEnabled(enabled)
                if (enabled) afterEnable(store.current().mode)
            }
        }
    }

    /** Mode picked in the first-time dialog: switches push on. */
    fun confirmMode(mode: PushMode) {
        viewModelScope.launch {
            switchLock.withLock {
                local.update { it.copy(modeDialogVisible = false) }
                store.setMode(mode)
                store.setEnabled(true)
                afterEnable(mode)
            }
        }
    }

    fun dismissModeDialog() {
        local.update { it.copy(modeDialogVisible = false) }
    }

    private suspend fun afterEnable(mode: PushMode) {
        if (!local.value.notificationsAllowed) effects.send(SettingsEffect.RequestNotificationPermission)
        else if (mode == PushMode.ALWAYS && local.value.batteryRestricted) effects.send(SettingsEffect.RequestBatteryExemption)
    }

    fun setMode(mode: PushMode) {
        viewModelScope.launch {
            store.setMode(mode)
            if (mode == PushMode.ALWAYS && store.current().enabled && local.value.batteryRestricted) {
                effects.send(SettingsEffect.RequestBatteryExemption)
            }
        }
    }

    /** Permission dialog answered (granted or not): continue with the battery exemption. */
    fun onNotificationPermissionResult(granted: Boolean) {
        local.update { it.copy(notificationsAllowed = granted) }
        viewModelScope.launch {
            val s = store.current()
            if (s.enabled && s.mode == PushMode.ALWAYS && local.value.batteryRestricted) {
                effects.send(SettingsEffect.RequestBatteryExemption)
            }
        }
    }

    /** „„Nicht stören“ durchbrechen“ of the Hausalarm „hoch“ (this device only). */
    fun setAlarmBypass(enabled: Boolean) {
        viewModelScope.launch { store.setAlarmBypass(enabled) }
    }

    fun setTopicEnabled(topic: String, enabled: Boolean) {
        if (topic == PushTopic.ADMIN_NOTICE) return
        viewModelScope.launch { store.setTopicMuted(topic, !enabled) }
    }

    /**
     * „Auch per E-Mail an …“ of a plugin topic: the person's choice on the
     * server (all their devices and the portal). One at a time; a failure
     * leaves the box as it was and says so.
     */
    fun setTopicEmail(topic: String, enabled: Boolean) {
        if (local.value.emailSaving != null) return
        local.update { it.copy(emailSaving = topic, emailFailed = false) }
        viewModelScope.launch {
            val ok = repository.setEmailTopic(topic, enabled)
            local.update { it.copy(emailSaving = null, emailFailed = !ok) }
        }
    }

    fun requestTest() {
        if (local.value.testState == TestState.Sending) return
        viewModelScope.launch {
            local.update { it.copy(testState = TestState.Sending) }
            val ok = repository.requestTest().isSuccess
            local.update { it.copy(testState = if (ok) TestState.Sent else TestState.Failed) }
        }
    }

    fun retry() = controller.retry()

    /** "Im Portal ändern": straight to "Meine Benachrichtigungen", signed in. */
    fun openQuietHoursInPortal() {
        viewModelScope.launch {
            val url = portalLinkResolver.resolve(PortalLinkResolver.NOTIFICATION_SETTINGS)
            effects.send(if (url != null) SettingsEffect.OpenUrl(url) else SettingsEffect.PortalUnavailable)
        }
    }
}
