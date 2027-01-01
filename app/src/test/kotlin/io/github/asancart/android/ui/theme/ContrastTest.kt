package io.github.asancart.android.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** WCAG 2.2 AA on the app's own colours (REQ-BRAND-002, T10.58): text 4.5:1, the edge of a control 3:1. */
class ContrastTest {
    private fun contrast(a: Color, b: Color): Float {
        val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (light + 0.05f) / (dark + 0.05f)
    }

    private fun check(name: String, least: Float, a: Color, b: Color) = contrast(a, b).let { assertTrue("$name is $it, least $least", it >= least) }

    @Test
    fun textAndControlsCanBeSeenInBothThemes() {
        for ((theme, c) in listOf("light" to LightAcColors, "dark" to DarkAcColors)) {
            for ((on, back) in listOf("bg" to c.bg, "surface" to c.surface, "surface2" to c.surface2)) {
                check("$theme: control on $on", 3f, c.control, back)
                check("$theme: ink on $on", 4.5f, c.ink, back)
                check("$theme: muted on $on", 4.5f, c.muted, back)
                check("$theme: brand text on $on", 4.5f, c.primaryText, back)
            }
            for (tone in Tone.entries) check("$theme: pill $tone", 4.5f, c.toneColor(tone), c.pillFill(tone))
            for (tone in Tone.entries) check("$theme: message $tone", 4.5f, c.toneColor(tone), c.surface)
            check("$theme: main button", 4.5f, c.onPrimary, c.primary)
            check("$theme: count on a tab", 4.5f, c.surface, c.bad)
        }
    }
}
