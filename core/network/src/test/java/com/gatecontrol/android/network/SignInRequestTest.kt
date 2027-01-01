package com.gatecontrol.android.network

import android.content.Context
import android.content.pm.ApplicationInfo
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.MachineFingerprint
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignInChangedException
import com.gatecontrol.android.data.isStill
import com.gatecontrol.android.data.withSignIn
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/** The app is signed in anew while requests are on their way, with the real wiring of [ApiClientProvider]. */
class SignInRequestTest {
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val storage = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val setup = SetupRepository(storage)
    private lateinit var server: MockWebServer
    private lateinit var provider: ApiClientProvider
    private val url get() = server.url("/").toString()

    @BeforeEach
    fun setUp() {
        server = MockWebServer().apply { start() }
        setup.save(url, "t1", 1)
        val context = mockk<Context> { every { applicationInfo } returns mockk<ApplicationInfo>(relaxed = true) }
        val auth = AuthInterceptor(
            { if (setup.isExpired()) "" else setup.getApiToken() }, { setup.getServerUrl() }, { "1.0.0" }, { "android" },
            stillSignedIn = { !setup.isExpired() && setup.isStill(it) }, signInRevision = { setup.revision.value },
        )
        provider = ApiClientProvider(auth, context, mockk<MachineFingerprint> { every { get() } returns "ab" }, MachineBindingMonitor())
    }

    @AfterEach
    fun tearDown() = server.shutdown()

    private val body = """{"ok":true,"plugins":[]}"""

    @Test
    fun `an answer that comes after the change is not delivered`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                setup.save(url, "t2", 1)
                return MockResponse().setBody(body)
            }
        }
        assertThrows(SignInChangedException::class.java) { runBlocking { provider.getClient(url).getClientPlugins("de") } }
        assertEquals("t1", server.takeRequest().getHeader("X-API-Token"))
    }

    @Test
    fun `a refusal that comes after the change is not delivered either`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                setup.save(url, "t2", 1)
                return MockResponse().setResponseCode(404)
            }
        }
        assertThrows(SignInChangedException::class.java) { runBlocking { provider.getClient(url).getClientPlugins("de") } }
    }

    @Test
    fun `a body still being read ends with the change`() {
        server.enqueue(MockResponse().setBody("x".repeat(200_000)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val call = provider.streamingClient(url).newCall(Request.Builder().url(server.url("/stream")).build())
        call.execute().use { r ->
            val source = r.body.source()
            source.readByteArray(10)
            setup.save(url, "t2", 1)
            assertThrows(SignInChangedException::class.java) { source.readByteArray() }
        }
    }

    @Test
    fun `work begun under one sign-in sends nothing under the next`() {
        server.enqueue(MockResponse().setBody(body))
        server.enqueue(MockResponse().setBody(body))
        val r = runBlocking {
            setup.withSignIn(changed = { "changed" }) {
                provider.getClient(url).getClientPlugins("de")
                setup.save(url, "t2", 1)
                provider.getClient(url).getClientPlugins("de")
                "sent"
            }
        }
        assertEquals("changed", r)
        assertEquals("t1", server.takeRequest().getHeader("X-API-Token"))
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `the same sign-in saved again disturbs nothing, a new one goes out with its token`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                setup.save(url, setup.getApiToken(), 1)
                return MockResponse().setBody(body)
            }
        }
        assertTrue(provider.getClient(url).getClientPlugins("de").isSuccessful)
        setup.save(url, "t2", 1)
        assertTrue(provider.getClient(url).getClientPlugins("de").isSuccessful)
        assertEquals(listOf("t1", "t2"), List(2) { server.takeRequest().getHeader("X-API-Token") })
    }

    @Test
    fun `the same person's new token goes along with work begun before it`() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setBody(body)) }
        val r = setup.withSignIn(changed = { "changed" }) {
            provider.getClient(url).getClientPlugins("de")
            setup.save(url, "t2", 1, samePerson = true)
            provider.getClient(url).getClientPlugins("de")
            "sent"
        }
        assertEquals("sent", r)
        assertEquals(listOf("t1", "t2"), List(2) { server.takeRequest().getHeader("X-API-Token") })
    }

    @Test
    fun `a try with a token not stored yet carries that token, not the present one`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"peerId":5}"""))
        provider.getClient(url).registerWithToken("t9", RegisterRequest("pixel", "android", "1.0.0"))
        assertEquals("t9", server.takeRequest().getHeader("X-API-Token"))
        assertEquals("t1", setup.getApiToken())
    }

    @Test
    fun `a token the server refused is not sent any more, a sign-in on the same server still works`() = runBlocking {
        every { storage.putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
        every { storage.clear(any()) } answers { stored.keys.retainAll(firstArg<Set<String>>()); Unit }
        setup.expire()
        server.enqueue(MockResponse().setBody(body))
        assertTrue(provider.getClient(url).getClientPlugins("de").isSuccessful)
        assertNull(server.takeRequest().getHeader("X-API-Token"))
    }

    @Test
    fun `setting up another server is no answer of the present sign-in`() = runBlocking {
        val other = MockWebServer().apply { start() }
        try {
            other.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    setup.save(other.url("/").toString(), "t9", 1)
                    return MockResponse().setBody(body)
                }
            }
            assertTrue(provider.getClient(other.url("/").toString()).getClientPlugins("de").isSuccessful)
            assertNull(other.takeRequest().getHeader("X-API-Token"))
        } finally {
            other.shutdown()
        }
    }
}
