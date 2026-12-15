package io.github.asancart.android.capture

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.PortableRegex
import io.github.asancart.android.core.template.TemplateStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T4.30, REQ-DEV-058 (T2.74) on the device's ICU: `^(?:a(?:b?){1})+$` on `a` × 1,000 matches, as in
 * the admin engine (the JDK needs a 32 MB stack for it, `:core:test`); 1,001 units are NO_MATCH
 * without running the pattern. ICU keeps its backtrack stack on the heap, so the app needs no thread.
 */
@RunWith(AndroidJUnit4::class)
class TextCapDeviceTest {
    private val pattern = "^(?:a(?:b?){1})+$"

    @Test
    fun theT274PatternMatchesOnIcuAndTheCapStopsItAt1001() {
        val re = PortableRegex.compile(pattern)
        assertNotNull(re.matchWhole("a".repeat(1000)))
        assertNull(re.matchWhole("a".repeat(999) + "c"))
        // Past the cap ICU still matches (no stack overflow); the engine doesn't run it (logged, not asserted).
        val t0 = System.nanoTime()
        val far = re.matchWhole("a".repeat(5000)) != null
        Log.i("AsancartTextCap", "API ${Build.VERSION.SDK_INT}: ICU $pattern on a x 5000: $far in ${(System.nanoTime() - t0) / 1_000_000} ms")

        val engine = DefaultTemplateEngine()
        val ignore = ParserTemplate(name = "x-ignore", senderPatterns = listOf("Bank X"), pattern = pattern, direction = Direction.Fixed(deposit = false), priority = 10)
        assertEquals(TemplateStatus.IGNORED, engine.run(ignore, "a".repeat(1000)).status)
        val over = engine.run(ignore, "a".repeat(1001))
        assertEquals(TemplateStatus.NO_MATCH, over.status)
        assertTrue(over.textTooLong)
    }
}
