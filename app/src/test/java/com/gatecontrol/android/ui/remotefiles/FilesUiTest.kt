package com.gatecontrol.android.ui.remotefiles

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.gatecontrol.android.remotefiles.BinItem
import com.gatecontrol.android.remotefiles.Crumb
import com.gatecontrol.android.remotefiles.FEntry
import com.gatecontrol.android.remotefiles.FLink
import com.gatecontrol.android.remotefiles.Fault
import com.gatecontrol.android.remotefiles.FilesAsk
import com.gatecontrol.android.remotefiles.FilesCore
import com.gatecontrol.android.remotefiles.FilesSession
import com.gatecontrol.android.remotefiles.FilesStore
import com.gatecontrol.android.remotefiles.FindLeft
import com.gatecontrol.android.remotefiles.FindStep
import com.gatecontrol.android.remotefiles.FindUi
import com.gatecontrol.android.remotefiles.Rights
import com.gatecontrol.android.remotefiles.ShareUi
import com.gatecontrol.android.remotefiles.TextEdit
import com.gatecontrol.android.remotefiles.TextFile
import com.gatecontrol.android.remotefiles.TransferUi
import com.gatecontrol.android.remotefiles.Way
import com.gatecontrol.android.remotefiles.Where
import com.gatecontrol.android.terminal.Latch
import com.gatecontrol.android.terminal.SshDevice
import com.gatecontrol.android.terminal.TermPhase
import com.gatecontrol.android.terminal.TermSettings
import com.gatecontrol.android.terminal.TermUi
import com.gatecontrol.android.ui.terminal.SshDeviceCard
import com.gatecontrol.android.ui.terminal.TerminalScreen
import com.gatecontrol.android.ui.terminal.TerminalScreenActions
import com.gatecontrol.android.ui.theme.GateControlTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/**
 * The files of an SSH device drawn in German, light and dark, with example values: list, selection, menus, transfers, the
 * questions, text, faults and „Als Administrator“. With `-Dgc.filesShots=<folder>` each picture is written there.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w390dp-h790dp-xhdpi")
class FilesUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val session = FilesSession(FilesCore(7, "Debian-Server", null, scope) { Locale.GERMAN }, object : FilesStore {
        override fun room() = 0L
        override fun create(name: String) = null
    }, { null })
    private val day = 86_400L
    private val now = System.currentTimeMillis() / 1000
    private val entries = listOf(
        FEntry("1", "bilder", "dir", mtime = now - 3 * day), FEntry("2", "css", "dir", mtime = now - 10 * day), FEntry("3", "index.html", "file", 4301, now),
        FEntry("4", "kontakt.html", "file", 2867, now), FEntry("5", "logo.png", "file", 88064, now - 10 * day), FEntry("6", "notizen.txt", "file", 1331, now - day),
        FEntry("7", "start.sh", "file", 512, now - 19 * day), FEntry("8", "webseite-alt.zip", "file", 19293798, now - 29 * day),
    )
    private val crumbs = listOf(Crumb("Lw", "/"), Crumb("L2hvbWU", "home"), Crumb("L2hvbWUvZGVtbw", "demo"), Crumb("L2hvbWUvZGVtby93ZWI", "webseite"))

    private var dark = false
    private var shot = 0

    private fun folder() = session.core.set {
        copy(opening = false, dir = this@FilesUiTest.crumbs.last().dir, home = this@FilesUiTest.crumbs[2].dir, write = true, sudo = true, account = "demo", crumbs = this@FilesUiTest.crumbs, entries = this@FilesUiTest.entries, free = 81_234_567_890, terminal = true)
    }

    private fun show(host: FilesHost = FilesHost()) {
        rule.setContent { GateControlTheme(darkTheme = dark) { Surface(color = MaterialTheme.colorScheme.background) { FilesScreen(session, host) } } }
        rule.waitForIdle()
    }

    /** All windows, from the back to the front. */
    private fun shoot(name: String) {
        rule.waitForIdle()
        val dir = System.getProperty("gc.filesShots")?.takeIf { it.isNotEmpty() } ?: return
        File(dir).mkdirs()
        rule.onAllNodes(isRoot()).fetchSemanticsNodes().forEachIndexed { i, node ->
            // a dialog and a sheet are windows of their own: each is drawn by itself
            val v = (node.root as androidx.compose.ui.platform.ViewRootForTest).view.rootView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            rule.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
            File(dir, "%02d-%s-%s.%d.png".format(++shot, name, if (dark) "dunkel" else "hell", i)).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun ask(a: FilesAsk, answers: MutableList<Any?> = mutableListOf()): MutableList<Any?> {
        rule.runOnUiThread { scope.launch { answers += session.core.ask<Any>(a) } }
        rule.waitForIdle()
        return answers
    }

    private fun walk() {
        folder()
        show()
        rule.onNodeWithTag("files_title", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Debian-Server · als demo").assertIsDisplayed()
        rule.onNodeWithText("4,2 KB", substring = true).assertIsDisplayed()
        shoot("liste")

        rule.onNodeWithContentDescription("Mehr zu logo.png").performClick()
        rule.onNodeWithText("Pfad ins Terminal einfügen").assertIsDisplayed()
        rule.onNodeWithText("Rechte ändern").assertIsDisplayed()
        shoot("menue")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
    }

    @Test fun `list and menu light`() = walk()

    @Test
    fun `list and menu dark`() {
        dark = true
        walk()
    }

    private fun picking() {
        folder()
        show()
        rule.onNodeWithText("logo.png").performTouchInput { longClick() }
        rule.onNodeWithText("notizen.txt").performClick()
        assertEquals(setOf("5", "6"), session.state.value.picked)
        rule.onNodeWithText("2 ausgewählt").assertIsDisplayed()
        rule.onNodeWithText("Aufs Handy").assertIsDisplayed()
        shoot("auswahl")
        val answers = ask(FilesAsk.Delete(com.gatecontrol.android.remotefiles.n(com.gatecontrol.android.R.plurals.files_del_title, 2, "logo.png"), entries.subList(4, 6)))
        rule.onNodeWithText("2 Einträge löschen?").assertIsDisplayed()
        shoot("loeschen")
        rule.onNodeWithText("Sofort endgültig löschen").performClick()
        rule.onNodeWithTag("ask_ok").performClick()
        rule.waitForIdle()
        assertEquals(listOf<Any?>(true), answers)
        // back ends the selection, not the page
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertTrue(session.state.value.picked.isEmpty())
    }

    @Test fun `select and delete light`() = picking()

    @Test
    fun `select and delete dark`() {
        dark = true
        picking()
    }

    private fun adding() {
        folder()
        var picked = 0
        show(FilesHost(pickFiles = { picked++ }))
        rule.onNodeWithContentDescription("Neu oder hochladen").performClick()
        rule.onNodeWithText("Neu in „webseite“").assertIsDisplayed()
        shoot("plus")
        rule.onNodeWithText("Dateien hochladen").performClick()
        rule.waitForIdle()
        assertEquals(1, picked)
        session.core.set {
            copy(
                transfers = listOf(
                    TransferUi(1, TransferUi.Kind.UP, "sommerfest-video.mp4", TransferUi.State.RUN, 62_000_000, 100_000_000, left = 40), TransferUi(3, TransferUi.Kind.UP, "preise.pdf", TransferUi.State.WAIT, 0, 90_000),
                    TransferUi(2, TransferUi.Kind.UP, "team.jpg", TransferUi.State.DONE, 90_000, 90_000), TransferUi(4, TransferUi.Kind.DOWN, "bericht.pdf", TransferUi.State.DONE, 70_000, 70_000, saved = "content://media/1"),
                    TransferUi(5, TransferUi.Kind.UP, "log.tar", TransferUi.State.FAILED, 0, 9, note = session.core.why("no_space", false)),
                ),
            )
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("2 Dateien werden hochgeladen")[0].assertIsDisplayed()
        rule.onNodeWithText("62 % · noch 40 s").assertIsDisplayed()
        rule.onNodeWithText("Auf dem Gerät ist nicht genug Platz.").assertIsDisplayed()
        shoot("uebertragungen")
    }

    @Test fun `plus and transfers light`() = adding()

    @Test
    fun `plus and transfers dark`() {
        dark = true
        adding()
    }

    private fun root() {
        folder()
        show()
        val answers = ask(FilesAsk.Password("demo", com.gatecontrol.android.remotefiles.n(com.gatecontrol.android.R.plurals.files_root_wrong, 2)))
        rule.onNodeWithText("Das Passwort stimmt nicht. Noch 2 Versuche.").assertIsDisplayed()
        rule.onNodeWithTag("ask_ok").assertIsNotEnabled()
        rule.onNodeWithTag("ask_password").performTextInput("Beispiel1")
        // a password for Android as well (dots; TalkBack does not read it out)
        assertTrue(androidx.compose.ui.semantics.SemanticsProperties.Password in rule.onNodeWithTag("ask_password").fetchSemanticsNode().config)
        shoot("passwort")
        rule.onNodeWithTag("ask_ok").assertIsEnabled().performClick()
        rule.waitForIdle()
        assertArrayEquals("Beispiel1".toCharArray(), answers.single() as CharArray)

        rule.runOnUiThread { session.core.setRoot(true) }
        session.core.set { copy(entries = entries.map { it.copy(owner = if (it.id == "7") "root" else "demo") }) }
        rule.onNodeWithTag("files_root").assertIsDisplayed()
        rule.onNodeWithText("root · ", substring = true).assertIsDisplayed()
        shoot("administrator")
    }

    @Test fun `administrator light`() = root()

    @Test
    fun `administrator dark`() {
        dark = true
        root()
    }

    private fun rights() {
        folder()
        show()
        val answers = ask(FilesAsk.RightsOf(entries[6], Rights("file", 420, "demo", "www-data", true), write = true, viaRoot = true))
        rule.onNodeWithTag("ask_ok").assertIsNotEnabled()
        rule.onNodeWithTag("right_64").performClick()
        rule.onNodeWithText("entspricht chmod 744").assertIsDisplayed()
        shoot("rechte")
        rule.onNodeWithTag("ask_ok").performClick()
        rule.waitForIdle()
        assertEquals(listOf<Any?>(484), answers)

        ask(FilesAsk.TypeName(com.gatecontrol.android.remotefiles.t(com.gatecontrol.android.R.string.files_system_title, ".ssh"), ".ssh", com.gatecontrol.android.remotefiles.t(com.gatecontrol.android.R.string.files_delete)))
        rule.onNodeWithTag("ask_ok").assertIsNotEnabled()
        rule.onNodeWithTag("ask_field").performTextInput(".ssh")
        rule.onNodeWithTag("ask_ok").assertIsEnabled()
        shoot("system")
    }

    @Test fun `rights and system folders light`() = rights()

    @Test
    fun `rights and system folders dark`() {
        dark = true
        rights()
    }

    private fun text() {
        folder()
        val body = "Notizen zur Webseite\n\n- Logo austauschen\n- Öffnungszeiten prüfen\n- Kontaktformular testen\n\nSicherung: jeden Sonntag\nals ZIP-Datei\n"
        val t = TextEdit(Where("Lw", false, 0), "notizen.txt", TextFile(body, false, "s", null, false, null, null, false, "Lw", "Ng"), true, 1)
        session.core.set { copy(text = t) }
        show()
        val field = find(rule.activity.window.decorView)!!
        assertFalse(field.isSaveEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
        rule.onNodeWithTag("text_save").assertIsNotEnabled()
        rule.runOnUiThread { field.text!!.insert(body.indexOf("testen"), "gründlich ") }
        repeat(200) {
            if (t.ui.value.changed == null) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
        }
        rule.onNodeWithText("geändert, nicht gespeichert").assertIsDisplayed()
        rule.onNodeWithTag("text_save").assertIsEnabled()
        assertTrue(t.live.toString().contains("gründlich testen"))
        assertEquals(4, t.ui.value.changed!!.from)
        shoot("text")
    }

    private fun find(v: View): CodeField? = when (v) {
        is CodeField -> v
        is android.view.ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
        else -> null
    }

    @Test fun `text light`() = text()

    @Test
    fun `text dark`() {
        dark = true
        text()
    }

    private fun places() {
        folder()
        session.core.set { copy(crumbs = listOf(Crumb("Lw", "/"), Crumb("L3Jvb3Q", "root")), dir = "L3Jvb3Q", entries = emptyList(), sudo = false, fault = Fault("denied", "L3Jvb3Q")) }
        show()
        rule.onNodeWithText("Keine Rechte für diesen Ordner").assertIsDisplayed()
        rule.onNodeWithText("Zurück zu demo").assertIsDisplayed()
        shoot("keine-rechte")

        folder()
        session.core.set { copy(fault = null, bin = listOf(BinItem("a", "alt.html", "/home/demo/webseite", (now - 60) * 1000, "file", 900), BinItem("b", "entwurf", "/home/demo", (now - day) * 1000, "dir", null))) }
        rule.onNodeWithText("war in /home/demo/webseite", substring = true).assertIsDisplayed()
        shoot("papierkorb")

        val found = listOf(entries[3].copy(dir = "Lw", where = "webseite"), FEntry("k", "kontakte", "link", link = FLink("/srv/kontakte", "dir"), dir = "Lw", where = "webseite/alt"))
        session.core.set { copy(bin = null, find = FindUi("webseite", "kontakt", found, false, FindStep(emptyList(), 1234, true, "end", FindLeft(denied = 2, hidden = 4)))) }
        rule.onNodeWithText("Nicht alles wurde durchsucht.").assertIsDisplayed()
        shoot("suche")

        session.core.set { copy(find = null, over = true, fault = Fault("device_disabled", null)) }
        rule.onNodeWithText("Neu öffnen").assertIsDisplayed()
        rule.onNodeWithText("Dieses Gerät ist in GateControl gerade ausgeschaltet.", substring = true).assertIsDisplayed()
        shoot("beendet")
    }

    @Test fun `faults, bin and search light`() = places()

    @Test
    fun `faults, bin and search dark`() {
        dark = true
        places()
    }

    @Test
    fun `only looking offers no change`() {
        folder()
        session.core.set { copy(write = false, terminal = false) }
        show()
        rule.onNodeWithContentDescription("Neu oder hochladen").assertDoesNotExist()
        rule.onNodeWithContentDescription("Mehr zu logo.png").performClick()
        rule.onNodeWithText("Aufs Handy speichern").assertIsDisplayed()
        rule.onNodeWithText("Rechte ansehen").assertIsDisplayed()
        listOf("Löschen", "Umbenennen", "Verschieben nach …", "Pfad ins Terminal einfügen").forEach { rule.onNodeWithText(it).assertDoesNotExist() }
    }

    @Test
    fun `shared files go up only after a tap on the button`() {
        folder()
        session.core.set { copy(share = ShareUi(2)) }
        var sent = 0
        show(FilesHost(uploadShared = { sent++ }))
        rule.onNodeWithText("2 Dateien. Öffne den Ordner, in den sie sollen.").assertIsDisplayed()
        assertEquals(0, sent)
        shoot("teilen-ordner")
        rule.onNodeWithTag("files_share_here").performClick()
        assertEquals(1, sent)
    }

    @Test
    fun `as administrator the folder says who changes something there`() {
        folder()
        session.core.set { copy(root = true, way = Way.Account("demo")) }
        show()
        rule.onNodeWithText("Änderungen hier geschehen mit den Rechten von „demo“.").assertIsDisplayed()
        shoot("wer-aendert-konto")
        session.core.set { copy(way = Way.Lost("demo")) }
        rule.onNodeWithText("Die Verbindung mit den Rechten von „demo“ ist abgebrochen.", substring = true).assertIsDisplayed()
        shoot("wer-aendert-abgebrochen")
        session.core.set { copy(way = Way.Move) }
        rule.onNodeWithText("Hier dürfen auch andere etwas ändern.").assertIsDisplayed()
        // in the bin and without „Als Administrator“ it is not said
        session.core.set { copy(bin = emptyList()) }
        rule.onNodeWithTag("files_way").assertDoesNotExist()
        session.core.set { copy(bin = null, root = false) }
        rule.onNodeWithTag("files_way").assertDoesNotExist()
    }

    private fun away() {
        folder()
        show()
        session.core.set { copy(transfers = listOf(TransferUi(1, TransferUi.Kind.UP, "sicherung.tar", TransferUi.State.FAILED, 40_000_000, 100_000_000, note = session.core.why("root_away", true), root = true))) }
        rule.onNodeWithTag("files_menu").performClick()
        rule.onNodeWithText("Übertragungen anzeigen").performClick()
        rule.onNodeWithText("Die App war länger als etwa 2 Minuten nicht im Vordergrund.", substring = true).assertIsDisplayed()
        shoot("administrator-uebertragung")
    }

    private fun awayAsk() {
        folder()
        show()
        ask(FilesAsk.Choice(com.gatecontrol.android.remotefiles.t(com.gatecontrol.android.R.string.files_root_over_title), listOf(com.gatecontrol.android.remotefiles.t(com.gatecontrol.android.R.string.files_err_root_away))))
        rule.onNodeWithText("Nicht mehr Administrator").assertIsDisplayed()
        shoot("administrator-beendet")
    }

    @Test fun `administrator ended in the background light`() = awayAsk()

    @Test
    fun `administrator ended in the background dark`() {
        dark = true
        awayAsk()
    }

    @Test fun `a transfer that ended with the administrator light`() = away()

    @Test
    fun `a transfer that ended with the administrator dark`() {
        dark = true
        away()
    }

    private fun twoBins() {
        folder()
        rule.runOnUiThread { session.core.setRoot(true) }
        session.core.set { copy(unread = "account_lost", bin = listOf(BinItem("1000~a", "alt.html", "/home/demo/webseite", (now - 60) * 1000, "file", 900, "demo"), BinItem("b", "nginx.conf", "/etc/nginx", (now - day) * 1000, "file", 90, "root"))) }
        show()
        rule.onNodeWithText("Papierkorb von demo").assertIsDisplayed()
        rule.onNodeWithText("Papierkorb von root").assertIsDisplayed()
        rule.onNodeWithText("Der Papierkorb des Kontos lässt sich gerade nicht lesen.", substring = true).assertIsDisplayed()
        shoot("papierkorb-zwei")
        ask(FilesAsk.Delete(com.gatecontrol.android.remotefiles.n(com.gatecontrol.android.R.plurals.files_del_title, 1, "logo.png"), entries.subList(4, 5), "demo"))
        rule.onNodeWithText("Das kommt in den Papierkorb von „demo“ auf dem Gerät.", substring = true).assertIsDisplayed()
        shoot("loeschen-konto")
    }

    @Test
    fun `a bin with unsafe rights says only that, and cannot be emptied`() {
        folder()
        session.core.set { copy(unread = "account_trash", bin = listOf(BinItem("b", "nginx.conf", "/etc/nginx", (now - day) * 1000, "file", 90, "root"))) }
        show()
        rule.onNodeWithText("Der Papierkorb dieses Kontos hat unsichere Rechte", substring = true).assertIsDisplayed()
        rule.onNodeWithText("lässt sich gerade nicht lesen", substring = true).assertDoesNotExist()
        rule.onNodeWithContentDescription("Mehr").performClick()
        rule.onNodeWithText("Papierkorb leeren").assertDoesNotExist()
    }

    @Test fun `two bins light`() = twoBins()

    @Test
    fun `two bins dark`() {
        dark = true
        twoBins()
    }

    private fun sharing() {
        var chosen: SshDevice? = null
        rule.setContent { GateControlTheme(darkTheme = dark) { Surface(color = MaterialTheme.colorScheme.surface) { ShareDevices(4, listOf("garten.jpg", "haus.jpg", "rechnung.pdf"), listOf(device, device.copy(id = 8, name = "Test-Server", description = "Ausprobieren")), { chosen = it }) } } }
        rule.onNodeWithText("4 Dateien · Auf welches Gerät?").assertIsDisplayed()
        rule.onNodeWithText("garten.jpg").assertIsDisplayed()
        shoot("teilen-geraet")
        rule.onNodeWithText("Test-Server").performClick()
        assertEquals(8L, chosen!!.id)
    }

    @Test fun `share sheet light`() = sharing()

    @Test
    fun `share sheet dark`() {
        dark = true
        sharing()
    }

    @Test
    fun `a name of the device is text and nothing else`() {
        folder()
        session.core.set { copy(entries = listOf(FEntry("x", "<b>%1\$s</b> %s 100 %.txt", "file", 1))) }
        show()
        rule.onNodeWithText("<b>%1\$s</b> %s 100 %.txt").assertIsDisplayed()
        ask(FilesAsk.Taken("%1\$s %d.txt", false))
        rule.onNodeWithText("„%1\$s %d.txt“ gibt es schon").assertIsDisplayed()
    }

    private val device = SshDevice(7, "Debian-Server", "Webseite", true, "term", "tmux", "off")

    private fun buttons() {
        val with = device.copy(files = com.gatecontrol.android.remotefiles.FilesOffer(true, false))
        var opened = 0
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(androidx.compose.ui.unit.Dp(10f))) {
                        SshDeviceCard(with, false, true, false, {}, {}, onFiles = { opened++ })
                        SshDeviceCard(device.copy(id = 8, name = "Alter Server"), false, true, false, {}, {})
                        SshDeviceCard(with.copy(id = 9, name = "Test-Server", online = false), false, true, false, {}, {})
                    }
                }
            }
        }
        rule.onNodeWithTag("ssh_files_7").assertIsDisplayed().performClick()
        assertEquals(1, opened)
        // without the field `files` nothing hints at it
        rule.onNodeWithTag("ssh_files_8").assertDoesNotExist()
        rule.onNodeWithTag("ssh_files_9").assertDoesNotExist()
        shoot("karte")
    }

    @Test fun `button on the card light`() = buttons()

    @Test
    fun `button on the card dark`() {
        dark = true
        buttons()
    }

    @Test
    fun `folder in the terminal only with files`() {
        val actions = TerminalScreenActions({ error("no view") }, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {}, {})
        val ui = TermUi(7, "Debian-Server", "work", TermPhase.Ready("work", false, false, false), 45, 38, files = true)
        val shown = androidx.compose.runtime.mutableStateOf(ui)
        rule.setContent { GateControlTheme(darkTheme = false) { TerminalScreen(shown.value, TermSettings(), Latch.OFF, Latch.OFF, null, 0L, false, actions, terminal = { androidx.compose.foundation.layout.Box(it) }) } }
        rule.onNodeWithTag("term_files").assertIsDisplayed()
        shoot("terminal")
        shown.value = ui.copy(files = false)
        rule.onNodeWithTag("term_files").assertDoesNotExist()
        shown.value = ui.copy(phase = TermPhase.Exited("shell", 0))
        rule.onNodeWithTag("term_files").assertDoesNotExist()
    }
}
