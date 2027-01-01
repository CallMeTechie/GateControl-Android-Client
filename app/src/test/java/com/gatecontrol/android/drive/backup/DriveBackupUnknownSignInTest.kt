package com.gatecontrol.android.drive.backup

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DrivePlacesPrefs
import com.gatecontrol.android.drive.PlacesSettings
import com.gatecontrol.android.drive.work.DriveWorkPhotos
import com.gatecontrol.android.drive.work.WorkSettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A sign-in that cannot be read for a moment does not switch the photo backup off, nor lose where it stands. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveBackupUnknownSignInTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val secure = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { stored[firstArg<String>()] as? String ?: secondArg() }
        every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
    }
    private val last = object : LastOwner { override var owner: String? = null }
    private var setup = SetupRepository(secure, last).apply { save(SERVER, "gc_one", 1) }
    private val live = mockk<DriveLive>(relaxed = true) { every { locked } returns MutableStateFlow(false) }
    private val work = mockk<DriveWorkPhotos>(relaxed = true) { every { settings } returns MutableStateFlow(WorkSettings()) }
    private val places = mockk<DrivePlacesPrefs>(relaxed = true) { every { settings } returns MutableStateFlow(PlacesSettings()) }

    private fun start(): DriveBackup {
        setup = SetupRepository(secure, last)
        return DriveBackup(
            context, mockk(relaxed = true), setup, mockk(relaxed = true), live, mockk(relaxed = true), mockk(relaxed = true), work,
            mockk(relaxed = true), mockk(relaxed = true), places,
        )
    }

    private fun check(known: Boolean) = runBlocking {
        val first = start()
        first.enable(DriveBackupMark(77, 5))
        first.update { it.copy(wifiOnly = false) }
        if (!known) last.owner = null
        stored.remove("server_url")
        val meanwhile = start()
        assertTrue(meanwhile.config.value.enabled)
        assertEquals(DriveBackupMark(77, 5), meanwhile.mark())
        meanwhile.update { it.copy(chargingOnly = true) }
        setup.restoreServerUrl(SERVER)
        val after = start()
        after.dropFormer(setup.signIn().owner)
        assertTrue(after.config.value.enabled && after.config.value.chargingOnly && !after.config.value.wifiOnly)
        assertEquals(DriveBackupMark(77, 5), after.mark())
        // somebody else starts without all that
        setup.save("https://two.example", "gc_two", 1)
        assertFalse(start().config.value.enabled)
    }

    @Test
    fun `the address is lost - the backup stays on with its settings and its mark`() = check(known = true)

    @Test
    fun `not even the last sign-in is known - the same`() = check(known = false)

    private companion object {
        const val SERVER = "https://one.example"
    }
}
