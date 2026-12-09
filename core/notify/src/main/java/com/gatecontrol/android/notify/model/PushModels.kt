package com.gatecontrol.android.notify.model

/**
 * Domain models of the notification center. Plain fields only: the inbox
 * cache stores them as JSON (Gson, field names), so renaming a field drops
 * the cached inbox once — never anything else.
 */

/** Priority of a message (contract: info | normal | high | critical). */
enum class PushPriority(val wire: String) {
    INFO("info"),
    NORMAL("normal"),
    HIGH("high"),
    CRITICAL("critical");

    companion object {
        fun fromWire(value: String?): PushPriority =
            entries.firstOrNull { it.wire == value } ?: NORMAL
    }
}

/** Action types of the fixed list in the contract. */
object PushActionType {
    const val OPEN_APP_ROUTE = "open_app_route"
    const val OPEN_PORTAL = "open_portal"
    const val MUTE_1H = "mute_1h"
    const val DONE = "done"
    const val ACK = "ack"

    /**
     * Runs one of the sending plugin's own quick actions (core 1.169+):
     * `POST /api/v1/client/actions/<plugin>/<id>` with `source: notification`.
     */
    const val QUICK_ACTION = "quick_action"

    /**
     * A button whose press goes back to the sending plugin (core 1.181+):
     * acknowledged like [DONE] with `state: read` and `action: <id>`; the core
     * then calls the plugin's `notifyAction` hook (e.g. "In 1 Std.", "Erledigt"
     * of a Familie reminder).
     */
    const val CALLBACK = "callback"

    val ALL = setOf(OPEN_APP_ROUTE, OPEN_PORTAL, MUTE_1H, DONE, ACK, QUICK_ACTION, CALLBACK)

    /** Actions that only acknowledge (no UI): run from the notification without opening the app. */
    val BACKGROUND = setOf(MUTE_1H, DONE, ACK, CALLBACK)
}

/** A button of a message (`data.actions[]`). */
data class PushAction(
    /** Action id; for [PushActionType.QUICK_ACTION] the quick action id (≤ 64). */
    val id: String,
    val label: String,
    val type: String,
    /** App route (open_app_route) or portal path (open_portal). */
    val target: String? = null,
    /** quick_action: the plugin whose quick action it is (the sender). */
    val plugin: String? = null,
    /** quick_action: ask before running it (in the app). */
    val confirm: Boolean = false,
    /** quick_action: `device` = the device must be unlocked / authenticated first. */
    val auth: String? = null,
) {
    val isQuickAction: Boolean get() = type == PushActionType.QUICK_ACTION && plugin != null

    /** quick_action that needs the device unlock (biometrics or PIN) before it runs. */
    val needsDeviceAuth: Boolean get() = isQuickAction && auth == AUTH_DEVICE

    companion object {
        const val AUTH_DEVICE = "device"
    }
}

/** Delivery state as far as this device knows it. */
object PushState {
    const val DELIVERED = "delivered"
    const val READ = "read"
    const val DISMISSED = "dismissed"
}

/** One notification as shown in the inbox, the shade and the detail screen. */
data class PushMessage(
    /** Delivery sequence (SSE id) — what acks refer to. */
    val seq: Long,
    /** Notification id — what `read`/`revoke` events refer to. */
    val id: Long,
    val eventId: String,
    val topic: String,
    val priority: String,
    val title: String,
    val body: String,
    /** ISO-8601 UTC, without milliseconds. */
    val createdAt: String?,
    val expiresAt: String?,
    val collapseKey: String?,
    val silent: Boolean,
    /** Deep link (`data.route`), an app route. */
    val route: String?,
    val actions: List<PushAction>,
    /** delivered | read | dismissed (see [PushState]). */
    val state: String = PushState.DELIVERED,
    /** Local time (epoch ms) the device got it; 0 = from the server inbox. */
    val receivedAt: Long = 0L,
    /** direct | tunnel — how the stream was connected when it arrived (null = inbox). */
    val via: String? = null,
    /**
     * The message's `data` object as JSON text (context keys of plugins,
     * e.g. `familie`); null when there is none. Untrusted: the app feature
     * that reads it validates every field.
     */
    val dataJson: String? = null,
    /**
     * Picture (core 1.169+): relative path on the own server
     * (`/notify-media/<id>.<ext>`), validated by the parser; null = none.
     * Gson leaves it null in inbox entries cached by older versions.
     */
    val imageUrl: String? = null,
    /**
     * `message` = a chat notification (core 1.177+): never in the inbox,
     * shown by the chat feature (one MessagingStyle notification per
     * conversation). Null for every other notification.
     */
    val kind: String? = null,
) {
    val priorityLevel: PushPriority get() = PushPriority.fromWire(priority)
    val isUnread: Boolean get() = state == PushState.DELIVERED
    val isChat: Boolean get() = kind == KIND_MESSAGE

    /** A data push (`kind: "data"`, core 1.193+): no banner, no inbox — only its `data` for an app feature. */
    val isData: Boolean get() = kind == KIND_DATA

    companion object {
        const val KIND_MESSAGE = "message"
        const val KIND_DATA = "data"
    }
}

