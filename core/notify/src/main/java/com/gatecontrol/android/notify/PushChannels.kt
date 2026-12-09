package com.gatecontrol.android.notify

import com.gatecontrol.android.notify.model.PushMessage
import com.gatecontrol.android.notify.model.PushPriority
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.WlanAlarm

/** Android importance of a channel (mirrors NotificationManager.IMPORTANCE_*). */
enum class ChannelImportance { MIN, LOW, DEFAULT, HIGH }

/** What a notification channel is for; the app turns it into a NotificationChannel. */
data class ChannelSpec(
    val id: String,
    val importance: ChannelImportance,
    /** Core topic or special channel (labels from the app's resources); null for plugin topics. */
    val key: String?,
    /** Label from the server (`hello.topics`) for plugin topics. */
    val label: String? = null,
    /** false: the channel has no sound and no vibration. */
    val sound: Boolean = true,
    /**
     * An alarm channel (Hausalarm „hoch“): alarm sound (`USAGE_ALARM`), notifications of category alarm, shown in
     * full on the lock screen.
     */
    val alarm: Boolean = false,
    /** Asks Android to let it through „Nicht stören“ (`setBypassDnd`; only honoured with DND access). */
    val bypassDnd: Boolean = false,
)

/**
 * Channel plan and notification ids.
 *
 * * `critical` — critical messages of any topic (high importance, sound).
 * * one channel per topic: `security` (high), `devices`, `services`,
 *   `system`, `admin_notice` and every plugin topic from `hello` (default;
 *   the doorbell and "Personen an der Kamera" of the door plugin high, so
 *   they pop up as a banner) —
 *   so sound and vibration can be set per topic in Android.
 * * `info` — info messages: default importance but without sound and
 *   vibration, so they still show on the lock screen (a low channel counts
 *   as "silent", which Pixel and others hide there). Replaces the old low
 *   channel `push_info`, whose importance the app can no longer raise.
 * * `silent` — `silent:true` (quiet hours, all-clear): low, posted silently.
 * * `connection` — the one ongoing notification of the push service (min).
 * * „Hausalarm“ (topic `alarm`, only when the server offers it): `alarm` for the alarm „hoch“ (alarm sound,
 *   category alarm, breaks through „Nicht stören“), `alarm_std` the same without the break-through (the
 *   switch in the app picks one: Android lets an app change the DND setting of an existing channel only with
 *   DND access), the topic channel (high) for „mittel“; the all-clear lands silently in `info`.
 */
object PushChannels {
    const val CRITICAL = "push_critical"
    const val INFO = "push_info_quiet"

    /** Earlier info channel (low importance); deleted when the channels are set up. */
    const val LEGACY_INFO = "push_info"
    const val SILENT = "push_silent"
    const val CONNECTION = "push_connection"

    /** Hausalarm „hoch“, breaks through „Nicht stören“. */
    const val ALARM = "push_alarm"

    /** Hausalarm „hoch“ with the break-through switched off in the app. */
    const val ALARM_STD = "push_alarm_std"
    private const val TOPIC_PREFIX = "push_topic_"

    /** Doorbell of the door plugin (`gatecontrol-door`): someone is at the door right now. */
    const val DOORBELL_TOPIC = "plugin:gatecontrol-door:doorbell"

    /** "Personen an der Kamera" of the door plugin (home-network cameras, 1.6.0): a person is in the picture right now. */
    const val HOME_CAMERA_TOPIC = "plugin:gatecontrol-door:kamera"

    /**
     * Topics whose channel is created with high importance (heads-up). The
     * importance of an existing channel is the user's: only new channels get it.
     */
    val HIGH_TOPICS = setOf(PushTopic.SECURITY, PushTopic.ALARM, DOORBELL_TOPIC, HOME_CAMERA_TOPIC)

    const val KEY_CRITICAL = "critical"
    const val KEY_INFO = "info"
    const val KEY_SILENT = "silent"
    const val KEY_CONNECTION = "connection"
    const val KEY_ALARM = "alarm_bypass"
    const val KEY_ALARM_STD = "alarm_std"

    private val INFO_SPEC = ChannelSpec(INFO, ChannelImportance.DEFAULT, KEY_INFO, sound = false)
    private val SILENT_SPEC = ChannelSpec(SILENT, ChannelImportance.LOW, KEY_SILENT, sound = false)
    val ALARM_SPEC = ChannelSpec(ALARM, ChannelImportance.HIGH, KEY_ALARM, alarm = true, bypassDnd = true)
    val ALARM_STD_SPEC = ChannelSpec(ALARM_STD, ChannelImportance.HIGH, KEY_ALARM_STD)

    /** Channels of the alarm „hoch“. */
    val ALARM_CHANNELS = setOf(ALARM, ALARM_STD)

