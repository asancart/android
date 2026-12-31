package io.github.asancart.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.profile.ActivationBlocker
import io.github.asancart.android.core.profile.Leftover
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.profile.RefreshState
import io.github.asancart.android.core.profile.RemoveState
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcSwitch
import io.github.asancart.android.ui.components.BackTopBar
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.KeyValues
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.home.HomeViewModel
import io.github.asancart.android.ui.home.ProfileCard
import io.github.asancart.android.ui.home.ProfileStats
import io.github.asancart.android.ui.home.TestSignal
import io.github.asancart.android.ui.home.describe
import io.github.asancart.android.ui.listener.ListenerList
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone
import java.time.Instant

/** What the Profile screen can start; the shell and the containers do it. */
class ProfileActions(
    val onBack: () -> Unit = {},
    val onToggle: (Boolean) -> Unit = {},
    /** Setup's first step: a Profile not paired yet. */
    val onConnect: () -> Unit = {},
    /** Pair again inside this Profile (REQ-APP-030). */
    val onReconnect: () -> Unit = {},
    val onEdit: () -> Unit = {},
    val onTest: () -> Unit = {},
    val onRefreshCards: () -> Unit = {},
    val onLeftoverChecked: () -> Unit = {},
    val onOpenPermissions: () -> Unit = {},
    /** The argument: also when Unpair fails (REQ-APP-040). */
    val onRemove: (Boolean) -> Unit = {},
    val onRemovalRead: () -> Unit = {},
    /** A Card Binding, by its place in the Profile's list. */
    val onOpenListener: (Int) -> Unit = {},
    /** A new Card Binding for the Card with this id. */
    val onNewListener: (String?) -> Unit = {},
    /** False when the phone couldn't store it. */
    val onHeartbeat: (HeartbeatSetting) -> Boolean = { true },
)

/** Design screen 11: one Profile's switch, connection, Cards and removal. */
@Composable
fun ProfileRoute(profile: Profile, vm: HomeViewModel, onBack: () -> Unit, onConnect: () -> Unit, onReconnect: () -> Unit, onEdit: () -> Unit, onOpenPermissions: () -> Unit, onOpenListener: (Int) -> Unit, onNewListener: (String?) -> Unit) {
    val container = LocalAppContainer.current
    val tasks = container.profileTasks
    val state by vm.state.collectAsStateWithLifecycle()
    val leftovers by tasks.leftovers.collectAsStateWithLifecycle()
    val refreshing by tasks.refreshing.collectAsStateWithLifecycle()
    val removing by tasks.removing.collectAsStateWithLifecycle()
    val unparsed by container.capture.unparsed.collectAsStateWithLifecycle()
    // An SMS permission granted in the system settings changes what blocks the switch.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val card = state.profiles.firstOrNull { it.id == profile.id } ?: return
    ProfileScreen(
        profile = profile,
        card = card,
        leftover = leftovers[profile.id],
        refresh = refreshing[profile.id],
        removal = removing[profile.id],
        unparsedCount = unparsed.count { it.profileId == profile.id },
        actions = ProfileActions(
            onBack = onBack,
            onToggle = { vm.setEnabled(profile.id, it) },
            onConnect = onConnect,
            onReconnect = onReconnect,
            onEdit = onEdit,
            onTest = { vm.test(profile.id) },
            onRefreshCards = { tasks.refresh(profile.id) },
            onLeftoverChecked = { tasks.leftoverChecked(profile.id) },
            onOpenPermissions = onOpenPermissions,
            onRemove = { tasks.remove(profile.id, evenIfUnpairFails = it) },
            onRemovalRead = { tasks.clearRemoval(profile.id) },
            onOpenListener = onOpenListener,
            onNewListener = onNewListener,
            onHeartbeat = { vm.setHeartbeat(profile.id, it) },
        ),
        otherWorks = otherWorks(profile, leftovers[profile.id]),
    )
}

