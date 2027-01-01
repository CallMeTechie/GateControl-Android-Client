package com.gatecontrol.android.gatedrop

import com.gatecontrol.android.gatedrop.GateDropSendWorker.Companion.Turn
import com.gatecontrol.android.gatedrop.GateDropSendWorker.Companion.turn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** In whose name a send goes out when its turn comes. */
class GateDropTurnTest {
    @Test
    fun `only under the sign-in it was made under`() {
        assertEquals(Turn.MINE, turn("a", "a", owned = true))
        assertEquals(Turn.MINE, turn("a", "a", owned = false))
        assertEquals(Turn.FORMER, turn("a", "b", owned = true))
        // made while nobody was signed in
        assertEquals(Turn.FORMER, turn("", "b", owned = true))
    }

    @Test
    fun `without an owner never in the name of whoever is signed in now`() {
        assertEquals(Turn.NOBODYS, turn(null, "b", owned = true))
        assertEquals(Turn.LATER, turn(null, "b", owned = false), "one of an older version still gets its own")
    }
}
