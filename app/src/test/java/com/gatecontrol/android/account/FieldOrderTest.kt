package com.gatecontrol.android.account

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Kotlin makes a class's fields from the top to the bottom. An `init` block, or a field, that starts a coroutine may run it at once
 * (a ViewModel's scope does): a field further down is still null there, whatever its type says. So every field such a coroutine
 * uses, by itself or in a function of the class it calls, stands above it.
 */
class FieldOrderTest {
    /** The name only looks the same: a parameter of a lambda or an argument's name. */
    private val sameName = setOf("DriveVaultViewModel.conflict", "StartArrangement.mailPins", "TabLayoutRepository.layout")

    private fun blank(s: String) = s.replace(Regex("[^\\n]"), " ")
    private fun code(source: String): String = source
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)) { blank(it.value) }
        .replace(Regex("\"\"\".*?\"\"\"", RegexOption.DOT_MATCHES_ALL)) { blank(it.value) }
        .replace(Regex("\"(\\\\.|[^\"\\\\\\n])*\"")) { blank(it.value) }
        .replace(Regex("//[^\\n]*")) { blank(it.value) }

    private fun end(s: String, open: Int): Int {
        var depth = 0
        for (i in open until s.length) when (s[i]) {
            '{' -> depth++
            '}' -> if (--depth == 0) return i + 1
        }
        return s.length
    }

    /** The body of a class whose header starts at [from]; null: it has none. */
    private fun body(s: String, from: Int): Int? {
        var parens = 0
        for (i in from until s.length) when {
            s[i] == '(' -> parens++
            s[i] == ')' -> parens--
            s[i] == '{' && parens == 0 -> return i
            s[i] == '\n' && parens == 0 && Regex("\\n\\s*(\\n|(@|[a-z]+ )*(class|fun|object|val|interface)\\b|\\})").matchesAt(s, i) -> return null
        }
        return null
    }

    private fun tooLate(source: String): Set<String> {
        val s = code(source)
        val found = sortedSetOf<String>()
        for (c in Regex("^( *)(?:[a-z]+ )*class (\\w+)", RegexOption.MULTILINE).findAll(s)) {
            val start = body(s, c.range.last + 1) ?: continue
            val b = s.substring(start, end(s, start))
            val pre = "^" + " ".repeat(c.groupValues[1].length + 4)
            fun lineEnd(i: Int) = b.indexOf('\n', i).let { if (it < 0) b.length else it }
            fun part(i: Int) = b.substring(i, b.indexOf("\n\n", i).let { if (it < 0) b.length else it })
            val fields = Regex("$pre(?:@\\w+(?:\\([^)]*\\))? )*(?:(?:private|internal|protected|override|public|open|final) )*va[lr] (\\w+)\\b(?![^\\n]*\\bget\\(\\))", RegexOption.MULTILINE).findAll(b)
                .filter { "by lazy" !in b.substring(it.range.first, lineEnd(it.range.first)) }.associate { it.groupValues[1] to it.range.first }
            val functions = Regex("$pre(?:[a-z]+ )*fun (?:<[^>]*> )?(?:\\w+\\.)?(\\w+)\\(", RegexOption.MULTILINE).findAll(b).associate { m ->
                val i = m.range.first
                val close = b.indexOf("\n" + pre.drop(1) + "}", i)
                m.groupValues[1] to if (b.substring(i, lineEnd(i)).trimEnd().endsWith("{") && close > 0) b.substring(i, close) else part(i)
            }
            fun uses(text: String, seen: Set<String>): Set<String> {
                val words = Regex("(?<![.\\w])\\w+").findAll(text).map { it.value }.toSet()
                val called = words.filter { it in functions && it !in seen && Regex("(?<![.\\w])$it\\s*[({]|::$it\\b").containsMatchIn(text) }
                return words.filter { it in fields }.toSet() + called.flatMap { uses(functions.getValue(it), seen + it) }
            }
            val starts = Regex("${pre}init \\{", RegexOption.MULTILINE).findAll(b).map { it.range.first to b.substring(it.range.first, end(b, b.indexOf('{', it.range.first))) } +
                fields.values.map { it to part(it) }.filter { Regex("\\b(launch|stateIn|collect|async)\\b").containsMatchIn(it.second) }
            for ((at, text) in starts) uses(text, emptySet()).filter { fields.getValue(it) > at && !Regex("va[lr] $it\\b").containsMatchIn(text) }.forEach { found += "${c.groupValues[2]}.$it" }
        }
        return found
    }

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    @Test
    fun `what a class starts while it is made uses no field made after it`() {
        val sources = (listOf(File(root, "app"), File(root, "tv")) + File(root, "core").listFiles().orEmpty()).map { File(it, "src/main/java") }.filter { it.isDirectory }
            .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" } }
        val found = sources.flatMap { tooLate(it.readText()) }.toSet()
        assertEquals(emptySet<String>(), found - sameName, "stands below the block that uses it: move it above")
        assertEquals(emptySet<String>(), sameName - found, "no longer needs its exception")
    }

    @Test
    fun `it is found - in the block itself, through a function, and in a field that starts something`() {
        fun of(text: String) = tooLate("class A(\n    val x: Int,\n) : B() {\n$text\n}\n")
        assertEquals(setOf("A._asked"), of("    init {\n        scope.launch { on.collect { _asked.value = null } }\n    }\n\n    private val _asked = flow()"))
        assertEquals(setOf("A.late"), of("    init {\n        scope.launch { go() }\n    }\n\n    private fun go() {\n        late.clear()\n    }\n\n    private val late = HashMap()"))
        assertEquals(setOf("A.late"), of("    val s = a.map { late }.stateIn(scope)\n\n    private val late = 1"))
        assertEquals(emptySet<String>(), of("    private val _asked = flow()\n\n    init {\n        scope.launch { on.collect { _asked.value = null } }\n    }"))
    }
}
