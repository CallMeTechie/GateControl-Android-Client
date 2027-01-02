package com.gatecontrol.android.vault

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What becomes of a form when its entry changed meanwhile — the same as in the other apps, and never a mixed login. */
class VaultEntryMergeTest {
    private val cases = JsonParser.parseString(javaClass.classLoader!!.getResource("vault-entry-merge-vectors.json")!!.readText())
        .asJsonObject.getAsJsonArray("cases").map { it.asJsonObject }

    private fun JsonObject.entry(k: String) = get(k).takeIf { it.isJsonObject }?.let { EntryData.fromJson(it.toString())!! }

    @Test
    fun `the same outcome as in the other apps`() {
        assertTrue(cases.size > 100)
        cases.forEachIndexed { i, c ->
            val (base, mine, theirs) = listOf("base", "mine", "theirs").map { c.entry(it) }
            val r = VaultEntryMerge.merge(base, mine!!, theirs!!)
            assertEquals(c.getAsJsonArray("clashes").map { it.asString }, r.clashes.sorted(), "clashes of $i")
            assertEquals(c.getAsJsonArray("kept").map { it.asString }, r.kept.sorted(), "kept of $i")
            assertEquals(VaultKeptId.json(c.entry("data")!!), VaultKeptId.json(r.data), "data of $i")
            assertEquals(VaultKeptId.json(c.entry("dataMine")!!), VaultKeptId.json(VaultEntryMerge.merge(base, mine, theirs, preferMine = true).data), "mine of $i")
        }
    }

    @Test
    fun `what belongs together always comes from one side, whatever was changed`() {
        val rnd = java.util.Random(7)
        for ((type, group) in listOf("login" to 0, "card" to 1, "wifi" to 2, "apikey" to 3)) repeat(2_000) {
            val names = VaultEntryMerge.GROUPS[group].map { it.removePrefix("fields.") } + "other"
            fun some() = names.filter { rnd.nextInt(4) > 0 }.associateWith { "${rnd.nextInt(3)}" }
            fun change(f: Map<String, String>) = f.toMutableMap().apply { repeat(rnd.nextInt(4)) { val k = names[rnd.nextInt(names.size)]; if (rnd.nextInt(4) == 0) remove(k) else put(k, "${rnd.nextInt(3)}") } }
            val base = EntryData(type, "T", fields = some())
            val mine = base.copy(fields = change(base.fields))
            val theirs = base.copy(fields = change(base.fields))
            for (prefer in listOf(false, true)) {
                val got = VaultEntryMerge.merge(base, mine, theirs, prefer).data
                for (g in listOf(VaultEntryMerge.GROUPS[group])) {
                    val keys = g.map { it.removePrefix("fields.") }
                    fun part(d: EntryData) = keys.map { d.fields[it].orEmpty() }
                    assertTrue(part(got) == part(mine) || part(got) == part(theirs), "$type $keys: ${part(base)} / ${part(mine)} / ${part(theirs)} -> ${part(got)}")
                }
            }
        }
    }

    @Test
    fun `blanks and empty lists are no change, a new key neither`() {
        val a = EntryData("login", "Bank", fields = mapOf("username" to "anna"))
        assertTrue(VaultEntryMerge.same(a, a.copy(title = " Bank ", fields = mapOf("username" to "anna", "password" to ""))))
        assertFalse(VaultEntryMerge.same(a, a.copy(fields = mapOf("username" to "Anna"))))
    }
}
