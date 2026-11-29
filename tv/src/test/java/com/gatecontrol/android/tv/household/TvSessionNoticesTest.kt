package com.gatecontrol.android.tv.household

import com.gatecontrol.android.notify.model.HouseholdNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Live notices of the person signed in on a household TV: only for this TV's own running session, briefly, never kept. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvSessionNoticesTest {

    private val session = "S".repeat(43)
    private val other = "T".repeat(43)
    private val alex = TvPerson(7, "Alex", "A", "green")

    private fun notice(sid: String?, kind: HouseholdNotice.Kind = HouseholdNotice.Kind.MAIL) =
        HouseholdNotice(52, kind, "Mila", "Treffen morgen", sid ?: "0000000000000000")

    @Test
    fun `the session id is the start of the SHA-256 the server holds`() {
        // sha256("SSS…S" × 43), as the server computes it with crypto.createHash
        assertEquals("b0679324228c3593", TvSessionNoticeRules.sidOf(session))
        assertNotEquals(TvSessionNoticeRules.sidOf(session), TvSessionNoticeRules.sidOf(other))
        assertNull(TvSessionNoticeRules.sidOf(null))
        assertNull(TvSessionNoticeRules.sidOf(""))
    }

    @Test
    fun `only while somebody is signed in and only for this session`() {
        val sid = TvSessionNoticeRules.sidOf(session)
        assertTrue(TvSessionNoticeRules.accept(notice(sid), session, alex))
        // the household view: nobody signed in
        assertFalse(TvSessionNoticeRules.accept(notice(sid), session, null))
        assertFalse(TvSessionNoticeRules.accept(notice(sid), null, alex))
        // sent for an earlier session (somebody else signed in meanwhile)
        assertFalse(TvSessionNoticeRules.accept(notice(TvSessionNoticeRules.sidOf(other)), session, alex))
    }

    @Test
    fun `shown with the person's name, the newest replaces the one before, gone after a few seconds`() {
        val test = TestScope(StandardTestDispatcher())
        val notices = TvSessionNotices().apply { scope = CoroutineScope(test.coroutineContext) }
        val sid = TvSessionNoticeRules.sidOf(session)

        notices.show(notice(sid), session, alex)
        val first = notices.current.value
        assertNotNull(first)
        assertEquals("Mila", first!!.title)
        assertEquals("Treffen morgen", first.body)
        assertEquals("Alex", first.person)
        assertEquals(HouseholdNotice.Kind.MAIL, first.kind)

        test.advanceTimeBy(TvSessionNoticeRules.SHOW_MS / 2)
        notices.show(notice(sid, HouseholdNotice.Kind.CHAT), session, alex)
        val second = notices.current.value!!
        assertEquals(HouseholdNotice.Kind.CHAT, second.kind)
        assertNotEquals(first.key, second.key)
        // the first one's timer does not take the second away
        test.advanceTimeBy(TvSessionNoticeRules.SHOW_MS / 2 + 1)
        test.runCurrent()
        assertEquals(second, notices.current.value)
        test.advanceTimeBy(TvSessionNoticeRules.SHOW_MS)
        test.runCurrent()
        assertNull(notices.current.value)
    }

    @Test
    fun `not for this session or without a person - nothing appears, clear removes it at once`() {
        val test = TestScope(StandardTestDispatcher())
        val notices = TvSessionNotices().apply { scope = CoroutineScope(test.coroutineContext) }
        notices.show(notice(TvSessionNoticeRules.sidOf(other)), session, alex)
        assertNull(notices.current.value)
        notices.show(notice(TvSessionNoticeRules.sidOf(session)), session, null)
        assertNull(notices.current.value)

        notices.show(notice(TvSessionNoticeRules.sidOf(session)), session, alex)
        assertNotNull(notices.current.value)
        notices.clear()
        assertNull(notices.current.value)
    }
}
