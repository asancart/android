package io.github.asancart.android.ui.profile

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.input.KeyboardType
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.ui.home.ProfileCard
import io.github.asancart.android.ui.theme.AsancartTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProfileScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private fun text(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    /** REQ-APP-030: removing drops the queue, so the question says how many deposits are lost with it. */
    @Test
    fun theRemovalQuestionSaysWhatIsLost() {
        val p = Profile(id = "p1", name = "main", target = ApiTarget.platform("https://api.example.test"))
        val card = ProfileCard(
            id = p.id, name = p.name, isPlatform = true, shopName = null, host = p.target.host, enabled = false, blockers = emptySet(), queueLength = 3,
            boundCards = emptyList(), setupFinished = false, paired = false, revoked = false, credentialLost = false, lastSmsAt = null, lastSignalAt = null,
        )
        rule.setContent { AsancartTheme(dark = false) { ProfileScreen(p, card, null, null, null, 2, ProfileActions()) } }
        rule.onNodeWithText(text(R.string.remove_profile)).performScrollTo().performClick()
        rule.onNode(hasText(text(R.string.remove_ask_queue, "۳"), substring = true)).assertIsDisplayed()
        rule.onNode(hasText(text(R.string.remove_ask_unparsed, "۲"), substring = true)).assertIsDisplayed()
    }

    /** Any other type lets a keyboard learn the code and suggest it later. */
    @Test
    fun theKeyboardTreatsTheCodeAsAPassword() {
        assertEquals(KeyboardType.Password, CODE_KEYBOARD.keyboardType)
        assertEquals(false, CODE_KEYBOARD.autoCorrectEnabled)
    }
}
