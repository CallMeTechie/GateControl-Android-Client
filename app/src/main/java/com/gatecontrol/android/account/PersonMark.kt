package com.gatecontrol.android.account

import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.profile.MyProfile
import java.util.Locale

/**
 * Who a sign-in belongs to, as far as the server's answers tell. The user number alone does not do: a server set up anew at
 * the same address counts from 1 again. Newer servers name their installation; with an older one the name of the person has
 * to fit too. Only hashes and the installation's random value are kept.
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

    /**
     * Are [a] and [b] ([of]) the same person? Another installation: certainly not. The same one: the number says it, whatever
     * the name by now. Otherwise number and name have to fit; null — not certain — for the same number with another name, and
     * when one of them is not known.
     */
    fun same(a: String?, b: String?): Boolean? {
        val x = a?.split(' ')?.takeIf { it.size == 3 && it[0] != NONE } ?: return null
        val y = b?.split(' ')?.takeIf { it.size == 3 && it[0] != NONE } ?: return null
        return when {
            x[2] != NONE && y[2] != NONE -> x[2] == y[2] && x[0] == y[0]
            x[0] != y[0] -> false
            x[1] != NONE && x[1] == y[1] -> true
            else -> null
        }
    }
}
