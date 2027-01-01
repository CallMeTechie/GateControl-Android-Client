package com.gatecontrol.android.network

import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.SignInChangedException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

/**
 * The app's token and client headers on every request, and the one place for a change of the sign-in meanwhile: a request
 * belongs to the sign-in it was made under ([mark], `withSignIn`). After a change it is not sent, and its answer is not
 * delivered ([SignInChangedException], for the callers the same as no network).
 */
class AuthInterceptor(
    private val tokenProvider: () -> String,
    /** The server the stored token belongs to; the token never goes anywhere else. */
    private val serverUrlProvider: () -> String,
    private val versionProvider: () -> String,
    private val platformProvider: () -> String,
    /** Is this still the app's sign-in? */
    private val stillSignedIn: (SignIn) -> Boolean = { it == SignIn(serverUrlProvider(), tokenProvider()) },
    /** Changes with every change of the sign-in: a long body asks [stillSignedIn] only then. Null: unknown. */
    private val signInRevision: () -> Long? = { null },
) : Interceptor {

    private fun signInNow(): SignIn = SignIn.bound() ?: SignIn(serverUrlProvider(), tokenProvider())

    /** [request] with the sign-in it is made under (when the call is created, not when it gets its turn). */
    fun mark(request: Request): Request =
        if (request.tag(SignIn::class.java) != null) request
        else request.newBuilder().tag(SignIn::class.java, signInNow()).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val requestBuilder = chain.request().newBuilder()

        // A request that already carries an explicit token (connection test
        // with a not-yet-saved token) keeps it; otherwise use the stored one —
        // but only towards the server it was issued by. Setting up another
        // server (setup code, company sign-in, connection test) must not hand
        // that server the old one's token.
        val revision = signInRevision()
        val made = chain.request().tag(SignIn::class.java) ?: signInNow()
        // made while the sign-in could not be read, and it is the same one: never out without its token
        val signIn = (if (!made.complete && stillSignedIn(made)) SignIn(serverUrlProvider(), tokenProvider()) else made)
            .takeIf { it.complete && chain.request().header("X-API-Token") == null && isServer(chain.request().url, it.serverUrl) }
        if (signIn != null) {
            if (!stillSignedIn(signIn)) throw SignInChangedException()
            // the same person may have a new token meanwhile: that one counts
            val token = sanitizeHeaderValue(tokenProvider().ifEmpty { signIn.header() })
            if (token.isNotEmpty()) requestBuilder.header("X-API-Token", token)
        }

        requestBuilder.header("X-Client-Version", sanitizeHeaderValue(versionProvider()))
        requestBuilder.header("X-Client-Platform", sanitizeHeaderValue(platformProvider()))

        // A person signed in on this household device (GateControl TV, DeviceSession): its session goes along, only
        // to the stored server.
        val session = DeviceSession.value
        val sent = if (session != null && chain.request().header(DeviceSession.HEADER) == null && isStoredServer(chain.request().url)) {
            requestBuilder.header(DeviceSession.HEADER, session)
            session
        } else {
            null
        }

        // ServerScopedHeadersInterceptor adds X-Machine-Fingerprint and strips the
        // token from any hop that leaves the configured server (redirects).

        val response = chain.proceed(requestBuilder.build())
        // the server no longer accepts the session: the TV forgets the person at once
        if (sent != null && response.code == 401) {
            val body = runCatching { response.peekBody(PEEK_BYTES).string() }.getOrNull()
            if (DeviceSession.isExpiredAnswer(body)) DeviceSession.expired(sent)
        }
        if (signIn == null) return response
        if (!stillSignedIn(signIn)) {
            response.close()
            throw SignInChangedException()
        }
        // 101: a WebSocket, closed by its owner
        return if (response.code == 101) response else response.newBuilder().body(guarded(response, signIn, revision)).build()
    }

    /** The body of [response], which ends with [SignInChangedException] once [signIn] is no longer the app's. */
    private fun guarded(response: Response, signIn: SignIn, atStart: Long?) = object : ForwardingSource(response.body.source()) {
        private var checked = atStart

        override fun read(sink: Buffer, byteCount: Long): Long {
            val n = super.read(sink, byteCount)
            val now = signInRevision()
            if (now == null || now != checked) {
                if (!stillSignedIn(signIn)) {
                    sink.clear()
                    throw SignInChangedException()
                }
                checked = now
            }
            return n
        }
    }.buffer().asResponseBody(response.body.contentType(), response.body.contentLength())

    private companion object {
        const val PEEK_BYTES = 2048L
    }

    private fun isStoredServer(url: HttpUrl): Boolean = isServer(url, serverUrlProvider())

    private fun isServer(url: HttpUrl, serverUrl: String): Boolean {
        val server = serverUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == server.scheme && url.host.equals(server.host, ignoreCase = true) && url.port == server.port
    }

    /** Strip non-ASCII and control characters that OkHttp rejects in header values. */
    private fun sanitizeHeaderValue(value: String): String =
        value.replace(Regex("[^\\x20-\\x7E]"), "").trim()
}
