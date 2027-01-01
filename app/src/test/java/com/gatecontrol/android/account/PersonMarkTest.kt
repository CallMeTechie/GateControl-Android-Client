package com.gatecontrol.android.account

import com.gatecontrol.android.profile.MyProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PersonMarkTest {
    private val x = "0123456789abcdef".repeat(4)
    private val y = "f".repeat(64)
    private fun mark(id: Int, name: String, installation: String? = null) = PersonMark.of("https://one.example", MyProfile(id, name, "", null, null, null, emptyList(), installation))

    private fun check(expected: PersonMark.Verdict, former: String?, now: String?) = assertEquals(expected, PersonMark.compare(former, now))

    @Test
    fun `without an installation number and name have to fit`() {
        check(PersonMark.Verdict.SAME, mark(7, "Anna Probe"), mark(7, " anna probe"))
        check(PersonMark.Verdict.NEW_NUMBER, mark(7, "Anna Probe"), mark(8, "Anna Probe"))
        check(PersonMark.Verdict.OTHER, mark(7, "Anna Probe"), mark(8, "Ben Muster"))
        check(PersonMark.Verdict.NEW_NAME, mark(7, "Anna Probe"), mark(7, "Ben Muster"))
        check(PersonMark.Verdict.NEW_NAME, mark(7, ""), mark(7, ""))
        check(PersonMark.Verdict.UNKNOWN, null, mark(7, "Anna Probe"))
        check(PersonMark.Verdict.UNKNOWN, mark(7, "Anna Probe"), "")
    }

    @Test
    fun `the same installation says it by the number, another one never alone`() {
        check(PersonMark.Verdict.SAME, mark(7, "Anna Probe", x), mark(7, "Anna Muster", x))
        check(PersonMark.Verdict.NEW_NUMBER, mark(7, "Anna Probe", x), mark(8, "Anna Probe", x))
        check(PersonMark.Verdict.OTHER, mark(7, "Anna Probe", x), mark(8, "Ben Muster", x))
        check(PersonMark.Verdict.NEW_NUMBER, mark(7, "", x), mark(8, "", x))
        check(PersonMark.Verdict.NEW_INSTALLATION, mark(7, "Anna Probe", x), mark(7, "Anna Probe", y))
        check(PersonMark.Verdict.NEW_NAME, mark(7, "Anna Probe", x), mark(7, "Ben Muster", y))
        check(PersonMark.Verdict.NEW_INSTALLATION, mark(7, "Anna Probe", x), mark(8, "Anna Probe", y))
        check(PersonMark.Verdict.OTHER, mark(7, "Anna Probe", x), mark(8, "Ben Muster", y))
        // one side does not name it: nothing follows from that
        check(PersonMark.Verdict.SAME, mark(7, "Anna Probe"), mark(7, "Anna Probe", y))
        check(PersonMark.Verdict.NEW_NAME, mark(7, "Anna Probe", x), mark(7, "Ben Muster"))
        // it was named before and is not now: that is no proof
        check(PersonMark.Verdict.NEW_INSTALLATION, mark(7, "Anna Probe", x), mark(7, "Anna Probe"))
    }

    @Test
    fun `only 64 hex digits are an installation, and no name is readable`() {
        for (bad in listOf("", "abc", x.uppercase(), x + "0", "g".repeat(64))) assertNull(PersonMark.installation(bad))
        assertEquals(x, PersonMark.installation(x))
        assertFalse(mark(7, "Anna Probe", x).contains("Anna", ignoreCase = true))
    }
}
