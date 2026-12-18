package com.gatecontrol.android.push

import com.gatecontrol.android.mail.MailPush
import com.gatecontrol.android.notify.model.PushMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PushOwnTargetTest {

    private fun msg(topic: String, data: String?) = PushMessage(
        seq = 1, id = 7, eventId = "e", topic = topic, priority = "normal", title = "Absender", body = "Betreff",
        createdAt = null, expiresAt = null, collapseKey = null, silent = false, route = null, actions = emptyList(), dataJson = data,
    )

    @Test
    fun `a new mail's push opens that mail`() {
        assertEquals(PushNavTarget.Mail("message:42", 7), PushOwnTarget.of(msg(MailPush.TOPIC_MAIL, """{"mail":{"messageId":42,"accountId":1}}""")))
    }

    @Test
    fun `a vault push opens the vault, other messages have no target of their own`() {
        assertEquals(PushNavTarget.Vault("emergency", 7), PushOwnTarget.of(msg("plugin:gatecontrol-vault:emergency", null)))
        assertNull(PushOwnTarget.of(msg("devices", null)))
        assertNull(PushOwnTarget.of(7, null, null, null, null))
    }

    @Test
    fun `a button with the plugin's own route opens the push's target, a real route its screen`() {
        val own = PushNavTarget.Mail("message:42", 7)
        assertEquals(own, PushOwnTarget.forAction("plg-gatecontrol-mail", 7, null, own))
        assertEquals(PushNavTarget.Vpn, PushOwnTarget.forAction("vpn", 7, null, own))
        // without a target of its own: the message, as before
        assertEquals(PushNavTarget.Detail(7), PushOwnTarget.forAction("plg-gatecontrol-mail", 7, null, null))
    }
}
