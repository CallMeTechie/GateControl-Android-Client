package com.gatecontrol.android.notify

import com.gatecontrol.android.network.PushHelloDto
import com.gatecontrol.android.network.PushIdsDto
import com.gatecontrol.android.network.PushNotificationDto
import com.gatecontrol.android.notify.model.EmailChannel
import com.gatecontrol.android.notify.model.HouseholdNotice
import com.gatecontrol.android.notify.model.PushAction
import com.gatecontrol.android.notify.model.PushActionType
import com.gatecontrol.android.notify.model.PushMessage
import com.gatecontrol.android.notify.model.PushPriority
import com.gatecontrol.android.notify.model.PushState
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.QuietHours
import com.gatecontrol.android.notify.model.QuietInfo
import com.gatecontrol.android.notify.model.ServerControl
import com.gatecontrol.android.notify.model.ServerState
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** One parsed server-sent event of `GET /api/v1/client/push`. */
sealed interface PushEvent {
    data class Hello(
        val keepaliveS: Int,
        val via: String,
        val unread: Int,
        val topics: List<PushTopic>,
        /** `hello.state`; null on servers without control events. */
        val state: ServerState? = null,
        /** `hello.quiet`; unknown on servers that do not send it. */
        val quiet: QuietInfo = QuietInfo.UNKNOWN,
    ) : PushEvent

    data class Notification(val message: PushMessage) : PushEvent

    /** Read on another device of the same person: hide here. Notification ids. */
    data class Read(val ids: List<Long>) : PushEvent

    /** Withdrawn by the server (e.g. replaced by an all-clear). Notification ids. */
    data class Revoke(val ids: List<Long>) : PushEvent

    /** `event: control` (no id, not acked): something changed on the server. */
    data class Control(val control: ServerControl) : PushEvent

    /**
     * `event: plugin` (core 1.177+, no id, not acked): a plugin's realtime
     * event for this person, e.g. the messenger's `message.new` or
     * `typing`. [data] is the plugin's JSON (≤ 4 KB) or null; untrusted —
     * the app feature that knows the plugin validates every field.
     */
    data class Plugin(val plugin: String, val type: String, val data: JsonElement?) : PushEvent

    /**
     * `event: household_notice` (core 1.331+, no id, not acked, never stored): a new mail or chat message of the person
     * signed in on this household TV right now. Only GateControl TV looks at it, and only while [HouseholdNotice.sid]
     * is its own session.
     */
    data class Household(val notice: HouseholdNotice) : PushEvent

    /** Unknown or malformed event (future types, `policy`, …): ignored. */
    data class Ignored(val type: String?, val reason: String) : PushEvent
}

/**
 * Turns SSE frames (event type + data) into [PushEvent]s and server payloads
 * into [PushMessage]s. Everything the server sends is validated here: only
 * plain text is shown, actions come from the fixed list of the contract and
 * their targets must be app routes or portal paths.
 */
object PushEventParser {

    private val gson = Gson()

    const val DEFAULT_KEEPALIVE_S = 25
    private const val MAX_TITLE = 120
    private const val MAX_BODY = 1000
    private const val MAX_ACTIONS = 4
    private const val MAX_IDS = 1000
    /** The server caps `data` at 4 KB; JSON escaping may add a little. */
    private const val MAX_DATA_JSON = 8192

    private val APP_ROUTE_RE = Regex("^(?:vpn|services|gateways|inbox|plg-[a-z0-9]+(?:-[a-z0-9]+)*)$")
    private val TOPIC_RE = Regex(
        "^(?:security|devices|alarm|services|system|admin_notice|plugin:[a-z0-9]+(?:-[a-z0-9]+)*:[a-z][a-z0-9_-]{0,31})$",
    )
    /** Id of a fixed-list action (server: ≤ 40). */
    val ACTION_ID_RE = Regex("^[A-Za-z0-9_.:-]{1,40}$")
    /** Same shape the server accepts for the `action` of an ack: ≤ 64, so a quick action id fits. */
    val ACK_ACTION_RE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    /** Id of a callback button (core: `[a-z0-9_-]{1,32}`). */
    val CALLBACK_ID_RE = Regex("^[a-z0-9_-]{1,32}$")
    /** Quick action id (core quickActions.js ACTION_ID_RE). */
    val QUICK_ACTION_ID_RE = Regex("^[A-Za-z0-9:._-]{1,64}$")
    /** Plugin id of a quick_action (same shape as in the topic). */
    private val PLUGIN_ID_RE = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    /** Picture of a message: a path under `/notify-media/` on the own server, nothing else. */
    val IMAGE_PATH_RE = Regex("^/notify-media/[A-Za-z0-9_-]{8,128}\\.(?:jpg|jpeg|png|webp)$")
    private val PORTAL_PATH_RE = Regex("^/[A-Za-z0-9._~!$&'()*+,;=:@%/?#-]{0,300}$")
    private val CONTROL_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val POLICY_VERSION_RE = Regex("^[A-Za-z0-9._:-]{1,64}$")
    private val CONFIG_HASH_RE = Regex("^[A-Za-z0-9+/=_.:-]{1,128}$")
    private val TIMESTAMP_RE = Regex("^[0-9TZ:+. -]{1,40}$")
    private val HHMM_RE = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
    private val TZ_RE = Regex("^[A-Za-z0-9_+/-]{1,64}$")
    /** Only plugin topics have an e-mail channel (core personMail.mailTopic). */
    private val EMAIL_TOPIC_RE = Regex("^plugin:[a-z0-9]+(?:-[a-z0-9]+)*:[a-z][a-z0-9_-]{0,31}$")

