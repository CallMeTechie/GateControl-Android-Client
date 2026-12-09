package com.gatecontrol.android.notify.model

/**
 * `data.wlan` of a „Hausalarm“ message (WLAN-Wächter, core `docs/feature-wlan-guard.md`, `v: 1`): what the detail
 * screen shows. Never a MAC address or BSSID — the message may go to people who are no admins.
 */
data class WlanAlarm(
    val incidentId: Long?,
    val level: Level,
    val kind: Kind?,
    /** `state: active` — the alarm is still running; false = `ended`. */
    val active: Boolean,
    val gatewayId: Long?,
    /** Name of the watching gateway („Gateway Zuhause“). */
    val gateway: String?,
    /** Epoch ms. */
    val startedAt: Long?,
    val endedAt: Long?,
    val cause: Cause?,
    /** Devices watched / gone. */
    val watched: Int?,
    val down: Int?,
    val devices: List<Device>,
    /** Only with a finding of the radio sensor (stage 2). */
    val radio: Radio?,
) {
    /** `high` = alarm „hoch“ (radio and devices), `medium` = one stage alone, `clear` = all-clear. */
    enum class Level(val wire: String) {
        HIGH("high"),
        MEDIUM("medium"),
        CLEAR("clear"),
    }

    enum class Kind(val wire: String) {
        /** Radio sensor and outage watch together. */
        ATTACK("attack"),

        /** Several watched devices gone at once. */
        OUTAGE("outage"),

        /** Deauth flood, devices still connected. */
        DEAUTH("deauth"),

        /** The radio sensor itself is gone. */
        SENSOR("sensor"),
    }

    enum class Cause(val wire: String) {
        DEAUTH("deauth"),
        ROUTER_OR_POWER("router_or_power"),
        WIFI_OR_AP("wifi_or_ap"),
    }

    /** A watched device by its name in the portal. */
    data class Device(val name: String, val state: DeviceState)

    enum class DeviceState(val wire: String) {
        /** Not reachable. */
        DOWN("down"),

        /** Was gone during this alarm and is back. */
        BACK("back"),

        /** Never gone. */
        UP("up"),
    }

    /** What the radio sensor counted (`frames` within `window_s` seconds, `broadcast` of them to everyone). */
    data class Radio(
        val channel: Int?,
        val frames: Int?,
        val broadcast: Int?,
        /** dBm of the deauth frames and, for comparison, of the own access point's beacons. */
        val rssi: Int?,
        val beaconRssi: Int?,
        /** The frames are probably forged (much weaker than the access point). */
        val spoofed: Boolean,
        val windowS: Int?,
    )
}

/** One `data.facts` entry of a message (label may be empty). */
data class PushFact(val label: String, val value: String)
