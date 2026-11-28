package com.gatecontrol.android.quickactions

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuickActionTileBadgesTest {

    private val battery = "M2 7h16v10H2zM21 10v4M6 10v4"
    private fun badge(value: String, state: String = "good") =
        QuickActionReadingItem("badge", "Batterie", value = value, unit = "%", icon = battery, state = state)

    // The door plugin: the battery rides on the lock's switch only.
    private val open = QuickActionItem("gatecontrol-door", "Tür & Kamera", "1:open", "Haustür öffnen", deviceId = "lock:1", deviceTitle = "Haustür")
    private val lockSwitch = QuickActionItem(
        "gatecontrol-door", "Tür & Kamera", "1:toggle", "Aufgesperrt", toggle = true, state = "off", deviceId = "lock:1", deviceTitle = "Haustür",
        widget = QuickActionWidgetItem(value = "Aufgesperrt", power = false, badge = badge("40")),
    )
    // The car: the charge level rides on the climate action, the lock has none.
    private val climate = QuickActionItem(
        "gatecontrol-skoda", "Fahrzeuge", "climate:1", "Klimatisierung", toggle = true, state = "off", deviceId = "car:1", deviceTitle = "Elroq",
        widget = QuickActionWidgetItem(power = false, badge = badge("31")),
    )
    private val carLock = QuickActionItem("gatecontrol-skoda", "Fahrzeuge", "lock:1", "Verriegelt", toggle = true, state = "on", deviceId = "car:1", deviceTitle = "Elroq")
    private val heater = QuickActionItem("gatecontrol-smarthome", "Smart Home", "switch:4", "Heizlüfter", toggle = true, state = "off")
    private val actions = listOf(climate, carLock, open, lockSwitch, heater)

    private fun texts(tiles: List<QuickActionItem>, from: List<QuickActionItem> = actions) =
        QuickActionTileBadges.of(tiles, from).mapValues { it.value.text }

    @Test
    fun `the device's badge goes to its first button in the arranged order, not to the one carrying it`() {
        // as on the screenshot: Haustür öffnen … Verriegelt, Aufgesperrt
        assertEquals(
            mapOf(open.key to "40 %", carLock.key to "31 %"),
            texts(listOf(open, heater, carLock, lockSwitch)),
        )
    }

    @Test
    fun `the carrier first keeps it, the device's other buttons after it have none`() {
        assertEquals(mapOf(lockSwitch.key to "40 %"), texts(listOf(lockSwitch, open)))
    }

    @Test
    fun `a single button of a device shows the device's badge`() {
        assertEquals(mapOf(carLock.key to "31 %"), texts(listOf(carLock)))
        assertEquals(mapOf(open.key to "40 %"), texts(listOf(open)))
    }

    @Test
    fun `devices are counted apart - two locks each show their own battery`() {
        val open2 = open.copy(id = "2:open", title = "Garage öffnen", deviceId = "lock:2")
        val switch2 = lockSwitch.copy(id = "2:toggle", deviceId = "lock:2", widget = lockSwitch.widget!!.copy(badge = badge("12", "crit")))
        val all = actions + open2 + switch2
        val b = QuickActionTileBadges.of(listOf(open, open2, lockSwitch, switch2), all)
        assertEquals(mapOf(open.key to "40 %", open2.key to "12 %"), b.mapValues { it.value.text })
        assertEquals("crit", b[open2.key]?.tone)
    }

    @Test
    fun `the same device id in another plugin is another device`() {
        val other = open.copy(plugin = "other", id = "x")
        assertEquals(mapOf(open.key to "40 %"), texts(listOf(open, other)))
    }

    @Test
    fun `without the server's list the pins' own badges count`() {
        assertEquals(mapOf(open.key to "40 %"), texts(listOf(open, lockSwitch), from = emptyList()))
    }

    @Test
    fun `nothing for a device without a badge or a lone action`() {
        assertTrue(QuickActionTileBadges.of(listOf(heater), actions).isEmpty())
        assertTrue(QuickActionTileBadges.of(emptyList(), actions).isEmpty())
    }

    @Test
    fun `a button's own badge wins over the device's`() {
        val own = carLock.copy(widget = QuickActionWidgetItem(power = false, badge = badge("99")))
        assertEquals(mapOf(own.key to "99 %"), texts(listOf(own), listOf(climate, own)))
    }

    // A symbol without a value (Synology's shield, Proxmox's server) on one action of a device.
    private val shield = "M12 2l8 4v6c0 5-3.5 9-8 10-4.5-1-8-5-8-10V6z"
    private val nas = QuickActionItem(
        "gatecontrol-synology", "Synology", "nas:1:status", "Status", deviceId = "nas:1", deviceTitle = "NAS",
        widget = QuickActionWidgetItem(badge = QuickActionReadingItem("badge", "Sicherheit", icon = shield, state = "good")),
    )
    private val nasBackup = QuickActionItem("gatecontrol-synology", "Synology", "nas:1:backup", "Sicherung starten", deviceId = "nas:1", deviceTitle = "NAS")
    private val nasReboot = QuickActionItem("gatecontrol-synology", "Synology", "nas:1:reboot", "Neu starten", deviceId = "nas:1", deviceTitle = "NAS")

    @Test
    fun `a badge without a value is not passed on to the device's other buttons`() {
        val all = actions + nas + nasBackup + nasReboot
        val b = QuickActionTileBadges.of(listOf(nasBackup, nasReboot), all)
        assertTrue(b.isEmpty(), "got $b")
        // neither without the server's list
        assertTrue(QuickActionTileBadges.of(listOf(nasBackup, nas), emptyList()).keys == setOf(nas.key))
    }

    @Test
    fun `a badge without a value stays on its own button, wherever it stands - as before`() {
        val all = actions + nas + nasBackup + nasReboot
        val b = QuickActionTileBadges.of(listOf(nasBackup, nasReboot, nas), all)
        assertEquals(setOf(nas.key), b.keys)
        assertEquals(null, b[nas.key]?.text)
        assertEquals("Sicherheit", b[nas.key]?.description)
        assertEquals(setOf(nas.key), QuickActionTileBadges.of(listOf(nas, nasBackup), all).keys)
    }

    @Test
    fun `a badge with a value is passed on, to the device's first button`() {
        assertEquals(mapOf(carLock.key to "31 %"), texts(listOf(carLock, climate)))
        assertEquals(mapOf(open.key to "40 %"), texts(listOf(heater, open, lockSwitch)))
    }

    @Test
    fun `a device's value badge passes on, while a symbol badge of the same device stays put`() {
        val car = climate.copy(deviceId = "nas:1", plugin = nas.plugin)
        val all = listOf(nas, car, nasBackup)
        val b = QuickActionTileBadges.of(listOf(nasBackup, nas, car), all)
        assertEquals(mapOf(nasBackup.key to "31 %", nas.key to null), b.mapValues { it.value.text })
    }
}
