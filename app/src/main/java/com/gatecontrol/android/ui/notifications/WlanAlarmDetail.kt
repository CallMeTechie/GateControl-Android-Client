package com.gatecontrol.android.ui.notifications

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.R
import com.gatecontrol.android.notify.model.PushFact
import com.gatecontrol.android.notify.model.WlanAlarm
import com.gatecontrol.android.ui.components.GcCard
import com.gatecontrol.android.ui.components.GcChip
import com.gatecontrol.android.ui.components.GcRowDivider
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One row of the detail lists: a label, the value and chips beside it. */
internal data class DetailRow(val label: String, val value: String, val chips: List<Pair<String, GcTone>> = emptyList())

/** Level of a Hausalarm as the hero chip shows it. */
@StringRes
internal fun wlanLevelLabel(level: WlanAlarm.Level): Int = when (level) {
    WlanAlarm.Level.HIGH -> R.string.push_wlan_level_high
    WlanAlarm.Level.MEDIUM -> R.string.push_wlan_level_medium
    WlanAlarm.Level.CLEAR -> R.string.push_wlan_level_clear
}

internal fun wlanLevelTone(level: WlanAlarm.Level): GcTone = when (level) {
    WlanAlarm.Level.HIGH -> GcTone.Error
    WlanAlarm.Level.MEDIUM -> GcTone.Warn
    WlanAlarm.Level.CLEAR -> GcTone.Ok
}

@StringRes
internal fun wlanKindLabel(kind: WlanAlarm.Kind): Int = when (kind) {
    WlanAlarm.Kind.ATTACK -> R.string.push_wlan_kind_attack
    WlanAlarm.Kind.OUTAGE -> R.string.push_wlan_kind_outage
    WlanAlarm.Kind.DEAUTH -> R.string.push_wlan_kind_deauth
    WlanAlarm.Kind.SENSOR -> R.string.push_wlan_kind_sensor
}

@StringRes
internal fun wlanCauseLabel(cause: WlanAlarm.Cause): Int = when (cause) {
    WlanAlarm.Cause.DEAUTH -> R.string.push_wlan_cause_deauth
    WlanAlarm.Cause.ROUTER_OR_POWER -> R.string.push_wlan_cause_router
    WlanAlarm.Cause.WIFI_OR_AP -> R.string.push_wlan_cause_wifi
}

/** „weg“ (red), „zurück“ (green), „da“ (green) — as in the portal's list of watched devices. */
internal fun wlanDeviceState(state: WlanAlarm.DeviceState): Pair<Int, GcTone> = when (state) {
    WlanAlarm.DeviceState.DOWN -> R.string.push_wlan_device_down to GcTone.Error
    WlanAlarm.DeviceState.BACK -> R.string.push_wlan_device_back to GcTone.Ok
    WlanAlarm.DeviceState.UP -> R.string.push_wlan_device_up to GcTone.Ok
}

/** „heute, 02:14:07“ / „gestern, …“ / date and time. */
@Composable
private fun dayTime(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochMilli(epochMs).atZone(zone)
    val day = when (at.toLocalDate()) {
        LocalDate.now(zone) -> stringResource(R.string.push_inbox_today).lowercase()
        LocalDate.now(zone).minusDays(1) -> stringResource(R.string.push_inbox_yesterday).lowercase()
        else -> dateOf(at.toLocalDate())
    }
    return day + ", " + at.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
}

/** Now, ticking every 30 s while [active] (the chip „läuft seit …“). */
@Composable
internal fun rememberNow(active: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        while (active) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    return now
}

/** The state chip of the hero: „läuft seit 3 min“ or „beendet“. */
@Composable
internal fun wlanStateChip(alarm: WlanAlarm, now: Long): Pair<String, GcTone>? = when {
    alarm.level == WlanAlarm.Level.CLEAR -> null
    !alarm.active -> stringResource(R.string.push_wlan_ended) to GcTone.Ok
    alarm.startedAt != null -> stringResource(R.string.push_wlan_running, shortDuration(now - alarm.startedAt!!)) to GcTone.Error
    else -> null
}

