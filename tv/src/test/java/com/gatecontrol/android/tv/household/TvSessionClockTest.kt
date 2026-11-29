package com.gatecontrol.android.tv.household

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** When the sign-in on the household TV ends by itself: 15 min without a key (warning 60 s before), 4 h, 2 min away. */
class TvSessionClockTest {

    private val idle = 15 * 60_000L
    private val max = 4 * 3_600_000L

    private fun tick(now: Long, lastKey: Long, inViewer: Boolean = false, started: Long = 0L) =
        TvSessionClock.tick(now, started, lastKey, idle, max, inViewer)

    @Test
    fun `active until a minute before the idle end, then the warning counts down, then idle`() {
        assertEquals(TvSessionClock.Tick.Active, tick(now = idle - 61_000L, lastKey = 0L))
        assertEquals(TvSessionClock.Tick.Warn(60), tick(now = idle - 60_000L, lastKey = 0L))
        assertEquals(TvSessionClock.Tick.Warn(42), tick(now = idle - 42_000L, lastKey = 0L))
        assertEquals(TvSessionClock.Tick.Warn(1), tick(now = idle - 10L, lastKey = 0L))
        assertEquals(TvSessionClock.Tick.End("idle"), tick(now = idle, lastKey = 0L))
        // a key starts the 15 minutes again
        assertEquals(TvSessionClock.Tick.Active, tick(now = idle, lastKey = idle - 1_000L))
    }

    @Test
    fun `the own viewer or player stops the idle clock, never the maximum`() {
        assertEquals(TvSessionClock.Tick.Active, tick(now = 2 * idle, lastKey = 0L, inViewer = true))
        assertEquals(TvSessionClock.Tick.End("max"), tick(now = max, lastKey = max - 1L, inViewer = true))
        assertEquals(TvSessionClock.Tick.End("max"), tick(now = max + 5, lastKey = max))
    }

    @Test
    fun `two minutes away sign out, a short look elsewhere does not`() {
        assertFalse(TvSessionClock.backTooLate(null, 10_000_000L))
        assertFalse(TvSessionClock.backTooLate(1_000L, 1_000L + 119_000L))
        assertTrue(TvSessionClock.backTooLate(1_000L, 1_000L + 120_000L))
    }

    @Test
    fun `the server hears of use at most every 4 minutes and only when somebody uses the TV`() {
        val touch = TvSessionClock.TOUCH_MS
        assertFalse(TvSessionClock.touchDue(now = touch - 1, lastTouchAt = 0L, lastKeyAt = 10L, inViewer = false))
        assertTrue(TvSessionClock.touchDue(now = touch, lastTouchAt = 0L, lastKeyAt = 10L, inViewer = false))
        assertFalse(TvSessionClock.touchDue(now = touch, lastTouchAt = 0L, lastKeyAt = 0L, inViewer = false))
        assertTrue(TvSessionClock.touchDue(now = touch, lastTouchAt = 0L, lastKeyAt = 0L, inViewer = true))
    }
}
