package com.gatecontrol.android.ui.mail

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import com.gatecontrol.android.mail.MAccount
import com.gatecontrol.android.mail.MAddress
import com.gatecontrol.android.mail.MSummary
import com.gatecontrol.android.ui.theme.GateControlTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Unread mail in the list (mockup „Ungelesen deutlicher“), light and dark: the accent dot in front only on unread mail
 * (TalkBack says „Ungelesen“), read mail quiet, a ticked unread row still a ticked row. With `MAILMULTI_SHOTS=<dir>` the
 * drawn pages are saved there (for a look, not part of CI).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "de-w411dp-h891dp")
class MailUnreadUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val now = System.currentTimeMillis()

    private fun s(id: Long, from: String, subject: String, snippet: String, account: Long = 1, unread: Boolean = false) = MSummary(
        id = id, accountId = account, folderId = 10, threadId = null, threadCount = 1, from = MAddress(from, "x$id@beispiel.de"), to = emptyList(),
        subject = subject, snippet = snippet, date = now - id * 3_600_000L, unread = unread, flagged = false, answered = false,
        hasAttachments = false, tab = MSummary.TAB_RELEVANT, savedToDrive = false, aiSummary = null,
    )

    private val mails = listOf(
        s(1, "Lieferservice", "Ihre Bestellung ist unterwegs", "Zustellung heute zwischen 10 und 14 Uhr.", unread = true),
        s(2, "Hausverwaltung", "Ablesung der Heizkosten", "Bitte am Montag zu Hause sein.", account = 2),
        s(3, "Bank", "Neuer Kontoauszug verfügbar", "Ihr Kontoauszug steht bereit.", unread = true),
        s(4, "Verein", "Einladung Jahreshauptversammlung", "Liebe Mitglieder, wir laden euch ein …", account = 2),
    )

    private fun account(id: Long, name: String, color: String) = MAccount(
        id = id, provider = MAccount.PROVIDER_IMAP, email = "$name@beispiel.de", name = name, color = color, kind = MAccount.KIND_PERSONAL,
        state = MAccount.STATE_OK, errorCode = null, errorAt = null, push = "relevant", ai = false, attachments = "off", signature = null,
    )

    private val accounts = listOf(account(1, "privat", "#46E0A0"), account(2, "verein", "#79B8FF"))

    private fun list(dark: Boolean, ticked: Set<Long>? = null) {
        rule.setContent {
            GateControlTheme(darkTheme = dark) {
                Scaffold(containerColor = MaterialTheme.colorScheme.background, modifier = Modifier.testTag("shot")) { inner ->
                    Box(Modifier.padding(inner).fillMaxSize()) {
                        Column {
                            mails.forEach { m ->
                                MailRow(
                                    m, accounts.first { it.id == m.accountId }, onClick = {}, onLongClick = {},
                                    selected = ticked?.contains(m.id) == true, selecting = ticked != null, onAvatar = if (ticked != null) ({}) else null,
                                )
                                MailDivider()
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun shot(name: String) {
        val dir = System.getenv("MAILMULTI_SHOTS") ?: return
        val bmp = rule.onNodeWithTag("shot").captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `light - the dot and Ungelesen only on unread mail`() {
        list(dark = false)
        shot("ungelesen-hell")
        rule.onNodeWithText("Ihre Bestellung ist unterwegs").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Ungelesen", useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun `dark - the same`() {
        list(dark = true)
        shot("ungelesen-dunkel")
        rule.onAllNodesWithContentDescription("Ungelesen", useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun `selecting - a ticked unread row keeps its dot`() {
        list(dark = false, ticked = setOf(1, 2))
        shot("ungelesen-auswahl-hell")
        rule.onAllNodesWithContentDescription("Ungelesen", useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun `selecting dark - the same`() {
        list(dark = true, ticked = setOf(1, 2))
        shot("ungelesen-auswahl-dunkel")
        rule.onAllNodesWithContentDescription("Ungelesen", useUnmergedTree = true).assertCountEquals(2)
    }
}
