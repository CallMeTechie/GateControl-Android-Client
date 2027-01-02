package com.gatecontrol.android.push

import com.gatecontrol.android.notify.model.PushMessage

/**
 * The screen a plugin's push opens on its own — a new mail, a Drive deadline or vault request, a Vault push, a task of
 * Notizen & Aufgaben — for the tap on the notification, „Öffnen“ in the message's detail and a button whose route has
 * no screen in the app (`plg-…`). Pure, unit-tested.
 */
object PushOwnTarget {

    /** The destinations a notification carries (see PushNotifier) → the target; null when it names none. */
    fun of(id: Long, vaultDest: String?, driveDest: String?, mailDest: String?, notizenDest: String?, dns: Boolean = false): PushNavTarget? = when {
        dns -> PushNavTarget.Dns
        vaultDest != null -> PushNavTarget.Vault(vaultDest, id)
        driveDest != null -> PushNavTarget.Drive(driveDest, id)
        mailDest != null -> PushNavTarget.Mail(mailDest, id)
        notizenDest != null -> PushNavTarget.Notizen(notizenDest, id)
        else -> null
    }

    /** The target of [message] itself; null for a message without one (it is its own detail). */
    fun of(message: PushMessage): PushNavTarget? = of(
        message.id,
        com.gatecontrol.android.vault.VaultPush.destination(message),
        com.gatecontrol.android.drive.DrivePush.destination(message),
        com.gatecontrol.android.mail.MailPush.destination(message),
        com.gatecontrol.android.notizen.NotizenPush.destination(message),
        com.gatecontrol.android.dnsprotect.DnsPush.opens(message),
    )

    /**
     * An `open_app_route` button of message [id]: its route — one without a screen in the app (the plugin's own
     * `plg-…` route would lead back to the message) opens [own], the message's own target, when it has one.
     */
    fun forAction(route: String?, id: Long, doorDest: String?, own: PushNavTarget?): PushNavTarget {
        val target = PushNavTarget.forRoute(route, id, doorDest)
        return if (own != null && target == PushNavTarget.Detail(id)) own else target
    }
}
