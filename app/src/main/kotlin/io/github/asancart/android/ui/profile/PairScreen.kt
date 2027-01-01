package io.github.asancart.android.ui.profile

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.DeviceName
import io.github.asancart.android.core.profile.Leftover
import io.github.asancart.android.core.profile.PairFailure
import io.github.asancart.android.core.profile.PairState
import io.github.asancart.android.core.profile.PairingCode
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.worksAt
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcField
import io.github.asancart.android.ui.components.AcIcon
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.KeyValues
import io.github.asancart.android.ui.components.ListGroup
import io.github.asancart.android.ui.components.ListRow
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.Screen
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.ScreenFoot
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.SecureScreen
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone

/**
 * The typed pairing code. Here and not in saved state: it is a secret until it is used, and saved state
 * is kept by the system outside the app. A rotation keeps it; a new process doesn't, and most likely
 * the code was used by then.
 */
class PairCodeModel : ViewModel() {
    var code by mutableStateOf("")

    override fun onCleared() {
        code = ""
    }
}

/**
 * Design screens 3 and 4 (REQ-APP-023): pair by QR code or typed code, for a new Profile or again inside the same one
 * (REQ-APP-030). The Pair runs in [io.github.asancart.android.core.profile.ProfileTasks], so leaving
 * the screen doesn't stop it. [onPaired]: this Profile is paired and can be used.
 */
@Composable
fun PairRoute(profile: Profile, onBack: () -> Unit, onPaired: () -> Unit, camera: QrCamera = PhoneCamera) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    val hasCamera = remember(context) { context.hasCamera() }
    val tasks = container.profileTasks
    val states by tasks.pairing.collectAsStateWithLifecycle()
    val leftovers by tasks.leftovers.collectAsStateWithLifecycle()
    val waiting by container.capture.waiting.collectAsStateWithLifecycle()
    val model = viewModel(key = "pair:" + profile.id) { PairCodeModel() }
    val state = states[profile.id]
    // Also a Pair that ended while the screen, or the process, was away.
    val usable = remember(profile, state) {
        state != PairState.Running && profile.paired && !profile.revoked && !container.connections.credentialLost(profile.id)
    }
    LaunchedEffect(state, usable) {
        if (usable) {
            model.code = ""
            tasks.clearPair(profile.id)
            onPaired()
        }
    }
    PairScreen(
        profile = profile,
        code = model.code,
        onCode = {
            model.code = it
            tasks.clearPair(profile.id)
        },
        defaultDeviceName = profile.connection?.deviceName ?: DeviceName.default(Build.MODEL, container.settings.deviceTag),
        state = state,
        leftover = leftovers[profile.id],
        waiting = waiting[profile.id].orEmpty(),
        onPair = { code, name -> tasks.pair(profile.id, code, name) },
        onLeftoverChecked = { tasks.leftoverChecked(profile.id) },
        onBack = onBack,
        otherWorks = otherWorks(profile, leftovers[profile.id]),
        scan = if (hasCamera) { enabled, onCode -> QrScanRoute(profile.target, enabled, camera, onCode) } else null,
    )
}

