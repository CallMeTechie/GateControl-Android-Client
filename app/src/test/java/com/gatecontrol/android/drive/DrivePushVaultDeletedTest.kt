package com.gatecontrol.android.drive

import com.gatecontrol.android.notify.model.PushMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Drive 1.35: the push „Tresor wurde gelöscht“ (topic `vault`, `data.drive.event` `deleted`). */
class DrivePushVaultDeletedTest {

    private val vault = "Vt9bJm0n2QwErTyUiOpAsD"
    private val cipher = "A".repeat(88)

    private fun msg(topic: String, data: String?) = PushMessage(
        seq = 1, id = 1, eventId = "e", topic = topic, priority = "normal", title = "Tresor wurde gelöscht", body = "",
        createdAt = null, expiresAt = null, collapseKey = "drive-vault-deleted:$vault", silent = false, route = null, actions = emptyList(), dataJson = data,
    )

    private val deleted = msg("plugin:gatecontrol-drive:vault", """{"drive":{"vault":"$vault","node":3,"area":"family:1","event":"deleted","nameCipher":"$cipher"}}""")

    @Test
    fun `which vault and its encrypted name`() {
        val d = DrivePush.vaultDeleted(deleted)!!
        assertEquals(vault, d.vaultId)
        assertEquals(cipher, d.nameCipher)
    }

    @Test
    fun `nothing to open`() {
        assertNull(DrivePush.destination(deleted))
    }

    @Test
    fun `a request is no deletion and still opens the vault`() {
        val request = msg("plugin:gatecontrol-drive:vault", """{"drive":{"vault":"$vault","node":3,"area":"mine:1","event":"request"}}""")
        assertNull(DrivePush.vaultDeleted(request))
        assertEquals("vault:$vault:3", DrivePush.destination(request))
        assertNull(DrivePush.vaultDeleted(msg("plugin:gatecontrol-drive:deadline", """{"drive":{"vault":"$vault","event":"deleted"}}""")))
        assertNull(DrivePush.vaultDeleted(msg("plugin:gatecontrol-drive:vault", null)))
    }

    @Test
    fun `shown even with the requests switched off`() {
        val off = DriveSettingsValues(notifyVaultRequests = false)
        assertTrue(DrivePush.shown(deleted, off))
    }
}
