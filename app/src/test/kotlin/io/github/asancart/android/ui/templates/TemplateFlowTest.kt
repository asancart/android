package io.github.asancart.android.ui.templates

import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.MainActivity
import io.github.asancart.android.R
import io.github.asancart.android.TestApp
import io.github.asancart.android.capture.InboxSms
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.template.CustomTemplateForm
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.StoredTemplate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/** T4.51 through the real activity: the Templates tab and the editor of custom templates (REQ-APP-003, DEC-014). */
@RunWith(RobolectricTestRunner::class)
class TemplateFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val app get() = RuntimeEnvironment.getApplication() as TestApp
    private val container get() = (app as AsancartApp).container
    private val profile get() = container.profiles.profiles.value.first()
    private val now = System.currentTimeMillis()
    private val custom get() = container.captureStore.templates().filter { it.custom }

    private fun official(name: String, bank: String, deposit: Boolean = true) =
        StoredTemplate(name, bank, 3, false, ParserTemplate(name = name, senderPatterns = listOf("700717"), pattern = "^$name (?<amount>\\d+)$", direction = Direction.Fixed(deposit), priority = 10))

    @Before
    fun setUp() {
        container.crashReports.markAsked()
        container.settings.completeFirstRun()
        runBlocking {
            container.capture.idle()
            container.captureStore.replaceTemplates(listOf(official("melli-account", "melli"), official("melli-otp", "melli", deposit = false), official("mellat-account", "mellat"), official("x-one", "newbank")))
            container.captureStore.insertUnparsed(UnparsedSms("u1", profile.id, "700717", "paid 2,500,000 to you\nbalance 99,999,111", Instant.ofEpochMilli(now - 4_000), UnparsedReason.NO_TEMPLATE_MATCHED, null, emptyList()))
            container.capture.refreshQueueSizes()
            container.capture.idle()
        }
        app.inbox = listOf(
            InboxSms(1, "Mother", "hello", now - 5_000),
            InboxSms(2, "700717", "paid 2,500,000 to you\nbalance 99,999,111", now - 4_000),
            InboxSms(3, "700717", "code 55555", now - 3_000),
        )
    }

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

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
        // "Save" opens when the trial has ended.
        rule.waitUntil(10_000) { runCatching { n.assertIsEnabled() }.isSuccess }
        n.performClick()
    }

    private fun tap(id: Int, vararg args: Any) = tap(text(id, *args))

    private fun shows(t: String) = rule.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty()

    private fun type(label: Int, value: String) = rule.onNodeWithContentDescription(text(label)).run {
        performScrollTo()
        performTextClearance()
        performTextInput(value)
    }

    private val secure get() = rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun theTabShowsTheTemplatesByBankWithTheOwnBanksFirst() {
        tap(R.string.nav_templates)
        await(R.string.templates_official_count, "۴")
        // No Card yet: every bank.
        for (bank in listOf("بانک ملی ایران", "بانک ملت", text(R.string.bank_other))) await(bank)
        assertFalse("a bank's id is nothing to read", shows("newbank"))
        assertFalse(shows("\u2066melli-otp\u2069"))
        tap("بانک ملی ایران")
        await("\u2066melli-otp\u2069")
        await("\u2066melli-account\u2069")
        await(R.string.template_ignores)
        container.profiles.update(profile.id) { it.copy(connection = Connection("d", "phone", ShopRef("s", "shop"), listOf(Card("c", "k", "6104********1907", "mellat")), emptyList())) }
        await(R.string.templates_other_banks, "۲")
        assertTrue(shows("بانک ملت"))
        assertFalse(shows("بانک ملی ایران"))
        tap(R.string.templates_other_banks, "۲")
        await("بانک ملی ایران")
    }

    @Test
    fun refreshAsksForNewTemplatesAndSaysWhenItFails() {
        tap(R.string.nav_templates)
        await(R.string.templates_auto)
        app.api = object : DeviceApi by app.deviceApi {
            override suspend fun parserTemplates(since: Instant?) = ApiResult.Unreachable("x")
        }
        tap(R.string.templates_refresh)
        await(R.string.templates_refresh_failed)
        await(R.string.templates_official_count, "۴")
        app.api = app.deviceApi
        tap(R.string.templates_refresh)
        rule.waitUntil(10_000) { !shows(text(R.string.templates_refresh_failed)) }
    }

    @Test
    fun aTemplateIsMadeFromAnUnparsedSmsTriedOnItSavedAndTheListReadAgain() {
        container.profiles.update(profile.id) {
            it.copy(
                connection = Connection("d", "phone", ShopRef("s", "shop"), listOf(Card("c", "k", "6037********4821", "melli")), emptyList()),
                cardBindings = listOf(CardBinding("700717", "melli-account", listOf("k"))), enabled = true, enabledAt = Instant.ofEpochMilli(now - 60_000),
            )
        }
        tap(R.string.nav_activity)
        tap(text(R.string.activity_tab_unparsed) + " ۱")
        tap("balance 99,999,111")
        tap(R.string.unparsed_make_template)
        await(R.string.template_result_errors)
        assertTrue("SMS with balances stay out of the app switcher", secure)
        tap(R.string.template_save)
        await(R.string.template_not_saved)
        await(R.string.template_error_name)
        await(R.string.template_error_amount)
        assertEquals(emptyList<StoredTemplate>(), custom)
        type(R.string.template_name, "Mine")
        type(R.string.template_pattern, "^paid (?<amount>[\\d,]+) to you\\nbalance [\\d,]+$")
        await("۲٬۵۰۰٬۰۰۰ ریال")
        await(R.string.template_trial_count, "۲", "۱")
        assertTrue("other people's SMS aren't looked at", rule.onAllNodes(hasText("hello", substring = true)).fetchSemanticsNodes().isEmpty())
        tap(R.string.template_trial_older)
        await(R.string.template_result_no_match)
        tap(R.string.template_save)
        await(R.string.template_saved_body, "۱")
        assertEquals(listOf("mine"), custom.map { it.name })
        tap(R.string.template_reread_yes)
        // The report has no bank: a custom template has none (DEC-014).
        rule.waitUntil(10_000) { container.captureStore.unparsed().isEmpty() }
        rule.waitUntil(10_000) { container.captureStore.sent().isNotEmpty() || container.captureStore.pendingCount(profile.id) > 0 }
        rule.waitUntil(10_000) { !secure }
    }

    @Test
    fun aPatternThatTakesTooLongCantBeSaved() {
        tap(R.string.nav_templates)
        tap(R.string.templates_new)
        type(R.string.template_name, "slow")
        type(R.string.template_senders, "700717")
        type(R.string.template_pattern, "^(?<amount>\\d+)(?:(?:[ab]{100}){100})?$")
        await(R.string.template_error_too_slow)
        rule.onNodeWithText(text(R.string.template_save)).assertIsNotEnabled().performClick()
        // The answer to the pattern before says nothing about this one.
        type(R.string.template_pattern, "^code (?<amount>\\d+)$")
        tap(R.string.template_save)
        await(R.string.template_saved_title)
        assertEquals(listOf("^code (?<amount>\\d+)$"), custom.map { it.template.pattern })
    }

    @Test
    fun aTrialAllowsOnlyTheFormAndTheInboxItWasMadeOn() {
        val inbox = listOf(IncomingSms("700717", "code 1", Instant.EPOCH), IncomingSms("700717", "code 2", Instant.EPOCH))
        val form = CustomTemplateForm(name = "a", senders = "700717", pattern = "^code (?<amount>\\d+)$")
        val trial = TemplateTrial.of(form, inbox, null)!!
        assertEquals(2, trial.deposits)
        assertTrue(trial.allows(form, inbox))
        assertFalse(trial.allows(form.copy(pattern = "^code \\d?(?<amount>\\d+)$"), inbox))
        assertFalse("another SMS came", trial.allows(form, inbox.toList()))
        assertFalse("the inbox wasn't read yet", TemplateTrial.of(form, null, null)!!.allows(form, null))
        assertNull(TemplateTrial.of(form, inbox, null) { false })
    }

    private fun repeats(vararg sms: Pair<Long, String>, pattern: String = "^\\+(?<amount>\\d+) (?:card|ref) (?<reference>\\d+)(?: [a-z])?$", madeFrom: IncomingSms? = null): Boolean {
        val inbox = sms.map { (minute, body) -> IncomingSms("700717", body, Instant.EPOCH.plusSeconds(minute * 60)) }
        val form = CustomTemplateForm(name = "a", senders = "700717", pattern = pattern)
        val trial = TemplateTrial.of(form, inbox, madeFrom)!!
        assertEquals(emptyList<Any>(), trial.errors)
        assertEquals("save is closed for it alone", !trial.referenceRepeats, trial.allows(form, inbox))
        return trial.referenceRepeats
    }

    @Test
    fun twoDepositsWithOneReferenceKeepATemplateFromBeingSaved() {
        assertTrue("a card number", repeats(9L to "+500 card 6219", 0L to "+700 card 6219"))
        assertTrue("not beside each other in the inbox", repeats(9L to "+500 card 6219", 5L to "+600 card 1111", 0L to "+700 card 6219"))
        assertTrue("one amount, another text", repeats(1L to "+500 card 6219 b", 0L to "+500 card 6219 a"))
        assertTrue("the same text again on another day", repeats(1_440L to "+500 card 6219", 0L to "+500 card 6219"))
        assertTrue("just over the time in which one text is one SMS", repeats(16L to "+500 card 6219", 0L to "+500 card 6219"))
        val from = IncomingSms("700717", "+500 card 6219", Instant.EPOCH.plusSeconds(86_400))
        assertTrue("the SMS it is made from counts too", repeats(0L to "+700 card 6219", madeFrom = from))
        assertTrue("and the same text of the day before", repeats(0L to "+500 card 6219", madeFrom = from))
    }

    @Test
    fun aReferenceThatIsNewForEachDepositOrOneSmsTwiceIsFine() {
        assertFalse(repeats(9L to "+500 ref 1", 0L to "+500 ref 2"))
        assertFalse("one SMS that came twice", repeats(0L to "+500 ref 1", 0L to "+500 ref 1"))
        assertFalse("the bank sent it again", repeats(20L to "+500 ref 1", 10L to "+500 ref 1", 0L to "+500 ref 1"))
        assertFalse("the receiver's copy and the inbox's", repeats(0L to "+500 ref 1", madeFrom = IncomingSms("700717", "+500 ref 1", Instant.EPOCH.plusSeconds(3))))
        assertFalse("no reference", repeats(9L to "+500 card 6219", 0L to "+700 card 6219", pattern = "^\\+(?<amount>\\d+) card \\d+$"))
        assertFalse("what isn't a deposit isn't reported", repeats(9L to "+500 ref 1", 0L to "-500 ref 1"))
    }

    @Test
    fun aRepeatingReferenceIsSaidInTheEditorAndLeavingItOutOpensSave() {
        app.inbox = listOf(InboxSms(1, "700717", "paid 500 card 6219", now - 5_000), InboxSms(2, "700717", "paid 700 card 6219", now - 3_000))
        tap(R.string.nav_templates)
        tap(R.string.templates_new)
        type(R.string.template_name, "card")
        type(R.string.template_senders, "700717")
        type(R.string.template_pattern, "^paid (?<amount>\\d+) card (?<reference>\\d+)$")
        await(R.string.template_error_reference_repeats)
        rule.onNodeWithText(text(R.string.template_save)).assertIsNotEnabled().performClick()
        assertEquals(emptyList<StoredTemplate>(), custom)
        type(R.string.template_pattern, "^paid (?<amount>\\d+) card \\d+$")
        tap(R.string.template_save)
        await(R.string.template_saved_title)
        assertEquals(1, custom.size)
    }

    @Test
    fun backAsksFirstWhenSomethingWasTyped() {
        fun back() {
            rule.waitForIdle()
            rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        }
        tap(R.string.nav_templates)
        tap(R.string.templates_new)
        await(R.string.template_edit_intro)
        back()
        // Nothing typed, nothing asked.
        await(R.string.templates_section_custom)
        tap(R.string.templates_new)
        type(R.string.template_name, "mine")
        back()
        await(R.string.template_leave_ask)
        tap(R.string.template_leave_no)
        rule.waitUntil(10_000) { !shows(text(R.string.template_leave_ask)) }
        rule.onNodeWithContentDescription(text(R.string.template_name)).assert(hasText("mine"))
        // The arrow at the top too.
        rule.onNodeWithContentDescription(text(R.string.back)).performClick()
        await(R.string.template_leave_ask)
        tap(R.string.template_leave_yes)
        await(R.string.templates_section_custom)
        tap(R.string.templates_new)
        rule.onNodeWithContentDescription(text(R.string.template_name)).assert(!hasText("mine"))
        // What was typed and taken back again isn't asked about either.
        type(R.string.template_name, "x")
        rule.onNodeWithContentDescription(text(R.string.template_name)).performTextClearance()
        back()
        await(R.string.templates_section_custom)
        assertFalse(shows(text(R.string.template_leave_ask)))
    }

    @Test
    fun aCustomTemplateIsChangedAndDeletedButNotWhileACardBindingUsesIt() {
        runBlocking { container.captureStore.deleteUnparsed("u1") }
        container.capture.refreshQueueSizes()
        tap(R.string.nav_templates)
        tap(R.string.templates_new)
        type(R.string.template_name, "melli-account")
        type(R.string.template_senders, "700717")
        type(R.string.template_pattern, "^code (?<amount>\\d+)$")
        tap(R.string.template_save)
        await(R.string.template_error_name_taken)
        type(R.string.template_name, "mine")
        type(R.string.template_pattern, "^code \\w(?<amount>\\d+)$")
        await(R.string.template_error_dialect, "\u2066\\w\u2069")
        type(R.string.template_pattern, "^" + "x".repeat(2_000) + "$")
        await(R.string.template_error_too_long)
        type(R.string.template_pattern, "^code (?<amount>\\d+)$")
        tap(R.string.template_save)
        // Nothing unparsed: nothing to offer.
        await(R.string.templates_section_custom)

        tap("\u2066mine\u2069")
        await(R.string.template_name_fixed)
        tap(R.string.template_unit_toman)
        await("۵۵۵٬۵۵۰ ریال")
        tap(R.string.template_save)
        await(R.string.templates_section_custom)
        assertEquals(listOf(10L), custom.map { it.template.amountUnit.toRials })

        container.profiles.update(profile.id) { it.copy(cardBindings = listOf(CardBinding("700717", "custom/mine", listOf("k")))) }
        fun delete() {
            tap("\u2066mine\u2069")
            // The trial comes a moment later and moves the button down.
            await("۵۵۵٬۵۵۰ ریال")
            tap(R.string.template_delete)
            await(R.string.template_delete_ask)
            tap(R.string.remove_yes)
        }
        delete()
        await(R.string.template_in_use_body, "«\u2068${profile.name}\u2069»")
        tap(R.string.ok)
        assertEquals(1, custom.size)
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        container.profiles.update(profile.id) { it.copy(cardBindings = emptyList()) }
        delete()
        await(R.string.templates_custom_none)
        assertEquals(emptyList<StoredTemplate>(), custom)
    }
}
