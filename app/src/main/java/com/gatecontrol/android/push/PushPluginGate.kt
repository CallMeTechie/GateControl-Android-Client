package com.gatecontrol.android.push

import com.gatecontrol.android.common.ContinueLink
import com.gatecontrol.android.familie.PluginAvailability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A push tapped on a cold start: the plugin list may still be empty (no cache yet) — a mail push would fall back to
 * the message. It waits until its plugin is known or the server was asked once, at most [WAIT_MS]. Pure, unit-tested.
 */
object PushPluginGate {
    /** Longer than the plugin list's own time limit (8 s): its answer still counts. */
    const val WAIT_MS = 10_000L

    /** Whether [target] can open with [plugins]: its plugin is listed, the list was asked ([settled]) or it needs none. */
    fun ready(target: PushNavTarget, plugins: PluginAvailability, settled: Boolean): Boolean = settled || when (target) {
        is PushNavTarget.Mail -> plugins.mail
        is PushNavTarget.Drive -> plugins.drive
        is PushNavTarget.Vault -> plugins.vault
        is PushNavTarget.Notizen -> plugins.notizen
        is PushNavTarget.Familie -> plugins.familieTab
        is PushNavTarget.Door -> plugins.door
        is PushNavTarget.Chat, is PushNavTarget.ChatLinked, is PushNavTarget.ChatShare -> plugins.messengerTab
        is PushNavTarget.Continue -> when (target.target) {
            is ContinueLink.Chat -> plugins.messengerTab
            is ContinueLink.MailDraft -> plugins.mail
        }
        else -> true
    }

    /**
     * Waits until [target] is [ready] in [state] (the plugins and whether the list was asked); the plugins to open it
     * with — after [timeoutMs] the last known ones (the target then falls back as before).
     */
    suspend fun await(
        target: PushNavTarget,
        state: Flow<Pair<PluginAvailability, Boolean>>,
        timeoutMs: Long = WAIT_MS,
    ): PluginAvailability {
        var last = PluginAvailability.NONE
        return withTimeoutOrNull(timeoutMs) {
            state.onEach { last = it.first }.first { (plugins, settled) -> ready(target, plugins, settled) }.first
        } ?: last
    }
}
