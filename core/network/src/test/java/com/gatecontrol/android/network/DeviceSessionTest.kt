package com.gatecontrol.android.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The household session of a GateControl TV: only to the stored server, forgotten on 401 `session_expired`. */
class DeviceSessionTest {

    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer
    private val value = "A".repeat(43)
    private var told = 0
    private val listener: () -> Unit = { told++ }

    @BeforeEach
    fun setUp() {
        server = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
        DeviceSession.set(value)
        DeviceSession.addExpiredListener(listener)
    }

    @AfterEach
    fun tearDown() {
        DeviceSession.removeExpiredListener(listener)
        DeviceSession.clear()
        server.shutdown()
        other.shutdown()
    }

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(AuthInterceptor({ "t" }, { server.url("/").toString() }, { "1.0.0" }, { "android-tv" }))
        .addNetworkInterceptor(ServerScopedHeadersInterceptor(server.url("/").toString().toHttpUrl()) { "" })
        .build()

    private fun get(url: okhttp3.HttpUrl) = client().newCall(Request.Builder().url(url).build()).execute().use { it.code }

    @Test
    fun `goes to the stored server only, never to another host or a redirect away`() {
        server.enqueue(MockResponse().setBody("{}"))
        get(server.url("/api/v1/client/plugins"))
        assertEquals(value, server.takeRequest().getHeader(DeviceSession.HEADER))

        other.enqueue(MockResponse().setBody("{}"))
        get(other.url("/x"))
        assertNull(other.takeRequest().getHeader(DeviceSession.HEADER))

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/away")))
        other.enqueue(MockResponse().setBody("{}"))
        get(server.url("/hop"))
        server.takeRequest()
        assertNull(other.takeRequest().getHeader(DeviceSession.HEADER))
    }

    @Test
    fun `a 401 session_expired forgets it and tells the listeners, another 401 does not`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"ok\":false,\"error\":\"unauthorized\"}"))
        assertEquals(401, get(server.url("/a")))
        assertEquals(value, DeviceSession.value)
        assertEquals(0, told)

        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"ok\":false,\"code\":\"session_expired\",\"error\":\"session_expired\"}"))
        assertEquals(401, get(server.url("/b")))
        assertNull(DeviceSession.value)
        assertEquals(1, told)

        // without a session nothing is sent
        server.enqueue(MockResponse().setBody("{}"))
        get(server.url("/c"))
        server.takeRequest(); server.takeRequest()
        assertNull(server.takeRequest().getHeader(DeviceSession.HEADER))
    }

    @Test
    fun `an old answer does not end a newer sign-in, and only the server's form is kept`() {
        DeviceSession.expired("B".repeat(43))
        assertEquals(value, DeviceSession.value)
        assertEquals(0, told)
        DeviceSession.set("short")
        assertNull(DeviceSession.value)
    }
}
