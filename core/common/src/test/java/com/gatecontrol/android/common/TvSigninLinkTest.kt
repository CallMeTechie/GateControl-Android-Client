package com.gatecontrol.android.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TvSigninLinkTest {

    private val id = "AbCdEfGhIjKlMnOpQrSt_-"

    @Test
    fun `parses the QR code of the sign-in dialog`() {
        assertEquals(
            TvSigninLink("https://gate.example.com", id),
            TvSigninLink.parse("gatecontrol://tv-signin?url=https%3A%2F%2Fgate.example.com&id=$id"),
        )
    }

    @Test
    fun `round trip of build and parse`() {
        assertEquals(TvSigninLink("https://gate.example.com:8443", id), TvSigninLink.parse(TvSigninLink.build("https://gate.example.com:8443", id)))
    }

    @Test
    fun `refuses other links, a pairing link and broken ids`() {
        assertNull(TvSigninLink.parse(null))
        assertNull(TvSigninLink.parse("gatecontrol://tv-pair?url=https%3A%2F%2Fgate.example.com&id=$id"))
        assertNull(TvSigninLink.parse("https://tv-signin?url=https%3A%2F%2Fgate.example.com&id=$id"))
        assertNull(TvSigninLink.parse("gatecontrol://tv-signin?url=https%3A%2F%2Fgate.example.com&id=short"))
        assertNull(TvSigninLink.parse("gatecontrol://tv-signin?id=$id"))
        assertNull(TvSigninLink.parse("gatecontrol://tv-signin?url=%ZZ&id=$id"))
        // and the other way round: a sign-in link is no pairing link
        assertNull(TvPairLink.parse("gatecontrol://tv-signin?url=https%3A%2F%2Fgate.example.com&id=$id"))
    }
}
