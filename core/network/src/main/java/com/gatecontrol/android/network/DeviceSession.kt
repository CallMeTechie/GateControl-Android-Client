package com.gatecontrol.android.network

import java.util.concurrent.CopyOnWriteArraySet

/**
 * The personal sign-in on a household device (GateControl TV that belongs to nobody, server ≥ 1.330.0): the session a
 * person got for this TV. Only in memory — never written anywhere, gone with the process. [AuthInterceptor] sends it as
 * [HEADER] to the stored server (and only there: [ServerScopedHeadersInterceptor] removes it from every other hop).
 * The phone app never sets one.
 *
 * The server answers 401 `session_expired` when it no longer counts (idle, maximum, signed out from the phone); then
 * [expired] forgets it and tells the listeners (the TV goes back to the household view and clears what was personal).
 */
object DeviceSession {
    const val HEADER = "X-GC-Session"
    private val VALUE_RE = Regex("^[A-Za-z0-9_-]{43}$")

    @Volatile
    var value: String? = null
        private set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** A new session (null: none). Only a value of the server's form is kept. */
    fun set(session: String?) {
        value = session?.takeIf { VALUE_RE.matches(it) }
    }

    fun clear() {
        value = null
    }

    fun addExpiredListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeExpiredListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /**
     * The server refused [sent] (401 `session_expired`) or ended it (push control): forgotten, listeners told — only
     * when it is still the current one (a newer sign-in is not ended by an old answer).
     */
    fun expired(sent: String?) {
        val now = value ?: return
        if (sent != null && sent != now) return
        value = null
        for (l in listeners) runCatching { l() }
    }

    /** Is [body] of a 401 the server's `session_expired`? */
    fun isExpiredAnswer(body: String?): Boolean = ApiErrors.code(body) == "session_expired" ||
        body?.contains("\"code\":\"session_expired\"") == true
}