    fun parse(type: String?, id: String?, data: String): PushEvent = try {
        when (type) {
            "hello" -> hello(gson.fromJson(data, PushHelloDto::class.java), objectOrEmpty(data))
            "control" -> control(JsonParser.parseString(data).asJsonObject)
            "notification" -> notification(gson.fromJson(data, PushNotificationDto::class.java), id)
            "read" -> PushEvent.Read(ids(gson.fromJson(data, PushIdsDto::class.java)))
            "revoke" -> PushEvent.Revoke(ids(gson.fromJson(data, PushIdsDto::class.java)))
            "plugin" -> plugin(data)
            "household_notice" -> householdNotice(data)
            else -> PushEvent.Ignored(type, "unknown_type")
        }
    } catch (e: Exception) {
        // Class name only: the payload may carry personal text.
        PushEvent.Ignored(type, "malformed_${e.javaClass.simpleName}")
    }

    private fun hello(dto: PushHelloDto?, raw: JsonObject): PushEvent.Hello {
        val topics = dto?.topics.orEmpty().mapNotNull { t ->
            val tid = t.id?.takeIf { TOPIC_RE.matches(it) } ?: return@mapNotNull null
            PushTopic(tid, clean(t.label, 80).ifBlank { tid })
        }.distinctBy { it.id }
        return PushEvent.Hello(
            keepaliveS = (dto?.keepaliveS ?: DEFAULT_KEEPALIVE_S).coerceIn(5, 600),
            via = if (dto?.via == "tunnel") "tunnel" else "direct",
            unread = (dto?.unread ?: 0).coerceAtLeast(0),
            topics = topics,
            state = raw.obj("state")?.let(::serverState),
            quiet = quietInfo(raw),
        )
    }

    /** `hello.state`; fields that are missing or malformed stay null (= unknown). */
    fun serverState(o: JsonObject): ServerState = ServerState(
        policyVersion = policyVersion(o.get("policy_version")),
        peerEnabled = o.bool("peer_enabled"),
        supportBundleRequested = o.bool("support_bundle_requested"),
        supportBundleRequestedAt = timestamp(o.str("support_bundle_requested_at")),
        configHash = o.str("config_hash")?.takeIf { CONFIG_HASH_RE.matches(it) },
    )

    /** Type of a plugin event as the core accepts it from `gc.events.emit`. */
    private val PLUGIN_EVENT_TYPE_RE = Regex("^[a-z][a-z0-9._-]{0,63}$")

    /** `{ plugin, type, data }`; anything else (or too big) is ignored. */
    private fun plugin(raw: String): PushEvent {
        if (raw.length > MAX_DATA_JSON) return PushEvent.Ignored("plugin", "too_large")
        val o = JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
            ?: return PushEvent.Ignored("plugin", "invalid")
        val plugin = o.str("plugin")?.takeIf { it.length <= 64 && PLUGIN_ID_RE.matches(it) }
            ?: return PushEvent.Ignored("plugin", "invalid_plugin")
        val type = o.str("type")?.takeIf { PLUGIN_EVENT_TYPE_RE.matches(it) }
            ?: return PushEvent.Ignored("plugin", "invalid_type")
        val data = o.get("data")?.takeIf { !it.isJsonNull }
        return PushEvent.Plugin(plugin, type, data)
    }

