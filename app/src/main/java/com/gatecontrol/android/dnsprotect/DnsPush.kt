package com.gatecontrol.android.dnsprotect

import com.gatecontrol.android.notify.model.PushMessage

/**
 * The DNS protection's pushes: a child's question (`page_ask`) and its answer, a device of the home network (`home_device`) open
 * the DNS protection. Pure, unit-tested.
 */
object DnsPush {
    const val ROUTE = "plg-gatecontrol-dns"
    private const val TOPIC = "plugin:gatecontrol-dns:"
    private val OPENS = setOf("page_ask", "page_answer", "home_device")
    private val ANSWERS = setOf("page_allow", "page_deny")

    fun opens(message: PushMessage): Boolean = message.topic.startsWith(TOPIC) && message.topic.removePrefix(TOPIC) in OPENS

    /** „1 Std. erlauben“ and „Ablehnen“ of a child's question: only on an unlocked phone, never by whoever holds it. */
    fun needsUnlock(actionId: String?): Boolean = actionId in ANSWERS
}
