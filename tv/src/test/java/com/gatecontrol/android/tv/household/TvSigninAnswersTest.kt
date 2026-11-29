package com.gatecontrol.android.tv.household

import com.gatecontrol.android.network.DeviceRoleInfo
import com.gatecontrol.android.network.HouseholdInfo
import com.gatecontrol.android.network.HouseholdPerson
import com.gatecontrol.android.network.HouseholdSessionAnswer
import com.gatecontrol.android.network.HouseholdSigninStartResponse
import com.gatecontrol.android.network.PermissionFlags
import com.gatecontrol.android.network.PermissionsResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The server's answers of the sign-in on a household TV (fields as in the server's routes/api/client/household.js). */
class TvSigninAnswersTest {

    private val server = "https://gate.example.com"
    private val id = "AbCdEfGhIjKlMnOpQrSt_-"
    private val secret = "B".repeat(43)
    private val now = 1_790_000_000_000L
    private val link = "gatecontrol://tv-signin?url=https%3A%2F%2Fgate.example.com&id=$id"

    private fun start(status: Int = 201, body: HouseholdSigninStartResponse? = HouseholdSigninStartResponse(true, id, secret, "KXR7-M4PD", now + 300_000L, 3, link)) =
        TvSigninAnswers.start(status, body, server, now)

    @Test
    fun `a started sign-in, the server's link only when it points to this sign-in on this server`() {
        assertEquals(TvSigninQr.Code(id, secret, "KXR7-M4PD", link, now + 300_000L, 3_000L), start())
        val foreign = start(body = HouseholdSigninStartResponse(true, id, secret, "KXR7-M4PD", now + 300_000L, 3, "gatecontrol://tv-signin?url=https%3A%2F%2Fevil.example&id=$id"))
        assertEquals(link, (foreign as TvSigninQr.Code).link)
        // a clock that is off: five minutes from now
        assertEquals(now + TvSigninAnswers.TTL_MS, (start(body = HouseholdSigninStartResponse(true, id, secret, "X", now + 86_400_000L)) as TvSigninQr.Code).expiresAt)
        assertEquals(TvSigninQr.Failed(TvSigninError.NOT_SUPPORTED), start(status = 404, body = null))
        assertEquals(TvSigninQr.Failed(TvSigninError.RATE_LIMITED), start(status = 429, body = null))
        assertEquals(TvSigninQr.Failed(TvSigninError.NETWORK), start(body = HouseholdSigninStartResponse(true, "short", secret, "X")))
    }

    @Test
    fun `poll steps`() {
        assertEquals(TvPollStep.Pending(3_000L), TvSigninAnswers.poll(200, HouseholdSessionAnswer(true, "pending", 3), null))
        val ok = HouseholdSessionAnswer(true, "approved", session = "S".repeat(43), user = HouseholdPerson(7, "Alex", "A", "green"))
        assertEquals(TvPollStep.Approved(ok), TvSigninAnswers.poll(200, ok, null))
        assertEquals(TvPollStep.Again, TvSigninAnswers.poll(200, HouseholdSessionAnswer(true, "approved"), null))
        assertEquals(TvPollStep.Again, TvSigninAnswers.poll(400, null, """{"ok":false,"error":"invalid_or_expired"}"""))
        assertEquals(TvPollStep.SlowDown, TvSigninAnswers.poll(429, null, """{"ok":false,"error":"slow_down","interval":3}"""))
        assertEquals(TvPollStep.Refused(TvSigninProblem.ChildNotAllowed), TvSigninAnswers.poll(403, null, """{"ok":false,"error":"child_not_allowed"}"""))
        assertEquals(TvPollStep.Unreachable, TvSigninAnswers.poll(502, null, null))
    }

    @Test
    fun `PIN problems`() {
        assertEquals(TvSigninProblem.WrongPin(3), TvSigninAnswers.pinProblem(401, """{"ok":false,"code":"wrong_pin","error":"wrong_pin","attemptsLeft":3}"""))
        assertEquals(TvSigninProblem.Locked(15), TvSigninAnswers.pinProblem(429, """{"ok":false,"error":"locked","retryAfter":900}"""))
        assertEquals(TvSigninProblem.NoPin, TvSigninAnswers.pinProblem(403, """{"ok":false,"error":"no_pin"}"""))
        assertEquals(TvSigninProblem.NotAllowed, TvSigninAnswers.pinProblem(403, """{"ok":false,"error":"not_allowed"}"""))
        assertEquals(TvSigninProblem.Network, TvSigninAnswers.pinProblem(500, null))
    }

    @Test
    fun `people and the mode of the TV`() {
        val tiles = TvSigninAnswers.tiles(listOf(HouseholdPerson(1, "Alex", "A", "green"), HouseholdPerson(2, "  "), HouseholdPerson(3, "Sam", null, null, locked = true)))
        assertEquals(listOf(TvPersonTile(TvPerson(1, "Alex", "A", "green"), false), TvPersonTile(TvPerson(3, "Sam", "S", null), true)), tiles)

        fun perm(device: DeviceRoleInfo?, hh: HouseholdInfo? = null) = PermissionsResponse(true, PermissionFlags(false, false, true, false), listOf("client"), device = device, household = hh)
        assertEquals(TvHouseholdMode.Household("Wohnzimmer", 900_000L, 14_400_000L), TvPeople.modeOf(perm(DeviceRoleInfo("household", "Wohnzimmer"), HouseholdInfo(idleS = 900, maxS = 14_400))))
        assertEquals(TvHouseholdMode.Household(null, 900_000L, 14_400_000L), TvPeople.modeOf(perm(DeviceRoleInfo("household", " "))))
        assertEquals(TvHouseholdMode.Personal, TvPeople.modeOf(perm(DeviceRoleInfo("personal"))))
        // an older server: unknown, the TV behaves as before
        assertEquals(TvHouseholdMode.Unknown, TvPeople.modeOf(perm(null)))
        assertNull(TvPeople.of(HouseholdPerson(0, "x")))
        assertTrue(TvPeople.of(HouseholdPerson(5, "mika"))!!.initials == "M")
    }
}
