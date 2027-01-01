package io.github.asancart.android.ui.profile

import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.MainActivity
import io.github.asancart.android.R
import io.github.asancart.android.TestApp
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CardsResponse
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.HeartbeatRequest
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.PairResponse
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.DeviceName
import io.github.asancart.android.core.profile.TargetUrl
import io.github.asancart.android.ui.field
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** T4.22 through the real activity: setting a Profile up, and what can go wrong on the way. */
@RunWith(RobolectricTestRunner::class)
class SetupFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val app get() = RuntimeEnvironment.getApplication() as TestApp
    private val container get() = (app as AsancartApp).container
    private val pairs = CopyOnWriteArrayList<PairRequest>()

    @Volatile
    private var gate: CompletableDeferred<Unit>? = null

    /** What Pair answers instead of the stub. */
    @Volatile
    private var pairAnswer: ApiResult<PairResponse>? = null

    @Volatile
    private var unpairAnswer: ApiResult<Unit>? = null

    @Volatile
    private var cardsAnswer: ApiResult<CardsResponse>? = null

    @Before
    fun setUp() {
        container.crashReports.markAsked()
        app.api = object : DeviceApi by app.deviceApi {
            override suspend fun pair(request: PairRequest): ApiResult<PairResponse> {
                pairs += request
                gate?.await()
                return pairAnswer ?: app.deviceApi.pair(request)
            }

            override suspend fun unpair(): ApiResult<Unit> = unpairAnswer ?: app.deviceApi.unpair()

            override suspend fun cards(): ApiResult<CardsResponse> = cardsAnswer ?: app.deviceApi.cards()
        }
    }

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)

    private fun node(id: Int, vararg args: Any): SemanticsNodeInteraction = rule.onNodeWithText(text(id, *args))

    /** A sentence in a longer text. */
    private fun part(id: Int) = rule.onNode(hasText(text(id), substring = true))

    private fun field(id: Int) = rule.field(text(id))

    private fun tap(id: Int, vararg args: Any) {
        await(id, *args)
        val n = node(id, *args)
        runCatching { n.performScrollTo() }
        n.performClick()
    }

    private fun await(id: Int, vararg args: Any) = await(text(id, *args))

    private fun await(t: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty() }

    private fun back() {
        // Its handler is there once the screen is.
        rule.waitForIdle()
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    private val profile get() = container.profiles.profiles.value.first()

    private val secure get() = rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun toCode() {
        tap(R.string.welcome_start)
        tap(R.string.setup_continue)
        await(R.string.pair_title)
    }

    private fun connect(code: String = StubDeviceApi.SAMPLE_PAIRING_CODE) {
        field(R.string.pair_code).performTextClearance()
        field(R.string.pair_code).performTextInput(code)
        tap(R.string.pair_button)
    }

    private fun pairedOnProfileScreen() {
        toCode()
        connect()
        await(R.string.connected_title)
        tap(R.string.setup_continue)
        fromChecklistToProfile()
    }

    /** The first pairing leads to the setup checklist (REQ-APP-024); the Profile screen is a tap on Home's card away. */
    private fun fromChecklistToProfile() {
        await(R.string.checklist_step_listeners)
        tap(R.string.checklist_later)
        await(R.string.home_section_profiles)
        rule.onNodeWithText(profile.name).performScrollTo().performClick()
        await(R.string.profile_section_connection)
    }

    /** The app draws edge to edge, so the window itself doesn't shrink for the keyboard. */
    @Test
    fun theMainActionStaysAboveTheKeyboard() {
        toCode()
        rule.waitForIdle()
        val before = node(R.string.pair_button).fetchSemanticsNode().boundsInRoot.bottom
        val keyboard = 300
        rule.activityRule.scenario.onActivity {
            val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard)).setVisible(WindowInsetsCompat.Type.ime(), true).build()
            ViewCompat.dispatchApplyWindowInsets(it.window.decorView, insets)
        }
        rule.waitForIdle()
        assertEquals(before - keyboard, node(R.string.pair_button).fetchSemanticsNode().boundsInRoot.bottom, 1f)
    }

    @Test
    fun fromWelcomeToThePairedProfileWithItsCards() {
        toCode()
        assertTrue("the code screen stays out of the app switcher", secure)
        // Typed on a Persian keyboard, without the dash.
        connect("k\u06F7qm \u06F2xpa")
        await(R.string.connected_title)
        assertFalse(secure)
        assertEquals("K7QM-2XPA", pairs.single().pairingCode)
        node(R.string.connected_body, StubDeviceApi.SAMPLE_SHOP.name).assertIsDisplayed()
        rule.onNodeWithText("بانک ملی").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("\u20666037 •••• •••• 4821\u2069").assertExists()

        tap(R.string.setup_continue)
        await(R.string.checklist_step_listeners)
        node(R.string.checklist_locked).assertExists()
        fromChecklistToProfile()
        // Off until a Card has its Card Binding and SMS are allowed (REQ-APP-027).
        rule.onNodeWithContentDescription(text(R.string.profile_switch_label, profile.name)).assertIsNotEnabled()
        rule.onNodeWithText("• " + text(R.string.blocker_no_binding)).assertExists()
        rule.onNodeWithText("• " + text(R.string.blocker_sms)).assertExists()
        back()
        await(R.string.home_section_profiles)
        container.fileLog.flush()
        val log = container.fileLog.files().joinToString("") { it.readText() }
        assertTrue("pair_ok" in log)
        assertFalse("K7QM" in log || "stub-credential" in log)
        assertTrue(container.profileTasks.leftovers.value.isEmpty())
    }

    @Test
    fun aCodeThatCantBeOneIsToldWithoutACall() {
        toCode()
        tap(R.string.pair_button)
        node(R.string.pair_code_blank).assertExists()
        connect("K7QM-2XP")
        node(R.string.pair_code_length).assertExists()
        connect("ن۷ضئ-۲طحش")
        node(R.string.pair_code_characters).assertExists()
        field(R.string.pair_device_name).performTextClearance()
        connect()
        node(R.string.pair_device_name_invalid).assertExists()
        assertTrue(pairs.isEmpty())
    }

    @Test
    fun everyRefusalHasItsWords() {
        toCode()
        val cases = listOf(
            ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "x") to R.string.pair_fail_code,
            ApiResult.Error(403, ErrorCode.PLAN_LIMIT, "x") to R.string.pair_fail_limit,
            ApiResult.Error(429, ErrorCode.RATE_LIMITED, "x", 6) to R.string.pair_fail_tries,
            ApiResult.Error(422, ErrorCode.VALIDATION_FAILED, "x") to R.string.pair_fail_name,
            ApiResult.Unreachable("ConnectException") to R.string.pair_fail_unreached,
            ApiResult.Error(201, ErrorCode.INVALID_RESPONSE, "") to R.string.pair_fail_answer,
            ApiResult.Error(0, ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, "") to R.string.pair_fail_store,
            ApiResult.Error(201, ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, "") to R.string.pair_fail_not_stored,
            ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") to R.string.pair_fail_other,
        )
        for ((answer, title) in cases) {
            pairAnswer = answer
            connect("AAAA-BBBB")
            await(title)
        }
        rule.onNodeWithText(text(R.string.error_http, "۵۰۳")).assertExists()
        // Typing a new code takes the old answer away.
        field(R.string.pair_code).performTextInput("2")
        node(R.string.pair_fail_other).assertDoesNotExist()
        assertFalse(profile.paired)
    }

    @Test
    fun aDoubleTapAndARotationWhilePairing() {
        toCode()
        gate = CompletableDeferred()
        connect()
        await(R.string.pair_busy)
        node(R.string.pair_busy).assertIsNotEnabled()
        field(R.string.pair_code).assertIsNotEnabled()
        rule.activityRule.scenario.recreate()
        await(R.string.pair_busy)
        assertTrue(secure)
        // Left while it runs, and back: still the same Pair.
        back()
        await(R.string.setup_edit_title)
        tap(R.string.setup_save)
        await(R.string.pair_busy)
        gate!!.complete(Unit)
        await(R.string.connected_title)
        assertEquals(1, pairs.size)
        rule.activityRule.scenario.recreate()
        await(R.string.connected_title)
        back()
        await(R.string.checklist_step_listeners)
    }

    @Test
    fun aTypedCodeOutlivesARotationButIsNotInTheSavedState() {
        toCode()
        field(R.string.pair_code).performTextInput("K7QM-2")
        val saved = Bundle()
        rule.activityRule.scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, saved) }
        val parcel = Parcel.obtain()
        parcel.writeBundle(saved)
        val bytes = parcel.marshall()
        parcel.recycle()
        assertTrue(bytes.size > 100)
        assertFalse("K7QM-2" in String(bytes, Charsets.UTF_16LE) || "K7QM-2" in String(bytes, Charsets.UTF_8))
        rule.activityRule.scenario.recreate()
        await(R.string.pair_title)
        field(R.string.pair_code).assertTextContains("K7QM-2")
    }

    @Test
    fun aLostAnswerIsToldUntilTheUserChecked() {
        toCode()
        pairAnswer = ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true)
        connect("AAAA-BBBB")
        await(R.string.pair_fail_lost)
        rule.onNode(hasText("«\u2068" + DeviceName.default(Build.MODEL, container.settings.deviceTag) + "\u2069»", substring = true)).assertExists()
        part(R.string.leftover_unsure).assertExists()
        pairAnswer = ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "")
        connect("AAAA-BBBB")
        await(R.string.pair_fail_code_after_lost)
        pairAnswer = null
        connect()
        await(R.string.connected_title)
        part(R.string.leftover_unsure).assertExists()
        tap(R.string.setup_continue)
        fromChecklistToProfile()
        await(R.string.profile_section_connection)
        part(R.string.leftover_unsure).assertExists()
        tap(R.string.leftover_checked)
        rule.waitUntil(5_000) { container.profileTasks.leftovers.value.isEmpty() }
        part(R.string.leftover_unsure).assertDoesNotExist()
    }

    /** qa-91: a dialog's text must be readable to its end on a small phone with large text. */
    @Test
    @Config(qualifiers = "w320dp-h480dp")
    fun aLongDialogScrolls() {
        RuntimeEnvironment.setFontScale(2f)
        rule.activityRule.scenario.recreate()
        toCode()
        pairAnswer = ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true)
        container.profileTasks.pair(profile.id, "AAAA-BBBB", "Galaxy")
        rule.waitUntil(5_000) { container.profileTasks.leftovers.value.isNotEmpty() }
        container.profileTasks.remove(profile.id, evenIfUnpairFails = false)
        await(R.string.leftover_title)
        rule.onNode(hasText("هیچ پروفایلی", substring = true) and hasScrollAction()).assertIsDisplayed()
        node(R.string.ok).assertIsDisplayed()
        part(R.string.leftover_unsure).assertExists()
        part(R.string.leftover_others).assertDoesNotExist()
        // Back and a tap beside it would lose the note.
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        node(R.string.leftover_title).assertExists()
        assertEquals(1, container.profileTasks.elsewhere.value.size)
    }

    /** The other Profile's Device has the same name there. */
    @Test
    fun theDialogSparesTheDeviceOfAnotherProfile() {
        toCode()
        connect()
        await(R.string.connected_title)
        val two = runBlocking { container.connections.setUp(null, "two", profile.target)!! }
        pairAnswer = ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true)
        container.profileTasks.pair(two.id, "AAAA-BBBB", "Galaxy")
        rule.waitUntil(5_000) { container.profileTasks.leftovers.value.isNotEmpty() }
        container.profileTasks.remove(two.id, evenIfUnpairFails = false)
        back()
        back()
        await(R.string.leftover_title)
        part(R.string.leftover_others).assertExists()
    }

    /** The code is a secret until it is used, and then it is of no use. */
    @Test
    fun aUsedCodeIsNotInTheFieldAgain() {
        pairedOnProfileScreen()
        cardsAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "")
        tap(R.string.cards_refresh)
        tap(R.string.profile_reconnect)
        await(R.string.pair_code_help)
        rule.onNodeWithText(StubDeviceApi.SAMPLE_PAIRING_CODE).assertDoesNotExist()
    }

    /** qa-91 N2: another Profile of this phone works there, with a Device of the same name. */
    @Test
    fun theNoteSparesTheDeviceOfAnotherProfile() {
        toCode()
        connect()
        await(R.string.connected_title)
        val two = runBlocking { container.connections.setUp(null, "two", profile.target)!! }
        pairAnswer = ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true)
        container.profileTasks.pair(two.id, "AAAA-BBBB", "Galaxy")
        rule.waitUntil(5_000) { container.profileTasks.leftovers.value.isNotEmpty() }
        back()
        back()
        await(R.string.home_section_profiles)
        rule.onNodeWithText("two").performScrollTo().performClick()
        await(R.string.remove_profile)
        part(R.string.leftover_others).assertExists()
        part(R.string.leftover_unsure).assertExists()
    }

    /** qa-91 S6: only the name while a Pair waits, and it is kept. */
    @Test
    fun theNameCanBeEditedWhileThePairWaits() {
        toCode()
        val waiting = CompletableDeferred<Unit>().also { gate = it }
        connect()
        rule.waitUntil(5_000) { pairs.isNotEmpty() }
        back()
        await(R.string.setup_fixed_pairing)
        field(R.string.setup_name).performTextClearance()
        field(R.string.setup_name).performTextInput("مغازه")
        tap(R.string.setup_save)
        rule.waitUntil(5_000) { profile.name == "مغازه" }
        assertFalse(profile.paired)
        waiting.complete(Unit)
        rule.waitUntil(5_000) { profile.paired }
        assertEquals("مغازه", profile.name)
    }

    @Test
    fun anotherServiceByItsAddress() {
        tap(R.string.welcome_start)
        tap(R.string.setup_custom)
        tap(R.string.setup_continue)
        node(R.string.setup_url_blank).assertExists()
        field(R.string.setup_url).performScrollTo().performTextInput("https://pay.example.com:\u06F8\u06F4\u06F4\u06F3/")
        tap(R.string.setup_continue)
        await(R.string.pair_intro_custom)
        assertEquals(ApiTarget.custom(TargetUrl.Valid("https://pay.example.com:8443")), profile.target)
        // Its code can have any form, and an address that isn't such a service has its own words.
        pairAnswer = ApiResult.Error(404, ErrorCode.HTTP_ERROR, "")
        connect("my-code")
        await(R.string.pair_fail_not_found)
        assertEquals("my-code", pairs.single().pairingCode)
    }

    @Test
    fun aSecondProfileIsMadeOnce() {
        tap(R.string.welcome_start)
        back()
        tap(R.string.profile_new)
        await(R.string.setup_target_intro_new)
        // Leaving makes none.
        back()
        await(R.string.home_section_profiles)
        assertEquals(1, container.profiles.profiles.value.size)
        tap(R.string.profile_new)
        field(R.string.setup_name).performTextClearance()
        tap(R.string.setup_continue)
        node(R.string.setup_name_blank).assertExists()
        field(R.string.setup_name).performTextInput("شعبه دو")
        tap(R.string.setup_continue)
        await(R.string.pair_title)
        back()
        await(R.string.setup_target_title)
        tap(R.string.setup_continue)
        await(R.string.pair_title)
        assertEquals(listOf(text(R.string.profile_default_name), "شعبه دو"), container.profiles.profiles.value.map { it.name })
        back()
        back()
        await(R.string.home_section_profiles)
        rule.onNodeWithText("شعبه دو").assertExists()
    }

    @Test
    fun theProfileScreenRenamesTestsAndRefreshes() {
        pairedOnProfileScreen()
        tap(R.string.profile_test_signal)
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text(R.string.profile_test_bad_title)).fetchSemanticsNodes().isEmpty() && rule.onAllNodes(hasText("سیگنال رسید", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        cardsAnswer = ApiResult.Error(429, ErrorCode.RATE_LIMITED, "کمی صبر کنید")
        tap(R.string.cards_refresh)
        await(R.string.cards_refresh_failed)
        rule.onNodeWithText("کمی صبر کنید").assertExists()
        cardsAnswer = ApiResult.Ok(CardsResponse(emptyList(), emptyList()))
        tap(R.string.cards_refresh)
        await(R.string.cards_none_title)

        tap(R.string.setup_edit_title)
        await(R.string.setup_fixed)
        field(R.string.setup_name).performTextClearance()
        field(R.string.setup_name).performTextInput("مغازه")
        tap(R.string.setup_save)
        await(R.string.profile_section_connection)
        assertEquals("مغازه", profile.name)
        assertEquals(ApiTarget.Kind.PLATFORM, profile.target.kind)
    }

    @Test
    fun removalAsksAndSaysWhatStays() {
        pairedOnProfileScreen()
        val old = profile.id
        tap(R.string.remove_profile)
        node(R.string.remove_ask_paired).assertExists()
        tap(R.string.cancel)
        assertTrue(profile.paired)

        unpairAnswer = ApiResult.Unreachable("ConnectException")
        tap(R.string.remove_profile)
        tap(R.string.remove_yes)
        await(R.string.remove_failed_title)
        rule.activityRule.scenario.recreate()
        await(R.string.remove_failed_title)
        assertEquals(old, profile.id)
        tap(R.string.remove_anyway)
        // Its screen is gone with it; what the user must do is said over Home.
        await(R.string.leftover_title)
        // Not lost with a tap beside it, nor with the Activity.
        rule.activityRule.scenario.recreate()
        await(R.string.leftover_title)
        tap(R.string.ok)
        await(R.string.home_section_profiles)
        node(R.string.leftover_title).assertDoesNotExist()
        assertTrue(container.profileTasks.elsewhere.value.isEmpty())
        assertNotEquals("a new default Profile (REQ-APP-021)", old, profile.id)
        assertNull(profile.connection)
    }

    /** The refresh is at the bottom, what a 401 means is at the top. */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aRefreshThatFindsThePhoneRevokedShowsIt() {
        pairedOnProfileScreen()
        tap(R.string.profile_test_signal)
        val arrived = hasText("سیگنال رسید", substring = true)
        rule.waitUntil(10_000) { rule.onAllNodes(arrived).fetchSemanticsNodes().isNotEmpty() }
        cardsAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "revoked")
        tap(R.string.cards_refresh)
        await(R.string.profile_revoked_title)
        rule.waitForIdle()
        node(R.string.profile_revoked_title).assertIsDisplayed()
        // An older success beside it would say the opposite.
        rule.onAllNodes(arrived).assertCountEquals(0)
    }

    /** Whom a code is of is known only once it is used, so the page says beforehand what becomes of the deposits that wait. */
    @Test
    fun pairingAgainSaysFirstWhatWaitsForWhichShop() {
        pairedOnProfileScreen()
        val shop = profile.connection!!.shop
        container.captureStore.enqueue(profile.id, io.github.asancart.android.core.queue.TransferReport("00000000-0000-4000-8000-000000000001", listOf("k"), 5_000, java.time.Instant.now()), java.time.Instant.now(), shop)
        container.connections.markRevoked(profile.id)
        container.capture.refreshQueueSizes()
        await(R.string.profile_revoked_title)
        back()
        tap(R.string.profile_reconnect)
        await(R.string.pair_waiting_title, "۱", "\u2068${shop.name}\u2069")
        await(R.string.pair_waiting_body)
    }

    @Test
    fun aRevokedProfileIsConnectedAgainFromHome() {
        pairedOnProfileScreen()
        val id = profile.id
        container.connections.markRevoked(id)
        await(R.string.profile_revoked_title)
        node(R.string.cards_refresh).assertDoesNotExist()
        back()
        await(R.string.home_section_profiles)
        node(R.string.profile_try_again).performScrollTo().assertIsEnabled()
        tap(R.string.profile_reconnect)
        await(R.string.pair_code_help)
        connect()
        await(R.string.connected_title)
        assertEquals(id, profile.id)
        assertFalse(profile.revoked)
    }
}
