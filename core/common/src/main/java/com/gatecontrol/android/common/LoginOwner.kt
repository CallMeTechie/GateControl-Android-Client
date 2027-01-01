package com.gatecontrol.android.common

import java.security.MessageDigest

/**
 * Key of the login data kept on the device belongs to (never the login itself). It is a hash of server + token — unless
 * the same person went on with a new token: then the data keeps the key it has ([Kept], set by SetupRepository).
 */
object LoginOwner {
    /** The key the data of a login is kept under, when it is not its own hash. */
    interface Kept {
        /** Null: kept under [raw] itself. */
        fun keyOf(raw: String): String?

        /** The key is stored but cannot be read for a moment (Android's key store): nobody knows whose the data is. */
        fun unreadable(): Boolean
    }

    @Volatile var kept: Kept? = null

    /** Short key of server + token; empty without a server. */
    fun key(serverUrl: String, token: String): String {
        val raw = raw(serverUrl, token)
        return if (raw.isEmpty()) raw else kept?.keyOf(raw) ?: raw
    }

    /** The hash itself, whatever the data is kept under. */
    fun raw(serverUrl: String, token: String): String {
        if (serverUrl.isBlank()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest("$serverUrl\n$token".toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}

/** Spellings of a server address: `https://Host:443/` and `https://host` are the same server. */
object ServerAddress {
    /** Lower-case scheme and host, no default port, no slash at the end; a path stays. Unreadable: only trimmed. */
    fun normal(url: String): String {
        val t = url.trim().trimEnd('/')
        val u = runCatching { java.net.URI(t) }.getOrNull() ?: return t
        val scheme = u.scheme?.lowercase() ?: return t
        val host = u.host?.lowercase() ?: return t
        if (u.rawUserInfo != null || u.rawQuery != null || u.rawFragment != null) return t
        val default = (scheme == "https" && u.port == 443) || (scheme == "http" && u.port == 80)
        val port = if (u.port > 0 && !default) ":${u.port}" else ""
        return "$scheme://$host$port${u.rawPath.orEmpty().trimEnd('/')}"
    }

    fun same(a: String, b: String): Boolean = a.isNotBlank() && normal(a) == normal(b)
}
