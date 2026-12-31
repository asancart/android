package io.github.asancart.android.core.template

import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The app's own matcher finds what `java.util.regex` finds, and no pattern holds it up (T4.51, qa-91). */
class BoundedMatcherTest {
    /** Patterns of the dialect, by chance; many are refused, as the dialect refuses them. */
    private class Patterns(private val r: Random) {
        private var names = ArrayDeque(NAMES)

        fun next(): String {
            names = ArrayDeque(NAMES)
            return "^" + either(3) + "$"
        }

        private fun either(depth: Int): String = List(if (r.nextInt(5) == 0) 2 else 1) { sequence(depth) }.joinToString("|")

        private fun sequence(depth: Int) = (0..r.nextInt(4)).joinToString("") { item(depth) + quantifier() }

        private fun item(depth: Int): String = when (if (depth == 0) r.nextInt(6) else r.nextInt(15)) {
            0, 1 -> "ab1 k".random(r).toString()
            2 -> listOf(".", "\\d", "\\D", "\\s", "\\S", "\\n", "\\u0061", "\\.", "^", "$").random(r)
            3, 4 -> listOf("[ab]", "[^a]", "[a-k]", "[^\\d]", "[\\s\\S]", "[\\D]", "[1a-]", "[^b-k\\s]").random(r)
            5 -> "a"
            6 -> "(${either(depth - 1)})"
            7, 8 -> "(?:${either(depth - 1)})"
            9 -> "(?=${either(depth - 1)})"
            10 -> "(?!${either(depth - 1)})"
            else -> names.removeFirstOrNull()?.let { "(?<$it>${either(depth - 1)})" } ?: "b"
        }

        private fun quantifier(): String = if (r.nextInt(2) == 0) "" else listOf("*", "+", "?", "{2}", "{1,}", "{0,2}", "{1}", "{1,3}", "{2,4}", "{2,}", "{0}").random(r) + if (r.nextInt(4) == 0) "?" else ""
    }

    @Test
    fun `it agrees with the platform on random patterns and texts, groups too`() {
        val r = Random(51)
        val patterns = Patterns(r)
        var compared = 0
        var matched = 0
        var grouped = 0
        while (compared < 400_000) {
            val source = patterns.next()
            val flags = listOf("", "", "i", "s", "is").random(r)
            val regex = try {
                PortableRegex.compile(source, flags)
            } catch (_: PortableRegex.InvalidPattern) {
                continue
            }
            repeat(20) {
                // Also Persian letters, a character outside the BMP and halves of one; often with a line break at the end.
                val text = List(r.nextInt(9)) { if (r.nextInt(12) == 0) RARE.random(r) else "aabbk1 \nAKx".random(r).toString() }.joinToString("") + if (r.nextInt(8) == 0) "\n" else ""
                val expected = regex.matchWithPlatform(text)?.named
                assertEquals(expected, regex.matchWhole(text)?.named, "$source flags $flags on ${text.replace("\n", "\\n")}")
                compared++
                if (expected != null) matched++
                if (expected?.values?.any { it != null } == true) grouped++
            }
        }
        println("compared $compared, matched $matched, with groups $grouped")
        assertTrue(matched > 20_000 && grouped > 2_000)
    }

    @Test
    fun `it gives the way that the platform takes first, and the last one of what repeats`() {
        fun groups(pattern: String, text: String, flags: String = "") = PortableRegex.compile(pattern, flags).let { p ->
            p.matchWhole(text)?.named.also { assertEquals(p.matchWithPlatform(text)?.named, it, pattern) }
        }
        assertEquals(mapOf("amount" to "12", "kind" to "3"), groups("^(?<amount>\\d+)(?<kind>\\d)$", "123"))
        assertEquals(mapOf("amount" to "1", "kind" to "23"), groups("^(?<amount>\\d+?)(?<kind>\\d+)$", "123"))
        assertEquals(mapOf("amount" to "ab", "kind" to "c"), groups("^(?<amount>a|ab)(?<kind>c|bcd)$", "abc"))
        assertEquals(mapOf("amount" to null, "kind" to "b"), groups("^(?:(?<amount>a)|(?<kind>b))$", "b"))
        assertEquals(mapOf("amount" to "aaa", "kind" to "a"), groups("^(?<amount>a{2,3})(?<kind>a{0,2})$", "aaaa"))
        assertEquals(mapOf("amount" to "aa", "kind" to "aa"), groups("^(?<amount>a{2,3}?)(?<kind>a{0,2})$", "aaaa"))
        assertEquals(mapOf("amount" to "k\n"), groups("^(?=K.)(?<amount>[^a]+)$", "k\n", "is"))
        // The lookahead matches at two places, and the way behind it is given up at the first.
        assertEquals(mapOf("amount" to "1"), groups("^[ab]*(?=([ab])*1)[ab]?(?<amount>\\d)1$", "ab11"))
        assertFailsWith<PortableRegex.DialectViolation> { PortableRegex.compile("^(?=(?<amount>a))a$") }
        assertFailsWith<PortableRegex.DialectViolation> { PortableRegex.compile("^(?:(?<amount>a))+$") }
    }

