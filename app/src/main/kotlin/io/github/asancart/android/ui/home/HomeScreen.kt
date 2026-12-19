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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcIcon
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.AcSwitch
import io.github.asancart.android.ui.components.Lead
import io.github.asancart.android.ui.components.LeadIcon
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.StatRow
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.AsancartMark
import io.github.asancart.android.ui.theme.Tone
import java.time.Instant

@Composable
fun HomeRoute(onOpenUnparsed: () -> Unit) {
    val container = LocalAppContainer.current
    val vm = viewModel {
        HomeViewModel(
            container.profiles,
            container.smsPermissions::granted,
            container.capture.queueSizes,
            container.sending.states,
            container.connections::credentialLost,
            container.sending::test,
        )
    }
    val state by vm.state.collectAsStateWithLifecycle()
    val unparsed by container.capture.unparsed.collectAsStateWithLifecycle()
    HomeScreen(state, unparsedCount = unparsed.size, onToggle = vm::setEnabled, onOpenUnparsed = onOpenUnparsed, onTest = vm::test)
}

/**
 * Home (design screen 10, REQ-APP-029), with the unparsed-SMS banner (REQ-APP-015), each Profile's
 * send state and test heartbeat (T4.4, REQ-APP-028) and the revoked or credential-lost banner
 * (REQ-APP-030, REQ-APP-030a). Not yet here: the new-Profile button and "continue setup" (T4.22).
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    unparsedCount: Int,
    onToggle: (String, Boolean) -> Unit,
    onOpenUnparsed: () -> Unit,
    onTest: (String) -> Unit = {},
    now: Instant = Instant.now(),
) {
    Column(Modifier.fillMaxSize()) {
        HomeHeader()
        ScreenBody {
            if (state.showAllOk) AcBanner(R.drawable.ic_check, stringResource(R.string.home_all_ok), tone = Tone.OK)
            if (unparsedCount > 0) {
                AcBanner(
                    icon = R.drawable.ic_sms,
                    title = stringResource(R.string.home_unparsed_title, PersianFormat.number(unparsedCount.toLong())),
                    body = stringResource(R.string.home_unparsed_body),
                    modifier = Modifier.clickable(role = Role.Button, onClick = onOpenUnparsed),
                )
            }
            SectionTitle(stringResource(R.string.home_section_profiles))
            for (profile in state.profiles) ProfileCardView(profile, onToggle, onTest, now)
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
        Text(stringResource(R.string.app_name), style = AcTheme.type.brand)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCardView(profile: ProfileCard, onToggle: (String, Boolean) -> Unit, onTest: (String) -> Unit, now: Instant) {
    val c = AcTheme.colors
    val context = LocalContext.current
    val none = "—"
    val notConnected = stringResource(R.string.profile_not_connected)
    AcCard {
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
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)) { append("\u2066${profile.host}\u2069") }
                    },
                    style = AcTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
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
        StatRow(
            PersianFormat.number(profile.queueLength.toLong()) to stringResource(R.string.profile_stat_queue),
            (profile.lastSmsAt?.let { TimeFormat.since(context, it, now) } ?: none) to stringResource(R.string.profile_stat_last_sms),
            (profile.lastSignalAt?.let { TimeFormat.since(context, it, now) } ?: none) to stringResource(R.string.profile_stat_last_signal),
        )
        when {
            profile.revoked -> AcBanner(R.drawable.ic_lock, stringResource(R.string.profile_revoked_title), tone = Tone.BAD, body = stringResource(R.string.profile_revoked_body))
            profile.credentialLost -> AcBanner(R.drawable.ic_lock, stringResource(R.string.profile_credential_lost_title), tone = Tone.BAD, body = stringResource(R.string.profile_credential_lost_body))
            profile.queueError != null -> Text(
                stringResource(R.string.profile_queue_error, describe(profile.queueError)),
                style = AcTheme.type.small,
                color = c.muted,
            )
        }
        val showChips = profile.boundCards.isNotEmpty() || !profile.enabled
        if (showChips) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (card in profile.boundCards) AcPill(PersianFormat.digits(card), dot = false)
                if (!profile.enabled) AcPill(stringResource(R.string.profile_off))
            }
        }
        if (!profile.setupFinished) AcPill(stringResource(R.string.profile_setup_unfinished), Tone.WARN)
        if (profile.paired && !profile.credentialLost) TestSignal(profile, onTest)
    }
}

/** REQ-APP-028: «ارسال سیگنال آزمایشی» and its result; on a revoked Profile «دوباره امتحان کن» (REQ-APP-030). */
@Composable
private fun TestSignal(profile: ProfileCard, onTest: (String) -> Unit) {
    when (val t = profile.test) {
        TestState.Busy -> AcBanner(R.drawable.ic_send, stringResource(R.string.profile_test_busy), tone = Tone.INFO)
        is TestState.Ok -> AcBanner(
            R.drawable.ic_check,
            stringResource(R.string.profile_test_ok_title, PersianFormat.digits(TimeFormat.clock(t.at))),
            tone = Tone.OK,
            body = stringResource(R.string.profile_test_ok_body, PersianFormat.number(t.latencyMs)),
        )
        is TestState.Failed -> AcBanner(R.drawable.ic_info, stringResource(R.string.profile_test_bad_title), tone = Tone.BAD, body = describe(t.error))
        is TestState.NotSent -> AcBanner(R.drawable.ic_info, stringResource(R.string.profile_test_bad_title), tone = Tone.BAD, body = stringResource(notSent(t.why)))
        null -> Unit
    }
    OutlinedButton(
        onClick = { onTest(profile.id) },
        enabled = profile.test != TestState.Busy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        AcIcon(R.drawable.ic_send, tint = AcTheme.colors.primaryText)
        Text(
            stringResource(if (profile.revoked) R.string.profile_try_again else R.string.profile_test_signal),
            style = AcTheme.type.button,
            color = AcTheme.colors.primaryText,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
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
