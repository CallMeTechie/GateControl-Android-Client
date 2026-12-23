package com.gatecontrol.android.ui.vault

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.gatecontrol.android.ui.components.GcSectionLabel
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.EntryData
import com.gatecontrol.android.vault.VVault
import com.gatecontrol.android.vault.VaultApiKey
import com.gatecontrol.android.vault.VaultSigningKeys
import com.gatecontrol.android.vault.VaultSigningKeys.Card
import com.gatecontrol.android.vault.VaultSigningKeys.KeyFile
import com.gatecontrol.android.vault.VaultView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.util.Base64

/**
 * Signing keys from files (A1–A6 of the approved draft): the tile, the review with locked, wrong, ready and skipped
 * files, the finished keystore and SSH entries with their file actions and the checksum warning. Test keys only (the
 * fixtures of [com.gatecontrol.android.vault.VaultSigningKeysTest], password „test123“). With `SIGNING_SHOTS=<dir>`
 * the drawn parts are saved there, light and dark (for a look, not part of CI).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h891dp")
class VaultSigningKeysUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val pw = "test" + 123
    private val content = mutableStateOf<@Composable () -> Unit>({})
    private val darkMode = mutableStateOf(false)
    private var started = false

    private val fixtures: Map<String, ByteArray> by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("signing-keys/fixtures.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { l -> l.substringBefore(' ') to Base64.getDecoder().decode(l.substringAfter(' ')) }
    }

    private fun file(name: String, as_: String = name) = KeyFile(as_, fixtures.getValue(name))
    private fun cards(vararg files: KeyFile) = VaultSigningKeys.cards(VaultSigningKeys.group(files.map(VaultSigningKeys::read)))

    private val personal = VaultView(VVault("v1", "personal", 1, "", "manage", 1, "", null, false, emptyList(), null), "Persönlich")

    private fun page(dark: Boolean = false, block: @Composable () -> Unit) {
        darkMode.value = dark
        content.value = block
        if (!started) {
            started = true
            rule.setContent {
                GateControlTheme(darkTheme = darkMode.value) {
                    // as in the app: the screens lie on a surface (its content colour)
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(
                            Modifier.testTag("shot").background(MaterialTheme.colorScheme.background).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) { content.value() }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun shot(name: String) {
        val dir = System.getenv("SIGNING_SHOTS") ?: return
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Composable
    private fun review(list: List<Card>, files: Int, known: Set<String> = emptySet(), onChange: (Int, Card) -> Unit = { _, _ -> }) {
        VaultSigningKeysReview(
            fileCount = files, cards = list, known = known, reading = false, checking = emptySet(),
            vaults = listOf(personal), writable = listOf(personal), target = personal.id, onTarget = {},
            busy = false, done = null, onPick = {}, onChange = onChange, onCheck = { _, _ -> }, onImport = {},
        )
    }

    @Test
    fun `A1 the tile in the import`() {
        var clicked = false
        val block: @Composable () -> Unit = {
            GcSectionLabel("Importieren aus")
            VaultSigningKeysTile { clicked = true }
        }
        page(block = block)
        rule.onNodeWithText("Signing-Keys").performClick()
        assertTrue(clicked)
        rule.onNodeWithText(".jks, .p12, .key, .pub, .pem, .ppk – mehrere auf einmal").assertExists()
        shot("A1-kachel")
        page(dark = true, block = block)
        shot("A1-kachel-dunkel")
    }

    @Test
    fun `A2 locked keystore and a wrong passphrase keep the button off`() {
        var list = cards(file("upload.jks", "upload-keystore.jks"), file("id_ed25519"), file("id_ed25519.pub"))
        list = list.toMutableList().also {
            it[0] = it[0].copy(password = "geheim-falsch")
            it[1] = VaultSigningKeys.unlock(it[1].copy(password = "falsch"))
        }
        val state = mutableStateOf(list)
        val block: @Composable () -> Unit = { review(state.value, 3, onChange = { i, c -> state.value = state.value.toMutableList().also { it[i] = c } }) }
        page(block = block)
        rule.onNodeWithText("3 Dateien · 2 Einträge erkannt").assertExists()
        rule.onNodeWithText("Java-Keystore · Passwort nötig").assertExists()
        rule.onNodeWithText("id_ed25519 + .pub").assertExists()
        rule.onNodeWithText("Passphrase stimmt nicht. Bitte erneut eingeben.").assertExists()
        rule.onNodeWithText("2 Einträge importieren").assertIsNotEnabled()
        shot("A2-pruefen")
        page(dark = true, block = block)
        shot("A2-pruefen-dunkel")
    }

    @Test
    fun `A3 everything fits, the button is on`() {
        var list = cards(file("upload.jks", "upload-keystore.jks"), file("id_ed25519"), file("id_ed25519.pub"))
        list = list.map { VaultSigningKeys.unlock(it.copy(password = pw)) }
        val block: @Composable () -> Unit = { review(list, 3) }
        page(block = block)
        rule.onNodeWithText("upload").assertExists()
        rule.onNodeWithText("wie Keystore-Passwort").assertExists()
        rule.onNodeWithText("Ed25519 · Paar erkannt · Passphrase geprüft").assertExists()
        rule.onNodeWithText("2 Einträge importieren").assertIsEnabled()
        shot("A3-bereit")
        page(dark = true, block = block)
        shot("A3-bereit-dunkel")
    }

    @Test
    fun `A3 another key password shows its own field with the error`() {
        val list = cards(file("other_keypass.jks", "release.jks")).map { VaultSigningKeys.unlock(it.copy(password = pw)) }
        page { review(list, 1) }
        rule.onNodeWithText("Key-Passwort stimmt nicht.").assertExists()
        rule.onNodeWithText("1 Eintrag importieren").assertIsNotEnabled()
        shot("A3-key-passwort")
    }

    @Test
    fun `A6 skipped files stay visible, a pub alone, a duplicate`() {
        val bytes = fixtures.getValue("upload.jks")
        val list = cards(
            KeyFile("release.jks", bytes.copyOf(bytes.size - 40)),
            KeyFile("big-store.jks", ByteArray(10), size = 48_000),
            KeyFile("notizen.txt", "Einkaufsliste".toByteArray()),
            file("deploy.pub"),
            file("id_ecdsa.pub", "server.pub"),
        )
        val known = setOf("SHA256:+5PfgD5MzSbFkh4hJbGQTfSVQcep61yJxFXinMHsCRg")
        val block: @Composable () -> Unit = { review(list, 5, known) }
        page(block = block)
        rule.onNodeWithText("Datei beschädigt oder kein Keystore").assertExists()
        rule.onNodeWithText("Zu groß").assertExists()
        rule.onNodeWithText("Kein Schlüssel erkannt").assertExists()
        rule.onNodeWithText("deploy.pub ohne Paar").assertExists()
        rule.onNodeWithText("Duplikat").assertExists()
        rule.onNodeWithText("1 Eintrag importieren").assertIsEnabled()
        shot("A6-fehler")
        page(dark = true, block = block)
        shot("A6-fehler-dunkel")
    }

    private fun keystoreEntry(): EntryData {
        val card = VaultSigningKeys.unlock(cards(file("upload.jks", "upload-keystore.jks")).single().copy(password = pw))
        return VaultSigningKeys.entry(card)!!.copy(title = "Beispiel-App Upload-Key")
    }

    @Test
    fun `A4 a keystore entry shows its file, not the Base64, and saves or copies it`() {
        val d = keystoreEntry()
        var toast: String? = null
        val block: @Composable () -> Unit = {
            VaultEntryHead(d, "Persönlich", personal = true)
            VaultSigningKeyIntegrityNotice(d)
            VaultEntryFields(d, 30) {}
            VaultSigningKeyActions(d, 30) { toast = it }
            VaultApiKeyActions(d, 30) {}
        }
        page(block = block)
        rule.onNodeWithText("API-Key / Secret · Java-Keystore").assertExists()
        rule.onNodeWithText("Keystore-Datei").assertExists()
        rule.onNodeWithText("Inhaber").assertExists()
        rule.onNodeWithText("CN=Beispiel, O=Beispiel").assertExists()
        rule.onNodeWithText(d.field("secret")).assertDoesNotExist()
        rule.onNodeWithText(".jks speichern").assertExists()
        shot("A4-keystore")
        rule.onNodeWithText("Als Base64").performClick()
        assertTrue(toast!!.contains("30"))
        val cm = rule.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        assertEquals(d.field("secret"), cm.primaryClip!!.getItemAt(0).text.toString())
        page(dark = true, block = block)
        shot("A4-keystore-dunkel")
    }

    @Test
    fun `A4 the warning when the file was changed outside the app`() {
        val d = keystoreEntry().let { it.copy(fields = it.fields + ("secret" to Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)))) }
        page { VaultSigningKeyIntegrityNotice(d) }
        rule.onNodeWithText("Die Datei im Eintrag stimmt nicht mehr", substring = true).assertExists()
        shot("A4-pruefsumme")
    }

    @Test
    fun `A5 an ssh entry with its save actions and the expiry of another entry`() {
        val card = VaultSigningKeys.unlock(cards(file("id_ed25519"), file("id_ed25519.pub")).single().copy(password = pw))
        val d = VaultSigningKeys.entry(card)!!
        val expiring = keystoreEntry().let { it.copy(title = "debug.keystore", fields = it.fields + ("expires" to LocalDate.now().plusDays(23).toString())) }
        val block: @Composable () -> Unit = {
            VaultEntryHead(d, "Persönlich", personal = true)
            VaultEntryFields(d, 30) {}
            VaultSigningKeyActions(d, 30) {}
            GcSectionLabel("Anderer Eintrag mit Ablauf")
            VaultApiKeyExpiryNotice(expiring, canWrite = true, onRotate = {}, onRemindOff = {})
        }
        page(block = block)
        rule.onNodeWithText("API-Key / Secret · SSH-Schlüssel").assertExists()
        rule.onNodeWithText("Privaten Schlüssel speichern").assertExists()
        rule.onNodeWithText(".pub speichern").assertExists()
        rule.onNodeWithText(d.field("secret")).assertDoesNotExist()
        assertEquals(VaultApiKey.PRESET_SSH, d.field("preset"))
        shot("A5-ssh")
        page(dark = true, block = block)
        shot("A5-ssh-dunkel")
    }
}