    /** Channels that always exist (the Hausalarm's only once the server offers the topic, see [forTopics]). */
    fun fixed(): List<ChannelSpec> = listOf(
        ChannelSpec(CRITICAL, ChannelImportance.HIGH, KEY_CRITICAL),
        INFO_SPEC,
        SILENT_SPEC,
        ChannelSpec(CONNECTION, ChannelImportance.MIN, KEY_CONNECTION, sound = false),
    ) + PushTopic.CORE.filter { it != PushTopic.ALARM }.map { topicChannel(it, null) }

    fun topicChannelId(topic: String): String = TOPIC_PREFIX + topic

    fun topicChannel(topic: String, label: String?): ChannelSpec = ChannelSpec(
        id = topicChannelId(topic),
        importance = if (topic in HIGH_TOPICS) ChannelImportance.HIGH else ChannelImportance.DEFAULT,
        key = topic.takeIf { it in PushTopic.CORE },
        label = label,
    )

    /** Channels for the topics of `hello` (plugin topics are created on the fly); `alarm` brings its two alarm channels. */
    fun forTopics(topics: List<PushTopic>): List<ChannelSpec> = topics.flatMap {
        val own = topicChannel(it.id, it.label)
        if (it.id == PushTopic.ALARM) listOf(ALARM_SPEC, ALARM_STD_SPEC, own) else listOf(own)
    }

    /**
     * Priority → channel. [alarmBypass]: the app switch „„Nicht stören“ durchbrechen“ (Hausalarm „hoch“).
     */
    fun channelFor(message: PushMessage, alarmBypass: Boolean = true): ChannelSpec = when {
        message.topic == PushTopic.ALARM -> alarmChannelFor(message, alarmBypass)
        message.silent -> SILENT_SPEC
        message.priorityLevel == PushPriority.CRITICAL -> ChannelSpec(CRITICAL, ChannelImportance.HIGH, KEY_CRITICAL)
        message.priorityLevel == PushPriority.INFO -> INFO_SPEC
        else -> topicChannel(message.topic, null)
    }

    /**
     * Hausalarm (contract `docs/feature-wlan-guard.md` § 4): `data.wlan.level` `high` (without it: priority
     * critical) → alarm channel; the all-clear (`clear`, info, silent) → `info` without sound but on the lock
     * screen; „mittel“ → the topic channel (high importance, sound, no break-through).
     */
    private fun alarmChannelFor(message: PushMessage, bypass: Boolean): ChannelSpec {
        val level = WlanAlarmParser.parse(message.dataJson)?.level
        return when {
            message.silent || level == WlanAlarm.Level.CLEAR || message.priorityLevel == PushPriority.INFO -> INFO_SPEC
            level == WlanAlarm.Level.HIGH || (level == null && message.priorityLevel == PushPriority.CRITICAL) ->
                if (bypass) ALARM_SPEC else ALARM_STD_SPEC
            else -> topicChannel(PushTopic.ALARM, null)
        }
    }

    /**
     * Android notification id: the same `collapse_key` replaces the shown
     * notification, otherwise one per notification id. Always ≥ 2^30, so it
     * never collides with the fixed ids of the foreground services.
     */
    fun notificationId(message: PushMessage): Int = notificationId(message.id, message.collapseKey)

    fun notificationId(id: Long, collapseKey: String?): Int {
        val key = if (collapseKey != null) "ck:$collapseKey" else "id:$id"
        return (key.hashCode() and 0x3fffffff) or 0x40000000
    }
}

/** Posts and removes message notifications (implemented by the app). */
interface PushPresenter {
    /** Creates or updates the channels for these topics (labels from the server). */
    suspend fun ensureTopicChannels(topics: List<PushTopic>)

    /**
     * Shows [message] under [notificationId] in [channel]. [quiet] posts it
     * without sound and banner (local mute); a muted message still lands in
     * the inbox, it is just not posted.
     */
    suspend fun show(message: PushMessage, notificationId: Int, channel: ChannelSpec, quiet: Boolean)

    fun cancel(notificationId: Int)

    /**
     * A chat notification (`kind: "message"`, core 1.177+): never in the
     * inbox; the app shows it in the conversation's notification
     * (MessagingStyle). [quiet] posts it without sound (local mute).
     */
    suspend fun showChat(message: PushMessage, quiet: Boolean) {}

    /**
     * Chat notifications [ids] were read on another device or withdrawn:
     * take them out of the conversation's notification.
     */
    fun chatGone(ids: Collection<Long>) {}

    /**
     * A message this device sees for the first time (not a replay of one it
     * already has), whether or not it is shown — for app features that act
     * on a message by themselves (e.g. answering a locate request).
     */
    suspend fun onNew(message: PushMessage) {}

    /**
     * A push the app handles completely by itself (e.g. a GateDrop
     * transfer offer): true keeps it out of the inbox and the shade; it is
     * still acknowledged as delivered. Data pushes (`kind: "data"`, core
     * 1.193+) never reach the inbox or the shade, whatever this answers.
     * Called for every notification before anything else; must be quick
     * and idempotent (replays after a reconnect).
     */
    fun consume(message: PushMessage): Boolean = false
}
