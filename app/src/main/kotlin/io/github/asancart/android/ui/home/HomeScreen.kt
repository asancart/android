package io.github.asancart.android.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.profile.ActivationBlocker
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.AcSwitch
import io.github.asancart.android.ui.components.Lead
import io.github.asancart.android.ui.components.LeadIcon
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.StatRow
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.AsancartMark
import io.github.asancart.android.ui.theme.Tone
import java.time.Instant

/** Home and the Profile screen show the same state, so they share one model. */
@Composable
fun homeViewModel(): HomeViewModel {
    val container = LocalAppContainer.current
    return viewModel {
        HomeViewModel(
            container.profiles,
            container.smsPermissions::granted,
            container.capture.queueSizes,
            container.sending.states,
            container.connections::credentialLost,
            container.sending::test,
            container.capture.loadedTemplates,
            container.sending::heartbeatChanged,
            container.capture.refused,
        )
    }
}

/** Where a tap on Home leads. */
class HomeActions(
    val onOpenUnparsed: () -> Unit = {},
    val onOpenProfile: (String) -> Unit = {},
    /** «ادامه راه‌اندازی» of a Profile whose setup isn't finished (design C1). */
    val onContinueSetup: (String) -> Unit = {},
    /** Pair again inside the Profile (REQ-APP-030). */
    val onReconnect: (String) -> Unit = {},
    val onNewProfile: () -> Unit = {},
)

@Composable
fun HomeRoute(vm: HomeViewModel, actions: HomeActions) {
    val container = LocalAppContainer.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val state by vm.state.collectAsStateWithLifecycle()
    val unparsed by container.capture.unparsed.collectAsStateWithLifecycle()
    HomeScreen(state, unparsedCount = unparsed.size, actions = actions, onToggle = vm::setEnabled, onTest = vm::test)
}

/**
 * Home (design screen 10, REQ-APP-029), with the unparsed-SMS banner (REQ-APP-015), each Profile's
 * send state and the revoked or credential-lost banner with its ways back (REQ-APP-030,
 * REQ-APP-030a). A tap on a card opens the Profile screen, which has the test heartbeat (REQ-APP-028).
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    unparsedCount: Int,
    actions: HomeActions,
    onToggle: (String, Boolean) -> Unit,
    onTest: (String) -> Unit = {},
    now: Instant = Instant.now(),
) {
    val title = stringResource(R.string.nav_home)
    Column(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        HomeHeader()
        ScreenBody {
            if (state.showAllOk) AcBanner(R.drawable.ic_check, stringResource(R.string.home_all_ok), tone = Tone.OK)
            if (unparsedCount > 0) {
                AcBanner(
                    icon = R.drawable.ic_sms,
                    title = stringResource(R.string.home_unparsed_title, PersianFormat.number(unparsedCount.toLong())),
                    body = stringResource(R.string.home_unparsed_body),
                    modifier = Modifier.clickable(role = Role.Button, onClick = actions.onOpenUnparsed),
                )
            }
            SectionTitle(stringResource(R.string.home_section_profiles))
            for (profile in state.profiles) ProfileCardView(profile, actions, onToggle, onTest, now)
            AcButton(stringResource(R.string.profile_new), actions.onNewProfile, Modifier.fillMaxWidth(), icon = R.drawable.ic_plus)
        }
    }
}

@Composable
private fun HomeHeader() {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 34 dp is under the full mark's 48 dp minimum, so the small mark (BRAND-007).
        AsancartMark(small = true, modifier = Modifier.width(34.dp))
        Text(stringResource(R.string.app_name), style = AcTheme.type.brand, modifier = Modifier.semantics { heading() })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCardView(profile: ProfileCard, actions: HomeActions, onToggle: (String, Boolean) -> Unit, onTest: (String) -> Unit, now: Instant) {
    val c = AcTheme.colors
    val notConnected = stringResource(R.string.profile_not_connected)
    AcCard(Modifier.clip(AcShapes.lg).clickable(onClickLabel = stringResource(R.string.profile_open, profile.name), role = Role.Button) { actions.onOpenProfile(profile.id) }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (profile.isPlatform) {
                Lead(Tone.PRIMARY) { AsancartMark(small = true, modifier = Modifier.width(28.dp)) }
            } else {
                LeadIcon(R.drawable.ic_code)
            }
            Column(Modifier.weight(1f)) {
                Text(profile.name, style = AcTheme.type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    buildAnnotatedString {
                        append(profile.shopName ?: notConnected)
                        append(" · ")
                        // Host stays LTR inside the RTL line (U+2066..U+2069 isolate it).
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)) { append("\u2066${breakable(profile.host)}\u2069") }
                    },
                    style = AcTheme.type.caption,
                    color = c.muted,
                    maxLines = if (LocalDensity.current.fontScale > 1.3f) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AcSwitch(
                checked = profile.enabled,
                onCheckedChange = { onToggle(profile.id, it) },
                enabled = profile.enabled || profile.canTurnOn,
                description = stringResource(R.string.profile_switch_label, profile.name),
            )
        }
        ProfileStats(profile, now)
        when {
            profile.revoked -> AcBanner(R.drawable.ic_lock, stringResource(R.string.profile_revoked_title), tone = Tone.BAD, body = stringResource(R.string.profile_revoked_body))
            profile.credentialLost -> AcBanner(R.drawable.ic_lock, stringResource(R.string.profile_credential_lost_title), tone = Tone.BAD, body = stringResource(R.string.profile_credential_lost_body))
            profile.enabled && ActivationBlocker.SMS_PERMISSION_MISSING in profile.blockers -> AcBanner(R.drawable.ic_sms, stringResource(R.string.home_sms_missing), tone = Tone.BAD)
            profile.queueError != null -> Text(
                stringResource(R.string.profile_queue_error, describe(profile.queueError)),
                style = AcTheme.type.small,
                color = c.muted,
            )
            profile.enabled && profile.signalError != null -> Text(stringResource(R.string.profile_signal_error, describe(profile.signalError)), style = AcTheme.type.small, color = c.muted)
        }
        if (profile.repairs.isNotEmpty()) AcBanner(R.drawable.ic_info, stringResource(R.string.home_repair_title), body = stringResource(R.string.home_repair_body))
        val showChips = profile.boundCards.isNotEmpty() || !profile.enabled
        if (showChips) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (card in profile.boundCards) AcPill(PersianFormat.digits(card), dot = false)
                if (!profile.enabled) AcPill(stringResource(R.string.profile_off))
            }
        }
        if (profile.revoked || profile.credentialLost) {
            AcButton(stringResource(R.string.profile_reconnect), { actions.onReconnect(profile.id) }, Modifier.fillMaxWidth(), kind = ButtonKind.TONAL)
            if (profile.revoked) TestSignal(profile, onTest)
        } else if (!profile.setupFinished) {
            AcPill(stringResource(R.string.profile_setup_unfinished), Tone.WARN)
            AcButton(stringResource(R.string.profile_continue_setup), { actions.onContinueSetup(profile.id) }, Modifier.fillMaxWidth(), kind = ButtonKind.TONAL)
        }
    }
}

/** Queue length, and time since the last SMS and signal (REQ-APP-029). */
@Composable
internal fun ProfileStats(profile: ProfileCard, now: Instant) {
    val context = LocalContext.current
    val none = "—"
    StatRow(
        PersianFormat.number(profile.queueLength.toLong()) to stringResource(R.string.profile_stat_queue),
        (profile.lastSmsAt?.let { TimeFormat.since(context, it, now) } ?: none) to stringResource(R.string.profile_stat_last_sms),
        (profile.lastSignalAt?.let { TimeFormat.since(context, it, now) } ?: none) to stringResource(R.string.profile_stat_last_signal),
    )
}

