package com.gatecontrol.android.drive

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Drive 1.35 (`vaultDelete`): the summary, the refusal `local_only`, the answer and the body of "Tresor löschen". */
class DriveJsonVaultDeleteTest {

    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject

    private val vault = "Vt9bJm0n2QwErTyUiOpAsD"
    private val dev = "a7K-bh8_xeRZDI08-8JcCw"
    private val cipher = "A".repeat(88)
    private val blocking = """{"nodeId":12,"parentId":3,"nameCipher":"$cipher","keyVersion":1,"deviceId":"$dev","deviceName":"Pixel 8","platform":"android","deviceState":"approved","state":"local","since":"2026-12-01T10:00:00.000Z"}"""

    @Test
    fun `the feature`() {
        val me = DriveJson.me(json("""{"me":{"id":1},"features":["vault","vaultDelete"]}"""))!!
        assertTrue(me.has(DMe.FEATURE_VAULT_DELETE))
    }

    @Test
    fun `the summary`() {
        val s = DriveJson.vaultSummary(json("""{"summary":{"vaultId":"$vault","nodeId":3,"areaId":"family:1","scope":"family","files":37,"folders":4,"bytes":96468992,
            "versions":{"count":2,"bytes":10},"trash":{"files":1,"bytes":5},"people":4,"devices":6,"keyless":false,"canDelete":true,
            "ways":["device","recovery","other"],"local":[$blocking]}}"""))!!
        assertEquals(vault, s.vaultId)
        assertEquals(3L, s.nodeId)
        assertEquals("family", s.scope)
        assertEquals(37, s.files)
        assertEquals(96468992L, s.bytes)
        assertEquals(4, s.people)
        assertFalse(s.keyless)
        assertTrue(s.canDelete)
        assertEquals(setOf("device", "recovery"), s.ways)
        val b = s.local.single()
        assertEquals(12L, b.nodeId)
        assertEquals(3L, b.parentId)
        assertEquals(cipher, b.nameCipher)
        assertEquals(dev, b.deviceId)
        assertEquals("Pixel 8", b.deviceName)
        assertEquals("local", b.state)
    }

    @Test
    fun `Drive 1_37 - the feature vaultPurge, the way member, a time travel for good`() {
        val me = DriveJson.me(json("""{"me":{"id":1},"features":["vault","vaultDelete","vaultPurge"]}"""))!!
        assertTrue(me.has(DMe.FEATURE_VAULT_PURGE))
        val s = DriveJson.vaultSummary(json("""{"summary":{"vaultId":"$vault","nodeId":3,"ways":["device","member","manage"]}}"""))!!
        assertEquals(setOf("device", "member", "manage"), s.ways)
        val d = DriveJson.vaultDeleted(json("""{"deleted":true,"vaultId":"$vault","nodeId":3,"files":1,"folders":0,"bytes":5,"via":"member"}"""))!!
        assertEquals("member", d.via)
        assertTrue(DriveJson.timeTravelPreview(json("""{"restore":0,"revert":0,"trash":2,"move":0,"forGood":true}"""))!!.forGood)
        assertFalse(DriveJson.timeTravelPreview(json("""{"restore":0,"revert":0,"trash":2,"move":0}"""))!!.forGood)
    }

    @Test
    fun `a summary without the ids is none, missing numbers are 0`() {
        assertNull(DriveJson.vaultSummary(json("""{"summary":{"nodeId":3}}""")))
        assertNull(DriveJson.vaultSummary(json("""{}""")))
        val s = DriveJson.vaultSummary(json("""{"summary":{"vaultId":"$vault","nodeId":3,"keyless":true,"ways":["manage"]}}"""))!!
        assertEquals(0, s.files)
        assertTrue(s.keyless)
        assertEquals(setOf("manage"), s.ways)
        assertTrue(s.local.isEmpty())
    }

    @Test
    fun `409 local_only names the folders, another refusal does not`() {
        val f = DriveJson.vaultDeleteBlocked(json("""{"ok":false,"code":"local_only","reason":"vault_delete","nodeId":12,"folders":[$blocking,{"broken":1}]}"""))!!
        assertEquals(listOf(12L), f.map { it.nodeId })
        assertNull(DriveJson.vaultDeleteBlocked(json("""{"ok":false,"code":"forbidden","reason":"proof"}""")))
        assertNull(DriveJson.vaultDeleteBlocked(null))
    }

    @Test
    fun `the answer says it went`() {
        val d = DriveJson.vaultDeleted(json("""{"ok":true,"deleted":true,"vaultId":"$vault","nodeId":3,"files":214,"folders":9,"bytes":1800,"via":"device"}"""))!!
        assertEquals(vault, d.vaultId)
        assertEquals(214, d.files)
        assertEquals("device", d.via)
        assertNull(DriveJson.vaultDeleted(json("""{"ok":true,"vaultId":"$vault"}""")))
    }

    @Test
    fun `the body - DELETE in every language and one way`() {
        val device = DriveJson.vaultDeleteBody(deviceId = dev, proof = "p".repeat(43))
        assertEquals("DELETE", device.get("confirm").asString)
        assertEquals(dev, device.get("deviceId").asString)
        assertEquals("p".repeat(43), device.get("proof").asString)
        assertFalse(device.has("recoveryAuth"))
        val rec = DriveJson.vaultDeleteBody(recoveryAuth = "r".repeat(43))
        assertEquals("r".repeat(43), rec.get("recoveryAuth").asString)
        assertFalse(rec.has("deviceId"))
        val manage = DriveJson.vaultDeleteBody()
        assertEquals(setOf("confirm"), manage.keySet())
    }

    @Test
    fun `the challenge`() {
        val c = "Q".repeat(110)
        assertEquals(c, DriveJson.vaultChallenge(json("""{"challenge":"$c","expiresAt":"x"}""")))
        assertNull(DriveJson.vaultChallenge(json("""{"challenge":"short"}""")))
    }

    @Test
    fun `the live event deleted`() {
        val e = DriveJson.vaultEvent(JsonParser.parseString("""{"vault":"$vault","event":"deleted","node":3}"""))!!
        assertEquals("deleted", e.event)
        assertEquals(vault, e.vault)
    }
}
