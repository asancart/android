package io.github.asancart.android.ui.activity

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.asancart.android.R
import io.github.asancart.android.capture.SentReport
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.sending.SendAgain
import io.github.asancart.android.ui.theme.AsancartTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** T4.73: the button in Activity asks first, and is there only when it can do something. */
@RunWith(RobolectricTestRunner::class)
class SendAgainTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int) = rule.activity.getString(id)

    private fun shown(id: Int) = rule.onAllNodesWithText(text(id)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theButtonAsksAndSendsOnceAndRestsWhileItRuns() {
        var state by mutableStateOf(SendAgain.NOTHING)
        var sent = 0
        rule.setContent {
            AsancartTheme(dark = false) {
                ActivityScreen(
                    ActivityTab.SENT, {}, emptyList(), {}, {},
                    sent = listOf(SentReport("r", "p", 1_000, Instant.EPOCH, ReportResult.Outcome.ACCEPTED, null, Instant.EPOCH)),
                    again = state, onSendAgain = { sent++ },
                )
            }
        }
        rule.waitForIdle()
        assertTrue(!shown(R.string.activity_send_again))
        state = SendAgain.POSSIBLE
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.activity_send_again)).performClick()
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        rule.waitForIdle()
        assertEquals(0, sent)
        rule.onNodeWithText(text(R.string.activity_send_again)).performClick()
        rule.onNodeWithText(text(R.string.send_again_yes)).performClick()
        rule.waitForIdle()
        assertEquals(1, sent)
        assertTrue(!shown(R.string.send_again_ask))
        state = SendAgain.RUNNING
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.activity_sending_again)).assertIsNotEnabled()
    }
}
