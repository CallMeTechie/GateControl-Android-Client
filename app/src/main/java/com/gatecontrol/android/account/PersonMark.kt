package com.gatecontrol.android.account

import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.profile.MyProfile
import java.util.Locale

/**
 * Who a sign-in belongs to, as far as the server's answers tell. The user number alone does not do: a server set up anew at
 * the same address counts from 1 again. Newer servers name their installation; with an older one the name of the person has
 * to fit too. Where they do not fit, nobody but the person can say: until then nothing is sent and nothing deleted. Only hashes and the installation's random value are kept.
 */
object PersonMark {
    private val INSTALLATION = Regex("^[0-9a-f]{64}$")
    private const val NONE = "-"

    /** The `installation` of `ping`, null when it is missing or nothing of the kind. */
    fun installation(raw: String?): String? = raw?.takeIf { INSTALLATION.matches(it) }

    /** What is kept of [p] at the server [serverUrl]. */
    fun of(serverUrl: String, p: MyProfile): String {
        val name = p.name.trim().lowercase(Locale.ROOT)
        return listOf(
            LoginOwner.raw(serverUrl, "person:${p.id}").ifEmpty { NONE },
            if (name.isEmpty()) NONE else LoginOwner.raw("name", name),
            installation(p.installation) ?: NONE,
        ).joinToString(" ")
    }

    enum class Verdict {
        SAME,
        /** Another number and another name: somebody else. */
        OTHER,
        /** Another number, but the name fits or is not known: a backup may have been put back where the old number was taken already. */
        NEW_NUMBER,
        /** The name fits, the installation is another, whatever the number: set up anew, or an older backup put back on a fresh server. */
        NEW_INSTALLATION,
        /** Number and name fit, but the server does not say its installation now, as it did before. */
        UNNAMED,
        /** The number fits, the name does not, and no installation says that it is the same one: renamed, or somebody else. */
        NEW_NAME,
        /** One of them is not known. */
        UNKNOWN,
    }

    /** Are [former] and [now] ([of]) the same person? */
    fun compare(former: String?, now: String?): Verdict {
        val x = former?.split(' ')?.takeIf { it.size == 3 && it[0] != NONE } ?: return Verdict.UNKNOWN
        val y = now?.split(' ')?.takeIf { it.size == 3 && it[0] != NONE } ?: return Verdict.UNKNOWN
        val named = x[2] != NONE && y[2] != NONE
        return when {
            x[0] != y[0] -> when {
                x[1] != NONE && y[1] != NONE && x[1] != y[1] -> Verdict.OTHER
                named && x[2] != y[2] -> Verdict.NEW_INSTALLATION
                else -> Verdict.NEW_NUMBER
            }
            named && x[2] == y[2] -> Verdict.SAME
            x[1] == NONE || x[1] != y[1] -> Verdict.NEW_NAME
            named -> Verdict.NEW_INSTALLATION
            // an older server now, or it did not answer: that says nothing for it
            x[2] != NONE -> Verdict.UNNAMED
            else -> Verdict.SAME
        }
    }
}
