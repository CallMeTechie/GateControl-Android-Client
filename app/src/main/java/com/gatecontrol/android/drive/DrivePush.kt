package com.gatecontrol.android.drive

import com.gatecontrol.android.notify.model.PushMessage
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Where a tap on a Drive push leads (pure, unit-tested): `deadline` (Drive 1.8, `data.drive = { node, area, deadline }`)
 * opens the file's page, `vault` (Drive 1.9, a device asks: `data.drive = { vault, node, area, event }`) the vault with
 * its requests; a vault deleted (Drive 1.35, `event: deleted`) has nothing to open. Other Drive pushes keep the message's
 * own detail.
 */
object DrivePush {
    private const val TOPIC_PREFIX = "plugin:$DRIVE_PLUGIN:"

    fun isDriveMessage(message: PushMessage): Boolean = message.topic.startsWith(TOPIC_PREFIX)

    /**
     * Whether [message] is shown as a notification: Drive's deadlines and vault requests can be off ([DriveSettingsValues]);
     * a vault deleted is always shown (the switch is about requests).
     */
    fun shown(message: PushMessage, settings: DriveSettingsValues): Boolean =
        !isDriveMessage(message) || vaultDeleted(message) != null || DriveSettingsLogic.showPush(message.topic.removePrefix(TOPIC_PREFIX), settings)

    /** `file:<node>` | `vault:<vault>:<node>`; null for other messages. */
    fun destination(message: PushMessage): String? {
        if (!isDriveMessage(message)) return null
        val drive = runCatching { JsonParser.parseString(message.dataJson ?: return null).asJsonObject.get("drive") }.getOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return when (message.topic.removePrefix(TOPIC_PREFIX)) {
            "deadline" -> drive.id("node")?.let { "file:$it" }
            "vault" -> {
                // Drive 1.35: a vault deleted elsewhere has nothing to open (the message's own detail)
                if (drive.text("event") == EVENT_DELETED) return null
                val vault = DriveJson.vaultId(drive.get("vault")?.takeIf { it.isJsonPrimitive }?.asString) ?: return null
                drive.id("node")?.let { "vault:$vault:$it" }
            }
            else -> null
        }
    }

    /**
     * The deadline a push of the topic `deadline` reminds of (`data.drive.deadline`) — Drive's own reminder, which it
     * only sends for a deadline „Notizen & Aufgaben“ does not ring (Drive 1.30.0); null for every other message.
     */
    fun deadlineOf(message: PushMessage): Long? {
        if (message.topic != TOPIC_PREFIX + "deadline") return null
        return runCatching { JsonParser.parseString(message.dataJson ?: return null).asJsonObject.get("drive") }.getOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject?.id("deadline")
    }

    /** A vault deleted by another person or device (Drive 1.35, `data.drive = { vault, node, area, event: 'deleted', nameCipher }`). */
    data class VaultDeleted(val vaultId: String, val nameCipher: String?)

    const val EVENT_DELETED = "deleted"

    /**
     * The push „Tresor wurde gelöscht“ (topic `vault`, `data.drive.event` `deleted`): which vault, and its encrypted name
     * (an app that still holds a key shows it); null for every other message.
     */
    fun vaultDeleted(message: PushMessage): VaultDeleted? {
        if (message.topic != TOPIC_PREFIX + "vault") return null
        val drive = runCatching { JsonParser.parseString(message.dataJson ?: return null).asJsonObject.get("drive") }.getOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        if (drive.text("event") != EVENT_DELETED) return null
        val vault = DriveJson.vaultId(drive.text("vault")) ?: return null
        return VaultDeleted(vault, DriveJson.nameCipher(drive.text("nameCipher")))
    }

    private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }

    private fun JsonObject.id(key: String): Long? = get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }?.takeIf { it > 0 }

    /** A destination of [destination] → the file's node id, or null. */
    fun fileOf(dest: String): Long? = dest.takeIf { it.startsWith("file:") }?.removePrefix("file:")?.toLongOrNull()?.takeIf { it > 0 }

    /** A destination of [destination] → vault id and its folder's node id, or null. */
    fun vaultOf(dest: String): Pair<String, Long>? {
        val parts = dest.split(':')
        if (parts.size != 3 || parts[0] != "vault") return null
        val vault = DriveJson.vaultId(parts[1]) ?: return null
        val node = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        return vault to node
    }
}
