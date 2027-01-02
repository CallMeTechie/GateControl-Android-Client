package com.gatecontrol.android.dnsprotect

import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.LicenseRepository
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.homecache.HomeCacheLan
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import retrofit2.Response
import java.util.concurrent.ConcurrentHashMap

/** One page for a while (plugin 1.3) and the same at home without the VPN (1.4): the answers, what is asked where, the proof. */
class DnsPagesTest {
    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject

    private val pages = """{ "mode": "allow", "reason": null, "recent": true, "danger": false,
        "choices": [{ "for": 15, "minutes": 15 }, { "for": 60, "minutes": 60 }, { "for": "morning", "until": "2026-11-04T06:00:00.000Z" }, { "for": 999 }],
        "running": [{ "id": 7, "domain": "Bezahlen.shop.example", "peerId": 14, "device": "Handy", "until": "2026-11-03T15:00:00.000Z", "by": { "userId": 2, "name": "Marc" }, "byMe": true }, { "id": 8, "domain": "<b>x" }],
        "asks": [], "inbox": [{ "id": 3, "domain": "spiele.example", "state": "open", "list": null, "can": "what", "danger": false, "name": "Lea", "device": { "peerId": 21, "name": "Leas Handy" } }],
        "children": [{ "userId": 4, "name": "Lea", "devices": [{ "peerId": 21, "name": "Leas Handy" }], "running": [] }] }"""

    private fun status(pages: String?, home: String?) = """{ "ok": true, "state": "active"${pages?.let { ", \"pages\": $it" }.orEmpty()}${home?.let { ", \"home\": $it" }.orEmpty()} }"""
    private fun read(pages: String?, home: String?) = DnsJson.status(json(status(pages, home)))!!

    @Test
    fun `the answer is read - an unknown word allows nothing, an address that is none is left out`() {
        val p = read(pages, null).pages!!
        assertEquals(listOf("15", "60", "morning"), p.choices.map { it.wants })
        assertEquals(listOf("bezahlen.shop.example"), p.running.map { it.domain })
        assertEquals(DnsPage.NO, p.inbox.single().can)
        assertNull(read(null, null).pages)
        assertNull(read("null", null).pages)
    }

    @Test
    fun `at home without the VPN the own part is the home network's, and until the phone is known there nothing may be done`() {
        for (s in DnsHome.KNOWN - DnsHome.READY) {
            val r = read(pages, """{ "state": "$s", "mode": "allow", "recent": true }""")
            assertEquals(DnsHome(s), r.home)
            assertNull(r.pages!!.mode)
            assertTrue(r.pages!!.running.isEmpty() && !r.pages!!.recent)
            assertEquals(listOf("Lea") to 1, r.pages!!.children.map { it.name } to r.pages!!.inbox.size)
        }
        val ready = read(pages, """{ "state": "ready", "mode": "ask", "recent": true, "choices": [], "running": [{ "id": 1, "domain": "a.example" }] }""").pages!!
        assertEquals("ask" to true, ready.mode to ready.running.single().home)
        assertNull(read(pages, """{ "state": "something" }""").home)
        assertEquals("children", read(pages, """{ "state": "unassigned", "mode": null, "reason": "children" }""").pages!!.reason)
        // a child is told that it asks here, before the phone is known as well
        assertTrue(read(pages, """{ "state": "unassigned", "mode": "ask" }""").let { it.home!!.child && it.pages!!.mode == null })
        // an older plugin of pages, a newer of home
        assertEquals("allow", read(null, """{ "state": "ready", "mode": "allow" }""").pages!!.mode)
    }

    @Test
    fun `of a pasted address only the host leaves the phone`() {
        for ((typed, host) in mapOf(
            "https://me:geheim@Shop.example:8443/x?code=1" to "Shop.example", " shop.example " to "shop.example", "shop.example/pfad" to "shop.example",
            "https://shop.example\\@andere.example" to "shop.example", "shop.example#a" to "shop.example", "" to null, "https://" to null,
        )) assertEquals(host, DnsLogic.hostOf(typed), typed)
        assertNull(DnsLogic.hostOf("a".repeat(2001)))
    }

    @Test
    fun `rules - the first duration, what is open already, the limits of the person are said`() {
        assertEquals("60", DnsLogic.firstChoice(listOf(DnsPageChoice("15"), DnsPageChoice("60"))))
        assertEquals("15", DnsLogic.firstChoice(listOf(DnsPageChoice("15"))))
        val open = listOf(DnsPageGrant(1, "shop.example"))
        assertTrue(DnsLogic.isOpen("shop.example", open) && DnsLogic.isOpen("a.shop.example", open))
        assertFalse(DnsLogic.isOpen("workshop.example", open))
        for (c in listOf("ask_limit", "home_limit")) assertEquals(DnsFailure.REFUSED, DnsLogic.failure(DnsResult.Failed(c, 429, "Heute nicht mehr.")))
        assertEquals(DnsFailure.RATE, DnsLogic.failure(DnsResult.Failed("rate_limited", 429)))
    }

    // ── what is asked ──

