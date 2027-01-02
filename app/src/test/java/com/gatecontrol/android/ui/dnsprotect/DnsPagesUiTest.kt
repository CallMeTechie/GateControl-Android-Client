package com.gatecontrol.android.ui.dnsprotect

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.dnsprotect.DnsCounters
import com.gatecontrol.android.dnsprotect.DnsDevice
import com.gatecontrol.android.dnsprotect.DnsHome
import com.gatecontrol.android.dnsprotect.DnsMay
import com.gatecontrol.android.dnsprotect.DnsPage
import com.gatecontrol.android.dnsprotect.DnsPageAsk
import com.gatecontrol.android.dnsprotect.DnsPageChild
import com.gatecontrol.android.dnsprotect.DnsPageChoice
import com.gatecontrol.android.dnsprotect.DnsPageDevice
import com.gatecontrol.android.dnsprotect.DnsPageGrant
import com.gatecontrol.android.dnsprotect.DnsPages
import com.gatecontrol.android.dnsprotect.DnsSnapshot
import com.gatecontrol.android.dnsprotect.DnsStatus
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

/** „Eine Seite geht nicht?“ as the approved mockups show it. With `-Pgc.filesShots=<folder>` its pictures are written there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h1100dp-xhdpi")
class DnsPagesUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val now = System.currentTimeMillis()
    private fun iso(minutes: Long) = Instant.ofEpochMilli(now + minutes * 60_000).toString()
    private val choices = listOf(DnsPageChoice("15"), DnsPageChoice("60"), DnsPageChoice("morning", iso(36 * 60)))

    private fun show(dark: Boolean = false, content: @Composable () -> Unit) {
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { content() } }
            }
        }
        rule.waitForIdle()
    }

    private fun shoot(name: String) {
        val dir = System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() } ?: return
        File(dir).mkdirs()
        rule.waitForIdle()
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun snapshot(pages: DnsPages?, home: String? = null) = DnsSnapshot(
        DnsStatus(DnsStatus.ACTIVE, DnsDevice(14, "Handy", "filtered"), profileName = "Standard", counters = DnsCounters("device", 4212, 712, 16.9), serverTime = iso(0),
            may = DnsMay(pause = true, durations = listOf(5, 30, 60), maxMinutes = 60), pages = pages, home = home?.let(::DnsHome)), now,
    )

    private val log = mutableListOf<String>()
    private val actions = DnsPageActions(
        open = { log += "open ${it.domain}" }, enter = { p, _ -> log += "enter $p" }, end = { log += "end ${it.id}" }, answer = { id, yes, f -> log += "answer $id $yes $f" },
        request = { log += "request $it" }, prove = { log += "prove" }, vpn = { log += "vpn" },
    )

    @Composable
    private fun Screen(ui: DnsUiState) = DnsProtectCards(ui, ui.snapshot!!, null, {}, {}, {}, pages = actions)
    private fun ui(pages: DnsPages?, home: String? = null, recent: List<DnsPage>? = null) = DnsUiState(snapshot = snapshot(pages, home), loaded = true, recent = recent)

    private val recent = listOf(
        DnsPage("bezahlen.blumenladen.example", 10, "ads", can = "allow"), DnsPage("bilder.blumenladen.example", 20, "ads", can = "allow"),
        DnsPage("paket-zustellung.example", 180, "malware", danger = true, can = "no"),
    )

    @Test
    fun `nothing of it without the server's word`() {
        show { Screen(ui(null)) }
        rule.onNodeWithText("Eine Seite geht nicht?").assertDoesNotExist()
    }

    @Test
    fun `last blocked - each with what may be done, and an address of one's own`() {
        show { Screen(ui(DnsPages("allow", recent = true, choices = choices), recent = recent)) }
        shoot("dns-zuletzt-gesperrt-hell")
        rule.onAllNodesWithText("Erlauben").onFirst().performClick()
        rule.onNodeWithText("Warum?").performClick()
        rule.onNodeWithText("Nicht dabei?").performClick()
        assertEquals(listOf("open bezahlen.blumenladen.example", "open paket-zustellung.example", "enter null"), log)
    }

    @Test
    fun `it runs - how long, the end, reload the page`() {
        val p = DnsPages("allow", recent = true, choices = choices, running = listOf(DnsPageGrant(7, "blumenladen.example", "Handy", iso(58), byMe = true)))
        show(dark = true) { Screen(ui(p, recent = recent).copy(fresh = true)) }
        shoot("dns-laeuft-dunkel")
        rule.onNodeWithText("noch 58 Minuten").assertExists()
        rule.onNodeWithText("Jetzt die Seite neu laden").assertExists()
        // what lies below an open page needs no button
        assertEquals(2, rule.onAllNodesWithText("erlaubt").fetchSemanticsNodes().size)
        rule.onNodeWithText("Beenden").performClick()
        assertEquals(listOf("end 7"), log)
    }

    @Test
    fun `a child's question - allowed for what was picked, a dangerous one only refused`() {
        fun ask(id: Long, domain: String, danger: Boolean) = DnsPageAsk(id, domain, "open", if (danger) "malware" else "ads", iso(-2), iso(118), "Mias Tablet", "Mia", if (danger) "no" else "allow", danger)
        val p = DnsPages(null, "admins_only", choices = choices, inbox = listOf(ask(3, "spiele.lernwelt.example", false), ask(4, "paket.example", true)), children = listOf(DnsPageChild(4, "Mia", listOf(DnsPageDevice(21, "Mias Tablet")))))
        show { Screen(ui(p)) }
        shoot("dns-eltern-hell")
        rule.onNodeWithText("15 Minuten").performClick()
        rule.onNodeWithText("Für 15 Minuten erlauben").performClick()
        rule.onNodeWithText("Mias Tablet").performClick()
        rule.onNodeWithText("Du siehst nur diese eine Adresse, nicht was Mia sonst aufruft.").assertExists()
        assertEquals(1, rule.onAllNodesWithText("Internet pausiert", substring = true).fetchSemanticsNodes().size)
        rule.onAllNodesWithText("Ablehnen").fetchSemanticsNodes().let { assertEquals(2, it.size) }
        assertEquals(1, rule.onAllNodesWithText("Für 15 Minuten erlauben").fetchSemanticsNodes().size)
        assertEquals(listOf("answer 3 true 15", "enter 21"), log)
    }

    @Test
    fun `a child asks - its questions and how they stand`() {
        val p = DnsPages("ask", recent = true, choices = choices, asks = listOf(DnsPageAsk(1, "alt.example", "denied", at = iso(-60)), DnsPageAsk(2, "spiele.lernwelt.example", "open", at = iso(-2))))
        show { Screen(ui(p, recent = listOf(DnsPage("spiele.lernwelt.example", 120, "ads", can = "ask", asked = "open"), DnsPage("bilder.tierlexikon.example", 120, "ads", can = "ask")))) }
        shoot("dns-kind-hell")
        rule.onNodeWithText("Fragen").performClick()
        assertEquals(listOf("open bilder.tierlexikon.example"), log)
        rule.onNodeWithText("abgelehnt").assertExists()
    }

    @Test
    fun `at home, not assigned - asked for, and the VPN when it is urgent`() {
        show { Screen(ui(DnsPages(), DnsHome.UNASSIGNED)) }
        shoot("dns-zuhause-bitte-hell")
        rule.onNodeWithText("Zu Hause geschützt").assertExists()
        // the VPN's numbers and its suspension say nothing about home
        rule.onNodeWithText("Schutz unterbrechen").assertDoesNotExist()
        rule.onNodeWithText("Um Zuordnung bitten").performClick()
        rule.onNodeWithText("VPN einschalten").performClick()
        assertEquals(listOf("request false", "vpn"), log)
    }

    @Test
    fun `at home, a child - it is told that it asks its parents`() {
        val state = androidx.compose.runtime.mutableStateOf(DnsHome(DnsHome.UNASSIGNED, child = true))
        show { Screen(ui(DnsPages()).let { u -> u.copy(snapshot = u.snapshot!!.let { it.copy(status = it.status.copy(home = state.value)) }) }) }
        shoot("dns-zuhause-kind-hell")
        rule.onNodeWithText("Zu Hause kannst du deine Eltern erst nach Seiten fragen", substring = true).assertExists()
        state.value = DnsHome(DnsHome.REQUESTED, child = true)
        rule.onNodeWithText("kannst du hier deine Eltern nach Seiten fragen", substring = true).assertExists()
        rule.onNodeWithText("Seiten erlauben", substring = true).assertDoesNotExist()
    }

    @Test
    fun `at home, where nothing may be done anyway - why, and nothing to ask for`() {
        val state = androidx.compose.runtime.mutableStateOf(ui(DnsPages(reason = "children"), DnsHome.UNASSIGNED))
        show { Screen(state.value) }
        rule.onNodeWithText("Eine gesperrte Seite können nur deine Eltern erlauben.").assertExists()
        rule.onNodeWithText("Um Zuordnung bitten").assertDoesNotExist()
        // asked before: only taken back
        state.value = ui(DnsPages(reason = "children"), DnsHome.REQUESTED)
        rule.onNodeWithText("Deine Bitte ist gesendet").assertExists()
        rule.onNodeWithText("Sobald ein Administrator zustimmt", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Bitte zurückziehen").assertExists()
        state.value = ui(DnsPages(reason = "admins_only"), DnsHome.UNASSIGNED)
        rule.onNodeWithText("Eine Seite geht nicht?").assertDoesNotExist()
    }

    @Test
    fun `at home, asked for`() {
        show(dark = true) { Screen(ui(DnsPages(), DnsHome.REQUESTED)) }
        shoot("dns-zuhause-gesendet-dunkel")
        rule.onNodeWithText("Bitte zurückziehen").performClick()
        assertEquals(listOf("request true"), log)
    }

    @Test
    fun `at home, a second router, an old gateway, no filter, not sure - what is wrong and the VPN`() {
        val state = androidx.compose.runtime.mutableStateOf(ui(DnsPages(), DnsHome.BEHIND_ROUTER))
        show { Screen(state.value) }
        shoot("dns-zuhause-router-hell")
        rule.onNodeWithText("Ein zweiter Router ist dazwischen").assertExists()
        rule.onNodeWithText("VPN einschalten").performClick()
        state.value = ui(DnsPages(), DnsHome.GATEWAY_OLD)
        rule.onNodeWithText("Das Gateway braucht ein Update").assertExists()
        rule.onNodeWithText("Zu Hause geschützt").assertDoesNotExist()
        state.value = ui(DnsPages(), DnsHome.FILTER_OFF)
        rule.onNodeWithText("Im Heimnetz filtert nichts").assertExists()
        rule.onNodeWithText("Zu Hause geschützt").assertDoesNotExist()
        state.value = ui(DnsPages(), DnsHome.PROVE)
        rule.onNodeWithText("Das Gateway prüft, welches Handy das ist …").assertExists()
        state.value = state.value.copy(problem = "unsure")
        rule.onNodeWithText("Noch einmal").performClick()
        assertEquals(listOf("vpn", "prove"), log)
    }

    @Composable
    private fun Sheet(o: DnsPageOpen, said: DnsSaid? = null) = DnsPageSheet(o, snapshot(DnsPages("allow", choices = choices)), false, said, { log += "close" }, { log += "ask" }, { f, d -> log += "allow $f $d" })

    @Test
    fun `how long - one hour to begin with`() {
        show { Sheet(DnsPageOpen(recent[0])) }
        shoot("dns-wie-lange-hell")
        rule.onNodeWithText("Für 1 Stunde erlauben").performClick()
        rule.onNodeWithText("bis morgen 7 Uhr").performClick()
        rule.onNodeWithText("Bis morgen 7 Uhr erlauben").performClick()
        assertEquals(listOf("allow 60 false", "allow morning false"), log)
    }

    @Test
    fun `dangerous - understood, or an administrator after saying so`() {
        val o = androidx.compose.runtime.mutableStateOf(DnsPageOpen(recent[2]))
        show { Sheet(o.value) }
        shoot("dns-gefaehrlich-hell")
        rule.onNodeWithText("Trotzdem 15 Minuten erlauben").assertDoesNotExist()
        rule.onNodeWithText("Verstanden").performClick()
        o.value = DnsPageOpen(recent[2].copy(can = "danger"))
        rule.onNodeWithText("Trotzdem 15 Minuten erlauben").assertIsNotEnabled()
        rule.onNodeWithText("Ich kenne diese Seite und halte die Meldung für falsch.").performClick()
        rule.onNodeWithText("Trotzdem 15 Minuten erlauben").performClick()
        assertEquals(listOf("close", "allow null true"), log)
    }

    @Test
    fun `an address of one's own for a child's device`() {
        show { DnsEntrySheet(DnsPageEntry(21, "Mia · Mias Tablet"), false, DnsSaid(text = "Diese Seite hat ein Admin für immer gesperrt.", error = true), {}, { log += it }) }
        rule.onNodeWithText("Prüfen").assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextInput("https://shop.example/a")
        shoot("dns-eingeben-hell")
        rule.onNodeWithText("Für Mia · Mias Tablet").assertExists()
        rule.onNodeWithText("Prüfen").performClick()
        assertEquals(listOf("https://shop.example/a"), log)
    }
}
