package com.gatecontrol.android.remote

import com.gatecontrol.android.data.SetupRepository
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Whose a ticket is: server and token of the app, and what a passing fault of Android's key store does not change. */
class RemoteAccessTest {
    private var url = "https://eins.beispiel/"
    private var token = "eins"
    private var stored = true
    private val setup = mockk<SetupRepository> {
        every { getServerUrl() } answers { url }
        every { getApiToken() } answers { token }
        every { isConfigured() } answers { url.isNotEmpty() && token.isNotEmpty() }
        every { hasStoredServerUrl() } answers { stored }
        every { hasStoredApiToken() } answers { stored }
    }
    private val api = RemoteApi(setup, mockk())

    @Test
    fun `another token, another server and signed out are another access`() {
        val a = api.access()!!
        assertTrue(api.still(a))
        assertFalse(a.toString().contains("eins"))
        token = "zwei"
        assertFalse(api.still(a))
        token = "eins"
        url = "https://zwei.beispiel/"
        assertFalse(api.still(a))
        url = ""
        token = ""
        stored = false
        assertNull(api.access())
        assertFalse(api.still(a))
    }

    @Test
    fun `a token that cannot be read for a moment has not changed`() {
        val a = api.access()!!
        token = ""
        assertTrue(api.still(a))
        token = "eins"
        assertEquals(a, api.access())
    }
}
