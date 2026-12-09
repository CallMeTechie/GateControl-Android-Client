package com.gatecontrol.android.notify

import com.gatecontrol.android.notify.model.PushActionType
import com.gatecontrol.android.notify.model.PushFact
import com.gatecontrol.android.notify.model.PushTopic
import com.gatecontrol.android.notify.model.WlanAlarm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/** „Hausalarm“ (WLAN-Wächter): the push of core `docs/feature-wlan-guard.md` § 4. */
class WlanAlarmParserTest {

    /** The contract's example, alarm „hoch“. */
    private val attack = """
        {"seq":310,"id":77,"event_id":"wlan_attack","topic":"alarm","priority":"critical","collapse_key":"wlan:12",
         "title":"WLAN-Angriff erkannt",
         "body":"Gateway Zuhause: Deauth-Flut auf Kanal 6. Kamera Einfahrt und Kamera Garten nicht erreichbar.",
         "created_at":"2026-12-09T01:14:53Z",
         "data":{"route":"gateways",
           "facts":[{"label":"Stufe","value":"Funk-Sensor + Ausfall-Wächter"},{"label":"Kanal","value":"6"},
                    {"label":"Trennungs-Frames","value":"412 in 10 s"},{"label":"Signalstärke","value":"-71 dBm, vermutlich gefälscht"},
                    {"label":"Geräte weg","value":"2 von 4"},{"label":"Beginn","value":"09.12.26, 02:14:07"}],
           "actions":[{"id":"details","type":"open_app_route","target":"gateways","label":"Details"},
                      {"id":"portal","type":"open_portal","target":"/gateways#gw/12/wlan","label":"Im Portal öffnen"},
                      {"id":"ack","type":"ack","label":"Gesehen"}],
           "wlan":{"v":1,"incident_id":7,"level":"high","kind":"attack","state":"active","gateway_id":12,"gateway":"Gateway Zuhause",
                   "started_at":"2026-12-09T01:14:07.000Z","ended_at":null,"cause":"deauth","watched":4,"down":2,
                   "devices":[{"name":"Kamera Einfahrt","state":"down"},{"name":"Kamera Garten","state":"down"},
                              {"name":"Kamera Haustür","state":"up"},{"name":"Kamera Hof","state":"back"}],
                   "radio":{"channel":6,"frames":412,"broadcast":380,"rssi":-71,"beacon_rssi":-48,"spoofed":true,"window_s":10}}}}
    """.trimIndent()

    private fun parsed(json: String) =
        assertInstanceOf(PushEvent.Notification::class.java, PushEventParser.parse("notification", null, json)).message

    @Test
    fun `the alarm keeps its topic, actions and data, the facts stay out of the text`() {
        val m = parsed(attack)
        assertEquals(PushTopic.ALARM, m.topic, "not folded into admin_notice")
        assertEquals("wlan:12", m.collapseKey)
        assertEquals("gateways", m.route)
        assertEquals(listOf(PushActionType.OPEN_APP_ROUTE, PushActionType.OPEN_PORTAL, PushActionType.ACK), m.actions.map { it.type })
        assertEquals("Gateway Zuhause: Deauth-Flut auf Kanal 6. Kamera Einfahrt und Kamera Garten nicht erreichbar.", m.body)
        assertNotNull(m.dataJson)
    }

    @Test
    fun `data wlan of the contract example`() {
        val a = WlanAlarmParser.of(parsed(attack))!!
        assertEquals(7L, a.incidentId)
        assertEquals(WlanAlarm.Level.HIGH, a.level)
        assertEquals(WlanAlarm.Kind.ATTACK, a.kind)
        assertTrue(a.active)
        assertEquals(12L, a.gatewayId)
        assertEquals("Gateway Zuhause", a.gateway)
        assertEquals(Instant.parse("2026-12-09T01:14:07Z").toEpochMilli(), a.startedAt)
        assertNull(a.endedAt)
        assertEquals(WlanAlarm.Cause.DEAUTH, a.cause)
        assertEquals(4, a.watched)
        assertEquals(2, a.down)
        assertEquals(
            listOf(WlanAlarm.DeviceState.DOWN, WlanAlarm.DeviceState.DOWN, WlanAlarm.DeviceState.UP, WlanAlarm.DeviceState.BACK),
            a.devices.map { it.state },
        )
        assertEquals("Kamera Einfahrt", a.devices.first().name)
        assertEquals(WlanAlarm.Radio(6, 412, 380, -71, -48, true, 10), a.radio)
    }

