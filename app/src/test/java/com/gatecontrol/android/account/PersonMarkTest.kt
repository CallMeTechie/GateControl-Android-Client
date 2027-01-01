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

    @Test
    fun `without an installation number and name have to fit`() {
        assertEquals(true, PersonMark.same(mark(7, "Anna Probe"), mark(7, " anna probe")))
        assertEquals(false, PersonMark.same(mark(7, "Anna Probe"), mark(8, "Anna Probe")))
        assertNull(PersonMark.same(mark(7, "Anna Probe"), mark(7, "Ben Muster")))
        assertNull(PersonMark.same(mark(7, ""), mark(7, "")))
        assertNull(PersonMark.same(null, mark(7, "Anna Probe")))
        assertNull(PersonMark.same(mark(7, "Anna Probe"), ""))
    }

    @Test
    fun `the installation decides, where both sides have it`() {
        assertEquals(true, PersonMark.same(mark(7, "Anna Probe", x), mark(7, "Anna Muster", x)), "renamed")
        assertEquals(false, PersonMark.same(mark(7, "Anna Probe", x), mark(7, "Anna Probe", y)), "set up anew, the same name")
        assertEquals(false, PersonMark.same(mark(7, "Anna Probe", x), mark(8, "Anna Probe", x)))
        // the server learned it in between
        assertEquals(true, PersonMark.same(mark(7, "Anna Probe"), mark(7, "Anna Probe", y)))
        assertNull(PersonMark.same(mark(7, "Anna Probe"), mark(7, "Ben Muster", y)))
    }

    @Test
    fun `only 64 hex digits are an installation, and no name is readable`() {
        for (bad in listOf("", "abc", x.uppercase(), x + "0", "g".repeat(64))) assertNull(PersonMark.installation(bad))
        assertEquals(x, PersonMark.installation(x))
        assertFalse(mark(7, "Anna Probe", x).contains("Anna", ignoreCase = true))
    }
}