@Composable
fun ProfileScreen(
    profile: Profile,
    card: ProfileCard,
    leftover: Leftover?,
    refresh: RefreshState?,
    removal: RemoveState?,
    unparsedCount: Int,
    actions: ProfileActions,
    now: Instant = Instant.now(),
    otherWorks: Boolean = false,
) {
    val connection = profile.connection
    val removing = removal == RemoveState.Running
    var askRemove by rememberSaveable { mutableStateOf(false) }

    // Found out by a button further down, e.g. the Cards refresh: the reason and the way back are at the top.
    val scroll = rememberScrollState()
    val cutOff = card.revoked || card.credentialLost
    LaunchedEffect(cutOff) { if (cutOff) scroll.animateScrollTo(0) }

    Column(Modifier.fillMaxSize()) {
        BackTopBar(profile.name, actions.onBack)
        ScreenBody(scroll = scroll) {
            if (cutOff) Reconnect(card, actions)
            if (leftover != null) LeftoverNote(leftover, profile, card.credentialLost, otherWorks, actions.onLeftoverChecked)
            if (connection == null) {
                AcCard {
                    Text(stringResource(R.string.blocker_not_paired), style = AcTheme.type.bodyMedium)
                    KeyValues(stringResource(R.string.kv_service) to "\u2066${profile.target.host}\u2069")
                    PrimaryButton(stringResource(R.string.profile_connect), actions.onConnect, enabled = !removing)
                }
            } else {
                SwitchCard(profile, card, actions)
                SectionTitle(stringResource(R.string.listeners_title))
                ListenerList(connection, profile.cardBindings, card.repairs, actions.onOpenListener, actions.onNewListener)
                if (connection.cards.isNotEmpty()) {
                    AcButton(stringResource(R.string.listener_new), { actions.onNewListener(null) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_plus)
                }
                // Neither can fetch Cards: a revoked credential is refused, a lost one can't be sent.
                if (!card.revoked && !card.credentialLost) Refresh(refresh, actions.onRefreshCards)
                SectionTitle(stringResource(R.string.profile_section_connection))
                AcCard {
                    KeyValues(
                        stringResource(R.string.kv_service) to "\u2066${profile.target.host}\u2069",
                        stringResource(R.string.kv_shop) to connection.shop.name,
                        stringResource(R.string.kv_device) to connection.deviceName,
                    )
                    ProfileStats(card, now)
                    if (card.queueError != null) {
                        Text(stringResource(R.string.profile_queue_error, describe(card.queueError)), style = AcTheme.type.small, color = AcTheme.colors.muted)
                    }
                    // On a revoked Profile the same heartbeat is «دوباره امتحان کن», in the banner above.
                    if (!card.revoked && !card.credentialLost) TestSignal(card) { actions.onTest() }
                    AcButton(stringResource(R.string.setup_edit_title), actions.onEdit, Modifier.fillMaxWidth(), kind = ButtonKind.TEXT, enabled = !removing)
                }
                SectionTitle(stringResource(R.string.signal_title))
                SignalCard(profile.heartbeat, actions.onHeartbeat)
            }
            AcButton(
                stringResource(if (removing) R.string.remove_busy else R.string.remove_profile),
                onClick = { askRemove = true },
                modifier = Modifier.fillMaxWidth(),
                kind = ButtonKind.DANGER,
                icon = R.drawable.ic_trash,
                enabled = !removing,
            )
        }
    }

    if (askRemove) {
        val lines = listOfNotNull(
            stringResource(if (profile.paired) R.string.remove_ask_paired else R.string.remove_ask_unpaired),
            if (card.queueLength > 0) stringResource(R.string.remove_ask_queue, PersianFormat.number(card.queueLength.toLong())) else null,
            if (unparsedCount > 0) stringResource(R.string.remove_ask_unparsed, PersianFormat.number(unparsedCount.toLong())) else null,
        )
        Ask(
            title = stringResource(R.string.remove_ask_title, profile.name),
            body = lines.joinToString("\n\n"),
            yes = stringResource(R.string.remove_yes),
            onYes = {
                askRemove = false
                actions.onRemove(false)
            },
            onNo = { askRemove = false },
        )
    }
    when (removal) {
        is RemoveState.UnpairFailed -> Ask(
            title = stringResource(R.string.remove_failed_title),
            body = describe(removal.failure) + "\n\n" + stringResource(R.string.remove_failed_body),
            yes = stringResource(R.string.remove_anyway),
            onYes = { actions.onRemove(true) },
            onNo = actions.onRemovalRead,
            retry = { actions.onRemove(false) },
        )
        RemoveState.CredentialLost -> Ask(
            title = stringResource(R.string.remove_lost_title),
            body = stringResource(R.string.remove_lost_body),
            yes = stringResource(R.string.remove_anyway),
            onYes = { actions.onRemove(true) },
            onNo = actions.onRemovalRead,
        )
        RemoveState.PhoneStorage -> Told(stringResource(R.string.remove_not_done), stringResource(R.string.error_phone_storage), onRead = actions.onRemovalRead)
        // Removed: the Profile, and this screen, are gone; the shell tells the user.
        is RemoveState.Removed, RemoveState.Running, null -> Unit
    }
}

/** REQ-APP-030, REQ-APP-030a: why nothing is sent, and the way back. */
@Composable
private fun Reconnect(card: ProfileCard, actions: ProfileActions) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AcBanner(
            R.drawable.ic_lock,
            stringResource(if (card.revoked) R.string.profile_revoked_title else R.string.profile_credential_lost_title),
            tone = Tone.BAD,
            body = stringResource(if (card.revoked) R.string.profile_revoked_body else R.string.profile_credential_lost_body),
        )
        PrimaryButton(stringResource(R.string.profile_reconnect), actions.onReconnect)
        if (card.revoked) TestSignal(card) { actions.onTest() }
    }
}

