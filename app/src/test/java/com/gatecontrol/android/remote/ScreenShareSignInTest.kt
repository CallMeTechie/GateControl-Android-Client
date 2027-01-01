package com.gatecontrol.android.remote

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** „Bildschirm freigeben“ ends with the sign-in it was switched on under. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenShareSignInTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val api = mockk<RemoteApi>(relaxed = true) {
        coEvery { register(any(), any()) } returns RemoteResult.Ok(mockk(relaxed = true))
    }

    private fun on() = runBlocking {
        ScreenShareRepository(context, api, mockk(relaxed = true)).also { r ->
            r.setEnabled(true)
            withTimeout(5_000) { while (!r.state.value.enabled || r.state.value.busy) delay(20) }
            assertTrue(ScreenShareRepository.isOn(context))
        }
    }

    private fun assertOff(r: ScreenShareRepository) {
        assertFalse(r.state.value.enabled)
        assertNull(r.state.value.code)
        assertNull(r.state.value.live)
        assertFalse(ScreenShareRepository.isOn(context))
        // not told to the server of the next sign-in
        coVerify(exactly = 0) { api.unregister() }
    }

    @Test
    fun `it ends when somebody else signs in`() = runBlocking {
        val r = on()
        r.changed()
        assertOff(r)
    }

    @Test
    fun `it ends when the server signs the app out`() = runBlocking {
        val r = on()
        r.signedOut()
        assertOff(r)
    }
}
