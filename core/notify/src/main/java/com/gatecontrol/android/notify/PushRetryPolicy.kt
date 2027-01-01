package com.gatecontrol.android.notify

import com.gatecontrol.android.network.ServerAnswers
import kotlin.random.Random

/** How one connection attempt of the push stream ended. */
sealed interface StreamOutcome {
    /** The stream was open and ended (server closed it, Caddy reload, network gone). */
    data class Ended(val openForMs: Long, val sawHello: Boolean) : StreamOutcome

    /** Non-2xx answer. [error] is the JSON `error` code when there was one. */
    data class HttpError(
        val code: Int,
        val error: String?,
        val retryAfterS: Long? = null,
        /** The machine binding rejected this device (403/400 with a binding message). */
        val bindingRejected: Boolean = false,
    ) : StreamOutcome

    /** No answer: DNS, TCP, TLS, reset … (class name only, never the message). */
    data class NetworkError(val kind: String) : StreamOutcome

    /** 2xx but not an event stream (captive portal, proxy page). */
    data object NotAStream : StreamOutcome

    /** No byte (not even the keepalive comment) for too long: the connection is dead. */
    data object Stale : StreamOutcome

    /** Reconnect requested (network changed). */
    data object Kicked : StreamOutcome
}

/** Why the client waits before the next attempt. */
enum class WaitReason {
    /** Network or server trouble: exponential backoff. */
    BACKOFF,

    /** 404: the server has no push yet (too old). Hourly. */
    SERVER_UNSUPPORTED,

    /** 503 push_disabled: push is off on the server. Hourly. */
    PUSH_DISABLED,

    /** 503 too_many_streams: global limit reached. Backoff. */
    SERVER_BUSY,

    /** 429: too many connection attempts. At least 15 minutes. */
    RATE_LIMITED,

    /** 403 direct_not_allowed: the admin allows push only through the tunnel. VPN up or hourly. */
    DIRECT_NOT_ALLOWED,

    /** The address this device comes from is blocked for a while. 1 to 15 minutes. */
    ADDRESS_BLOCKED,

    /** 401 / 403 without a reason GateControl gives (a page of the web server, a firewall). 1 to 15 minutes. */
    REFUSED,
}

/** Why the server does not accept this device. Tried again hourly, and when something changes. */
enum class BlockReason {
    /** GateControl itself does not accept the token ([ServerAnswers.signInRefused]). */
    AUTH,

    /** 403 machine binding: the token is bound to another device. */
    MACHINE_BINDING,
}

sealed interface RetryDecision {
    data class After(val delayMs: Long, val reason: WaitReason) : RetryDecision
    data class Blocked(val reason: BlockReason, val delayMs: Long) : RetryDecision
}

/**
 * Reconnect rules of the contract: exponential backoff with jitter from 1 s
 * to 5 min for transient trouble; hourly while the server has no push or has
 * it switched off, or when it refuses this device; at least 15 min after 429;
 * 1 to 15 min when something on the way refuses, so a block is not prolonged.
 */
class PushRetryPolicy(private val random: Random = Random.Default) {

    companion object {
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 5 * 60_000L
        const val HOURLY_MS = 60 * 60_000L
        const val RATE_LIMIT_MS = 15 * 60_000L

        const val REFUSED_MIN_MS = 60_000L
        const val REFUSED_MAX_MS = 15 * 60_000L

        /** A stream open at least this long counts as healthy: the next failure starts the backoff anew. */
        const val STABLE_MS = 60_000L
    }

    /**
     * Backoff before attempt number [attempt] (0 = first retry): the delay
     * doubles from [MIN_BACKOFF_MS] up to [MAX_BACKOFF_MS]; "equal jitter"
     * picks it from the upper half so devices don't reconnect in lockstep.
     */
    fun backoffMs(attempt: Int): Long {
        val exp = MIN_BACKOFF_MS shl attempt.coerceIn(0, 20)
        val capped = exp.coerceAtMost(MAX_BACKOFF_MS)
        val half = capped / 2
        return half + random.nextLong(half + 1)
    }

    /** Up to +10 % so a fleet of devices spreads its hourly retries. */
    private fun jittered(baseMs: Long): Long = baseMs + random.nextLong(baseMs / 10 + 1)

    fun decide(outcome: StreamOutcome, attempt: Int): RetryDecision = when (outcome) {
        is StreamOutcome.Kicked -> RetryDecision.After(0, WaitReason.BACKOFF)
        is StreamOutcome.Ended ->
            if (outcome.openForMs >= STABLE_MS) RetryDecision.After(backoffMs(0), WaitReason.BACKOFF)
            else RetryDecision.After(backoffMs(attempt), WaitReason.BACKOFF)
        is StreamOutcome.NetworkError,
        is StreamOutcome.NotAStream,
        is StreamOutcome.Stale -> RetryDecision.After(backoffMs(attempt), WaitReason.BACKOFF)
        is StreamOutcome.HttpError -> http(outcome, attempt)
    }

    private fun http(e: StreamOutcome.HttpError, attempt: Int): RetryDecision = when {
        e.code == 403 && e.error == "direct_not_allowed" ->
            RetryDecision.After(jittered(HOURLY_MS), WaitReason.DIRECT_NOT_ALLOWED)
        e.bindingRejected -> RetryDecision.Blocked(BlockReason.MACHINE_BINDING, jittered(HOURLY_MS))
        (e.code == 401 || e.code == 403) && ServerAnswers.signInRefused(e.error) -> RetryDecision.Blocked(BlockReason.AUTH, jittered(HOURLY_MS))
        e.code == 401 || e.code == 403 || e.error == ServerAnswers.ADDRESS_BLOCKED -> {
            val growing = (REFUSED_MIN_MS shl attempt.coerceIn(0, 10)).coerceAtMost(REFUSED_MAX_MS)
            val serverHint = (e.retryAfterS ?: 0L).coerceIn(0L, HOURLY_MS / 1000L) * 1000L
            RetryDecision.After(jittered(maxOf(growing, serverHint)), if (e.error == ServerAnswers.ADDRESS_BLOCKED) WaitReason.ADDRESS_BLOCKED else WaitReason.REFUSED)
        }
        e.code == 404 -> RetryDecision.After(jittered(HOURLY_MS), WaitReason.SERVER_UNSUPPORTED)
        e.code == 429 -> {
            val serverHint = (e.retryAfterS ?: 0L) * 1000L
            RetryDecision.After(jittered(maxOf(RATE_LIMIT_MS, serverHint)), WaitReason.RATE_LIMITED)
        }
        e.code == 503 && e.error == "push_disabled" ->
            RetryDecision.After(jittered(HOURLY_MS), WaitReason.PUSH_DISABLED)
        e.code == 503 && e.error == "too_many_streams" ->
            RetryDecision.After(backoffMs(attempt), WaitReason.SERVER_BUSY)
        else -> RetryDecision.After(backoffMs(attempt), WaitReason.BACKOFF)
    }
}
