package com.gatecontrol.android.drive.vault

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.DriveApi
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import com.gatecontrol.android.vault.VaultCheck
import com.google.gson.JsonObject
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec

/** A vault folder's keys this phone knows: names, files and keys go out only with these; before a change devices are compared. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveVaultKnownKeysTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val api = mockk<DriveApi>(relaxed = true)
    private val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { 9 }, "AES") }
    private val deviceKey = DriveVaultDeviceKey(File(context.filesDir, "device.key"), cipher, cipher)
    private val me = deviceKey.publicKey()
    private var time = 0L

    /** The app as it starts. */
    private fun start() = DriveVaultSession(
        context, api, deviceKey, mockk(relaxed = true), mockk(relaxed = true),
        DriveVaultLocalStore(File(context.filesDir, "data"), File(context.filesDir, "keys")),
    ).also {
        it.known = KnownVaultKeys(File(context.filesDir, "known.bin"), DriveVaultCrypto.PREFIX_DRIVE, cipher::encrypt, cipher::decrypt)
        it.clock = { time }
    }

    // ── the server ──
    private val id = DriveVaultCrypto.newVaultId()
    private val other = DriveVaultCrypto.newKeyPair()
    private val recoveryKey = DriveVaultCrypto.randomBytes(32)
    private val recovery = DriveVaultCrypto.recoveryKeyPair(recoveryKey)
    private val tks = sortedMapOf(1 to DriveVaultCrypto.newVaultKey())
    private val wraps = sortedMapOf<Int, String>()
    private val named = CopyOnWriteArrayList<Pair<String, Int>>()
    private var rotated: JsonObject? = null

    private fun vault() = DVault(id, 5, null, null, null, tks.lastKey(), DriveVaultCrypto.b64u(recovery.publicKey), false, emptyList(), 0)
    private fun device(pub: ByteArray) = DVaultDevice(DriveVaultCrypto.deviceId(pub), 7, "Tablet", null, DriveVaultCrypto.b64u(pub), "approved", null)

    /** The vault gets a new key, handed on by a holder of the one before, or from nobody this phone can tell. */
    private fun newKey(linked: Boolean, version: Int = tks.lastKey() + 1) {
        val before = tks[version - 1]
        tks[version] = DriveVaultCrypto.newVaultKey()
        wraps[version] = if (linked) DriveVaultCrypto.wrapNext(tks.getValue(version), me, before!!, id, version) else DriveVaultCrypto.wrapKey(tks.getValue(version), me, id, version)
    }

    init {
        wraps[1] = DriveVaultCrypto.wrapKey(tks.getValue(1), me, id, 1)
        coEvery { api.vault(id) } answers { DResult.Ok(vault()) }
        coEvery { api.vaultKeys(id, any()) } answers { DResult.Ok(DVaultKeys(secondArg(), "approved", tks.lastKey(), wraps.map { DVaultWrap(it.key, it.value) })) }
        coEvery { api.createVaultFolder(any(), any(), any()) } answers { named += secondArg<String>() to thirdArg<Int>(); DResult.Failed("x", 500) }
        coEvery { api.vaultDevices(id) } answers { DResult.Ok(listOf(device(me), device(other.publicKey))) }
        coEvery { api.vaultRotate(id, any()) } answers { rotated = secondArg(); DResult.Ok(vault().copy(keyVersion = tks.lastKey() + 1)) }
    }

    private suspend fun DriveVaultSession.opened() = apply { assertEquals(DResult.Ok(DriveVaultSession.Access.Open), open(vault())) }
    private suspend fun DriveVaultSession.later() = apply { time += 31_000; createFolder(id, 5, "x") }
    private fun code(r: DResult<*>) = (r as DResult.Failed).code

    @Test
    fun `a key that follows is taken by itself, also one that came while the vault was open`() = runBlocking {
        val s = start().opened()
        newKey(linked = true)
        s.later()
        assertEquals(2, named.single().second)
        assertEquals("x", DriveVaultCrypto.decryptName({ tks[it] }, id, named.single().first))
        assertNull(s.keyQuestion(id))
        assertNull(start().opened().keyQuestion(id))
    }

    @Test
    fun `another key - nothing is written and no device approved before a person confirmed it`() = runBlocking {
        val s = start().opened()
        newKey(linked = false)
        time += 31_000
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.createFolder(id, 5, "x")))
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.approve(id, device(other.publicKey))))
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.rotate(id)))
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.newRecovery(id)))
        assertTrue(named.isEmpty())
        val q = s.keyQuestion(id)!!
        assertEquals(VaultCheck.KEY, q.check)
        assertTrue(!s.confirmKey(id, "x") && s.confirmKey(id, q.code))
        s.createFolder(id, 5, "x")
        assertEquals(2, named.single().second)
    }

    @Test
    fun `an earlier key is back, or another one of the same version - asked, nothing is written with it`() = runBlocking {
        for (back in listOf(true, false)) {
            File(context.filesDir, "known.bin").delete()
            val s = start().opened()
            newKey(linked = true)
            s.later()
            named.clear()
            if (back) {
                tks.remove(2)
                wraps.remove(2)
            } else {
                newKey(linked = false, version = 2)
            }
            time += 31_000
            assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.createFolder(id, 5, "x")))
            assertTrue(named.isEmpty())
            assertEquals(if (back) VaultCheck.EARLIER else VaultCheck.KEY, s.keyQuestion(id)!!.check)
            tks.keys.removeAll { it > 1 }
            wraps.keys.removeAll { it > 1 }
        }
    }

    @Test
    fun `a file is on its way while the vault gets another key of the same version - it is not made one of the vault with the old one`() = runBlocking {
        val s = start().opened()
        newKey(linked = true)
        s.later()
        val commits = CopyOnWriteArrayList<String>()
        coEvery { api.upload(any<File>(), any(), any()) } answers {
            time += 31_000
            newKey(linked = false, version = 2)
            DResult.Ok("m1")
        }
        coEvery { api.commitVault(any(), any(), any(), any(), any(), any()) } answers { commits += thirdArg<String>(); DResult.Failed("x", 500) }
        val uri = Uri.parse("content://picked/1")
        ShadowContentResolver.registerProviderInternal("picked", DriveVaultLockWhileWorkingTest.Picked())
        shadowOf(context.contentResolver).registerInputStream(uri, "Inhalt".byteInputStream())
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.upload(id, 5, uri, name = "Urlaub.jpg")))
        assertTrue(commits.isEmpty())
    }

    @Test
    fun `what was encrypted before the vault got another key of the same version never counts as current, whenever it is asked`() = runBlocking {
        val s = start().opened()
        newKey(linked = true)
        s.later()
        val k = (s.writeKey(id) as DResult.Ok).value
        assertEquals(DResult.Ok(Unit), s.stillCurrent(id, k))
        newKey(linked = false, version = 2)
        // another place of the app has the new keys already
        time += 31_000
        s.ready(id)
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.writeKey(id)))
        assertTrue(s.stillCurrent(id, k) is DResult.Failed)
        time += 31_000
        assertTrue(s.stillCurrent(id, k) is DResult.Failed)
        // confirmed: it is the vault's, the one of before is not
        assertTrue(s.confirmKey(id, s.keyQuestion(id)!!.code))
        val now = (s.writeKey(id) as DResult.Ok).value
        for (wait in listOf(0, 31_000)) {
            time += wait
            assertEquals(DriveVaultSession.CODE_KEY_CHANGED, code(s.stillCurrent(id, k)))
            assertEquals(DResult.Ok(Unit), s.stillCurrent(id, now))
        }
        s.lock()
        time += 31_000
        assertEquals(DriveVaultSession.CODE_KEY_CHANGED, code(s.stillCurrent(id, k)))
        assertEquals("what was begun is carried through", DResult.Ok(Unit), s.stillCurrent(id, now))
    }

    @Test
    fun `other keys are seen but do not come - nothing is written with the one of before, however soon it is tried again`() = runBlocking {
        val s = start().opened()
        newKey(linked = true)
        s.later()
        named.clear()
        newKey(linked = false, version = 2)
        coEvery { api.vault(id) } returns DResult.Offline
        time += 31_000
        repeat(3) { assertEquals(DResult.Offline, s.createFolder(id, 5, "x")) }
        assertTrue(named.isEmpty())
        coEvery { api.vault(id) } answers { DResult.Ok(vault()) }
        assertEquals(DriveVaultSession.CODE_KEY_CHECK, code(s.createFolder(id, 5, "x")))
    }

    @Test
    fun `a new key - only for devices whose number was compared, and it says which one it follows`() = runBlocking {
        val s = start().opened()
        assertEquals(DriveVaultSession.CODE_DEVICES_CHECK, code(s.rotate(id)))
        assertNull(rotated)
        val q = s.rotateAsked(id)!!
        assertEquals(listOf(DriveVaultCrypto.deviceId(other.publicKey)) to DriveVaultCrypto.b64u(recovery.publicKey), q.devices.map { it.deviceId } to q.recoveryPub)
        val number = DriveVaultCrypto.safetyNumber(other.publicKey)
        assertEquals(DriveVaultSession.CODE_DEVICES_CHECK, code(s.rotate(id, mapOf(q.devices.single().deviceId to "another"), freshRecovery = true)))
        assertTrue(s.rotate(id, mapOf(q.devices.single().deviceId to number), freshRecovery = true) is DResult.Ok)
        val w = rotated!!.getAsJsonArray("wraps").map { it.asJsonObject }.associate { it.get("deviceId").asString to it.get("wrap").asString }
        val mine = DriveVaultCrypto.unwrapKey(w.getValue(DriveVaultCrypto.deviceId(me)), deviceKey.keyPair(), id, 2)
        val theirs = w.getValue(DriveVaultCrypto.deviceId(other.publicKey))
        assertArrayEquals(mine, DriveVaultCrypto.unwrapKey(theirs, other, id, 2))
        assertTrue(DriveVaultCrypto.follows(theirs, mine, other.publicKey, tks.getValue(1), id, 2))
        // the next time neither the device nor the recovery key made here is asked about
        tks[2] = mine
        wraps[2] = w.getValue(DriveVaultCrypto.deviceId(me))
        s.later()
        assertNull(s.keyQuestion(id))
        rotated = null
        assertEquals(DriveVaultSession.CODE_DEVICES_CHECK, code(s.rotate(id)))
        assertEquals("only the recovery key there is", emptyList<String>() to true, s.rotateAsked(id)!!.let { it.devices.map { d -> d.deviceId } to (it.recoveryPub != null) })
        assertTrue(!s.sawRecovery(id, DriveVaultCrypto.formatRecoveryKey(DriveVaultCrypto.randomBytes(32))) && !s.sawRecovery(id, "x"))
        assertTrue(s.sawRecovery(id, DriveVaultCrypto.formatRecoveryKey(recoveryKey)))
        assertTrue(s.rotate(id) is DResult.Ok)
        assertTrue("the recovery key there is goes on fitting", rotated!!.has("recoveryWrap"))
    }
}