    private val SID_RE = Regex("^[0-9a-f]{16}$")

    /** `{ id, kind: mail|chat, title, body, at, sid }`; plain text, title ≤ 120, body ≤ 160; anything else is ignored. */
    private fun householdNotice(raw: String): PushEvent {
        if (raw.length > MAX_DATA_JSON) return PushEvent.Ignored("household_notice", "too_large")
        val o = JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
            ?: return PushEvent.Ignored("household_notice", "invalid")
        val kind = HouseholdNotice.Kind.fromWire(o.str("kind")) ?: return PushEvent.Ignored("household_notice", "invalid_kind")
        val sid = o.str("sid")?.takeIf { SID_RE.matches(it) } ?: return PushEvent.Ignored("household_notice", "invalid_sid")
        val title = clean(o.str("title"), HouseholdNotice.MAX_TITLE)
        if (title.isBlank()) return PushEvent.Ignored("household_notice", "invalid_title")
        val id = o.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.takeIf { it > 0 } ?: 0L
        return PushEvent.Household(HouseholdNotice(id, kind, title, clean(o.str("body"), HouseholdNotice.MAX_BODY), sid))
    }

    /** `ids` of the control `places`: at most 100 positive ids, never a name or a point. */
    private fun placeIds(e: com.google.gson.JsonElement?): List<Long> =
        e?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { v -> v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.takeIf { it > 0 } }
            ?.distinct()?.take(100).orEmpty()

    private fun control(o: JsonObject): PushEvent {
        val control = when (o.str("type")) {
            "policy_changed" -> ServerControl.PolicyChanged(policyVersion(o.get("policy_version")))
            "support_bundle_requested" -> ServerControl.SupportBundleRequested(timestamp(o.str("requested_at")))
            "peer_state" -> ServerControl.PeerState(o.bool("enabled") ?: return PushEvent.Ignored("control", "invalid"))
            "config_changed" -> ServerControl.ConfigChanged
            "places" -> ServerControl.PlacesChanged(placeIds(o.get("ids")), o.bool("deleted") == true)
            "household_session" -> ServerControl.HouseholdSession(
                o.str("state")?.takeIf { it.length <= 32 } ?: return PushEvent.Ignored("control", "invalid"),
                o.str("reason")?.takeIf { it.length <= 32 },
            )
            else -> return PushEvent.Ignored("control", "unknown_control")
        }
        return PushEvent.Control(control)
    }

    /**
     * Quiet hours of `hello` or of the `GET push/prefs` answer ([o] is the
     * whole object): unknown when the field is missing (older server) or
     * malformed, none when it is null.
     */
    fun quietInfo(o: JsonObject): QuietInfo {
        if (!o.has("quiet")) return QuietInfo.UNKNOWN
        val q = o.get("quiet")
        if (q == null || q.isJsonNull) return QuietInfo.NONE
        if (!q.isJsonObject) return QuietInfo.UNKNOWN
        val qo = q.asJsonObject
        val from = qo.str("from")?.takeIf { HHMM_RE.matches(it) } ?: return QuietInfo.UNKNOWN
        val to = qo.str("to")?.takeIf { HHMM_RE.matches(it) } ?: return QuietInfo.UNKNOWN
        if (from == to) return QuietInfo.NONE
        return QuietInfo(
            known = true,
            hours = QuietHours(
                from = from,
                to = to,
                tz = qo.str("tz")?.takeIf { TZ_RE.matches(it) },
                criticalBypass = qo.bool("critical_bypass") ?: true,
            ),
        )
    }

