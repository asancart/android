package io.github.asancart.android

import io.github.asancart.android.ui.activity.SendAgainQuestion
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.capture.SentReport
import io.github.asancart.android.sending.SendAgain
import io.github.asancart.android.R
import androidx.compose.ui.res.stringResource
import io.github.asancart.android.ui.profile.Ask
import io.github.asancart.android.ui.profile.Told
import io.github.asancart.android.ui.profile.SignalCard
import io.github.asancart.android.ui.listener.SetupScreen
import io.github.asancart.android.ui.listener.ListenerView
import io.github.asancart.android.ui.listener.ListenerScreen
import io.github.asancart.android.ui.listener.ListenerInput
import io.github.asancart.android.ui.listener.ListenerActions
import io.github.asancart.android.ui.home.TestState
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.BindingRepair
import io.github.asancart.android.core.profile.BindingProblem
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.capture.SmsProcessor
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.ActivationBlocker
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.Leftover
import io.github.asancart.android.core.profile.PairFailure
import io.github.asancart.android.core.profile.PairState
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.RefreshState
import io.github.asancart.android.core.profile.TargetUrl
import io.github.asancart.android.ui.home.HomeActions
import io.github.asancart.android.ui.home.HomeScreen
import io.github.asancart.android.ui.home.HomeUiState
import io.github.asancart.android.ui.home.ProfileCard
import io.github.asancart.android.ui.profile.ConnectedScreen
import io.github.asancart.android.ui.profile.ElsewhereDialog
import io.github.asancart.android.ui.profile.PairScreen
import io.github.asancart.android.ui.profile.QrScanCard
import io.github.asancart.android.ui.profile.ScanState
import io.github.asancart.android.ui.profile.ProfileActions
import io.github.asancart.android.ui.profile.ProfileScreen
import io.github.asancart.android.ui.profile.TargetScreen
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.capture.TemplateSaved
import io.github.asancart.android.capture.TemplatesCheck
import io.github.asancart.android.core.template.CustomTemplateForm
import io.github.asancart.android.ui.MainShell
import io.github.asancart.android.ui.templates.RereadOffer
import io.github.asancart.android.ui.templates.TemplateEditActions
import io.github.asancart.android.ui.templates.TemplateEditScreen
import io.github.asancart.android.ui.templates.TemplateTrial
import io.github.asancart.android.ui.templates.TemplatesScreen
import io.github.asancart.android.ui.activity.ActivityScreen
import io.github.asancart.android.ui.activity.ActivityTab
import io.github.asancart.android.ui.activity.UnparsedDetailScreen
import io.github.asancart.android.ui.logs.LogsScreen
import io.github.asancart.android.ui.permissions.PermissionStatus
import io.github.asancart.android.ui.permissions.PermissionsScreen
import io.github.asancart.android.ui.Tab
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.AsancartTheme
import io.github.asancart.android.ui.welcome.WelcomeScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

