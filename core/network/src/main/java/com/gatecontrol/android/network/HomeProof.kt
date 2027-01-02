package com.gatecontrol.android.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.coroutines.coroutineContext

/**
 * "At home, on this phone" (the gateway's docs/home-proof.md): a number that counts once, to be sent to the gateway in the
 * home network at one of [urls]. The gateway sees for itself which device it came from. The number is never logged.
 */
class HomeProof internal constructor(internal val nonce: String, val urls: List<String>, internal val tlsSha256: String) {
    override fun toString(): String = "HomeProof(${urls.size})"

    companion object {
        private const val PATH = "/home-proof"
        private val NONCE = Regex("^[A-Za-z0-9_-]{43}$")

        /** The answer of `POST pages/home-prove`; null when anything about it is off. Only private IPv4 addresses count. */
        fun parse(o: JsonObject?): HomeProof? {
            fun text(k: String) = o?.get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val nonce = text("nonce")?.takeIf { NONCE.matches(it) } ?: return null
            val pin = HomeCache.normalizeSha256(text("tlsSha256")) ?: return null
            val urls = o?.get("urls")?.takeIf { it.isJsonArray }?.asJsonArray?.take(8).orEmpty()
                .mapNotNull { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
                .filter { raw ->
                    val u = raw.toHttpUrlOrNull()
                    u != null && u.scheme == "https" && u.username.isEmpty() && u.password.isEmpty() && u.fragment == null && u.query == null &&
                        u.encodedPath == PATH && isPrivateIpv4(u.host)
                }
            return if (urls.isEmpty()) null else HomeProof(nonce, urls, pin)
        }
    }
}

/**
 * Sends a [HomeProof]: only over a connection with exactly the certificate the server named ([pinnedClient]: nothing is
 * sent before it was compared), only through the home network. [socketsFor]: sockets to an address through the Wi-Fi /
 * Ethernet network; null: there is none, nothing is sent.
 */
class HomeProofSender(
    private val socketsFor: (String) -> SocketFactory?,
    private val base: OkHttpClient = DEFAULT_BASE,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    /** [OK], or why not: [BEHIND_ROUTER], [UNSURE], `unknown`, `too_many`, [FAILED]. The next address only when one could not be reached. */
    suspend fun send(proof: HomeProof): String = withContext(Dispatchers.IO) {
        val job = coroutineContext[Job]
        for (url in proof.urls) post(url, proof, job)?.let { return@withContext it }
        FAILED
    }

    private fun post(url: String, proof: HomeProof, job: Job?): String? {
        val host = url.toHttpUrlOrNull()?.host ?: return null
        val sockets = socketsFor(host) ?: return null
        val client = pinnedClient(base, host, proof.tlsSha256, sockets, timeoutMs, timeoutMs).newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        val body = JsonObject().apply { addProperty("nonce", proof.nonce) }.toString().toRequestBody("application/json".toMediaType())
        val call = client.newCall(Request.Builder().url(url).header("X-GateControl-Proof", "1").post(body).build())
        val cancel = job?.invokeOnCompletion { call.cancel() }
        return try {
            call.execute().use { response ->
                if (response.code == 200) return OK
                val code = runCatching { JsonParser.parseString(response.peekBody(1024).string()).asJsonObject.get("code").asString }.getOrNull()
                if (code in CODES) code else FAILED
            }
        } catch (_: IOException) {
            null
        } finally {
            cancel?.dispose()
        }
    }

    companion object {
        const val OK = "ok"
        const val BEHIND_ROUTER = "behind_router"
        const val UNSURE = "unsure"
        const val FAILED = "failed"
        private val CODES = setOf(BEHIND_ROUTER, UNSURE, "unknown", "too_many")
        private const val TIMEOUT_MS = 6_000L

        /** A plain client: none of the app's interceptors, tokens or logs. */
        private val DEFAULT_BASE: OkHttpClient by lazy { OkHttpClient.Builder().build() }
    }
}
