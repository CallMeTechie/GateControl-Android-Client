package com.gatecontrol.android.notify

import com.gatecontrol.android.notify.model.PushFact
import com.gatecontrol.android.notify.model.PushMessage
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.WlanAlarm
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant

/**
 * Reads what the detail screen and the channel choice need from a message's `data` (kept as JSON text in
 * [PushMessage.dataJson]): `data.wlan` of a „Hausalarm“ message and `data.facts` of any message. Untrusted:
 * every field is checked, text is plain and capped; anything malformed is left out.
 */
object WlanAlarmParser {

    /** Contract version this app reads; another one falls back to the facts. */
    const val VERSION = 1
    const val MAX_FACTS = 6
    private const val MAX_DEVICES = 32
    private const val MAX_NAME = 60
    private val CONTROL_RE = Regex("[\\u0000-\\u001F\\u007F]")

    /** `data.wlan` of an `alarm` message; null for other topics, other versions or a malformed object. */
    fun of(message: PushMessage): WlanAlarm? =
        if (message.topic == PushTopic.ALARM) parse(message.dataJson) else null

    fun parse(dataJson: String?): WlanAlarm? {
        val data = obj(dataJson) ?: return null
        val w = data.get("wlan")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        if (w.int("v") != VERSION) return null
        val level = WlanAlarm.Level.entries.firstOrNull { it.wire == w.str("level") } ?: return null
        val devices = w.get("devices")?.takeIf { it.isJsonArray }?.asJsonArray.orEmpty().mapNotNull { e ->
            val d = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val name = clean(d.str("name"), MAX_NAME).ifEmpty { return@mapNotNull null }
            val state = WlanAlarm.DeviceState.entries.firstOrNull { it.wire == d.str("state") } ?: return@mapNotNull null
            WlanAlarm.Device(name, state)
        }.take(MAX_DEVICES)
        val radio = w.get("radio")?.takeIf { it.isJsonObject }?.asJsonObject?.let { r ->
            WlanAlarm.Radio(
                channel = r.int("channel")?.takeIf { it in 1..233 },
                frames = r.int("frames")?.takeIf { it >= 0 },
                broadcast = r.int("broadcast")?.takeIf { it >= 0 },
                rssi = r.int("rssi")?.takeIf { it in -127..0 },
                beaconRssi = r.int("beacon_rssi")?.takeIf { it in -127..0 },
                spoofed = r.bool("spoofed") == true,
                windowS = r.int("window_s")?.takeIf { it in 1..3600 },
            )
        }
        val watched = w.int("watched")?.takeIf { it in 0..1000 }
        return WlanAlarm(
            incidentId = w.long("incident_id")?.takeIf { it > 0 },
            level = level,
            kind = WlanAlarm.Kind.entries.firstOrNull { it.wire == w.str("kind") },
            active = w.str("state") != "ended",
            gatewayId = w.long("gateway_id")?.takeIf { it > 0 },
            gateway = clean(w.str("gateway"), MAX_NAME).ifEmpty { null },
            startedAt = time(w.str("started_at")),
            endedAt = time(w.str("ended_at")),
            cause = WlanAlarm.Cause.entries.firstOrNull { it.wire == w.str("cause") },
            watched = watched,
            down = w.int("down")?.takeIf { it >= 0 && (watched == null || it <= watched) },
            devices = devices,
            radio = radio,
        )
    }

    /** `data.facts` of any message: at most [MAX_FACTS], plain text (label ≤ 30, value ≤ 40), no repeats. */
    fun facts(dataJson: String?): List<PushFact> {
        val arr = obj(dataJson)?.get("facts")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { e ->
            val o = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val value = clean(o.get("value")?.takeIf { it.isJsonPrimitive }?.asString, 40).ifEmpty { return@mapNotNull null }
            PushFact(clean(o.get("label")?.takeIf { it.isJsonPrimitive }?.asString, 30), value)
        }.distinct().take(MAX_FACTS)
    }

    private fun obj(json: String?): JsonObject? =
        json?.let { runCatching { JsonParser.parseString(it) }.getOrNull() }?.takeIf { it.isJsonObject }?.asJsonObject

    private fun time(value: String?): Long? =
        value?.takeIf { it.length <= 40 }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private fun clean(value: String?, max: Int): String =
        value?.let { CONTROL_RE.replace(it, " ") }?.trim()?.take(max).orEmpty()

    private fun JsonObject.prim(key: String): com.google.gson.JsonPrimitive? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive

    private fun JsonObject.str(key: String): String? = prim(key)?.takeIf { it.isString }?.asString

    private fun JsonObject.bool(key: String): Boolean? = prim(key)?.takeIf { it.isBoolean }?.asBoolean

    private fun JsonObject.long(key: String): Long? =
        prim(key)?.takeIf { it.isNumber }?.asBigDecimal?.let { runCatching { it.longValueExact() }.getOrNull() }

    private fun JsonObject.int(key: String): Int? = long(key)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

    private fun Iterable<JsonElement>?.orEmpty(): Iterable<JsonElement> = this ?: emptyList()
}