/** „Was passiert ist“: stage, gateway, radio finding, devices gone, cause, start, end and duration. */
@Composable
internal fun wlanRows(alarm: WlanAlarm): List<DetailRow> {
    val rows = mutableListOf<DetailRow>()
    alarm.kind?.let { rows += DetailRow(stringResource(R.string.push_wlan_stage), stringResource(wlanKindLabel(it))) }
    alarm.gateway?.let { rows += DetailRow(stringResource(R.string.push_wlan_gateway), it) }
    alarm.radio?.let { r ->
        r.channel?.let { rows += DetailRow(stringResource(R.string.push_wlan_channel), it.toString()) }
        if (r.frames != null) {
            val value = if (r.windowS != null) stringResource(R.string.push_wlan_frames_value, r.frames!!, r.windowS!!) else r.frames.toString()
            val chips = listOfNotNull(r.broadcast?.takeIf { it > 0 }?.let { stringResource(R.string.push_wlan_frames_broadcast, it) to GcTone.Neutral })
            rows += DetailRow(stringResource(R.string.push_wlan_frames), value, chips)
        }
        if (r.rssi != null) {
            val chips = buildList {
                if (r.spoofed) add(stringResource(R.string.push_wlan_spoofed) to GcTone.Warn)
                r.beaconRssi?.let { add(stringResource(R.string.push_wlan_rssi_beacon, it) to GcTone.Neutral) }
            }
            rows += DetailRow(stringResource(R.string.push_wlan_rssi), stringResource(R.string.push_wlan_rssi_value, r.rssi!!), chips)
        }
    }
    if (alarm.down != null && alarm.watched != null && alarm.watched!! > 0) {
        rows += DetailRow(stringResource(R.string.push_wlan_down), stringResource(R.string.push_wlan_down_value, alarm.down!!, alarm.watched!!))
    }
    alarm.cause?.let { rows += DetailRow(stringResource(R.string.push_wlan_cause), stringResource(wlanCauseLabel(it))) }
    alarm.startedAt?.let { rows += DetailRow(stringResource(R.string.push_wlan_started), dayTime(it)) }
    val ended = alarm.endedAt
    if (ended != null) {
        rows += DetailRow(stringResource(R.string.push_wlan_ended_at), dayTime(ended))
        alarm.startedAt?.takeIf { it <= ended }?.let { rows += DetailRow(stringResource(R.string.push_wlan_duration), shortDuration(ended - it)) }
    }
    return rows
}

/** A titled card of label/value rows (the facts of any message, the Hausalarm's „Was passiert ist“). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailRowsCard(title: String, rows: List<DetailRow>) {
    if (rows.isEmpty()) return
    val extra = GateControlTheme.extraColors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GcSectionLabel(title, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
        GcCard(contentPadding = PaddingValues(vertical = 4.dp), verticalArrangement = Arrangement.Top) {
            rows.forEachIndexed { i, row ->
                if (i > 0) GcRowDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    if (row.label.isEmpty()) {
                        // a device: its name, the state at the end
                        Text(row.value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                        row.chips.forEach { (text, tone) -> GcChip(text, tone = tone, small = true) }
                        return@Row
                    }
                    Text(row.label, style = MaterialTheme.typography.bodyMedium, color = extra.muted, modifier = Modifier.weight(0.42f))
                    FlowRow(
                        Modifier.weight(0.58f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(row.value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        row.chips.forEach { (text, tone) -> GcChip(text, tone = tone, small = true) }
                    }
                }
            }
        }
    }
}

/** The facts of a message (`data.facts`) as a list. */
@Composable
internal fun FactsCard(facts: List<PushFact>) {
    // a fact without a label spans the row like a device's name
    DetailRowsCard(stringResource(R.string.push_detail_section_facts), facts.map { DetailRow(it.label, it.value) })
}

/** „Was passiert ist“ and „Überwachte Geräte“ of a Hausalarm. */
@Composable
internal fun WlanAlarmSections(alarm: WlanAlarm) {
    DetailRowsCard(stringResource(R.string.push_wlan_section_what), wlanRows(alarm))
    if (alarm.devices.isNotEmpty()) {
        DetailRowsCard(
            stringResource(R.string.push_wlan_section_devices),
            alarm.devices.map { d ->
                val (label, tone) = wlanDeviceState(d.state)
                DetailRow("", d.name, listOf(stringResource(label) to tone))
            },
        )
    }
}
