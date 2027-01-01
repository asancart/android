package io.github.asancart.android.ui

import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.MainActivity
import io.github.asancart.android.R
import io.github.asancart.android.TestApp
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.ui.components.AcField
import io.github.asancart.android.ui.home.ProfileCard
import io.github.asancart.android.ui.home.TestSignal
import io.github.asancart.android.ui.home.TestState
import io.github.asancart.android.ui.theme.AsancartTheme
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** T10.58: what a screen reader gets of each screen, through the real activity. */
@RunWith(RobolectricTestRunner::class)
class ScreensAccessibilityTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val container get() = (RuntimeEnvironment.getApplication() as AsancartApp).container
    private val profile get() = container.profiles.profiles.value.first()

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

    private fun tap(t: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty() }
        val n = rule.onAllNodesWithText(t).onFirst()
        runCatching { n.performScrollTo() }
        n.performClick()
    }

    private fun tap(id: Int, vararg args: Any) = tap(text(id, *args))

    private fun back() {
        rule.waitForIdle()
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    /** The screen that is up says [pane], has [title] as a heading, and nothing on it is too small to hit. */
    private fun screen(pane: String, title: String = pane) {
        fun panes() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).fetchSemanticsNodes().map { it.config[SemanticsProperties.PaneTitle] }
        rule.waitUntil(10_000) { panes() == listOf(pane) }
        val headings = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).fetchSemanticsNodes().map { n -> n.config[SemanticsProperties.Text].joinToString() }
        assertTrue("$title in $headings", title in headings)
        val least = 48 * rule.activity.resources.displayMetrics.density - 1
        for (n in rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()) {
            val b = n.touchBoundsInRoot
            // One that is cut by the edge of the list shows only a part.
            if (n.boundsInRoot.height < n.size.height - 1) continue
            assertTrue("$pane: ${n.config} is ${b.width} x ${b.height}", b.height >= least && b.width >= least)
            // The touch area reaches past a small element where there is room; a choice is that high itself.
            if (n.config.getOrNull(SemanticsProperties.Role) in setOf(Role.Tab, Role.RadioButton)) assertTrue("$pane: ${n.config} is ${n.size.height} high", n.size.height >= least)
        }
    }

    @Test
    fun everyScreenSaysItsNameAndHasItAsAHeading() {
        container.crashReports.markAsked()
        screen(text(R.string.welcome_title))
        tap(R.string.welcome_start)
        screen(text(R.string.setup_target_title))
        tap(R.string.setup_continue)
        screen(text(R.string.pair_title))
        rule.field(text(R.string.pair_code)).performTextInput(StubDeviceApi.SAMPLE_PAIRING_CODE)
        tap(R.string.pair_button)
        screen(text(R.string.connected_title))
        tap(R.string.setup_continue)
        screen(text(R.string.checklist_title, profile.name))
        tap("بانک ملی")
        screen(text(R.string.listener_new))
        back()
        tap(R.string.blocker_sms_open)
        screen(text(R.string.permissions_title))
        back()
        tap(R.string.checklist_later)
        screen(text(R.string.nav_home), text(R.string.app_name))
        tap(profile.name)
        screen(profile.name)
        back()
        container.captureStore.insertUnparsed(UnparsedSms("u1", profile.id, "700717", "paid\n2,500,000", Instant.now(), UnparsedReason.NO_TEMPLATE_MATCHED, null, emptyList()))
        container.capture.refreshQueueSizes()
        // The count on the tab says what it counts.
        rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(text(R.string.nav_unparsed_count, "۱"))).fetchSemanticsNodes().isNotEmpty() }
        tap(R.string.nav_activity)
        screen(text(R.string.activity_title))
        tap(text(R.string.activity_tab_unparsed) + " ۱")
        tap("2,500,000")
        screen(text(R.string.unparsed_title))
        back()
        tap(R.string.nav_templates)
        screen(text(R.string.templates_title))
        tap(R.string.templates_new)
        screen(text(R.string.templates_new))
        back()
        tap(R.string.nav_settings)
        screen(text(R.string.settings_title))
        tap(R.string.logs_title)
        screen(text(R.string.logs_title))
    }
}

@RunWith(RobolectricTestRunner::class)
class PartsAccessibilityTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun compose(v: View): View? = if (v.accessibilityNodeProvider != null) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { compose(g.getChildAt(it)) } }

    /** What Android's accessibility services get, each with the texts of the parts that can't be reached by themselves. */
    private fun nodes(): List<AccessibilityNodeInfo> {
        val ids = rule.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes().map { it.id }
        return rule.runOnUiThread<List<AccessibilityNodeInfo>> { read(ids) }
    }

    private fun read(ids: List<Int>): List<AccessibilityNodeInfo> {
        val p = compose(rule.activity.window.decorView)!!.accessibilityNodeProvider
        return ids.mapNotNull { p.createAccessibilityNodeInfo(it) }.filter { !it.text.isNullOrEmpty() || it.isEditable }
    }

    @Test
    fun aFieldSaysItsLabelOnceItsTextAndItsError() {
        var error by mutableStateOf<String?>(null)
        rule.setContent { AsancartTheme(dark = false) { Column { AcField("LABEL", "typed", {}, help = "HELP", error = error) } } }
        rule.waitForIdle()
        // One element: the label and the help are in it, and it is still a field with what was typed.
        val own = rule.field("LABEL").fetchSemanticsNode().config
        assertEquals(listOf("LABEL", "HELP"), own[SemanticsProperties.Text].map { it.text })
        assertEquals("typed", own[SemanticsProperties.EditableText].text)
        var all = nodes()
        assertEquals(1, all.count { it.text.toString() == "LABEL" })
        val field = all.single { it.isEditable }
        assertEquals("typed" to "android.widget.EditText", field.text.toString() to field.className)
        assertTrue(field.isScreenReaderFocusable && all.none { it.text.toString() in setOf("LABEL", "HELP") && it.isScreenReaderFocusable })

        error = "WRONG"
        rule.waitForIdle()
        all = nodes()
        assertEquals("WRONG", all.single { it.isEditable }.error.toString())
        assertTrue(all.none { it.text.toString() == "HELP" })
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, all.single { it.text.toString() == "WRONG" }.liveRegion)
        // The label belongs to the field for a finger too.
        rule.onNodeWithText("LABEL").performClick()
    }

    @Test
    fun everyStepOfTheTestSignalIsSaid() {
        var state by mutableStateOf<TestState?>(null)
        rule.setContent { AsancartTheme(dark = false) { Column { TestSignal(ProfileCard("p", "p", true, "shop", "host", enabled = true, blockers = emptySet(), queueLength = 0, boundCards = emptyList(), setupFinished = true, test = state)) {} } } }
        val said = { rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text).orEmpty().size } }
        rule.waitForIdle()
        assertEquals(emptyList<Int>(), said())
        for ((s, lines) in listOf(TestState.Busy to 1, TestState.Ok(Instant.EPOCH, 42) to 2, TestState.Failed(SendError.Unreachable("x")) to 2, TestState.NotSent(Beat.Why.REVOKED) to 2)) {
            state = s
            rule.waitForIdle()
            assertEquals("$s: title and body as one", listOf(lines), said())
        }
    }
}