/**
 * Renders the scaffold screens in light and dark, Persian RTL, at 360 x 760 dp, into
 * app/build/outputs/screenshots for comparison with design/mockups.html. CI uploads them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "fa-rIR-ldrtl-w360dp-h760dp-port-xhdpi")
class ScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val container get() = (RuntimeEnvironment.getApplication() as AsancartApp).container

    @Test fun welcomeLight() = shoot("welcome-light", dark = false) { WelcomeScreen(versionName = BuildConfig.VERSION_NAME, onStart = {}) }

    @Test fun welcomeDark() = shoot("welcome-dark", dark = true) { WelcomeScreen(versionName = BuildConfig.VERSION_NAME, onStart = {}) }

    @Test fun homeLight() = shoot("home-light", dark = false) { MainShell(Tab.HOME) }

    @Test fun homeDark() = shoot("home-dark", dark = true) { MainShell(Tab.HOME) }

    @Test fun activityLight() = shoot("activity-light", dark = false) { MainShell(Tab.ACTIVITY) }

    @Test fun activityDark() = shoot("activity-dark", dark = true) { MainShell(Tab.ACTIVITY) }

    @Test fun templatesLight() = shoot("templates-light", dark = false) { MainShell(Tab.TEMPLATES) }

    @Test fun templatesDark() = shoot("templates-dark", dark = true) { MainShell(Tab.TEMPLATES) }

    @Test fun settingsLight() = shoot("settings-light", dark = false) { MainShell(Tab.SETTINGS) }

    @Test fun settingsDark() = shoot("settings-dark", dark = true) { MainShell(Tab.SETTINGS) }

    private val now = Instant.now()
    private val samples = listOf(
        UnparsedSms("u1", "p", "700717", "\u0628\u0627\u0646\u0643 \u0645\u0644\u064A \u0627\u064A\u0631\u0627\u0646\n\u0627\u0646\u062A\u0642\u0627\u0644 \u0627\u0632 6219:5,000,000+\n\u062D\u0633\u0627\u0628:10000\n\u0645\u0627\u0646\u062F\u0647:203,088,329\n0820-09:14", now.minusSeconds(3600), UnparsedReason.NO_TEMPLATE_MATCHED, null, listOf("melli-interest", "melli-account", "melli-otp")),
        UnparsedSms("u2", "p", "Bank Mellat", "\u062D\u0633\u0627\u06281122334455\n\u0648\u0627\u0631\u06CC\u0632 \u0634\u0628\u06272,000,000\n\u0645\u0627\u0646\u062F\u064717,480,000\n05/08/19-18:30", now.minusSeconds(26 * 3600), UnparsedReason.DIRECTION_UNKNOWN, "mellat-account", listOf("mellat-interest", "mellat-account")),
    )

    @Composable
    private fun Sent(again: SendAgain) = ActivityScreen(
        ActivityTab.SENT, {}, emptyList(), {}, {},
        sent = listOf(ReportResult.Outcome.ACCEPTED to null, ReportResult.Outcome.DUPLICATE to null, ReportResult.Outcome.REJECTED to "UNKNOWN_CARD_KEY")
            .mapIndexed { i, (r, why) -> SentReport("r$i", "p", 2_500_000L * (i + 1), now.minusSeconds(3600L * i), r, why, now) },
        again = again,
    )

    @Test fun sentAgainPossible() = shoots("sent-again") { Sent(SendAgain.POSSIBLE) }

    @Test fun sentAgainRunning() = shoots("sent-again-running") { Sent(SendAgain.RUNNING) }

    @Test fun sentAgainQuestion() = shoots("sent-again-question") { SendAgainQuestion({}, {}) }

    @Composable
    private fun UnparsedList() = ActivityScreen(ActivityTab.UNPARSED, {}, samples, {}, {})

    @Test fun unparsedListLight() = shoot("unparsed-list-light", dark = false) { UnparsedList() }

    @Test fun unparsedListDark() = shoot("unparsed-list-dark", dark = true) { UnparsedList() }

    @Test fun unparsedDetailLight() = shoot("unparsed-detail-light", dark = false) { UnparsedDetailScreen(samples[0], {}, {}, {}) }

    @Test fun unparsedDetailDark() = shoot("unparsed-detail-dark", dark = true) { UnparsedDetailScreen(samples[1], {}, {}, {}) }

    private val someGranted = PermissionStatus(receiveSms = true, readSms = true, batteryExempt = false, notifications = true, autostartConfirmed = false, smsLocked = false)
    private val locked = someGranted.copy(receiveSms = false, readSms = false, smsLocked = true)

    @Test fun permissionsLight() = shoot("permissions-light", dark = false) { PermissionsScreen(someGranted, {}, {}, {}, {}, {}, {}, {}) }

    @Test fun permissionsLockedDark() = shoot("permissions-locked-dark", dark = true) { PermissionsScreen(locked, {}, {}, {}, {}, {}, {}, {}) }

    @Test fun logsLight() = shoot("logs-light", dark = false) { SampleLogs() }

    @Test fun logsDark() = shoot("logs-dark", dark = true) { SampleLogs() }

    @Composable
    private fun SampleLogs() = LogsScreen(
        profiles = container.profiles.profiles.collectAsState().value,
        optedIn = container.profiles.profiles.collectAsState().value.map { it.id }.toSet(),
        lines = listOf(
            "{\"time\":\"2026-11-12T10:00:00Z\",\"level\":\"INFO\",\"app\":\"android\",\"env\":\"debug\",\"msg\":\"profile_ready\",\"profile_id\":\"default\"}",
            "{\"time\":\"2026-11-12T10:00:05Z\",\"level\":\"WARN\",\"app\":\"android\",\"env\":\"debug\",\"msg\":\"templates_refresh_failed\",\"http\":\"503\"}",
        ),
        onBack = {},
        onCrashReports = { _, _ -> },
        onShare = {},
    )

    // T4.22: Profile setup and the Profile screen, each also with the largest text (200 %).
    private val unpaired get() = container.profiles.profiles.value.first()
    private val connection = Connection(
        "d1", "SM-A546E", ShopRef("s1", "کافه نارنج"),
        listOf(Card("c1", "k1", "6037********4821", "melli"), Card("c2", "k2", "6104********1907", "mellat")),
        StubDeviceApi.SAMPLE_BANKS,
    )
    private val paired get() = unpaired.copy(connection = connection)
    private val custom get() = unpaired.copy(name = "شعبه دو", target = ApiTarget.custom(TargetUrl.Valid("https://pay.example.com:8443")))

    @Composable
    private fun Target(p: Profile?, fixed: Boolean = false, why: Int = R.string.setup_fixed) = TargetScreen(p == null, fixed, why, p?.name ?: "پروفایل ۲", p?.target ?: container.platform, container.platform, false, false, false, {}, { _, _ -> })

    @Composable
    private fun Pair(p: Profile, code: String, state: PairState?, leftover: Leftover? = null) = PairScreen(p, code, {}, "SM-A546E", state, leftover, { _, _ -> }, {}, {})

    private fun card(p: Profile, blockers: Set<ActivationBlocker> = emptySet(), enabled: Boolean = false, revoked: Boolean = false, lost: Boolean = false, queue: Int = 0, error: SendError? = null, repairs: Map<CardBinding, BindingRepair> = emptyMap()) = ProfileCard(
        id = p.id, name = p.name, isPlatform = p.target.kind == ApiTarget.Kind.PLATFORM, shopName = p.connection?.shop?.name, host = p.target.host, enabled = enabled,
        blockers = blockers, queueLength = queue, boundCards = emptyList(), setupFinished = enabled, paired = p.paired, revoked = revoked, credentialLost = lost,
        lastSmsAt = now.minusSeconds(3600), lastSignalAt = now.minusSeconds(120), queueError = error, repairs = repairs, conflictWith = "شعبه دو".takeIf { ActivationBlocker.NO_SHARED_CARD in blockers },
    )

    @Composable
    private fun OneProfile(p: Profile, card: ProfileCard = card(p), leftover: Leftover? = null, refresh: RefreshState? = null) = ProfileScreen(p, card, leftover, refresh, null, 0, ProfileActions(), now)

    @Test fun setupTarget() = shoots("setup-target") { Target(unpaired) }

    @Test fun setupTargetCustom() = shoots("setup-target-custom") { Target(custom) }

    @Test fun setupRename() = shoots("setup-rename") { Target(paired, fixed = true) }

    @Test fun setupCode() = shoots("setup-code") { Pair(unpaired, "K7QM-2XP4", null) }

    // T4.21: the QR scan; no camera in a test, so its picture is empty.
    @Composable
    private fun Scan(state: ScanState, sees: String? = null) = PairScreen(unpaired, "", {}, "SM-A546E K7QM", null, null, { _, _ -> }, {}, {}, scan = { enabled, onCode ->
        QrScanCard(state, unpaired.target, enabled, { m, onText, _ -> Box(m); LaunchedEffect(Unit) { if (sees != null) onText(sees) } }, {}, {}, {}, {}, onCode)
    })

    @Test fun setupScan() = shoots("setup-scan") { Scan(ScanState.CLOSED) }

    @Test fun setupScanOpen() = shoots("setup-scan-open") { Scan(ScanState.OPEN) }

    @Test fun setupScanOther() = shoots("setup-scan-other") { Scan(ScanState.OPEN, """{"v":1,"url":"https://pay.example.com","code":"K7QM-2XP4","cards":[]}""") }

    @Test fun setupScanLocked() = shoots("setup-scan-locked") { Scan(ScanState.LOCKED) }

    @Test fun setupScanFailed() = shoots("setup-scan-failed") { Scan(ScanState.FAILED) }

    @Test fun setupCodeWaiting() = shoots("setup-code-waiting") { PairScreen(paired.copy(connection = connection.copy(revokedAt = now)), "", {}, "SM-A546E K7QM", null, null, { _, _ -> }, {}, {}, waiting = listOf("کافه نارنج" to 3)) }

    @Test fun unparsedOtherShop() = shoots("unparsed-other-shop") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.OTHER_SHOP, reportId = "r", shop = ShopRef("s", "کافه نارنج"), waits = true), {}, {}, {}) }

    @Test fun unparsedOtherShopUnread() = shoots("unparsed-other-shop-unread") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.OTHER_SHOP, shop = ShopRef("s", "کافه نارنج")), {}, {}, {}) }

    @Test fun setupConnectedMoved() = shoots("setup-connected-moved") { ConnectedScreen(paired.copy(enabled = false), connection, null, {}, {}, movedFrom = "فروشگاه قدیمی") }

    @Test fun setupCodeBusy() = shoots("setup-code-busy") { Pair(unpaired, "K7QM-2XP4", PairState.Running) }

    @Test fun setupCodeLost() = shoots("setup-code-lost") { Pair(custom, "K7QM-2XP4", PairState.Failed(PairFailure.AnswerLost), leftover = Leftover(custom.target.baseUrl, setOf("SM-A546E K7QM"), answerLost = true)) }

    @Test fun setupCodeLimit() = shoots("setup-code-limit") { Pair(unpaired, "K7QM-2XP4", PairState.Failed(PairFailure.DeviceLimit)) }

    @Test fun setupConnected() = shoots("setup-connected") { ConnectedScreen(paired, connection, null, {}, {}) }

    @Test fun setupConnectedNoCards() = shoots("setup-connected-no-cards") { ConnectedScreen(paired, connection.copy(cards = emptyList()), Leftover(paired.target.baseUrl, setOf("SM-A546E K7QM"), answerLost = true), {}, {}) }

    @Test fun profileUnpaired() = shoots("profile-unpaired") { OneProfile(unpaired) }

    @Test fun profileBlocked() = shoots("profile-blocked") { OneProfile(paired, card(paired, ActivationBlocker.entries.toSet()), refresh = RefreshState.Failed(ApiResult.Unreachable("x"))) }

    @Test fun profileOn() = shoots("profile-on") { OneProfile(paired, card(paired, enabled = true), refresh = RefreshState.Done(now)) }

    @Test fun profileRevoked() = shoots("profile-revoked") { OneProfile(paired, card(paired, revoked = true, enabled = true, queue = 3)) }

    @Test fun profileLost() = shoots("profile-lost") { OneProfile(paired, card(paired, lost = true)) }

    @Test fun profileReplaced() = shoots("profile-replaced") { OneProfile(paired, leftover = Leftover(paired.target.baseUrl, setOf("SM-A546E K7QM"), answerLost = false, replaced = true)) }

    @Test fun setupSpareOthers() = shoots("setup-spare-others") {
        PairScreen(unpaired, "", {}, "SM-A546E K7QM", null, Leftover(unpaired.target.baseUrl, setOf("SM-A546E K7QM"), answerLost = true), { _, _ -> }, {}, {}, otherWorks = true)
    }

    @Test fun setupOtherServiceBefore() = shoots("setup-other-before") { Pair(custom, "", null, leftover = Leftover("https://api.asancart.org", setOf("SM-A546E K7QM"), answerLost = true)) }

    @Test fun setupPhoneFull() = shoots("setup-phone-full") { Pair(unpaired, "K7QM-2XP4", PairState.Failed(PairFailure.PhoneStorage)) }

    @Test fun setupRenamePairing() = shoots("setup-rename-pairing") { Target(unpaired, fixed = true, why = R.string.setup_fixed_pairing) }

    @Test fun elsewhere() = shoots("elsewhere") { ElsewhereDialog("https://pay.example.com:8443", setOf("SM-A546E K7QM", "گوشی صندوق"), keepOne = true) {} }

    @Test fun homeProfiles() = shoots("home-profiles") {
        HomeScreen(HomeUiState(listOf(card(paired, enabled = true), card(paired.copy(id = "r", name = "شعبه دو"), revoked = true), card(custom.copy(id = "c")))), 0, HomeActions(), { _, _ -> }, now = now)
    }

    // T4.23, T4.44, T4.47, T4.41: Card Bindings, the setup checklist, the signal card, Home with trouble.
    private val listen = CardBinding("700717", "melli-account", listOf("k1"))
    private val listening get() = paired.copy(cardBindings = listOf(listen))

    private fun official(name: String, bank: String, sender: String) =
        StoredTemplate(name, bank, 1, false, ParserTemplate(name = name, senderPatterns = listOf(sender), pattern = "^بانک ملی ایران\\nانتقال:(?<amount>[\\d,]+)\\+[\\s\\S]*$", direction = Direction.Fixed(true), priority = 10))

    private val templates = listOf(official("melli-account", "melli", "700717"), official("melli-transfer", "melli", "700717"), official("mellat-account", "mellat", "Bank Mellat"))
    private val bankSms = IncomingSms("700717", "بانک ملی ایران\nانتقال:25,000,000+\nحساب:10000\nمانده:198,088,329\n0820-14:21", now.minusSeconds(3600))

    @Composable
    private fun Listener(p: Profile, input: ListenerInput, inbox: List<IncomingSms>? = listOf(bankSms), problem: BindingProblem? = null, typing: Boolean = false, byHand: Boolean = true, locked: Boolean = false) {
        val processor = SmsProcessor(DefaultTemplateEngine())
        val view = ListenerView.of(input, p, templates, inbox.orEmpty()) { sms, b -> processor.preview(sms, p, b, templates) }
        ListenerScreen(p.connection!!, isNew = p.cardBindings.isEmpty(), isLast = false, view, true, input, typing, inbox == null, locked, byHand, problem, false, ListenerActions())
    }

    @Test fun listener() = shoots("listener") { Listener(paired, ListenerInput(listOf("k1"))) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1700dp-port-xhdpi")
    fun listenerWhole() = shoots("listener-whole") { Listener(listening, ListenerInput(listOf("k1"), "700717", "melli-account")) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1500dp-port-xhdpi")
    fun listenerClosed() = shoots("listener-closed") { Listener(paired, ListenerInput(listOf("k2"), ""), inbox = null, typing = true) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1700dp-port-xhdpi")
    fun listenerOtherBank() = shoots("listener-other-bank") {
        Listener(paired, ListenerInput(listOf("k2"), "700717", "melli-account"), problem = BindingProblem.OtherBank("melli", setOf("mellat")))
    }

    private val many get() = paired.copy(connection = connection.copy(cards = (1..12).map { connection.cards.first().copy(cardId = "m$it", cardKey = "m$it", maskedNumber = "6037********${3340 + it}") }))

    @Test fun listenerAsk() = shoots("listener-ask") { Listener(paired, ListenerInput(listOf("k1")), inbox = null, byHand = false) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w320dp-h533dp-port-hdpi")
    fun listenerAskSmall() = shoots("listener-ask-320") { Listener(many, ListenerInput(listOf("m5")), inbox = null, byHand = false) }

    @Test fun listenerLocked() = shoots("listener-locked") { Listener(paired, ListenerInput(listOf("k1")), inbox = null, locked = true) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun listenerByHand() = shoots("listener-by-hand") { Listener(paired, ListenerInput(listOf("k1")), inbox = null) }

    @Test fun listenerMany() = shoots("listener-many") { Listener(many, ListenerInput(listOf("m5"))) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w320dp-h533dp-port-hdpi")
    fun listenerManySmall() = shoots("listener-many-320") { Listener(many, ListenerInput(listOf("m5"))) }

    @Test fun checklistStart() = shoots("checklist-start") { SetupScreen(paired, connection, card(paired, setOf(ActivationBlocker.NO_CARD_BINDING, ActivationBlocker.SMS_PERMISSION_MISSING)), 3, null, ProfileActions(), {}) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun checklistDone() = shoots("checklist-done") {
        val p = paired.copy(cardBindings = listOf(listen, CardBinding("Bank Mellat", "mellat-account", listOf("k2"))))
        SetupScreen(p, connection, card(p, enabled = true).copy(test = TestState.Ok(now, 87)), 0, null, ProfileActions(), {})
    }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1800dp-port-xhdpi")
    fun profileWhole() = shoots("profile-whole") {
        val p = paired.copy(cardBindings = listOf(listen, CardBinding("Bank Mellat", "melli-account", listOf("k2"))), heartbeat = HeartbeatSetting(true, 900))
        OneProfile(p, card(p, setOf(ActivationBlocker.NO_SHARED_CARD), repairs = mapOf(p.cardBindings[1] to BindingRepair.OTHER_BANK)))
    }

    @Test fun signalInterval() = shoots("signal") { Column { SignalCard(HeartbeatSetting(true, 900)) { true }; SignalCard(HeartbeatSetting(false, 900)) { false } } }

    @Test fun homeAllOk() = shoots("home-all-ok") { HomeScreen(HomeUiState(listOf(card(listening, enabled = true))), 0, HomeActions(), { _, _ -> }, now = now) }

    @Test fun homeCantSend() = shoots("home-cant-send") {
        val p = card(listening, enabled = true, queue = 2, error = SendError.Answer(503, "HTTP_ERROR", ""))
        HomeScreen(HomeUiState(listOf(p, card(listening.copy(id = "2", name = "شعبه دو"), enabled = true, repairs = mapOf(listen to BindingRepair.CARD_GONE)).copy(signalError = SendError.Answer(503, "HTTP_ERROR", "")))), 0, HomeActions(), { _, _ -> }, now = now)
    }

    // T4.51: the Templates tab and the editor of custom templates.
    private val mine = StoredTemplate("custom/my-melli-transfer", null, 1, true, ParserTemplate(name = "my-melli-transfer", senderPatterns = listOf("700717", "+98700717"), pattern = "^بانک ملی ایران\\nانتقال:(?<amount>[\\d,]+)\\+\\nحساب:\\d+\\nمانده:[\\d,]+\\n\\d+-\\d+:\\d+$", direction = Direction.Fixed(true), priority = 50))

    @Composable
    private fun Edit(form: CustomTemplateForm, tries: Int = 0, closed: Boolean = false, refused: TemplateSaved? = null, canSave: Boolean = true, inbox: List<IncomingSms> = listOf(bankSms, samples[0].sms)) =
        TemplateEditScreen(isNew = tries > 0, form, TemplateTrial.of(form, if (closed) emptyList() else inbox, null)!!, tries, closed, refused, false, canSave, TemplateEditActions())

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun templatesOwnBank() = shoots("templates-own") {
        TemplatesScreen(templates + official("saderat-account", "saderat", "x") + mine, TemplatesCheck(now.minusSeconds(3600)), listOf(paired.copy(connection = connection.copy(cards = connection.cards.take(1)))), {}, {}, {}, now)
    }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun templatesNoCards() = shoots("templates-failed") { TemplatesScreen(templates, TemplatesCheck(now.minusSeconds(26 * 3600), failed = true), listOf(unpaired), {}, {}, {}, now) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h2300dp-port-xhdpi")
    fun templateEdit() = shoots("template-edit") { Edit(CustomTemplateForm.of(mine.template)) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h2300dp-port-xhdpi")
    fun templateErrors() = shoots("template-errors") { Edit(CustomTemplateForm.from("700717", bankSms.body).copy(mode = CustomTemplateForm.Mode.KEYWORD, priority = "x"), tries = 1) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun templateSlow() = shoots("template-slow") { Edit(CustomTemplateForm.of(mine.template).copy(pattern = "^(?<amount>\\d+)(?:(?:[ab]{100}){100})?$"), canSave = false) }

    @Test @Config(qualifiers = "fa-rIR-ldrtl-w360dp-h1100dp-port-xhdpi")
    fun templateReference() = shoots("template-reference") {
        val later = IncomingSms(bankSms.sender, bankSms.body.replace("5,000,000", "7,500,000"), bankSms.receivedAt.plusSeconds(7_200))
        Edit(CustomTemplateForm.of(mine.template).copy(pattern = "^بانک ملی ایران\\nانتقال:(?<amount>[\\d,]+)\\+\\nحساب:(?<reference>\\d+)\\nمانده:[\\d,]+\\n\\d+-\\d+:\\d+$"), canSave = false, inbox = listOf(later, bankSms))
    }

    @Test fun templateTop() = shoots("template-top") { Edit(CustomTemplateForm.from("700717", bankSms.body).copy(name = "melli-account"), tries = 1, closed = true, refused = TemplateSaved.NameTaken) }

    @Test fun templateLeave() = shoots("template-leave") {
        Ask(stringResource(R.string.template_leave_ask), stringResource(R.string.template_leave_body), stringResource(R.string.template_leave_yes), {}, {}, no = stringResource(R.string.template_leave_no))
    }

    @Test fun templateReread() = shoots("template-reread") { RereadOffer(3, {}, {}) }

    @Test fun unparsedOtherBank() = shoots("unparsed-other-bank") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.OTHER_BANK, reportId = "r"), {}, {}, {}) }
    @Test fun unparsedRefused() = shoots("unparsed-refused") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.REFUSED, reportId = "r"), {}, {}, {}) }
    @Test fun unparsedTooSlow() = shoots("unparsed-too-slow") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.TEMPLATE_TOO_SLOW, templateName = "my-melli-transfer"), {}, {}, {}) }
    @Test fun unparsedRepeated() = shoots("unparsed-repeated") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.REPEATED, templateName = "my-bank"), {}, {}, {}) }
    @Test fun unparsedOtherSender() = shoots("unparsed-other-sender") { UnparsedDetailScreen(samples[0].copy(reason = UnparsedReason.OTHER_SENDER, reportId = "r"), {}, {}, {}) }
    @Test fun unparsedTooLate() = shoots("unparsed-too-late") { Told(androidx.compose.ui.res.stringResource(R.string.unparsed_too_late_title), androidx.compose.ui.res.stringResource(R.string.unparsed_too_late_body)) {} }

    /** Light, dark, and light with 200 % text. */
    private fun shoots(name: String, content: @Composable () -> Unit) {
        var dark by mutableStateOf(false)
        var scale by mutableStateOf(1f)
        val app = container
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalAppContainer provides app, LocalLayoutDirection provides LayoutDirection.Rtl, LocalDensity provides Density(density.density, scale)) {
                AsancartTheme(dark = dark) { Box(Modifier.fillMaxSize().background(AcTheme.colors.bg)) { content() } }
            }
        }
        save("$name-light")
        dark = true
        save("$name-dark")
        dark = false
        scale = 2f
        save("$name-200")
    }

    private fun save(name: String) {
        rule.waitForIdle()
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File("build/outputs/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shoot(name: String, dark: Boolean, content: @Composable () -> Unit) {
        val app = container
        // The one-time crash-report question is a dialog: answered here so the screen is alone.
        app.crashReports.markAsked()
        rule.setContent {
            CompositionLocalProvider(LocalAppContainer provides app, LocalLayoutDirection provides LayoutDirection.Rtl) {
                // Screens drawn alone get the theme background the app's shell gives them.
                AsancartTheme(dark = dark) { Box(Modifier.fillMaxSize().background(AcTheme.colors.bg)) { content() } }
            }
        }
        save(name)
    }
}
