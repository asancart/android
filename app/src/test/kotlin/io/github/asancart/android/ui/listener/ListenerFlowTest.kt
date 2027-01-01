package io.github.asancart.android.ui.listener

import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.MainActivity
import io.github.asancart.android.R
import io.github.asancart.android.TestApp
import io.github.asancart.android.capture.InboxSms
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.StoredTemplate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** T4.23, T4.44 through the real activity: Card Bindings from the setup checklist and the Profile screen. */
@RunWith(RobolectricTestRunner::class)
class ListenerFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val app get() = RuntimeEnvironment.getApplication() as TestApp
    private val container get() = (app as AsancartApp).container
    private val profile get() = container.profiles.profiles.value.first()
    private val now = System.currentTimeMillis()

    /** Two senders, as the bank's official templates list them; they are not equal by REQ-DEV-051. */
    private val melli = listOf("700717", "+98700717")

    private fun template(name: String, bank: String?, senders: List<String>, word: String, deposit: Boolean = true) =
        StoredTemplate(name, bank, 1, bank == null, ParserTemplate(name = name, senderPatterns = senders, pattern = "^$word (?<amount>[\\d,]+)\\nbalance [\\d,]+$", direction = Direction.Fixed(deposit), priority = 10))

    @Before
    fun setUp() {
        container.crashReports.markAsked()
        runBlocking {
            container.capture.idle()
            container.captureStore.replaceTemplates(
                listOf(template("melli-account", "melli", melli, "deposit"), template("melli-otp", "melli", melli, "code", deposit = false), template("mellat-account", "mellat", listOf("Bank Mellat"), "deposit")),
            )
            container.capture.refreshQueueSizes()
            container.capture.idle()
        }
        app.inbox = listOf(
            InboxSms(1, "Mother", "hello", now - 5_000),
            InboxSms(2, "+98700717", "deposit 2,500,000\nbalance 99,999,111", now - 4_000),
            InboxSms(3, "+98700717", "code 55,555\nbalance 1", now - 3_000),
        )
    }

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

    /** The last text on the screen is in the message when it never comes. */
    private fun await(t: String) = try {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty() }
    } catch (e: ComposeTimeoutException) {
        throw AssertionError("no «$t» on: " + rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes().joinToString(" | ") { it.config[SemanticsProperties.Text].joinToString() }, e)
    }

    private fun await(id: Int, vararg args: Any) = await(text(id, *args))

    private fun tap(t: String) {
        await(t)
        val n = rule.onAllNodesWithText(t).onFirst()
        runCatching { n.performScrollTo() }
        n.performClick()
    }

    private fun tap(id: Int, vararg args: Any) = tap(text(id, *args))

    private fun back() {
        rule.waitForIdle()
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    private val secure get() = rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun toChecklist() {
        tap(R.string.welcome_start)
        tap(R.string.setup_continue)
        await(R.string.pair_title)
        rule.onNodeWithContentDescription(text(R.string.pair_code)).performTextInput(StubDeviceApi.SAMPLE_PAIRING_CODE)
        tap(R.string.pair_button)
        await(R.string.connected_title)
        tap(R.string.setup_continue)
        await(R.string.checklist_step_listeners)
    }

    @Test
    fun fromTheChecklistToAProfileThatIsOn() {
        toChecklist()
        await(R.string.checklist_done, "۰")
        tap("بانک ملی")
        // Suggested from the inbox, checked on the deposit and not on the newer code SMS.
        await("\u2066+98700717\u2069")
        await(R.string.listener_sender_count, "۲")
        await(R.string.listener_check_ok)
        rule.onNodeWithText("۲٬۵۰۰٬۰۰۰ ریال").performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithText("hello", substring = true).fetchSemanticsNodes().let { assertTrue("only the bank's SMS", it.isEmpty()) }
        assertTrue("an SMS with its balance stays out of the app switcher", secure)
        tap(R.string.listener_save)
        await(R.string.listener_ready)
        assertFalse(secure)
        assertEquals(listOf(CardBinding("+98700717", "melli-account", listOf("ck_melli_4821"))), profile.cardBindings)

        shadowOf(app).grantPermissions(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
        rule.activityRule.scenario.recreate()
        await(R.string.checklist_step_test)
        val switch = text(R.string.profile_switch_label, profile.name)
        rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(switch)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription(switch).performScrollTo().assertIsOff().performClick()
        rule.waitUntil(5_000) { profile.enabled }
        rule.onNodeWithContentDescription(switch).assertIsOn()
        container.fileLog.flush()
        val log = container.fileLog.files().joinToString("") { it.readText() }
        assertTrue("binding_saved" in log)
        assertFalse("99,999,111" in log || "2,500,000" in log || "ck_melli" in log)
    }

    @Test
    fun aTypedSenderAndNothingChosenYet() {
        app.inbox = null
        toChecklist()
        tap("بانک ملت")
        await(R.string.listener_ask_title)
        // Not chosen for the user, and not even shown before they say that they choose by hand.
        assertFalse(shows("\u2066Bank Mellat\u2069"))
        tap(R.string.listener_save)
        await(R.string.listener_error_sender)
        tap(R.string.listener_by_hand)
        await("\u2066Bank Mellat\u2069")
        await(R.string.listener_sender_by_hand)
        assertFalse(shows(text(R.string.listener_sender_suggested)))
        await(R.string.listener_foot_none)
        tap(R.string.listener_sender_other)
        tap(R.string.listener_save)
        assertTrue(profile.cardBindings.isEmpty())
        rule.onNodeWithContentDescription(text(R.string.listener_sender_field)).performScrollTo().performTextInput("9870")
        await(R.string.listener_check_none)
        tap(R.string.listener_save)
        await(R.string.listener_ready)
        assertEquals(listOf(CardBinding("9870", "mellat-account", listOf("ck_mellat_1907"))), profile.cardBindings)
    }

    private fun shows(t: String) = rule.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty()

    /** Answers the system's question. [forGood]: it isn't asked again. */
    private fun answer(granted: Boolean, forGood: Boolean = false) {
        rule.waitForIdle()
        rule.waitUntil(5_000) { shadowOf(rule.activity).lastRequestedPermission != null }
        val asked = shadowOf(rule.activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS), asked.requestedPermissions.toList())
        if (granted) shadowOf(app).grantPermissions(*asked.requestedPermissions)
        for (p in asked.requestedPermissions) shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(p, !granted && !forGood)
        @Suppress("DEPRECATION")
        rule.runOnUiThread {
            rule.activity.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, IntArray(2) { if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED })
        }
    }

    /** T4.76: a new phone. */
    @Test
    fun thePermissionComesFirstAndThenTheSenderIsSuggested() {
        val inbox = app.inbox
        app.inbox = null
        toChecklist()
        tap("بانک ملی")
        await(R.string.listener_ask_body)
        tap(R.string.perm_allow)
        app.inbox = inbox
        answer(granted = true)
        await(R.string.listener_sender_suggested)
        awaitChosen("+98700717")
        assertFalse(shows(text(R.string.listener_ask_title)))
        await(R.string.listener_foot_sender, "\u2066+98700717\u2069")
        tap(R.string.listener_save)
        rule.waitUntil(10_000) { profile.cardBindings.singleOrNull()?.sender == "+98700717" }
    }

    @Test
    fun refusedTheSenderIsChosenByHand() {
        app.inbox = null
        toChecklist()
        tap("بانک ملی")
        tap(R.string.perm_allow)
        answer(granted = false)
        // Both senders of the bank, none of them chosen or marked.
        await("\u2066700717\u2069")
        await(R.string.listener_sender_by_hand)
        assertFalse(shows(text(R.string.listener_sender_suggested)))
        await(R.string.listener_foot_none)
        await(R.string.listener_ask_body)
        tap("\u2066700717\u2069")
        awaitChosen("700717")
        tap(R.string.listener_save)
        rule.waitUntil(10_000) { profile.cardBindings.singleOrNull()?.sender == "700717" }
    }

    /** Refused for good, or locked for an app from a file: Android doesn't ask, so another question would do nothing. */
    @Test
    fun refusedForGoodThePageThatHelpsIsOffered() {
        app.inbox = null
        toChecklist()
        tap("بانک ملی")
        tap(R.string.perm_allow)
        answer(granted = false, forGood = true)
        await(R.string.listener_ask_locked)
        assertFalse(shows(text(R.string.perm_allow)))
        await("\u2066700717\u2069")
        tap(R.string.blocker_sms_open)
        await(R.string.permissions_title)
        back()
        tap("\u2066700717\u2069")
        awaitChosen("700717")
        tap(R.string.listener_save)
        rule.waitUntil(10_000) { profile.cardBindings.singleOrNull()?.sender == "700717" }
    }

    /** With the permission, but no SMS of this bank on the phone: the app can't tell either. */
    @Test
    fun withNoSmsOfTheBankNothingIsSuggested() {
        app.inbox = listOf(InboxSms(1, "Mother", "hello", now - 5_000))
        toChecklist()
        tap("بانک ملی")
        await(R.string.listener_sender_by_hand)
        assertFalse(shows(text(R.string.listener_sender_suggested)) || shows(text(R.string.listener_ask_title)))
        await(R.string.listener_foot_none)
        tap(R.string.listener_save)
        await(R.string.listener_error_sender)
        assertTrue(profile.cardBindings.isEmpty())
    }

    private fun SemanticsNodeInteraction.inView() = fetchSemanticsNode().let { it.boundsInRoot.height.toInt() >= it.size.height - 1 && it.size.height > 0 }

    /** T4.76, a phone of 320 x 533 dp: the sender that is saved stands beside the button, and one tap leads to it. */
    @Test @Config(qualifiers = "fa-rIR-ldrtl-w320dp-h485dp-port-hdpi")
    fun withTwelveCardsTheSenderIsSeenBeforeItIsSaved() {
        toChecklist()
        container.profiles.update(profile.id) { p ->
            val first = StubDeviceApi.SAMPLE_CARDS.first()
            p.copy(connection = p.connection!!.copy(cards = p.connection!!.cards + (1..10).map { first.copy(cardId = "card_x$it", cardKey = "ck_x$it", maskedNumber = "6037********${1000 + it}") }))
        }
        tap("\u20666037 •••• •••• 1009\u2069")
        val foot = text(R.string.listener_foot_sender, "\u2066+98700717\u2069")
        await(foot)
        assertTrue(rule.onNodeWithText(foot).inView())
        // The chosen Card, and the eleven others behind a button.
        assertFalse(shows("\u20666037 •••• •••• 1001\u2069"))
        tap(R.string.listener_more_cards, "۱۱")
        await("\u20666037 •••• •••• 1001\u2069")
        val sender = rule.onNodeWithText("\u2066+98700717\u2069")
        assertFalse(sender.inView())
        assertTrue(rule.onNodeWithText(foot).inView())
        rule.onNodeWithText(foot).performClick()
        rule.waitUntil(5_000) { sender.inView() }
        // None chosen: saving leads there too, and saves nothing.
        rule.onNodeWithText(text(R.string.listener_sender_other)).performScrollTo().performClick()
        rule.onNodeWithText("\u20666037 •••• •••• 1001\u2069").performScrollTo()
        rule.onNodeWithText(text(R.string.listener_save)).performClick()
        rule.waitUntil(5_000) { shows(text(R.string.listener_error_sender)) && rule.onNodeWithText(text(R.string.listener_error_sender)).inView() }
        assertTrue(profile.cardBindings.isEmpty())
        // The keyboard is open for the sender itself: the line makes room.
        for (height in listOf(300, 0)) {
            rule.activityRule.scenario.onActivity {
                val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, height)).setVisible(WindowInsetsCompat.Type.ime(), height > 0).build()
                ViewCompat.dispatchApplyWindowInsets(it.window.decorView, insets)
            }
            rule.waitUntil(5_000) { shows(text(R.string.listener_foot_none)) == (height == 0) }
        }
    }

    @Test
    fun aWrongTemplateIsRefusedAndRepaired() {
        toChecklist()
        // Saved when it was right; since then the template became Mellat's (REQ-APP-007).
        container.profiles.update(profile.id) { it.copy(cardBindings = listOf(CardBinding("Bank Mellat", "mellat-account", listOf("ck_melli_4821")))) }
        await(R.string.listener_repair)
        rule.onNodeWithText(text(R.string.listener_repair_bank)).assertExists()
        tap(R.string.listener_repair)
        await(R.string.listener_title)
        // Kept, with the right bank's template suggested; the wrong one can't be saved again.
        val binding = CardBinding("Bank Mellat", "mellat-account", listOf("ck_melli_4821"))
        assertTrue(container.bindings.save(profile.id, binding, binding) is io.github.asancart.android.core.profile.BindingProblem.OtherBank)
        await("\u2066melli-account\u2069")
        tap("\u2066+98700717\u2069")
        await(R.string.listener_check_ok)
        tap(R.string.listener_save)
        await(R.string.listener_ready)
        assertEquals("melli-account", profile.cardBindings.single().templateName)
    }

    private fun awaitChosen(sender: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasText("\u2066$sender\u2069") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).fetchSemanticsNodes().isNotEmpty()
    }

    /** The editor's state goes with it: one that was saved, or left, isn't there again the next time. */
    @Test
    fun aListenerCanBeEditedAgainAndAgain() {
        toChecklist()
        container.profiles.update(profile.id) { it.copy(cardBindings = listOf(CardBinding("9870", "melli-account", listOf("ck_melli_4821")))) }
        tap(R.string.listener_ready)
        tap("\u2066+98700717\u2069")
        tap(R.string.listener_save)
        rule.waitUntil(10_000) { profile.cardBindings.single().sender == "+98700717" }
        tap(R.string.listener_ready)
        tap(R.string.listener_sender_other)
        rule.onNodeWithContentDescription(text(R.string.listener_sender_field)).performScrollTo().performTextReplacement("9870")
        tap(R.string.listener_save)
        rule.waitUntil(10_000) { profile.cardBindings.single().sender == "9870" }
        // Left without saving: nothing of it stays, in the list or in the editor.
        tap(R.string.listener_ready)
        tap("\u2066+98700717\u2069")
        awaitChosen("+98700717")
        rule.activityRule.scenario.recreate()
        await(R.string.listener_title)
        awaitChosen("+98700717")
        back()
        tap(R.string.listener_ready)
        await(R.string.listener_title)
        awaitChosen("9870")
        assertEquals("9870", profile.cardBindings.single().sender)
    }

    @Test
    fun aSecondListenerOnTheSameSmsIsRefusedWithTheReason() {
        val second = StubDeviceApi.SAMPLE_CARDS.first().copy(cardId = "card_9", cardKey = "ck_9", maskedNumber = "6037********9999")
        toChecklist()
        container.profiles.update(profile.id) {
            it.copy(connection = it.connection!!.copy(cards = it.connection!!.cards + second), cardBindings = listOf(CardBinding("+98700717", "melli-account", listOf("ck_melli_4821"))))
        }
        await("\u20666037 •••• •••• 9999\u2069")
        tap("\u20666037 •••• •••• 9999\u2069")
        await(R.string.listener_check_ok)
        tap(R.string.listener_save)
        await(R.string.listener_error_title)
        rule.onNode(hasText("بانک ملی · ۴۸۲۱", substring = true)).assertExists()
        assertEquals(1, profile.cardBindings.size)
    }

    @Test
    fun deletingTheLastListenerTurnsTheProfileOffAndSaysSo() {
        toChecklist()
        container.profiles.update(profile.id) { it.copy(cardBindings = listOf(CardBinding("700717", "melli-account", listOf("ck_melli_4821"))), enabled = true) }
        await(R.string.listener_ready)
        tap(R.string.listener_ready)
        tap(R.string.listener_delete)
        await(R.string.listener_delete_ask)
        rule.onNode(hasText(text(R.string.listener_delete_last), substring = true)).assertExists()
        tap(R.string.remove_yes)
        rule.waitUntil(10_000) { profile.cardBindings.isEmpty() }
        assertFalse(profile.enabled)
        await(R.string.checklist_locked)
        back()
        await(R.string.home_section_profiles)
    }
}
