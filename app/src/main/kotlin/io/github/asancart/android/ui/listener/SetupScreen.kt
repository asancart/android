package io.github.asancart.android.ui.listener

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.RefreshState
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.BackTopBar
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.ScreenFoot
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.home.ProfileCard
import io.github.asancart.android.ui.home.TestSignal
import io.github.asancart.android.ui.home.TestState
import io.github.asancart.android.ui.profile.ProfileActions
import io.github.asancart.android.ui.profile.Refresh
import io.github.asancart.android.ui.profile.SwitchCard
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone

/** Which of the three steps are done (REQ-APP-024). */
data class SetupSteps(val listeners: Boolean, val permissions: Boolean, val test: Boolean) {
    val count: Int get() = listOf(listeners, permissions, test).count { it }

    companion object {
        /** [permissionsMissing]: required ones (REQ-APP-026). */
        fun of(profile: Profile, card: ProfileCard, permissionsMissing: Int): SetupSteps {
            val bound = profile.cardBindings.flatMap { it.cardKeys }.toSet()
            val cards = profile.connection?.cards.orEmpty()
            return SetupSteps(
                listeners = cards.isNotEmpty() && cards.all { it.cardKey in bound } && card.repairs.isEmpty(),
                permissions = permissionsMissing == 0,
                test = card.enabled && (card.lastSignalAt != null || card.test is TestState.Ok),
            )
        }
    }
}

/**
 * Design C4 (REQ-APP-024): what is left to do after pairing, in order. Every step can be left and
 * done later; Home leads back here.
 */
@Composable
fun SetupScreen(profile: Profile, connection: Connection, card: ProfileCard, permissionsMissing: Int, refresh: RefreshState?, actions: ProfileActions, onHome: () -> Unit) {
    val steps = SetupSteps.of(profile, card, permissionsMissing)
    Column(Modifier.fillMaxSize()) {
        BackTopBar(stringResource(R.string.checklist_title, profile.name), actions.onBack)
        ScreenBody(Modifier.weight(1f)) {
            Text(stringResource(R.string.checklist_done, PersianFormat.number(steps.count.toLong())), style = AcTheme.type.small, color = AcTheme.colors.muted)

            Step(stringResource(R.string.checklist_step_listeners), steps.listeners)
            ListenerList(connection, profile.cardBindings, card.repairs, actions.onOpenListener, actions.onNewListener)
            if (connection.cards.isEmpty()) Refresh(refresh, actions.onRefreshCards)

            Step(stringResource(R.string.checklist_step_permissions), steps.permissions)
            Text(
                if (steps.permissions) stringResource(R.string.settings_permissions_ok) else stringResource(R.string.settings_permissions_missing, PersianFormat.number(permissionsMissing.toLong())),
                style = AcTheme.type.small,
                color = AcTheme.colors.muted,
            )
            if (!steps.permissions) AcButton(stringResource(R.string.blocker_sms_open), actions.onOpenPermissions, Modifier.fillMaxWidth())

            Step(stringResource(R.string.checklist_step_test), steps.test)
            if (card.enabled || card.canTurnOn) {
                SwitchCard(profile, card, actions)
                if (card.enabled) TestSignal(card) { actions.onTest() }
            } else if (card.conflictWith != null) {
                AcBanner(R.drawable.ic_info, stringResource(R.string.blocker_no_shared, card.conflictWith))
            } else {
                AcBanner(R.drawable.ic_lock, stringResource(R.string.checklist_locked), tone = Tone.INFO)
            }
        }
        ScreenFoot {
            if (steps.count == 3) {
                PrimaryButton(stringResource(R.string.checklist_home), onHome)
            } else {
                AcButton(stringResource(R.string.checklist_later), onHome, Modifier.fillMaxWidth(), kind = ButtonKind.TONAL)
            }
        }
    }
}

@Composable
private fun Step(title: String, done: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = AcTheme.type.title, modifier = Modifier.weight(1f).semantics { heading() })
        if (done) AcPill(stringResource(R.string.checklist_step_done), Tone.OK)
    }
}