    /**
     * The e-mail channel of the `GET push/prefs` answer ([o] is the whole
     * object): unknown when `email_topics` is missing (server before
     * 1.225.0) or not a list; entries without an id or a boolean are left
     * out, as are ids that are no plugin topic.
     */
    fun emailChannel(o: JsonObject): EmailChannel {
        val list = o.get("email_topics")?.takeIf { it.isJsonArray }?.asJsonArray ?: return EmailChannel.UNKNOWN
        val topics = LinkedHashMap<String, Boolean>()
        for (e in list) {
            if (!e.isJsonObject) continue
            val t = e.asJsonObject
            val id = t.str("id")?.takeIf { EMAIL_TOPIC_RE.matches(it) } ?: continue
            val on = t.bool("enabled") ?: continue
            if (topics.size < 200) topics[id] = on
        }
        val to = o.str("email_to")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 254 && !CONTROL_RE.containsMatchIn(it) }
        return EmailChannel(known = true, topics = topics, to = to, ready = o.bool("email_ready") == true)
    }

    /**
     * Opaque version text (the server sends 16 hex characters, as in the
     * heartbeat and the policy ETag); a number is taken as its text.
     * Anything else is unknown. Never compared other than for equality.
     */
    private fun policyVersion(e: JsonElement?): String? {
        if (e == null || !e.isJsonPrimitive) return null
        val p = e.asJsonPrimitive
        val text = when {
            p.isNumber -> p.asBigDecimal.stripTrailingZeros().toPlainString()
            p.isString -> p.asString
            else -> return null
        }
        return text.takeIf { POLICY_VERSION_RE.matches(it) }
    }

    private fun objectOrEmpty(data: String): JsonObject =
        runCatching { JsonParser.parseString(data).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull() ?: JsonObject()

    private fun timestamp(value: String?): String? = value?.trim()?.takeIf { TIMESTAMP_RE.matches(it) }

    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun notification(dto: PushNotificationDto?, sseId: String?): PushEvent {
        val message = toMessage(dto, sseId?.toLongOrNull())
            ?: return PushEvent.Ignored("notification", "invalid")
        return PushEvent.Notification(message)
    }

    private fun ids(dto: PushIdsDto?): List<Long> =
        dto?.ids.orEmpty().filter { it > 0 }.distinct().take(MAX_IDS)

    /**
     * A server notification (stream event or inbox item) as [PushMessage];
     * null when it lacks what the contract guarantees (seq, id, title).
     */
    fun toMessage(dto: PushNotificationDto?, fallbackSeq: Long? = null, receivedAt: Long = 0L, via: String? = null): PushMessage? {
        if (dto == null) return null
        val seq = dto.seq ?: fallbackSeq ?: return null
        val id = dto.id ?: return null
        if (seq <= 0 || id <= 0) return null
        val kind = dto.kind?.takeIf { it == PushMessage.KIND_MESSAGE || it == PushMessage.KIND_DATA }
        val title = clean(dto.title, MAX_TITLE)
        // A data push (core 1.193+) carries only `data`: no title needed.
        if (title.isBlank() && kind != PushMessage.KIND_DATA) return null
        val topic = dto.topic?.takeIf { TOPIC_RE.matches(it) } ?: PushTopic.ADMIN_NOTICE
        val state = when (dto.state) {
            PushState.READ -> PushState.READ
            PushState.DISMISSED -> PushState.DISMISSED
            else -> PushState.DELIVERED
        }
        return PushMessage(
            seq = seq,
            id = id,
            eventId = clean(dto.eventId, 80),
            topic = topic,
            priority = PushPriority.fromWire(dto.priority).wire,
            title = title,
            // „Hausalarm“: the facts stay out of the text (lock screen) — the detail screen lists them.
            body = clean(dto.body, MAX_BODY, keepNewlines = true).let { if (topic == PushTopic.ALARM) it else withFacts(it, dto.data) },
            createdAt = dto.createdAt?.take(40),
            expiresAt = dto.expiresAt?.take(40),
            collapseKey = dto.collapseKey?.take(120)?.takeIf { it.isNotBlank() },
            silent = dto.silent == true,
            route = route(dto.data),
            actions = actions(dto.data),
            state = state,
            receivedAt = receivedAt,
            via = via,
            dataJson = dto.data?.toString()?.takeIf { it.length <= MAX_DATA_JSON },
            imageUrl = imagePath(dto.imageUrl),
            kind = kind,
        )
    }

    /** `imageUrl`: only a `/notify-media/…` path (resolved against the own server by the app). */
    fun imagePath(value: String?): String? = value?.trim()?.takeIf { IMAGE_PATH_RE.matches(it) }

    private fun route(data: JsonObject?): String? {
        val r = data?.get("route")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        return r.takeIf { APP_ROUTE_RE.matches(it) }
    }

    /**
     * `data.facts: [{ label, value }]` (e.g. a Familie reminder: "Ladestand
     * 32 %", "Termin Mo 07:30") as a last line of the text, at most four.
     *
     * A fact that adds nothing is left out: one whose value and label both
     * already appear in the body (e.g. Smart Home "Batterie schwach", whose
     * body already names "Bewegungsmelder Wintergarten 14 %"), and repeats
     * of the same fact. When nothing new remains, no extra line is added.
     */
    internal fun withFacts(body: String, data: JsonObject?): String {
        val arr = data?.get("facts")?.takeIf { it.isJsonArray }?.asJsonArray ?: return body
        val bodyKey = factKey(body)
        val seen = HashSet<String>()
        val facts = arr.mapNotNull { e ->
            val o = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val label = clean(o.get("label")?.takeIf { it.isJsonPrimitive }?.asString, 30)
            val value = clean(o.get("value")?.takeIf { it.isJsonPrimitive }?.asString, 40)
            if (value.isEmpty()) return@mapNotNull null
            val labelKey = factKey(label)
            val valueKey = factKey(value)
            if (!seen.add("$labelKey\u0000$valueKey")) return@mapNotNull null
            if (bodyKey.contains(valueKey) && (labelKey.isEmpty() || bodyKey.contains(labelKey))) return@mapNotNull null
            if (label.isEmpty()) value else "$label: $value"
        }.take(4)
        if (facts.isEmpty()) return body
        val line = facts.joinToString(" · ")
        return (if (body.isEmpty()) line else "$body\n$line").take(MAX_BODY)
    }

    /**
     * [body] without the facts line [withFacts] added to it (the detail screen lists the facts on their own).
     * Unchanged when the last line is not exactly that line.
     */
    fun withoutFacts(body: String, dataJson: String?): String {
        if (body.isEmpty() || dataJson == null) return body
        val data = runCatching { JsonParser.parseString(dataJson) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return body
        val cut = body.lastIndexOf('\n')
        val prefix = if (cut >= 0) body.substring(0, cut) else ""
        return if (withFacts(prefix, data) == body) prefix else body
    }

    private val FACT_SPACE_RE = Regex("[\\s\\u00A0\\u2007\\u202F]+")

    /** Text as compared for redundant facts: lower case, any run of spaces as one. */
    private fun factKey(text: String): String = FACT_SPACE_RE.replace(text, " ").trim().lowercase()

    private fun actions(data: JsonObject?): List<PushAction> {
        val arr = data?.get("actions")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = mutableListOf<PushAction>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            fun str(key: String): String? = o.get(key)?.takeIf { it.isJsonPrimitive }?.asString
            val type = str("type")?.takeIf { it in PushActionType.ALL } ?: continue
            if (type == PushActionType.QUICK_ACTION) {
                quickAction(o)?.let { out += it }
                if (out.size == MAX_ACTIONS) break
                continue
            }
            // A callback names what the plugin gets back: without a valid id it is dropped.
            if (type == PushActionType.CALLBACK && str("id")?.let { CALLBACK_ID_RE.matches(it) } != true) continue
            val id = str("id")?.takeIf { ACTION_ID_RE.matches(it) } ?: type
            val label = clean(str("label"), 40)
            val target = str("target")
            val validTarget = when (type) {
                PushActionType.OPEN_APP_ROUTE -> target?.takeIf { APP_ROUTE_RE.matches(it) } ?: continue
                // A path on the own portal — never a URL to somewhere else.
                PushActionType.OPEN_PORTAL -> target?.takeIf { PORTAL_PATH_RE.matches(it) && !it.startsWith("//") } ?: continue
                else -> null
            }
            out += PushAction(id = id, label = label.ifBlank { id }, type = type, target = validTarget)
            if (out.size == MAX_ACTIONS) break
        }
        return out.distinctBy { it.id }
    }

    /**
     * `{ id, label, type:'quick_action', plugin, confirm, auth? }`: one of the
     * sending plugin's quick actions (core checks that the plugin is the
     * sender). Without a valid id, plugin or label it is dropped.
     */
    private fun quickAction(o: JsonObject): PushAction? {
        val id = o.str("id")?.takeIf { QUICK_ACTION_ID_RE.matches(it) } ?: return null
        val plugin = o.str("plugin")?.takeIf { it.length <= 64 && PLUGIN_ID_RE.matches(it) } ?: return null
        val label = clean(o.str("label"), 40).ifBlank { return null }
        return PushAction(
            id = id,
            label = label,
            type = PushActionType.QUICK_ACTION,
            plugin = plugin,
            confirm = o.bool("confirm") == true,
            auth = if (o.str("auth") == PushAction.AUTH_DEVICE) PushAction.AUTH_DEVICE else null,
        )
    }

    /** Plain text only: control characters removed, length capped. */
    private fun clean(value: String?, max: Int, keepNewlines: Boolean = false): String {
        if (value.isNullOrEmpty()) return ""
        var s = CONTROL_RE.replace(value, "")
        if (!keepNewlines) s = s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
        return s.trim().take(max)
    }
}
