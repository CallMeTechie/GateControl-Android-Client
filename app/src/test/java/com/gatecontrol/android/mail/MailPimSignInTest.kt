package com.gatecontrol.android.mail

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.account.TestSignIn
import com.google.gson.JsonObject
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Contacts and calendars while the app is signed in anew: nothing of the former account is mixed into the present one's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MailPimSignInTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = TestSignIn()
    private val api = mockk<MailApi>(relaxed = true)
    private val cache = MailCache(context, app.setup)

    private fun card(id: Long, name: String) = MCardSummary(
        id, 1, name, name, "A", null, null, emptyList(), null, false, null, emptyList(), emptyList(), null, null,
    )
    private fun page(vararg c: MCardSummary, next: String? = null, version: Long = 9) = MResult.Ok(MCardPage(c.toList(), next, version, emptyList()) to JsonObject())

    @Before
    fun setUp() {
        mockkStatic("com.gatecontrol.android.mail.MailPimCallsKt")
        app.first()
    }

    @After
    fun tearDown() = unmockkStatic("com.gatecontrol.android.mail.MailPimCallsKt")

    @Test
    fun `signed in anew between two pages - nothing of the former contacts is kept`() = runBlocking {
        coEvery { api.cards(cursor = null, since = any(), limit = any()) } returns page(card(1, "Anna"), next = "p2")
        coEvery { api.cards(cursor = "p2", since = any(), limit = any()) } coAnswers { app.other(); page(card(2, "Ben")) }
        val pim = MailPimRepository(api, cache)
        assertEquals(MResult.Offline, pim.syncCards())
        assertEquals(emptyList<MCardSummary>(), pim.cards.value)
        assertNull(cache.cards())
    }

    @Test
    fun `contacts still in memory are not completed for another account, they are loaded anew`() = runBlocking {
        val asked = mutableListOf<Long?>()
        coEvery { api.cards(cursor = any(), since = captureNullable(asked), limit = any()) } returnsMany
            listOf(page(card(1, "Anna")), page(card(1, "Anna")), page(card(2, "Ben")))
        val pim = MailPimRepository(api, cache)
        pim.syncCards()
        pim.syncCards()
        app.other()
        pim.syncCards()
        assertEquals(listOf(null, 9L, null), asked)
        assertEquals(listOf(2L), pim.cards.value.map { it.id })
        assertEquals(listOf(2L), cache.cards()!!.first.map { it.id })
    }

    @Test
    fun `calendars that come after the change are neither shown nor stored`() = runBlocking {
        val mine = MCalendars(emptyList(), emptyList(), mockk(relaxed = true), emptyList())
        coEvery { api.calendars() } coAnswers { app.other(); MResult.Ok(mine to JsonObject().apply { addProperty("probe", 1) }) }
        val pim = MailPimRepository(api, cache)
        assertEquals(MResult.Offline, pim.refreshCalendars())
        assertNull(pim.calendars.value)
        assertEquals(0, java.io.File(context.noBackupFilesDir, "mail").walkTopDown().count { it.name == "calendars.json" })
    }
}
