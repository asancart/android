package io.github.asancart.android.core.template

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * REQ-DEV-058 (T2.74): a normalized text (REQ-DEV-050) over 1,000 UTF-16 units is NO_MATCH for every
 * template without running the pattern; at 1,000 the pattern runs. And the JDK stack: these JVM
 * tests run on threads with a 32 MB stack (`core/build.gradle.kts`, `-Xss32m`), so the JDK matches
 * where the admin engine and ICU do: `^(?:a(?:b?){1})+$` on `a` × 1,000 overflowed a cold JDK
 * at 1 MB (docs-14).
 */
class TextCapTest {
    private val engine = DefaultTemplateEngine()

    private fun t(pattern: String, direction: Direction = Direction.Fixed(deposit = true), name: String = "x-deposit") =
        ParserTemplate(name = name, senderPatterns = listOf("Bank X"), pattern = pattern, direction = direction, priority = 10)

    private val digits = t("^x*(?<amount>\\d+)$")

    @Test
    fun `1,000 units run the pattern, 1,001 are NO_MATCH unrun`() {
        val at = engine.run(digits, "x".repeat(995) + "12345")
        assertEquals(TemplateStatus.DEPOSIT, at.status)
        assertEquals(12_345L, at.amount)
        assertFalse(at.textTooLong)

        val over = engine.run(digits, "x".repeat(996) + "12345")
        assertEquals(TemplateStatus.NO_MATCH, over.status)
        assertTrue(over.textTooLong)
        assertFalse(over.matched)
        assertEquals(null, over.amount)
        // An ignore template that takes any text doesn't take it either: every template, every direction.
        val anything = t("^[\\s\\S]*$", Direction.Fixed(deposit = false), "x-ignore")
        assertEquals(TemplateStatus.IGNORED, engine.run(anything, "a".repeat(1000)).status)
        assertEquals(TemplateStatus.NO_MATCH, engine.run(anything, "a".repeat(1001)).status)
        assertTrue(engine.run(anything, "a".repeat(5000)).textTooLong)
    }

    @Test
    fun `the cap counts the normalized text in UTF-16 units`() {
        val anything = t("^[\\s\\S]*$", Direction.Fixed(deposit = false))
        // Spaces the whitespace step drops don't count.
        assertEquals(TemplateStatus.IGNORED, engine.run(anything, "a".repeat(1000) + "   ").status)
        assertEquals(TemplateStatus.IGNORED, engine.run(anything, "a".repeat(500) + "\n\n\n" + "a".repeat(499)).status)
        // A character outside the BMP is U+FFFD after normalization: one unit, not two.
        assertEquals(TemplateStatus.IGNORED, engine.run(anything, "a".repeat(999) + "😀").status)
        assertTrue(engine.run(anything, "a".repeat(1000) + "😀").textTooLong)
        // Persian text: one unit a letter, a ZWNJ one more.
        assertEquals(TemplateStatus.IGNORED, engine.run(anything, "واریز‌".repeat(166) + "abcd").status)
        assertTrue(engine.run(anything, "واریز‌".repeat(166) + "abcde").textTooLong)
    }

    @Test
    fun `sender and compile steps come first, as in the admin engine`() {
        val long = "a".repeat(1001)
        assertEquals(TemplateStatus.SENDER_MISMATCH, engine.run(digits, long, sender = "Bank Y").status)
        val bad = t("^(?<amount>\\d+$")
        val r = engine.run(bad, long)
        assertEquals(TemplateStatus.INVALID_TEMPLATE, r.status)
        assertFalse(r.textTooLong)
    }

    @Test
    fun `a set over the cap has no winner and every result says why`() {
        val set = engine.runSet(listOf(digits, t("^[\\s\\S]*$", Direction.Fixed(deposit = false), "x-ignore")), "1".repeat(1001))
        assertEquals(null, set.outcome)
        assertTrue(set.results.all { it.status == TemplateStatus.NO_MATCH && it.textTooLong })
    }

    @Test
    fun `the T2-74 pattern on a x 1,000 matches on the JVM as in the admin engine and ICU`() {
        val p = "^(?:a(?:b?){1})+$"
        assertNotNull(PortableRegex.compile(p).matchWhole("a".repeat(1000)))
        assertEquals(null, PortableRegex.compile(p).matchWhole("a".repeat(999) + "c"))
        val ignore = t(p, Direction.Fixed(deposit = false))
        assertEquals(TemplateStatus.IGNORED, engine.run(ignore, "a".repeat(1000)).status)
        assertEquals(TemplateStatus.NO_MATCH, engine.run(ignore, "a".repeat(999) + "c").status)
        assertTrue(engine.run(ignore, "a".repeat(1001)).textTooLong)
    }
}
