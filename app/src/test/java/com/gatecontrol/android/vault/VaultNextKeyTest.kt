package com.gatecontrol.android.vault

import com.gatecontrol.android.drive.vault.DriveVaultCrypto
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A new key that says which one it follows (the values every app checks), and what the app remembers of the keys. */
class VaultNextKeyTest {
    private val values = JsonParser.parseString(javaClass.getResource("/vault-next-key-vectors.json")!!.readText()).asJsonObject
    private fun JsonObject.key(name: String) = VaultCrypto.unb64(get(name).asString)
    private fun JsonObject.text(name: String) = get(name).asString

    @Test
    fun `vault - the seal of every app`() {
        for (x in values.getAsJsonArray("vault").map { it.asJsonObject }) {
            val (id, rev) = x.text("vaultId") to x.get("rev").asInt
            val sealed = x.text("sealed")
            assertEquals(sealed, VaultCrypto.sealNext(x.key("next"), x.key("publicKey"), x.key("before"), id, rev))
            assertArrayEquals(x.key("next"), VaultCrypto.openSealed(sealed, x.key("publicKey"), x.key("secretKey")))
            assertTrue(VaultCrypto.follows(sealed, x.key("next"), x.key("publicKey"), x.key("before"), id, rev))
            assertFalse(VaultCrypto.follows(sealed, x.key("next"), x.key("publicKey"), x.key("next"), id, rev))
            assertFalse(VaultCrypto.follows(sealed, x.key("next"), x.key("publicKey"), x.key("before"), id, rev + 1))
            assertFalse(VaultCrypto.follows(VaultCrypto.sealKey(x.key("next"), x.key("publicKey")), x.key("next"), x.key("publicKey"), x.key("before"), id, rev))
        }
    }

    @Test
    fun `drive and notes - the wrap of every app`() {
        for ((name, prefix) in listOf("drive" to DriveVaultCrypto.PREFIX_DRIVE, "notes" to DriveVaultCrypto.PREFIX_NOTES)) for (x in values.getAsJsonArray(name).map { it.asJsonObject }) {
            val (id, version) = x.text("vaultId") to x.get("keyVersion").asInt
            val wrap = x.text("wrap")
            val pair = DriveVaultCrypto.KeyPair(x.key("publicKey"), x.key("privateKey"))
            assertEquals(wrap, DriveVaultCrypto.wrapNext(x.key("next"), pair.publicKey, x.key("before"), id, version, prefix))
            assertArrayEquals(x.key("next"), DriveVaultCrypto.unwrapKey(wrap, pair, id, version, prefix))
            assertTrue(DriveVaultCrypto.follows(wrap, x.key("next"), pair.publicKey, x.key("before"), id, version, prefix))
            assertFalse(DriveVaultCrypto.follows(wrap, x.key("next"), pair.publicKey, x.key("next"), id, version, prefix))
        }
    }

    private val id = VaultCrypto.newId()
    private val userKey = VaultCrypto.newVaultKey()
    private val keys = List(4) { VaultCrypto.newVaultKey() }

    @Test
    fun `remembered - written with the newest one, everything survives the file, only this account opens it`() {
        val t = VaultTrust()
        t.personal = id
        t.me = 7
        assertTrue(t.add(id, 1, keys[0]))
        assertFalse(t.add(id, 1, keys[0]))
        assertTrue(t.add(id, 2, keys[1], VaultTrust.READ))
        assertArrayEquals(keys[0], t.latest(id)!!.key)
        t.add(id, 2, keys[2])
        t.setPerson(id, 9, VaultCrypto.b64(keys[3]))
        t.deny(id, keys[1])
        val text = t.seal(userKey)
        assertNull(VaultTrust.open(text, keys[0]))
        assertNull(VaultTrust.open(text.dropLast(4), userKey))
        val back = VaultTrust.open(text, userKey)!!
        assertEquals(listOf<Any?>(id, 7, VaultCrypto.b64(keys[3])), listOf(back.personal, back.me, back.personOf(id, 9)))
        assertArrayEquals(keys[2], back.latest(id)!!.key)
        assertEquals(listOf(true, false, true), listOf(back.usable(id, 1, keys[0]), back.usable(id, 2, keys[1]), back.usable(id, 2, keys[2])))
        assertTrue(back.isDenied(id, keys[1]))
        // a generation is part of it: the same key as another one is not known
        assertFalse(back.usable(id, 2, keys[0]))
    }

    @Test
    fun `confirmed by a person - what was written with before may still be encrypted anew from, what was never known may not`() {
        val t = VaultTrust()
        t.add(id, 1, keys[0])
        t.add(id, 2, keys[1])
        t.add(id, 2, keys[3], VaultTrust.READ)
        t.deny(id, keys[2])
        t.confirm(id, 3, keys[2])
        assertFalse(t.isDenied(id, keys[2]))
        assertEquals(listOf(false, false, true), listOf(t.usable(id, 1, keys[0]), t.usable(id, 2, keys[1]), t.usable(id, 3, keys[2])))
        assertEquals(listOf(true, true, true, false), listOf(t.source(id, 1, keys[0]), t.source(id, 2, keys[1]), t.source(id, 3, keys[2]), t.source(id, 2, keys[3])))
        assertTrue(VaultTrust.open(t.seal(userKey), userKey)!!.confirmed(id, 3, keys[2]))
        t.remove(id, 3, keys[2])
        assertNull(t.latest(id))
    }

    @Test
    fun `tried again - only the last one is kept, but never less than what the server names`() {
        val t = VaultTrust()
        t.add(id, 1, keys[0])
        t.tryKey(id, 2, keys[1])
        t.tryKey(id, 2, keys[2])
        assertEquals(listOf(true, false, true), listOf(t.usable(id, 1, keys[0]), t.usable(id, 2, keys[1]), t.usable(id, 2, keys[2])))
        t.name(id, listOf(keys[0], keys[2]))
        t.tryKey(id, 2, keys[3])
        assertTrue(t.usable(id, 2, keys[2]))
    }
}