/** [scan]: the QR code part, given whether it can be used now and what to do with a code; null on a phone without a camera. */
@Composable
fun PairScreen(
    profile: Profile,
    code: String,
    onCode: (String) -> Unit,
    defaultDeviceName: String,
    state: PairState?,
    leftover: Leftover?,
    onPair: (String, String) -> Unit,
    onLeftoverChecked: () -> Unit,
    onBack: () -> Unit,
    otherWorks: Boolean = false,
    scan: (@Composable (Boolean, (String) -> Unit) -> Unit)? = null,
    /** The Shops that reports of this Profile wait for, with their number. Which Shop a code is of is known only once it is used. */
    waiting: List<Pair<String, Int>> = emptyList(),
) {
    SecureScreen()
    var deviceName by rememberSaveable { mutableStateOf(defaultDeviceName) }
    var tried by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val scroll = rememberScrollState()
    val custom = profile.target.kind == ApiTarget.Kind.CUSTOM
    val parsed = PairingCode.parse(code, profile.target.kind)
    val name = DeviceName.clean(deviceName)
    val busy = state == PairState.Running
    val failure = (state as? PairState.Failed)?.why

    // The result is at the top, above the fields: bring it into view.
    LaunchedEffect(failure) { if (failure != null) scroll.animateScrollTo(0) }

    fun connect() {
        tried = true
        focus.clearFocus()
        if (busy || parsed !is PairingCode.Valid || name == null) return
        onPair(parsed.code, name)
    }

    Screen(stringResource(if (profile.paired) R.string.profile_reconnect else R.string.pair_title), onBack) {
        ScreenBody(Modifier.weight(1f), scroll) {
            if (failure != null) {
                val (title, body) = describe(failure, custom)
                AcBanner(R.drawable.ic_info, title, modifier = Modifier.announced(), tone = Tone.BAD, body = body)
            }
            if (leftover != null && !busy) LeftoverNote(leftover, profile, otherWorks, onLeftoverChecked)
            if (!busy) for ((shop, count) in waiting) {
                AcBanner(R.drawable.ic_send, stringResource(R.string.pair_waiting_title, PersianFormat.number(count.toLong()), "\u2068$shop\u2069"), body = stringResource(R.string.pair_waiting_body))
            }
            val intro = when {
                custom -> if (scan == null) R.string.pair_intro_custom else R.string.pair_intro_custom_scan
                else -> if (scan == null) R.string.pair_intro_platform else R.string.pair_intro_platform_scan
            }
            Text(stringResource(intro), style = AcTheme.type.small)
            scan?.invoke(!busy) { scanned ->
                onCode(scanned)
                tried = true
                focus.clearFocus()
                // Without a usable name the code waits in its field, and the name says what is wrong.
                if (!busy && name != null) onPair(scanned, name)
            }
            AcField(
                label = stringResource(R.string.pair_code),
                value = code,
                onValue = { onCode(it.take(CODE_MAX)) },
                help = stringResource(R.string.pair_code_help),
                error = if (tried) (parsed as? PairingCode.Invalid)?.let { stringResource(text(it.reason)) } else null,
                placeholder = if (custom) null else "K7QM-2XP4",
                ltr = true,
                enabled = !busy,
                keyboard = CODE_KEYBOARD,
            )
            AcField(
                label = stringResource(R.string.pair_device_name),
                value = deviceName,
                onValue = { deviceName = it.take(DeviceName.MAX) },
                help = stringResource(R.string.pair_device_name_help),
                error = if (tried && name == null) stringResource(R.string.pair_device_name_invalid) else null,
                enabled = !busy,
                keyboard = KeyboardOptions(imeAction = ImeAction.Done),
                actions = KeyboardActions(onDone = { connect() }),
            )
            AcCard(flat = true) {
                KeyValues(
                    stringResource(R.string.kv_profile) to profile.name,
                    stringResource(R.string.kv_service) to "\u2066${profile.target.host}\u2069",
                )
            }
        }
        ScreenFoot {
            PrimaryButton(stringResource(if (busy) R.string.pair_busy else R.string.pair_button), onClick = ::connect, busy = busy)
        }
    }
}

/** More than any code has; a pasted page doesn't fill the field. */
private const val CODE_MAX = 200

@StringRes
private fun text(reason: PairingCode.Reason): Int = when (reason) {
    PairingCode.Reason.BLANK -> R.string.pair_code_blank
    PairingCode.Reason.CHARACTERS -> R.string.pair_code_characters
    PairingCode.Reason.LENGTH -> R.string.pair_code_length
}

