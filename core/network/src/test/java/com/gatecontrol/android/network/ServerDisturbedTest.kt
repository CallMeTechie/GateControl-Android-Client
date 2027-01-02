package com.gatecontrol.android.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** A 401 / 403 that GateControl did not write is no lost right: for the callers the same as no network. */
class ServerDisturbedTest {
    private val server = MockWebServer()
    private val client by lazy { OkHttpClient.Builder().addInterceptor(ServerDisturbedInterceptor(server.url("/"))).build() }

    @BeforeEach fun up() = server.start()
    @AfterEach fun down() = server.shutdown()

    private fun get(path: String = "/api/v1/client/plugins/x/api/me", method: String = "GET") =
        client.newCall(Request.Builder().url(server.url(path)).method(method, null).build()).execute()

    private fun answer(code: Int, body: String, vararg headers: Pair<String, String>) =
        server.enqueue(MockResponse().setResponseCode(code).setBody(body).apply { headers.forEach { setHeader(it.first, it.second) } })

    private fun disturbed(what: String) = assertThrows(ServerDisturbedException::class.java, { get() }, what)

    @Test
    fun `a page or an empty answer - no network`() {
        for (code in listOf(401, 403)) for (body in listOf("<html>Forbidden</html>", "", "Access denied", "{}", "[1]", """{"ok":false}""", """{"message":"Forbidden"}""", """{"error":{"message":"Forbidden"}}""")) {
            answer(code, body)
            val e = disturbed(body)
            assertEquals(code to false, e.http to e.addressBlocked)
        }
    }

    @Test
    fun `a blocked address, as older and newer servers say it`() {
        answer(403, "Forbidden", "X-Gc-Block" to "1")
        assertTrue(disturbed("older").addressBlocked)
        answer(503, """{"ok":false,"error":"address_blocked"}""", "X-Gc-Block" to "1", "Retry-After" to "300")
        val e = disturbed("newer")
        assertEquals(Triple(503, true, 300L), Triple(e.http, e.addressBlocked, e.retryAfterS))
        for (code in listOf(403, 429, 451, 503)) {
            answer(code, """{"ok":false,"error":"address_blocked","code":"address_blocked"}""")
            assertTrue(disturbed("without the header").addressBlocked)
        }
    }

    @Test
    fun `what GateControl or a plugin says reaches the caller, whole`() {
        for (body in listOf("""{"ok":false,"error":"Unauthorized"}""", """{"ok":false,"code":"NO_USER"}""", """{"error":{"code":"forbidden","reason":"device"}}""", """{"ok":false,"message":"Gerade nicht"}""")) {
            answer(403, body)
            get().use { assertEquals(403 to body, it.code to it.body.string()) }
        }
        for (code in listOf(200, 404, 500, 503)) {
            answer(code, "<html></html>")
            get().use { assertEquals(code, it.code) }
        }
        answer(503, """{"ok":false,"error":"push_disabled"}""")
        get().use { assertEquals(503, it.code) }
        answer(403, "<html></html>")
        get("/media/file.mp4").use { assertEquals(403, it.code) }
        answer(403, "")
        get(method = "HEAD").use { assertEquals(403, it.code) }
    }

    @Test
    fun `what is kept goes only after a refusal everybody knows`() {
        for ((http, code) in listOf(403 to "forbidden", 403 to "module_off", 401 to "login", 403 to "no_seat", 401 to "unauthorized", 403 to "account_disabled")) assertTrue(ServerAnswers.refused(http, code), code)
        for ((http, code) in listOf(401 to "http_401", 403 to "http_403", 403 to "bridge_locked", 403 to "something_new", 503 to "forbidden", 409 to "no_access", 500 to "http_500")) assertFalse(ServerAnswers.refused(http, code), code)
    }

    @Test
    fun `which refusals are about the access of this device`() {
        for (c in listOf("token_required", "scope_required", "account_disabled", "Unauthorized", "http_403")) assertTrue(ServerAnswers.aboutAccess(c), c)
        for (c in listOf("forbidden", "read_only", "readonly", "no_user")) assertFalse(ServerAnswers.aboutAccess(c), c)
        for (c in listOf("no_user", "binding", "session_required")) assertTrue(ServerAnswers.signInRefused(c), c)
        for (c in listOf("bridge_locked", "rate_limited", "forbidden")) assertFalse(ServerAnswers.signInRefused(c), c)
        assertEquals(MachineBindingError.MISMATCH, MachineBindingError.fromResponse(403, """{"ok":false,"error":"Gebunden","code":"binding"}"""))
        assertFalse(ServerAnswers.signInRefused(null))
        assertFalse(ServerAnswers.signInRefused("address_blocked"))
    }
}
