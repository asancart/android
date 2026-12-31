package io.github.asancart.android.core.template

import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.fixtures.ParserTemplateFixtures
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every `parser-templates` fixture, cross-bank negative and reference pair, on the JVM (REQ-PT-040).
 * The fixtures are private (Asancart documents): `scripts/sync-parser-templates.sh` copies them
 * locally; without them this test is skipped.
 */
class ParserTemplateFixturesTest {
    private val suite = ParserTemplateFixtures { name ->
        val url = javaClass.classLoader.getResource("parser-templates/$name") ?: error("missing fixture file $name")
        url.readText()
    }

    @Test
    fun `all fixtures pass and the engine agrees with the reference on every pair`() {
        assumeTrue("fixtures not synced (scripts/sync-parser-templates.sh)", javaClass.classLoader.getResource("parser-templates/oracle.json") != null)
        val report = suite.run(DefaultTemplateEngine())
        println(report)
        assertTrue(report.failures.isEmpty(), report.toString())
        assertTrue(report.banks >= 15)
        assertTrue(report.templates >= 38)
        assertEquals(suite.banks.sumOf { it.fixtures.size }, report.fixturesTotal)
        assertEquals(report.fixturesTotal, report.fixturesPassed)
        assertTrue(report.negativesTotal > 0)
        assertEquals(report.negativesTotal, report.negativesPassed)
        assertTrue(report.oraclePairsTotal >= report.templates * report.fixturesTotal)
        assertEquals(report.oraclePairsTotal, report.oraclePairsAgreeing)
    }

    @Test
    fun `no official template comes near the limits, on the longest SMS either`() {
        assumeTrue("fixtures not synced (scripts/sync-parser-templates.sh)", javaClass.classLoader.getResource("parser-templates/oracle.json") != null)
        val templates = suite.banks.flatMap { it.templates }
        val sizes = templates.associate { it.name to PortableRegex.compile(it.pattern, it.flags).size!! }
        println("largest: ${sizes.entries.sortedByDescending { it.value }.take(3)}")
        assertTrue(sizes.values.max() * 5 < BoundedMatcher.MAX_SIZE)
        val texts = suite.banks.flatMap { it.fixtures }.map { it.smsText.trimEnd() }.flatMap { listOf((it + "\n").repeat(20).take(1000), it + "1".repeat((1000 - it.length).coerceAtLeast(0))) }
        assertTrue(texts.any { it.length == 1000 })
        val steps = templates.associate { t ->
            val regex = PortableRegex.compile(t.pattern, t.flags)
            t.name to texts.maxOf { regex.steps(Normalizer.normalizeText(it, t.normalize)) }
        }
        println("most steps: ${steps.entries.sortedByDescending { it.value }.take(3)} of ${BoundedMatcher.MAX_STEPS}")
        assertTrue(steps.values.max() * 20 < BoundedMatcher.MAX_STEPS)
    }
}