    private val stored = ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(secure, object : LastOwner { override var owner: String? = null }).apply { save("https://one.example", "gc_one", 1) }
    private val api = mockk<ApiClient>(relaxed = true)
    private val provider = mockk<ApiClientProvider>(relaxed = true) { every { getClient(any()) } returns api }
    private val settings = mockk<SettingsRepository>(relaxed = true) { every { getLocale() } returns flowOf("de") }
    private val license = LicenseRepository().apply { updatePermissions(services = true, traffic = false, dns = false, rdp = false, vpnDns = LicenseRepository.VpnDns("gatecontrol-dns", "filtering")) }
    private var known: String? = "192.168.1.20"
    private val lan = mockk<HomeCacheLan>(relaxed = true) { every { localHeaderIfKnown() } answers { known }; coEvery { localHeader() } returns "192.168.1.20" }
    private val posts = mutableListOf<Pair<String, JsonObject>>()
    private var home: String? = null
    private val proof = """{ "ok": true, "nonce": "${"n".repeat(43)}", "urls": ["https://192.168.1.2:9080/home-proof"], "tlsSha256": "${"ab".repeat(32)}", "seconds": 60 }"""

    private fun repo() = DnsRepository(setup, provider, license, settings, lan).also {
        coEvery { api.pluginGetWithLocal(any(), "status", any(), "192.168.1.20") } answers { Response.success(json(status(pages, home))) }
        coEvery { api.pluginGet(any(), "status", any()) } answers { Response.success(json(status(pages, null))) }
        coEvery { api.pluginPostWithLocal(any(), any(), any(), any(), "192.168.1.20") } answers {
            posts += secondArg<String>() to thirdArg()
            Response.success(json(if (secondArg<String>() == "pages/home-prove") proof else """{ "ok": true, "grant": { "stronger": null }, "status": ${status(pages, home)} }"""))
        }
    }

    @Test
    fun `the phone's address in the home network goes along, also when it is known only after the first question`() = runTest {
        home = """{ "state": "unassigned" }"""
        known = null
        val r = repo()
        assertEquals(DnsHome.UNASSIGNED, (r.refresh(1) as DnsResult.Ok).value.status.home?.state)
        coVerify(exactly = 1) { api.pluginGet(any(), "status", any()) }
        coVerify(exactly = 1) { api.pluginGetWithLocal(any(), "status", any(), "192.168.1.20") }
    }

    @Test
    fun `at home the own pages go over the home's way, a child's device and an answer never`() = runTest {
        home = """{ "state": "ready", "mode": "allow", "recent": true }"""
        val r = repo()
        r.refresh(1)
        r.allowPage("a.example", null, "60", false, 1)
        r.allowPage("a.example", 21, "morning", false, 1)
        r.allowPage("b.example", null, "60", true, 1)
        r.endPage(DnsPageGrant(5, "a.example", home = true), 1)
        r.endPage(DnsPageGrant(6, "a.example"), 1)
        r.answerPage(3, true, "15", 1)
        r.answerPage(3, false, "15", 1)
        r.requestHome(false, 1)
        assertEquals(
            listOf(
                "pages/home-allow" to """{"domain":"a.example","for":60}""", "pages/allow" to """{"domain":"a.example","peerId":21,"for":"morning"}""",
                "pages/home-allow" to """{"domain":"b.example","danger":true}""", "pages/home-end" to """{"id":5}""", "pages/end" to """{"id":6}""",
                "pages/answer" to """{"id":3,"allow":true,"for":15}""", "pages/answer" to """{"id":3,"allow":false}""", "pages/home-request" to "{}",
            ),
            posts.map { it.first to it.second.toString() },
        )
    }

    @Test
    fun `the gateway is asked by itself once a minute, by the person at once - and what it says is kept, not the number`() = runTest {
        home = """{ "state": "prove" }"""
        val r = repo()
        var said = "unsure"
        var sent = 0
        r.proofs = { sent++; said }
        r.refresh(1)
        assertFalse(r.prove(false, 0, 1))
        assertEquals("unsure", r.problem.value)
        r.prove(false, 59_999, 1)
        assertEquals(1, sent)
        said = "ok"
        assertTrue(r.prove(true, 59_999, 1))
        assertEquals(2 to null, sent to r.problem.value)
        r.prove(false, 120_000, 1)
        assertEquals(3, sent)
    }

    @Test
    fun `somebody else signs in while the gateway is asked - nothing of the answer stays, and it is asked anew`() = runTest {
        home = """{ "state": "prove" }"""
        val r = repo()
        var sent = 0
        r.proofs = { sent++; setup.save("https://two.example", "gc_two", 2); r.dropFormer("x"); "behind_router" }
        r.refresh(1)
        assertFalse(r.prove(false, 0, 1))
        assertNull(r.problem.value)
        assertNull(r.snapshot.value)
        r.proofs = { sent++; "unsure" }
        r.prove(false, 1, 1)
        assertEquals(2 to "unsure", sent to r.problem.value)
        r.dropFormer("x")
        assertNull(r.problem.value)
    }

    @Test
    fun `a limit comes with the server's sentence`() = runTest {
        home = """{ "state": "unassigned" }"""
        val r = repo()
        r.refresh(1)
        coEvery { api.pluginPostWithLocal(any(), "pages/home-request", any(), any(), any()) } returns
            Response.error(429, """{ "ok": false, "code": "home_limit", "error": "Heute schon dreimal gebeten." }""".toResponseBody("application/json".toMediaType()))
        assertEquals("Heute schon dreimal gebeten.", (r.requestHome(false, 1) as DnsResult.Failed).message)
        assertEquals(DnsHome.UNASSIGNED, r.snapshot.value?.status?.home?.state)
    }
}
