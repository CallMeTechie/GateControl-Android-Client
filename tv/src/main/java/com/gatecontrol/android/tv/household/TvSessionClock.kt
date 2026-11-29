package com.gatecontrol.android.tv.household

/**
 * When the personal sign-in on the household TV ends by itself (pure, unit-tested; times in elapsed-realtime ms):
 *  - [idleMs] without a key of the remote — [WARN_MS] before, „Noch da?“ with the seconds left;
 *  - [maxMs] after the sign-in, whatever happens;
 *  - [BACKGROUND_MS] after leaving GateControl (Home key, another app) — GateControl's own viewer or player does not
 *    count as leaving, and while it is in front the remote's keys go to it: the idle clock stands still.
 * Standby, screen saver and photo frame end it at once (the activity, not this clock).
 */
object TvSessionClock {
    const val WARN_MS = 60_000L
    const val BACKGROUND_MS = 2 * 60_000L

    /** How often the TV tells the server the session is still used (the server's idle limit is a bit longer). */
    const val TOUCH_MS = 4 * 60_000L

    sealed interface Tick {
        data object Active : Tick

        /** „Noch da?“: [secondsLeft] until the sign-out. */
        data class Warn(val secondsLeft: Int) : Tick

        /** Signed out: [reason] as the server knows it (`idle`, `max`). */
        data class End(val reason: String) : Tick
    }

    /**
     * [startedAt] the sign-in, [lastKeyAt] the last key (or the moment the own viewer was left), [inViewer]: GateControl's
     * viewer or player is in front.
     */
    fun tick(now: Long, startedAt: Long, lastKeyAt: Long, idleMs: Long, maxMs: Long, inViewer: Boolean): Tick {
        if (now - startedAt >= maxMs) return Tick.End(REASON_MAX)
        if (inViewer) return Tick.Active
        val idle = now - lastKeyAt
        if (idle >= idleMs) return Tick.End(REASON_IDLE)
        val left = idleMs - idle
        return if (left <= WARN_MS) Tick.Warn(((left + 999) / 1000).toInt().coerceAtLeast(1)) else Tick.Active
    }

    /** Back in GateControl after [stoppedAt] (null: it was not left): sign out when it was away too long. */
    fun backTooLate(stoppedAt: Long?, now: Long): Boolean = stoppedAt != null && now - stoppedAt >= BACKGROUND_MS

    /** Time to tell the server the session is used: somebody pressed a key (or watches) since the last touch. */
    fun touchDue(now: Long, lastTouchAt: Long, lastKeyAt: Long, inViewer: Boolean): Boolean =
        now - lastTouchAt >= TOUCH_MS && (inViewer || lastKeyAt > lastTouchAt)

    const val REASON_IDLE = "idle"
    const val REASON_MAX = "max"
    const val REASON_BACKGROUND = "background"
    const val REASON_STANDBY = "standby"
    const val REASON_SCREENSAVER = "screensaver"
    const val REASON_FRAME = "frame"
    const val REASON_MENU_KEY = "menu_key"
    const val REASON_BUTTON = "button"
}