/** REQ-APP-027: the switch, and while it can't be turned on, why. */
@Composable
internal fun SwitchCard(profile: Profile, card: ProfileCard, actions: ProfileActions) {
    AcCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (card.enabled) R.string.profile_on else R.string.profile_off), style = AcTheme.type.title)
                Text(stringResource(if (card.enabled) R.string.profile_on_sub else R.string.profile_off_sub), style = AcTheme.type.small, color = AcTheme.colors.muted)
            }
            AcSwitch(
                checked = card.enabled,
                onCheckedChange = actions.onToggle,
                enabled = card.enabled || card.canTurnOn,
                description = stringResource(R.string.profile_switch_label, profile.name),
            )
        }
        for (b in card.blockers) {
            Text(
                "• " + when (b) {
                    ActivationBlocker.NO_CARD_BINDING -> stringResource(R.string.blocker_no_binding)
                    ActivationBlocker.SMS_PERMISSION_MISSING -> stringResource(R.string.blocker_sms)
                    ActivationBlocker.NO_SHARED_CARD -> stringResource(R.string.blocker_no_shared, card.conflictWith.orEmpty())
                },
                style = AcTheme.type.small,
                color = AcTheme.colors.warn,
            )
        }
        if (ActivationBlocker.SMS_PERMISSION_MISSING in card.blockers) {
            AcButton(stringResource(R.string.blocker_sms_open), actions.onOpenPermissions, Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun Refresh(state: RefreshState?, onRefresh: () -> Unit) {
    when (state) {
        is RefreshState.Done -> Text(
            stringResource(R.string.cards_refresh_ok, PersianFormat.digits(TimeFormat.clock(state.at))),
            style = AcTheme.type.small,
            color = AcTheme.colors.muted,
            modifier = Modifier.announced(),
        )
        is RefreshState.Failed -> AcBanner(R.drawable.ic_info, stringResource(R.string.cards_refresh_failed), Modifier.announced(), Tone.BAD, describe(state.result))
        RefreshState.PhoneStorage -> AcBanner(R.drawable.ic_info, stringResource(R.string.cards_refresh_failed), Modifier.announced(), Tone.BAD, stringResource(R.string.error_phone_storage))
        RefreshState.Running, null -> Unit
    }
    AcButton(
        stringResource(if (state == RefreshState.Running) R.string.cards_refresh_busy else R.string.cards_refresh),
        onRefresh,
        Modifier.fillMaxWidth(),
        icon = R.drawable.ic_refresh,
        enabled = state != RefreshState.Running,
    )
}

/** A failed call of the Profile screen, in the words Home uses for a failed send (REQ-APP-014). */
@Composable
internal fun describe(r: ApiResult<*>): String = when (r) {
    is ApiResult.Unreachable -> stringResource(if (r.reason == ProfileConnections.STORE_UNAVAILABLE) R.string.error_store_unavailable else R.string.error_unreachable)
    ApiResult.NoCredential -> stringResource(R.string.profile_credential_lost_title)
    is ApiResult.Error -> when {
        r.code == ErrorCode.PROFILE_NOT_FOUND -> stringResource(R.string.profile_gone)
        r.code == ErrorCode.INVALID_RESPONSE -> stringResource(R.string.answer_not_understood)
        r.message.isNotBlank() -> r.message.take(MESSAGE_MAX)
        else -> stringResource(R.string.error_http, PersianFormat.digits(r.httpStatus.toString()))
    }
    is ApiResult.Ok -> ""
}

/** The most of a target's own message a screen shows. */
internal const val MESSAGE_MAX = 300

/** A question with a dangerous yes. [retry]: a third way, first in line. */
@Composable
internal fun Ask(title: String, body: String, yes: String, onYes: () -> Unit, onNo: () -> Unit, retry: (() -> Unit)? = null) {
    AlertDialog(
        onDismissRequest = onNo,
        title = { Text(title, style = AcTheme.type.title) },
        text = { DialogText(body) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (retry != null) TextButton(onClick = retry) { Text(stringResource(R.string.profile_try_again), color = AcTheme.colors.primaryText) }
                TextButton(onClick = onYes) { Text(yes, color = AcTheme.colors.bad) }
                TextButton(onClick = onNo) { Text(stringResource(R.string.cancel), color = AcTheme.colors.muted) }
            }
        },
        containerColor = AcTheme.colors.surface,
    )
}

/** At 200 % text on a small phone it is longer than the screen. */
@Composable
internal fun DialogText(text: String) = Text(text, Modifier.verticalScroll(rememberScrollState()), style = AcTheme.type.small)

/** A message to read and close. */
@Composable
internal fun Told(title: String, body: String, mustRead: Boolean = false, onRead: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!mustRead) onRead() },
        title = { Text(title, style = AcTheme.type.title) },
        text = { DialogText(body) },
        confirmButton = { TextButton(onClick = onRead) { Text(stringResource(R.string.ok), color = AcTheme.colors.primaryText) } },
        containerColor = AcTheme.colors.surface,
    )
}