/** REQ-APP-028: «ارسال سیگنال آزمایشی» and its result; on a revoked Profile «دوباره امتحان کن» (REQ-APP-030). */
@Composable
internal fun TestSignal(profile: ProfileCard, onTest: (String) -> Unit) {
    // Whoever pressed the button hears each step: under way, arrived, failed and why.
    val said = Modifier.announced()
    // A signal that arrived before the credential was refused would say the opposite of the banner above.
    when (val t = profile.test.takeUnless { profile.revoked && it is TestState.Ok }) {
        TestState.Busy -> AcBanner(R.drawable.ic_send, stringResource(R.string.profile_test_busy), said, tone = Tone.INFO)
        is TestState.Ok -> AcBanner(
            R.drawable.ic_check,
            stringResource(R.string.profile_test_ok_title, PersianFormat.digits(TimeFormat.clock(t.at))),
            said,
            tone = Tone.OK,
            body = stringResource(R.string.profile_test_ok_body, PersianFormat.number(t.latencyMs)),
        )
        is TestState.Failed -> AcBanner(R.drawable.ic_info, stringResource(R.string.profile_test_bad_title), said, tone = Tone.BAD, body = describe(t.error))
        is TestState.NotSent -> AcBanner(R.drawable.ic_info, stringResource(R.string.profile_test_bad_title), said, tone = Tone.BAD, body = stringResource(notSent(t.why)))
        null -> Unit
    }
    AcButton(
        stringResource(if (profile.revoked) R.string.profile_try_again else R.string.profile_test_signal),
        onClick = { onTest(profile.id) },
        modifier = Modifier.fillMaxWidth(),
        icon = R.drawable.ic_send,
        enabled = profile.test != TestState.Busy,
    )
}

private fun notSent(why: Beat.Why): Int = when (why) {
    Beat.Why.REVOKED -> R.string.profile_revoked_title
    Beat.Why.CREDENTIAL_LOST -> R.string.profile_credential_lost_title
    Beat.Why.NOT_PAIRED, Beat.Why.GONE -> R.string.error_not_paired
}

/**
 * The error as the user reads it (REQ-APP-014, REQ-APP-028): the target's own message when it sent
 * one (Persian on the Platform), else what happened, with the HTTP status.
 */
@Composable
internal fun describe(e: SendError): String = when (e) {
    is SendError.Unreachable ->
        if (e.reason == ReportSender.STORE_UNAVAILABLE) stringResource(R.string.error_store_unavailable) else stringResource(R.string.error_unreachable)
    // Status 0: no request failed, the phone couldn't write its own state down.
    is SendError.Answer -> if (e.httpStatus == 0) stringResource(R.string.error_phone_storage) else e.message.ifBlank { stringResource(R.string.error_http, PersianFormat.digits(e.httpStatus.toString())) }
}

/** At large text a host with a port is longer than its line: it breaks before the port or a dot, never inside a number (T4.56). */
internal fun breakable(host: String): String = host.replace(".", "\u200B.").replace(":", "\u200B:")
