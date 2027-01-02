package com.gatecontrol.android.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * What a `401` / `403` says. GateControl refuses with a JSON answer that names a reason. Anything else with this status (the
 * page of a web server in front of it, a firewall, an address that is blocked for a while) says nothing about the sign-in or
 * a right: it is a disturbance, and passes.
 */
object ServerAnswers {
    /** The address this device comes from is blocked for a while. */
    const val ADDRESS_BLOCKED = "address_blocked"

    /** On every answer to a blocked address, also where it names no reason (an older server: 403 as text; newer ones: 503). */
    private const val BLOCK_HEADER = "X-Gc-Block"

    fun addressBlocked(response: Response, body: String?): Boolean =
        response.code >= 400 && (response.header(BLOCK_HEADER) != null || reason(body) == ADDRESS_BLOCKED)

    /**
     * Refusals of GateControl about the access of this device. Only these count as a refused sign-in — a code nobody here knows
     * is a disturbance. The same list in every app (client-core `utils/answer-kind.js`, "Zugang").
     */
    private val SIGN_IN = setOf(
        "unauthorized", "invalid_token", "session_expired", "token_required", "scope_required", "device_scope", "binding", "machine_mismatch",
        "wrong_peer", "already_registered", "fingerprint_required",
        "account_disabled", "no_user", "no_device", "no_peer", "not_registered", "login", "login_required", "session_required", "signin_required",
        // servers that give no code
        "user account is disabled", "token does not have permission for this resource", "api token required",
    )

    /** The server's own words for "not for this token": what waits to be sent waits on. */
    private val ACCESS = SIGN_IN - setOf("no_user")

    private fun parse(body: String?): JsonObject? =
        body?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }

    /** The reason an answer names: `error` / `code` / `message`, or `error { code }` of a plugin. */
    fun reason(body: String?): String? {
        val o = parse(body) ?: return null
        fun JsonObject.text(k: String) = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()?.ifEmpty { null }
        val error = o.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        return error?.text("code") ?: o.text("code") ?: o.text("error") ?: error?.text("message") ?: o.text("message")
    }

    /**
     * GateControl and its plugins answer with `ok: false`, a code or an error. `{"message":"Forbidden"}` alone is what gateways
     * and firewalls say.
     */
    private fun ours(body: String?): Boolean {
        val o = parse(body) ?: return false
        if (reason(body) == null) return false
        fun JsonObject.named(k: String) = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString } != null
        val ok = o.get("ok")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
        return ok == false || o.named("code") || o.named("error") || o.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.named("code") == true
    }

    /** `401` / `403` without a word of GateControl, or a refusal because of the address. */
    fun disturbed(response: Response, body: String?): Boolean =
        addressBlocked(response, body) || (response.code == 401 || response.code == 403) && !ours(body)

    /** Refusals of a right ("Erlaubnis" of the same list). */
    private val PERMISSION = setOf(
        "household_not_allowed", "kiosk_forbidden", "not_allowed", "forbidden", "not_member", "no_access", "no_seat", "license_required",
        "not_licensed", "feature_off", "module_off", "admin_required",
    )

    /**
     * Is a `401` / `403` with [code] (as the plugins' clients read it, `http_<n>` without one) a refusal after which what is
     * kept for it may go? A code nobody here knows, or none, ends nothing and drops nothing.
     */
    fun refused(http: Int, code: String?): Boolean =
        (http == 401 || http == 403) && code?.lowercase().let { it in SIGN_IN || it in PERMISSION }

    /** The same of an answer that failed (its body is read here). */
    fun refused(response: retrofit2.Response<*>): Boolean =
        (response.code() == 401 || response.code() == 403) && refused(response.code(), reasonOf(response))

    /** Does the server say with [e] that the sign-in of this device is over? Any other `401` may pass: the sign-in stays. */
    fun signedOut(e: retrofit2.HttpException): Boolean = e.code() == 401 && signInRefused(e.response()?.let(::reasonOf))

    private fun reasonOf(response: retrofit2.Response<*>): String? = reason(runCatching { response.errorBody()?.string() }.getOrNull())

    /** Is [reason] one of GateControl's own refusals of the sign-in? */
    fun signInRefused(reason: String?): Boolean = reason?.lowercase() in SIGN_IN

    /**
     * Does a `403` with [code] (as the plugins' clients read it, `http_403` without one) concern the access of this device and
     * not the thing asked for? Then what waits to be sent goes on waiting.
     */
    fun aboutAccess(code: String): Boolean = code == "http_403" || code.lowercase() in ACCESS
}

/** The server answered [http], but not GateControl ([ServerAnswers.disturbed]): for the callers the same as no network. */
class ServerDisturbedException(val http: Int, val addressBlocked: Boolean, val retryAfterS: Long?) : IOException("refused on the way (HTTP $http)")

/**
 * On the client of one GateControl server: a [ServerAnswers.disturbed] answer of its API ends as [ServerDisturbedException].
 * So no caller takes it for a lost right and drops what it keeps, or what was never sent.
 */
class ServerDisturbedInterceptor(private val serverUrl: HttpUrl) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code < 400) return response
        val url = response.request.url
        // (an answer to HEAD has no body to tell by)
        if (!url.host.equals(serverUrl.host, ignoreCase = true) || !url.encodedPath.contains("/api/") || response.request.method == "HEAD") return response
        val body = runCatching { response.peekBody(MAX_PEEK).string() }.getOrNull()
        if (!ServerAnswers.disturbed(response, body)) return response
        val blocked = ServerAnswers.addressBlocked(response, body)
        val retryAfter = response.header("Retry-After")?.trim()?.toLongOrNull()
        response.close()
        throw ServerDisturbedException(response.code, blocked, retryAfter)
    }

    private companion object {
        const val MAX_PEEK = 65_536L
    }
}