    @Test
    fun `facts are read for the detail screen, at most six`() {
        val facts = WlanAlarmParser.facts(parsed(attack).dataJson)
        assertEquals(6, facts.size)
        assertEquals(PushFact("Stufe", "Funk-Sensor + Ausfall-Wächter"), facts.first())
        val many = """{"facts":[${(1..9).joinToString(",") { """{"label":"L$it","value":"V$it"}""" }},{"label":"x"},"y"]}"""
        assertEquals((1..6).map { PushFact("L$it", "V$it") }, WlanAlarmParser.facts(many))
        assertEquals(emptyList<PushFact>(), WlanAlarmParser.facts(null))
        assertEquals(emptyList<PushFact>(), WlanAlarmParser.facts("not json"))
    }

    @Test
    fun `an ended outage without radio finding`() {
        val a = WlanAlarmParser.parse(
            """{"wlan":{"v":1,"level":"medium","kind":"outage","state":"ended","gateway":"Gateway Zuhause",
                "started_at":"2026-12-09T17:00:10Z","ended_at":"2026-12-09T17:02:00Z","cause":"router_or_power",
                "watched":4,"down":0,"devices":[{"name":"Kamera Hof","state":"back"}]}}""",
        )!!
        assertEquals(WlanAlarm.Level.MEDIUM, a.level)
        assertFalse(a.active)
        assertEquals(110_000L, a.endedAt!! - a.startedAt!!)
        assertEquals(WlanAlarm.Cause.ROUTER_OR_POWER, a.cause)
        assertNull(a.radio)
    }

    @Test
    fun `other versions, levels and malformed fields`() {
        assertNull(WlanAlarmParser.parse("""{"wlan":{"v":2,"level":"high"}}"""), "unknown version: the facts take over")
        assertNull(WlanAlarmParser.parse("""{"wlan":{"v":1,"level":"loud"}}"""))
        assertNull(WlanAlarmParser.parse("""{"wlan":"high"}"""))
        assertNull(WlanAlarmParser.parse(null))
        val a = WlanAlarmParser.parse(
            """{"wlan":{"v":1,"level":"clear","kind":"nope","cause":"aliens","gateway":"  ","watched":3,"down":9,"started_at":"gestern",
                "devices":[{"name":"","state":"down"},{"name":"Kamera Garten","state":"weird"},{"name":"Kamera\u0007 Einfahrt","state":"up"},5],
                "radio":{"channel":999,"frames":-1,"rssi":12,"spoofed":"yes"}}}""",
        )!!
        assertEquals(WlanAlarm.Level.CLEAR, a.level)
        assertNull(a.kind)
        assertNull(a.cause)
        assertNull(a.gateway)
        assertNull(a.down, "more down than watched")
        assertNull(a.startedAt)
        assertEquals(listOf("Kamera  Einfahrt"), a.devices.map { it.name })
        assertEquals(WlanAlarm.Radio(null, null, null, null, null, false, null), a.radio)
    }

    @Test
    fun `only messages of the topic alarm are read as Hausalarm`() {
        val other = parsed(attack.replace("\"topic\":\"alarm\"", "\"topic\":\"devices\""))
        assertNull(WlanAlarmParser.of(other))
    }

    @Test
    fun `other topics keep their facts line, the detail screen takes it off again`() {
        val m = parsed(attack.replace("\"topic\":\"alarm\"", "\"topic\":\"devices\""))
        // „Kanal: 6“ is in the text already and left out of the line
        assertTrue(m.body.endsWith("\nStufe: Funk-Sensor + Ausfall-Wächter · Trennungs-Frames: 412 in 10 s · Signalstärke: -71 dBm, vermutlich gefälscht · Geräte weg: 2 von 4"), m.body)
        assertEquals(
            "Gateway Zuhause: Deauth-Flut auf Kanal 6. Kamera Einfahrt und Kamera Garten nicht erreichbar.",
            PushEventParser.withoutFacts(m.body, m.dataJson),
        )
        // a body whose last line is no facts line stays as it is
        assertEquals("a\nb", PushEventParser.withoutFacts("a\nb", m.dataJson))
        assertEquals("a\nb", PushEventParser.withoutFacts("a\nb", null))
    }

    @Test
    fun `hello offers the topic alarm`() {
        val hello = assertInstanceOf(
            PushEvent.Hello::class.java,
            PushEventParser.parse("hello", null, """{"keepalive_s":25,"topics":[{"id":"alarm","label":"Hausalarm"},{"id":"devices","label":"Geräte"}]}"""),
        )
        assertEquals(listOf("alarm", "devices"), hello.topics.map { it.id })
        assertFalse(hello.topics.first().isPlugin)
    }
}