    private val sms = "\u0628\u0627\u0646\u06A9\n\u0627\u0646\u062A\u0642\u0627\u0644: 1,250,000 \u0631\u06CC\u0627\u0644 \u0628\u0647 \u062D\u0633\u0627\u0628 0302***9007\n\u0645\u0627\u0646\u062F\u0647: 48,730,250\n1405/10/10 12:31\n993218841726\n096444"

    /** A slow one takes hours in `java.util.regex`. */
    @Test
    fun `no pattern takes long, on the longest text either`() {
        val any = "[\\s\\S]*"
        val slow = listOf(
            "^$any\\d+$any(?<amount>[\\d,]+)$any\\d+$any\\d+$any\\d+$any\\d+${any}X$",
            "^${"\\d*".repeat(400)}x$",
            "^${any.repeat(240)}X$",
            "^${"[\\s\\S]{0,60}".repeat(24)}X$",
            "^(?!${any}Z${any}Z)${any}\\d*${any}\\d*X$",
        )
        for (p in slow) {
            val regex = PortableRegex.compile(p)
            for (text in listOf(sms, "1".repeat(1000), (sms + "\n").repeat(9).take(1000))) {
                val ms = measureTimeMillis { assertNull(regex.matchWhole(text)) }
                assertTrue(ms < 2_000, "${p.take(40)} took $ms ms")
                println("${p.take(30)} size ${regex.size} on ${text.length}: $ms ms")
            }
        }
        assertEquals("0", PortableRegex.compile(slow[0].replace("X$", "$")).matchWhole(sms)!!["amount"]?.take(1)?.let { "0" })
    }

    @Test
    fun `what a user would write stays far below the limits`() {
        val long = (sms + "\n").repeat(9).take(1000)
        val written = mapOf(
            "made from an SMS" to CustomTemplateForm.from("1", sms).pattern,
            "made from an SMS of 1,000 characters" to CustomTemplateForm.from("1", long).pattern,
            "five gaps" to "^[\\s\\S]*?\u0627\u0646\u062A\u0642\u0627\u0644:? ?(?<amount>[\\d,]+)[\\s\\S]*\u062D\u0633\u0627\u0628[\\s\\S]*\\d{4}[\\s\\S]*\u0645\u0627\u0646\u062F\u0647[\\s\\S]*$",
            "two lookaheads for any place" to "^(?=[\\s\\S]*\u0645\u0627\u0646\u062F\u0647)(?![\\s\\S]*(?:\u0631\u0645\u0632|\u06A9\u062F))[\\s\\S]*?(?<amount>[\\d,]{4,20})[\\s\\S]*$",
        )
        for ((name, pattern) in written) {
            val regex = PortableRegex.compile(pattern)
            val steps = listOf(sms, long, "1".repeat(1000), "\u0645\u0627\u0646\u062F\u0647 ".repeat(166)).maxOf(regex::steps)
            println("custom, $name: ${regex.size} instructions of ${BoundedMatcher.MAX_SIZE}, $steps steps of ${BoundedMatcher.MAX_STEPS}")
            assertTrue(regex.size!! * 2 < BoundedMatcher.MAX_SIZE && steps * 20 < BoundedMatcher.MAX_STEPS, name)
        }
    }

    @Test
    fun `what would still take too long gives up at a fixed step, and the engine says so`() {
        val big = "^(?<amount>\\d+)(?:(?:[ab]{100}){100})?$"
        assertNull(PortableRegex.compile(big).size)
        assertFailsWith<PortableRegex.GaveUp> { PortableRegex.compile(big).matchWhole("1") }
        val far = "^[\\s\\S]*${"(?=[\\s\\S]*1)".repeat(20)}(?<amount>X)$"
        for (p in listOf(big, far)) {
            val t = ParserTemplate(name = "t", senderPatterns = listOf("1"), pattern = p, direction = Direction.Fixed(deposit = true), priority = 1)
            var r: TemplateResult? = null
            val ms = measureTimeMillis { r = DefaultTemplateEngine().run(t, "1".repeat(1000)) }
            assertEquals(TemplateStatus.NO_MATCH to true, r!!.status to r!!.gaveUp, p.take(40))
            assertTrue(ms < 3_000, "$ms ms")
        }
        assertNotNull(PortableRegex.compile("^\\d{1,1000}$").matchWhole("1".repeat(1000)))
        // Reading it would take as much stack.
        assertNull(PortableRegex.compile("^" + "(".repeat(900) + "1" + ")".repeat(900) + "$").size)
    }

    private companion object {
        val NAMES = listOf("amount", "sign", "kind")
        val RARE = listOf("\uD83D\uDE00", "\uD83D", "\uDE00", "\u0645", "\u06F1", "\u212A", "\u2028", "\r")
    }
}