/** REQ-DEV-001's errors and REQ-APP-043's client-only results, in words: what happened, is the code still good, what to do. */
@Composable
internal fun describe(f: PairFailure, custom: Boolean): Pair<String, String> = when (f) {
    is PairFailure.CodeRefused ->
        stringResource(R.string.pair_fail_code) to stringResource(if (f.afterLostAnswer) R.string.pair_fail_code_after_lost else R.string.pair_fail_code_body)
    PairFailure.DeviceLimit -> stringResource(R.string.pair_fail_limit) to stringResource(R.string.pair_fail_limit_body)
    is PairFailure.TooManyTries -> stringResource(R.string.pair_fail_tries) to stringResource(R.string.pair_fail_tries_body, wait(f.retryAfterSec))
    PairFailure.NameRefused -> stringResource(R.string.pair_fail_name) to stringResource(R.string.pair_fail_name_body)
    PairFailure.NotReached ->
        stringResource(R.string.pair_fail_unreached) to stringResource(if (custom) R.string.pair_fail_unreached_custom else R.string.pair_fail_unreached_body)
    PairFailure.AnswerLost -> stringResource(R.string.pair_fail_lost) to stringResource(R.string.pair_fail_lost_body)
    PairFailure.PhoneStorage -> stringResource(R.string.pair_fail_phone) to stringResource(R.string.pair_fail_phone_body)
    PairFailure.StoreBusy -> stringResource(R.string.pair_fail_store) to stringResource(R.string.pair_fail_store_body)
    PairFailure.NotStoredUndone -> stringResource(R.string.pair_fail_not_stored) to stringResource(R.string.pair_fail_undone_body)
    PairFailure.NotStored -> stringResource(R.string.pair_fail_not_stored) to stringResource(R.string.pair_fail_not_undone_body)
    PairFailure.BadAnswer -> stringResource(R.string.pair_fail_answer) to stringResource(R.string.pair_fail_answer_body)
    PairFailure.ProfileGone -> stringResource(R.string.pair_fail_other) to stringResource(R.string.profile_gone)
    is PairFailure.Refused -> stringResource(R.string.pair_fail_other) to when {
        // The target's own words when it sent some, as for a failed send (REQ-APP-014).
        f.message.isNotBlank() -> f.message.take(MESSAGE_MAX)
        custom && f.httpStatus in setOf(404, 405) -> stringResource(R.string.pair_fail_not_found)
        else -> stringResource(R.string.error_http, PersianFormat.digits(f.httpStatus.toString()))
    }
}

@Composable
private fun wait(seconds: Long?): String = when {
    seconds == null || seconds <= 0 || seconds > 86_400 -> stringResource(R.string.wait_moments)
    seconds < 60 -> stringResource(R.string.wait_seconds, PersianFormat.number(seconds))
    seconds < 3600 -> stringResource(R.string.since_minutes, PersianFormat.number((seconds + 59) / 60))
    else -> stringResource(R.string.since_hours, PersianFormat.number((seconds + 3599) / 3600))
}

/** For the pairing code: as a password, so that no keyboard learns or suggests it; the text stays readable. */
internal val CODE_KEYBOARD = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Next)

/** Whether another Profile has a Device in use where [leftover] tells of an extra one (qa-91 N2). */
@Composable
internal fun otherWorks(profile: Profile, leftover: Leftover?): Boolean {
    val profiles by LocalAppContainer.current.profiles.profiles.collectAsStateWithLifecycle()
    return leftover != null && profiles.worksAt(leftover.service, exceptId = profile.id)
}

/** The dashboard may list a Device of this phone that nothing here uses: why, and which one to revoke ([Leftover]). */
@Composable
internal fun LeftoverNote(leftover: Leftover, profile: Profile, otherWorks: Boolean, onChecked: () -> Unit) {
    val why = stringResource(if (leftover.answerLost) R.string.leftover_answer_lost else R.string.leftover_replaced)
    // Lost before the Profile got another service: that one's dashboard is meant.
    val service = if (leftover.service == profile.target.baseUrl) null else stringResource(R.string.leftover_service, "\u2066${hostOf(leftover.service)}\u2069")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AcBanner(R.drawable.ic_info, stringResource(R.string.leftover_title), body = listOfNotNull(why, whichToRevoke(leftover.names, otherWorks), service).joinToString(" "))
        AcButton(stringResource(R.string.leftover_checked), onChecked, kind = ButtonKind.TEXT)
    }
}

