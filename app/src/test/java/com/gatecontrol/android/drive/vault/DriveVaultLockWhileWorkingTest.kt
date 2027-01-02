package com.gatecontrol.android.drive.vault

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.gatecontrol.android.familie.emergency.AesGcmCipher
import com.gatecontrol.android.drive.DResult
import com.gatecontrol.android.drive.DVault
import com.gatecontrol.android.drive.DVaultCreated
import com.gatecontrol.android.drive.DVaultDevice
import com.gatecontrol.android.drive.DVaultKeys
import com.gatecontrol.android.drive.DVaultRecovery
import com.gatecontrol.android.drive.DVaultWrap
import com.gatecontrol.android.drive.DriveApi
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

/** A vault folder locks (the app goes to the background) while something is being worked on with its keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DriveVaultLockWhileWorkingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val api = mockk<DriveApi>(relaxed = true)
    private val cipher = AesGcmCipher { SecretKeySpec(ByteArray(32) { 9 }, "AES") }
    private val deviceKey = DriveVaultDeviceKey(File(context.filesDir, "device.key"), cipher, cipher)
    private val session = DriveVaultSession(
        context, api, deviceKey, mockk(relaxed = true), mockk(relaxed = true),
        DriveVaultLocalStore(File(context.filesDir, "data"), File(context.filesDir, "keys")),
    )

    /** The picked file's name and size. */
    class Picked : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("bild.jpg", 6L)) }
        override fun getType(uri: Uri) = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
    }

    private fun vault(id: String, pub: String?) = DVault(id, 5, null, null, null, 1, pub, false, emptyList(), 0)
    private fun device(pub: ByteArray, state: String) = DVaultDevice(DriveVaultCrypto.deviceId(pub), 7, null, null, DriveVaultCrypto.b64u(pub), state, null)

    /** A new vault made here → its id and key. */
    private suspend fun made(): Pair<String, ByteArray> {
        coEvery { api.createVault(any()) } answers { firstArg<JsonObject>().let { DResult.Ok(DVaultCreated(vault(it.get("id").asString, it.get("recoveryPub").asString), null)) } }
        val id = (session.create(1, "Tresor") as DResult.Ok).value.vault.id
        return id to session.vaultKey(id, 1)!!.copyOf()
    }

    @Test
    fun `a file is uploaded while it locks - its name has the vault's key, or nothing was sent`() = runBlocking {
        val (id, tk) = made()
        val names = CopyOnWriteArrayList<String>()
        coEvery { api.upload(any<File>(), any(), any()) } answers { session.lock(); DResult.Ok("m1") }
        coEvery { api.commitVault(any(), any(), any(), any(), any(), any()) } answers { names += thirdArg<String>(); DResult.Failed("x", 500) }
        val uri = Uri.parse("content://picked/1")
        ShadowContentResolver.registerProviderInternal("picked", Picked())
        shadowOf(context.contentResolver).registerInputStream(uri, "Inhalt".byteInputStream())
        session.upload(id, 5, uri, name = "Urlaub.jpg")
        assertEquals("what was begun is carried through", 1, names.size)
        assertEquals("Urlaub.jpg", DriveVaultCrypto.decryptName({ tk }, id, names.single()))
        assertNull("locked stays locked", session.vaultKey(id, 1))
    }

    @Test
    fun `opened with the recovery key while it locks - this device gets the vault's key, or nothing was sent`() = runBlocking {
        val id = DriveVaultCrypto.newVaultId()
        val tk = DriveVaultCrypto.newVaultKey()
        val recovery = DriveVaultCrypto.randomBytes(32)
        val pair = DriveVaultCrypto.recoveryKeyPair(recovery)
        val pub = DriveVaultCrypto.b64u(pair.publicKey)
        coEvery { api.vaultRecovery(id) } returns DResult.Ok(DVaultRecovery(pub, 1, listOf(DVaultWrap(1, DriveVaultCrypto.wrapKey(tk, pair.publicKey, id, 1)))))
        coEvery { api.vaultAsk(id, any()) } answers { session.lock(); DResult.Ok(device(deviceKey.publicKey(), "pending")) }
        val sent = CopyOnWriteArrayList<DVaultWrap>()
        coEvery { api.vaultApprove(id, any(), any(), any()) } answers { sent += thirdArg<List<DVaultWrap>>(); DResult.Ok(device(deviceKey.publicKey(), "approved")) }
        session.recover(vault(id, pub), DriveVaultCrypto.formatRecoveryKey(recovery))
        for (w in sent) assertArrayEquals(tk, DriveVaultCrypto.unwrapKey(w.wrap, deviceKey.keyPair(), id, 1))
    }

    @Test
    fun `what somebody works with is not overwritten by locking`() = runBlocking {
        val (id, tk) = made()
        val held = session.vaultKey(id, 1)!!
        session.lock()
        assertArrayEquals(tk, held)
        assertNull(session.vaultKey(id, 1))
    }

    /** A vault of another device, this one approved → how often its keys were fetched. */
    private fun approved(during: () -> Unit = {}): Pair<DVault, java.util.concurrent.atomic.AtomicInteger> {
        val id = DriveVaultCrypto.newVaultId()
        val wrap = DVaultWrap(1, DriveVaultCrypto.wrapKey(DriveVaultCrypto.newVaultKey(), deviceKey.publicKey(), id, 1))
        val fetched = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.vaultKeys(id, any()) } answers { fetched.incrementAndGet(); during(); DResult.Ok(DVaultKeys(secondArg(), "approved", 1, listOf(wrap))) }
        coEvery { api.vault(id) } returns DResult.Ok(vault(id, null))
        return vault(id, null) to fetched
    }

    @Test
    fun `once locked only the person opens it again - nothing else fetches the keys`() = runBlocking {
        val (v, fetched) = approved()
        assertEquals(DResult.Ok(DriveVaultSession.Access.Open), session.open(v))
        session.lock()
        assertEquals(DResult.Failed("locked", 0), session.open(v))
        assertEquals(DResult.Failed("locked", 0), session.reload(v.id))
        // a name of an older key, a file, a new folder: as a refresh or an event would
        session.createFolder(v.id, 5, "x")
        session.approve(v.id, device(DriveVaultCrypto.newKeyPair().publicKey, "pending"))
        session.rotate(v.id)
        session.newRecovery(v.id)
        assertEquals(1, fetched.get())
        assertTrue(!session.unlocked(v.id))
        session.allow(v.id)
        assertEquals(DResult.Ok(DriveVaultSession.Access.Open), session.open(v))
        assertEquals(2, fetched.get())
    }

    @Test
    fun `it locks while it is opened with the recovery key - it stays locked and says so, wherever it happens`() = runBlocking {
        for (at in listOf("recovery", "ask", "approve", "never")) {
            val id = DriveVaultCrypto.newVaultId()
            val recovery = DriveVaultCrypto.randomBytes(32)
            val pair = DriveVaultCrypto.recoveryKeyPair(recovery)
            val pub = DriveVaultCrypto.b64u(pair.publicKey)
            fun here(step: String) { if (step == at) session.lock() }
            coEvery { api.vaultRecovery(id) } answers { here("recovery"); DResult.Ok(DVaultRecovery(pub, 1, listOf(DVaultWrap(1, DriveVaultCrypto.wrapKey(DriveVaultCrypto.newVaultKey(), pair.publicKey, id, 1))))) }
            coEvery { api.vaultAsk(id, any()) } answers { here("ask"); DResult.Ok(device(deviceKey.publicKey(), "pending")) }
            coEvery { api.vaultApprove(id, any(), any(), any()) } answers { here("approve"); DResult.Ok(device(deviceKey.publicKey(), "approved")) }
            coEvery { api.vaultKeys(id, any()) } returns DResult.Offline
            val r = session.recover(vault(id, pub), DriveVaultCrypto.formatRecoveryKey(recovery))
            assertEquals(at, if (at == "never") DResult.Ok(DriveVaultSession.Access.Open) else DResult.Failed("locked", 0), r)
            assertEquals(at, at == "never", session.unlocked(id))
            assertEquals(at, at != "never", session.isShut(id))
        }
    }

    @Test
    fun `it locks between the person's yes and the opening - it stays locked`() = runBlocking {
        val (v, fetched) = approved()
        session.allow(v.id)
        session.lock()
        assertEquals(DResult.Failed("locked", 0), session.open(v))
        assertEquals(0, fetched.get())
        session.allow(v.id)
        assertEquals(DResult.Ok(DriveVaultSession.Access.Open), session.open(v))
    }

    @Test
    fun `it locks while it is being opened - it stays locked`() = runBlocking {
        val (v, _) = approved { session.lock() }
        assertEquals(DResult.Failed("locked", 0), session.open(v))
        assertTrue(!session.unlocked(v.id))
        assertEquals(DResult.Failed("locked", 0), session.open(v))
    }

    @Test
    fun `an empty key is never used`() {
        val zero = ByteArray(32)
        val pair = DriveVaultCrypto.newKeyPair()
        fun refused(what: String, block: () -> Unit) = assertTrue(what, runCatching(block).exceptionOrNull() is DriveVaultCrypto.DriveVaultException)
        refused("for a device") { DriveVaultCrypto.wrapKey(zero, pair.publicKey, "v", 1) }
        refused("a folder kept here") { DriveVaultCrypto.sealLocalKey(zero, pair.publicKey, "x") }
        refused("a name") { DriveVaultCrypto.encryptName(zero, "v", 1, "x") }
        refused("a content") { DriveVaultCrypto.encryptContent(zero, "v", 1, "x".byteInputStream(), 1, java.io.ByteArrayOutputStream()) }
    }
}