/** A topic the device may get (`hello.topics`). */
data class PushTopic(
    val id: String,
    val label: String,
) {
    val isPlugin: Boolean get() = id.startsWith("plugin:")

    /** `admin_notice` (manual messages, tests) cannot be muted. */
    val isLocked: Boolean get() = id == ADMIN_NOTICE

    companion object {
        const val SECURITY = "security"
        const val DEVICES = "devices"
        const val SERVICES = "services"
        const val SYSTEM = "system"
        const val ADMIN_NOTICE = "admin_notice"

        /**
         * „Hausalarm“ (WLAN-Wächter, core `docs/feature-wlan-guard.md`): a WLAN attack or cameras gone. Not only
         * for admins; the alarm „hoch“ has its own channel that may break through „Nicht stören“.
         */
        const val ALARM = "alarm"
        val CORE = listOf(SECURITY, DEVICES, ALARM, SERVICES, SYSTEM, ADMIN_NOTICE)
    }
}

/**
 * Quiet hours of the person (set in the portal, `hello.quiet` /
 * `GET push/prefs` → `quiet`). The server applies them (`silent:true`);
 * the app only shows them. [from]/[to] are `HH:MM` in [tz].
 */
data class QuietHours(
    val from: String,
    val to: String,
    /** IANA zone; null = the server's own. */
    val tz: String?,
    /** Critical messages still sound during quiet hours. */
    val criticalBypass: Boolean,
)

/**
 * What this device knows about the quiet hours: [known] is false while no
 * server ever said (older servers); [hours] null with [known] = none set.
 */
data class QuietInfo(val known: Boolean, val hours: QuietHours?) {
    companion object {
        val UNKNOWN = QuietInfo(false, null)
        val NONE = QuietInfo(true, null)
    }
}

/**
 * The person's e-mail channel of plugin topics (`GET push/prefs` →
 * `email_topics`, `email_to`, `email_ready`; core 1.225.0+): which topics
 * also arrive by e-mail to the account address. The same switches as
 * „Auch per E-Mail an …“ in the portal, per person — not per device.
 * [known] is false while no server said (older servers): nothing is shown.
 */
data class EmailChannel(
    val known: Boolean,
    /** Topic id → e-mail on. Only topics with an e-mail channel are listed. */
    val topics: Map<String, Boolean>,
    /** The account address the mails go to; null: the account has none. */
    val to: String?,
    /** GateControl has an SMTP server set up. */
    val ready: Boolean,
) {
    /** The switch can be changed: there is an address and a mail server. */
    val usable: Boolean get() = known && ready && !to.isNullOrBlank()

    companion object {
        val UNKNOWN = EmailChannel(false, emptyMap(), null, false)
    }
}

/**
 * `hello.state`: the server's view of this device, sent on every (re)connect
 * by servers that also send `control` events. Every field may be missing
 * (null) — then nothing is known about it. A token without a bound peer
 * gets `peer_enabled:false` and no config hash.
 */
data class ServerState(
    /** Client policy version: opaque text (16 hex), the same as heartbeat `policyVersion` and the policy ETag. */
    val policyVersion: String? = null,
    val peerEnabled: Boolean? = null,
    val supportBundleRequested: Boolean? = null,
    /** Server time (UTC) as the heartbeat sends it, `YYYY-MM-DD HH:MM:SS`; compared as text. */
    val supportBundleRequestedAt: String? = null,
    /** Hash of the peer's current WireGuard config (as `config/check` uses it). */
    val configHash: String? = null,
)

/** `event: control`: the server tells the device right away what heartbeat polling used to find out. */
sealed interface ServerControl {
    data class PolicyChanged(val version: String?) : ServerControl
    data class SupportBundleRequested(val requestedAt: String?) : ServerControl
    data class PeerState(val enabled: Boolean) : ServerControl
    data object ConfigChanged : ServerControl
    /** GateControl 1.299 „Meine Orte“: places of the owner were created, changed or ([deleted]) removed — load them again. */
    data class PlacesChanged(val ids: List<Long>, val deleted: Boolean) : ServerControl
    /** GateControl 1.330 (household devices): the personal sign-in on this TV ended (phone, administrator, expired). */
    data class HouseholdSession(val state: String, val reason: String?) : ServerControl
}

/**
 * `event: household_notice` (GateControl 1.331, household devices): a new mail ([Kind.MAIL]) or chat message
 * ([Kind.CHAT]) of the person signed in on this TV — [title] (the sender) and [body] (subject or short text, may be
 * empty) exactly like the phone's push, nothing else. Never stored; [sid] is the start of the SHA-256 of the session
 * the server sent it for (the TV shows it only while that is its own session).
 */
data class HouseholdNotice(val id: Long, val kind: Kind, val title: String, val body: String, val sid: String) {
    enum class Kind(val wire: String) {
        MAIL("mail"),
        CHAT("chat");

        companion object {
            fun fromWire(raw: String?): Kind? = entries.firstOrNull { it.wire == raw }
        }
    }

    companion object {
        const val MAX_TITLE = 120
        const val MAX_BODY = 160
    }
}
