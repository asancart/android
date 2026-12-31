package io.github.asancart.android.capture

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.TemplateStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** T4.51: no template holds up the reading of SMS, on the phone's own processor. The first of these never ends in ICU. */
@RunWith(AndroidJUnit4::class)
class SlowTemplateDeviceTest {
    private val any = "[\\s\\S]*"

    @Test(timeout = 120_000)
    fun everyPatternEndsInAShortTime() {
        val patterns = mapOf(
            "^$any\\d+$any(?<amount>[\\d,]+)$any\\d+$any\\d+$any\\d+$any\\d+${any}X$" to false,
            "^${any.repeat(240)}(?<amount>\\d)X$" to false,
            "^${"[\\s\\S]{0,60}".repeat(24)}(?<amount>\\d)X$" to false,
            "^$any${"(?=${any}1)".repeat(20)}(?<amount>X)$" to true,
        )
        for ((pattern, givesUp) in patterns) {
            val t = ParserTemplate(name = "t", senderPatterns = listOf("1"), pattern = pattern, direction = Direction.Fixed(deposit = true), priority = 1)
            val engine = DefaultTemplateEngine()
            val start = SystemClock.elapsedRealtime()
            val r = engine.run(t, "1".repeat(1000))
            val ms = SystemClock.elapsedRealtime() - start
            Log.i("AsancartFixtures", "API ${Build.VERSION.SDK_INT}: ${pattern.length} characters, gave up ${r.gaveUp}: $ms ms")
            assertEquals(TemplateStatus.NO_MATCH to givesUp, r.status to r.gaveUp)
            assertTrue("$ms ms", ms < 10_000)
        }
    }
}
