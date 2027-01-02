package com.gatecontrol.android.vault

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

/** The same values as in the other apps: one change, one id, on every device. */
class VaultKeptIdTest {
    private val vectors = JsonParser.parseString(javaClass.classLoader!!.getResource("vault-kept-id-vectors.json")!!.readText()).asJsonObject
    private val key = Base64.getUrlDecoder().decode(vectors.get("userKey").asString)

    @Test
    fun `the id of a kept change is the one the other apps give it`() {
        val all = vectors.getAsJsonArray("kept")
        assertEquals(5, all.size())
        all.map { it.asJsonObject }.forEach { v ->
            val data = EntryData.fromJson(v.get("entry").toString())!!
            assertEquals(v.get("json").asString, VaultKeptId.json(data))
            assertEquals(v.get("keptId").asString, VaultKeptId.kept(key, v.get("id").asString, v.get("baseRev").asInt, data))
        }
    }

    @Test
    fun `the next id is the one the other apps give`() {
        val v = vectors.getAsJsonArray("next").single().asJsonObject
        assertEquals(v.get("nextId").asString, VaultKeptId.next(key, v.get("id").asString))
    }

    /** A second example, made and checked apart from the first. */
    @Test
    fun `an entry as it comes out of the vault gives the shared ids`() {
        val x = JsonParser.parseString(javaClass.classLoader!!.getResource("vault-kept-id-example.json")!!.readText()).asJsonObject
        val data = EntryData.fromJson(x.get("entryAsDecrypted").toString())!!
        val userKey = ByteArray(32) { it.toByte() }
        assertEquals(x.get("entryJson").asString, VaultKeptId.json(data))
        val kept = VaultKeptId.kept(userKey, "AAECAwQFBgcICQoLDA0ODw", 3, data)
        assertEquals(x.getAsJsonObject("kept").get("id").asString, kept)
        assertEquals(x.getAsJsonObject("next").get("id").asString, VaultKeptId.next(userKey, kept))
    }

    @Test
    fun `copies made in two languages are the same, an entry and its copy are not`() {
        val de = EntryData("note", "Bank (Konflikt)")
        val en = EntryData("note", "Bank (conflict)")
        assertTrue(VaultKeptId.same(de, en, copies = true))
        assertFalse(VaultKeptId.same(de, en, copies = false))
        assertFalse(VaultKeptId.same(de, en.copy(notes = "x"), copies = true))
    }
}
