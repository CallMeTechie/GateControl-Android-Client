package com.gatecontrol.android.notify

import com.gatecontrol.android.notify.model.PushMessage
import com.gatecontrol.android.notify.model.PushTopic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PushChannelsTest {

    private fun msg(priority: String, topic: String = "devices", silent: Boolean = false, id: Long = 1, ck: String? = null) =
        PushMessage(
            seq = id, id = id, eventId = "e", topic = topic, priority = priority, title = "t", body = "",
            createdAt = null, expiresAt = null, collapseKey = ck, silent = silent, route = null, actions = emptyList(),
        )

    @Test
    fun `priority maps to channel and importance`() {
        assertEquals(PushChannels.CRITICAL, PushChannels.channelFor(msg("critical")).id)
        assertEquals(ChannelImportance.HIGH, PushChannels.channelFor(msg("critical")).importance)
        assertEquals(PushChannels.INFO, PushChannels.channelFor(msg("info")).id)
        // Info: no sound, but not a "silent" (low) channel — those are hidden on the lock screen.
        assertEquals(ChannelImportance.DEFAULT, PushChannels.channelFor(msg("info")).importance)
        assertEquals(false, PushChannels.channelFor(msg("info")).sound)
        assertEquals(true, PushChannels.channelFor(msg("normal")).sound)
        assertEquals("push_info_quiet", PushChannels.INFO)
        assertEquals("push_topic_devices", PushChannels.channelFor(msg("normal")).id)
        assertEquals("push_topic_devices", PushChannels.channelFor(msg("high")).id)
        assertEquals(ChannelImportance.DEFAULT, PushChannels.channelFor(msg("high")).importance)
        assertEquals(ChannelImportance.HIGH, PushChannels.channelFor(msg("normal", topic = "security")).importance)
    }

    @Test
    fun `silent beats priority`() {
        val c = PushChannels.channelFor(msg("critical", silent = true))
        assertEquals(PushChannels.SILENT, c.id)
        assertEquals(ChannelImportance.LOW, c.importance)
        assertEquals(false, c.sound)
    }

    @Test
    fun `plugin topics get their own channel with the server label`() {
        val specs = PushChannels.forTopics(listOf(PushTopic("plugin:skoda:charging", "Fahrzeug · Laden")))
        assertEquals("push_topic_plugin:skoda:charging", specs.single().id)
        assertEquals("Fahrzeug · Laden", specs.single().label)
        assertNull(specs.single().key)
        assertEquals(ChannelImportance.DEFAULT, specs.single().importance)
    }

    @Test
    fun `fixed channels cover every core topic and the connection channel at min importance`() {
        val ids = PushChannels.fixed().associateBy { it.id }
        // The Hausalarm's channels only appear once the server offers the topic (hello).
        PushTopic.CORE.filter { it != PushTopic.ALARM }.forEach { assertTrue(PushChannels.topicChannelId(it) in ids, it) }
        assertTrue(PushChannels.ALARM !in ids && PushChannels.ALARM_STD !in ids && PushChannels.topicChannelId(PushTopic.ALARM) !in ids)
        assertEquals(ChannelImportance.MIN, ids.getValue(PushChannels.CONNECTION).importance)
    }

    @Test
    fun `same collapse key replaces, otherwise one id per notification`() {
        assertEquals(PushChannels.notificationId(msg("high", id = 1, ck = "gateway:3")), PushChannels.notificationId(msg("high", id = 2, ck = "gateway:3")))
        assertNotEquals(PushChannels.notificationId(msg("high", id = 1)), PushChannels.notificationId(msg("high", id = 2)))
        for (i in 1L..2000L) {
            val nid = PushChannels.notificationId(i, if (i % 2 == 0L) "k$i" else null)
            assertTrue(nid >= 0x40000000, "id $nid collides with fixed service ids")
        }
    }

    // ─── Hausalarm (core docs/feature-wlan-guard.md § 4) ─────────────────

    private fun alarm(level: String?, priority: String = "critical", silent: Boolean = false) = msg(priority, topic = PushTopic.ALARM, silent = silent)
        .copy(dataJson = level?.let { """{"route":"gateways","wlan":{"v":1,"level":"$it","kind":"attack","state":"active"}}""" })

    @Test
    fun `hello with the topic alarm brings both alarm channels and the topic channel`() {
        val specs = PushChannels.forTopics(listOf(PushTopic(PushTopic.ALARM, "Hausalarm"), PushTopic("devices", "Geräte")))
        assertEquals(listOf(PushChannels.ALARM, PushChannels.ALARM_STD, "push_topic_alarm", "push_topic_devices"), specs.map { it.id })
        val alarm = specs[0]
        assertTrue(alarm.alarm && alarm.bypassDnd && alarm.sound)
        assertEquals(ChannelImportance.HIGH, alarm.importance)
        val std = specs[1]
        assertTrue(!std.alarm && !std.bypassDnd && std.sound, "without break-through: no alarm category or alarm sound either")
        assertEquals(ChannelImportance.HIGH, std.importance)
        assertEquals(ChannelImportance.HIGH, specs[2].importance)
        assertEquals(PushTopic.ALARM, specs[2].key)
    }

    @Test
    fun `alarm high goes to the alarm channel, the switch picks the one without break-through`() {
        assertEquals(PushChannels.ALARM, PushChannels.channelFor(alarm("high")).id)
        assertEquals(PushChannels.ALARM, PushChannels.channelFor(alarm("high"), alarmBypass = true).id)
        assertEquals(PushChannels.ALARM_STD, PushChannels.channelFor(alarm("high"), alarmBypass = false).id)
        // a rule may lower the priority: the level decides
        assertEquals(PushChannels.ALARM, PushChannels.channelFor(alarm("high", priority = "high")).id)
        // without data.wlan: priority critical within the topic
        assertEquals(PushChannels.ALARM, PushChannels.channelFor(alarm(null)).id)
    }

    @Test
    fun `alarm medium sounds on the topic channel without break-through`() {
        val c = PushChannels.channelFor(alarm("medium", priority = "high"))
        assertEquals("push_topic_alarm", c.id)
        assertEquals(ChannelImportance.HIGH, c.importance)
        assertTrue(c.sound && !c.bypassDnd)
        // even when a rule made it critical: „mittel“ never breaks through
        assertEquals("push_topic_alarm", PushChannels.channelFor(alarm("medium", priority = "critical")).id)
        assertEquals("push_topic_alarm", PushChannels.channelFor(alarm(null, priority = "high")).id)
    }

    @Test
    fun `the all-clear is silent but stays on the lock screen`() {
        for (m in listOf(alarm("clear", priority = "info", silent = true), alarm("clear", priority = "high"), alarm(null, priority = "info"), alarm("high", silent = true))) {
            val c = PushChannels.channelFor(m)
            assertEquals(PushChannels.INFO, c.id)
            assertEquals(false, c.sound)
            assertEquals(ChannelImportance.DEFAULT, c.importance)
        }
    }

    @Test
    fun `alarm and all-clear share the collapse key and so the notification`() {
        val a = alarm("high").copy(id = 77, collapseKey = "wlan:12")
        val clear = alarm("clear", priority = "info", silent = true).copy(id = 78, collapseKey = "wlan:12")
        val sensor = alarm("medium").copy(id = 79, collapseKey = "wlan:12:sensor")
        assertEquals(PushChannels.notificationId(a), PushChannels.notificationId(clear))
        assertNotEquals(PushChannels.notificationId(a), PushChannels.notificationId(sensor))
    }
}
