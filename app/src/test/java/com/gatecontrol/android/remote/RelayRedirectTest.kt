package com.gatecontrol.android.remote

import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.ServerScopedHeadersInterceptor
import io.mockk.every
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The WebSocket of the SSH window and the screen sharing: a redirect takes neither the token nor the ticket anywhere. */
class RelayRedirectTest {
    @Test
    fun `a redirect of the relay to another host is not followed`() {
        MockWebServer().use { server ->
            MockWebServer().use { foreign ->
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", foreign.url("/steal")))
                foreign.enqueue(MockResponse().setResponseCode(200))
                val base = server.url("/").toString()
                // as ApiClientProvider builds it: the token on the request, taken off again towards another host
                val client = OkHttpClient.Builder()
                    .addInterceptor { c -> c.proceed(c.request().newBuilder().header("X-API-Token", "gc_token").build()) }
                    .addNetworkInterceptor(ServerScopedHeadersInterceptor(base.toHttpUrl()) { "" })
                    .build()
                val setup = mockk<SetupRepository> {
                    every { getServerUrl() } returns base
                    every { isConfigured() } returns true
                }
                val provider = mockk<ApiClientProvider> { every { mediaStreamClient(any()) } returns client }
                val relay = RemoteApi(setup, provider).relayClient()!!.second
                val over = CountDownLatch(1)
                relay.newWebSocket(
                    Request.Builder().url(server.url("/relay")).header("Sec-WebSocket-Protocol", "ticket").build(),
                    object : WebSocketListener() {
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = over.countDown()
                    },
                )
                assertTrue(over.await(10, TimeUnit.SECONDS))
                assertEquals("gc_token", server.takeRequest().getHeader("X-API-Token"))
                assertEquals(0, foreign.requestCount)
            }
        }
    }
}