/**
 * How to recognise the extra Device, without ever leading to another phone's (T4.56): by its name and by its
 * last contact, which goes on only for a Device in use; and when unsure, revoke nothing.
 */
@Composable
private fun whichToRevoke(names: Set<String>, otherWorks: Boolean): String {
    // LRI..PDI: a Latin name keeps its order in the Persian sentence.
    val name = names.filter { it.isNotBlank() }.joinToString(stringResource(R.string.leftover_or)) { "«\u2068$it\u2069»" }.ifEmpty { stringResource(R.string.leftover_this_phone) }
    return listOfNotNull(
        stringResource(R.string.leftover_which, name),
        if (otherWorks) stringResource(R.string.leftover_others) else null,
        stringResource(R.string.leftover_unsure),
    ).joinToString(" ")
}

/** The same for a [service] none of whose Profiles tells of it; [keepOne]: one of them does use a Device there. */
@Composable
internal fun ElsewhereDialog(service: String, names: Set<String>, keepOne: Boolean, onRead: () -> Unit) {
    val body = stringResource(R.string.elsewhere_body, "\u2066${hostOf(service)}\u2069")
    Told(stringResource(R.string.leftover_title), body + " " + whichToRevoke(names, keepOne), mustRead = true, onRead = onRead)
}

/** The host of a service's base URL, as the user knows it. */
private fun hostOf(baseUrl: String): String = ApiTarget(ApiTarget.Kind.CUSTOM, baseUrl).host

/** Design screen 5: the Shop and its Cards, as Pair answered. */
@Composable
fun ConnectedScreen(profile: Profile, connection: Connection, leftover: Leftover?, onLeftoverChecked: () -> Unit, onContinue: () -> Unit, otherWorks: Boolean = false, movedFrom: String? = null) {
    val c = AcTheme.colors
    val title = stringResource(R.string.connected_title)
    Column(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        ScreenBody(Modifier.weight(1f).padding(top = 14.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(84.dp).clip(CircleShape).background(c.ok.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                    AcIcon(R.drawable.ic_check, tint = c.ok, size = 44.dp)
                }
                Text(title, style = AcTheme.type.display, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.connected_body, connection.shop.name), style = AcTheme.type.small, color = c.muted, textAlign = TextAlign.Center)
            }
            // It was on before, and nothing is reported until the user has done this.
            if (movedFrom != null && !profile.enabled) AcBanner(R.drawable.ic_info, stringResource(R.string.moved_title), body = stringResource(R.string.moved_body, "\u2068$movedFrom\u2069"))
            if (leftover != null) LeftoverNote(leftover, profile, otherWorks, onLeftoverChecked)
            AcCard {
                KeyValues(
                    stringResource(R.string.kv_profile) to profile.name,
                    stringResource(R.string.kv_service) to "\u2066${profile.target.host}\u2069",
                    stringResource(R.string.kv_device) to connection.deviceName,
                )
            }
            SectionTitle(stringResource(R.string.cards_title))
            CardList(connection)
        }
        ScreenFoot { PrimaryButton(stringResource(R.string.setup_continue), onContinue) }
    }
}

/** The Shop's verified Cards: bank and masked number. */
@Composable
internal fun CardList(connection: Connection) {
    if (connection.cards.isEmpty()) {
        AcBanner(R.drawable.ic_info, stringResource(R.string.cards_none_title), tone = Tone.INFO, body = stringResource(R.string.cards_none_body))
        return
    }
    ListGroup {
        connection.cards.forEachIndexed { i, card ->
            ListRow(connection.bankName(card), divider = i > 0, sub = PersianFormat.card(card.maskedNumber))
        }
    }
}

/** The bank's Persian name; its id when the target sent no such Bank. */
internal fun Connection.bankName(card: Card): String = banks.firstOrNull { it.id == card.bankId }?.name ?: card.bankId
