package com.gatecontrol.android.ui.settings

import com.gatecontrol.android.common.TvSigninLink
import com.gatecontrol.android.network.TvSessionItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** „Am TV anmelden“ on the phone: the server's answers, the server check of the TV's QR code, the list of sign-ins. */
class TvSigninRulesTest {

    @Test
    fun `error codes of signin approve`() {
        assertEquals(TvSigninError.INVALID_CODE, TvSigninRules.errorOf(400, "invalid_code"))
        assertEquals(TvSigninError.LOCKED, TvSigninRules.errorOf(429, "locked"))
        assertEquals(TvSigninError.CHILD_NOT_ALLOWED, TvSigninRules.errorOf(403, "child_not_allowed"))
        assertEquals(TvSigninError.NOT_ALLOWED, TvSigninRules.errorOf(403, "not_allowed"))
        assertEquals(TvSigninError.NOT_ALLOWED, TvSigninRules.errorOf(403, "personal_only"))
        assertEquals(TvSigninError.RATE_LIMITED, TvSigninRules.errorOf(429, null))
        assertEquals(TvSigninError.NOT_SUPPORTED, TvSigninRules.errorOf(404, null))
        assertEquals(TvSigninError.NETWORK, TvSigninRules.errorOf(502, null))
    }

    @Test
    fun `the QR code must name this phone's server`() {
        val link = TvSigninLink("https://gate.example.com", "AbCdEfGhIjKlMnOpQrSt_-")
        assertTrue(TvSigninRules.sameServer(link, "https://gate.example.com/"))
        assertTrue(TvSigninRules.sameServer(link, "https://GATE.example.com:443"))
        assertFalse(TvSigninRules.sameServer(link, "https://other.example.com"))
    }

    @Test
    fun `the sign-ins newest first, nothing broken`() {
        val list = TvSigninRules.running(listOf(TvSessionItem(1, "Küche", "pin", 10L), TvSessionItem(0, "x"), TvSessionItem(2, "Wohnzimmer", "phone", 20L)))
        assertEquals(listOf(2L, 1L), list.map { it.id })
    }
}
