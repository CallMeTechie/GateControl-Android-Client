package com.gatecontrol.android.common

import java.net.URI
import java.net.URLDecoder

/**
 * The QR code of the dialog „Wer bist du?“ on a household TV (server ≥ 1.330.0,
 * `POST /api/v1/client/household/signin/start`): `gatecontrol://tv-signin?url=https://gate.example.com&id=<sign-in id>`.
 * Only the server and the sign-in id — never the display code or the TV's poll secret. The person's phone approves with
 * its own device token (`POST /api/v1/client/household/signin/approve`), then the TV is signed in as that person.
 *
 * Pure parsing (java.net only) so it is unit-testable without Android.
 */
data class TvSigninLink(val serverUrl: String, val signinId: String) {

    companion object {
        /** The server's sign-in ids: 16 random bytes, base64url without padding. */
        private val ID_RE = Regex("^[A-Za-z0-9_-]{22}$")

        /** Parses a scanned/opened link; null if it is not a valid TV sign-in link. */
        fun parse(raw: String?): TvSigninLink? {
            if (raw.isNullOrBlank() || raw.length > 2048) return null
            val uri = try {
                URI(raw.trim())
            } catch (_: Exception) {
                return null
            }
            if (!uri.scheme.equals("gatecontrol", ignoreCase = true)) return null
            if (!uri.host.equals("tv-signin", ignoreCase = true)) return null
            val params = try {
                (uri.rawQuery ?: return null).split("&").mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null else URLDecoder.decode(part.substring(0, idx), "UTF-8") to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                }.toMap()
            } catch (_: IllegalArgumentException) {
                return null
            }
            val url = EnrollmentLink.normalizeServerUrl(params["url"]) ?: return null
            val id = params["id"]?.takeIf { ID_RE.matches(it) } ?: return null
            return TvSigninLink(url, id)
        }

        /** The link for a sign-in (what the server puts into `link`; the TV builds it itself if the field is missing). */
        fun build(serverUrl: String, signinId: String): String =
            "gatecontrol://tv-signin?url=" + java.net.URLEncoder.encode(serverUrl, "UTF-8") + "&id=" + signinId
    }
}
