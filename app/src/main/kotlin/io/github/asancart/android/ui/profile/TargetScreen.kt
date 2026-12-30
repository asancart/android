package io.github.asancart.android.ui.profile

import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.BuildConfig
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.PairState
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.TargetUrl
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcField
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.BackTopBar
import io.github.asancart.android.ui.components.Lead
import io.github.asancart.android.ui.components.LeadIcon
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.RadioMark
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.ScreenFoot
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.AsancartMark
import io.github.asancart.android.ui.theme.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Stores the first step of Profile setup once, whatever the screen does meanwhile (a double tap, a rotation). */
class TargetFormModel(private val setUp: suspend (String?, String, ApiTarget) -> Profile?) : ViewModel() {
    sealed interface State {
        data object Idle : State

        data object Busy : State

        data class Saved(val profileId: String) : State

        /** The Profile was removed meanwhile. */
        data object Gone : State

        /** The phone couldn't store it. */
        data object NotStored : State
    }

    var state: State by mutableStateOf(State.Idle)
        private set

    fun save(profileId: String?, name: String, target: ApiTarget) {
        if (state == State.Busy || state is State.Saved) return
        state = State.Busy
        viewModelScope.launch {
            state = try {
                setUp(profileId, name, target)?.let { State.Saved(it.id) } ?: State.Gone
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                State.NotStored
            }
        }
    }

    fun done() {
        state = State.Idle
    }
}

/**
 * Design screen 2 (REQ-APP-022): the Platform, preselected with its address built in, or another
 * service by the address the user types. [profile] null makes a new Profile (REQ-APP-020), which is
 * stored only when the user goes on. A paired Profile keeps its target: only its name is edited.
 */
@Composable
fun TargetRoute(profile: Profile?, profileCount: Int, onBack: () -> Unit, onSaved: (String) -> Unit) {
    val container = LocalAppContainer.current
    val model = viewModel(key = "target:" + (profile?.id ?: "new")) { TargetFormModel(container.connections::setUp) }
    val fallbackName = if (profileCount == 0) stringResource(R.string.profile_default_name) else stringResource(R.string.profile_numbered, PersianFormat.number(profileCount + 1L))
    val state = model.state
    val pairs by container.profileTasks.pairing.collectAsStateWithLifecycle()
    val pairing = profile != null && pairs[profile.id] == PairState.Running
    LaunchedEffect(state) {
        if (state is TargetFormModel.State.Saved) {
            model.done()
            onSaved(state.profileId)
        }
        if (state == TargetFormModel.State.Gone) {
            model.done()
            onBack()
        }
    }
    TargetScreen(
        isNew = profile == null,
        // A Pair on its way uses the service: only the name can change until it ends (qa-91 S6).
        fixed = profile?.paired == true || pairing,
        fixedWhy = if (pairing) R.string.setup_fixed_pairing else R.string.setup_fixed,
        initialName = profile?.name ?: fallbackName,
        initialTarget = profile?.target ?: container.platform,
        platform = container.platform,
        allowHttp = BuildConfig.DEBUG,
        busy = state == TargetFormModel.State.Busy,
        notStored = state == TargetFormModel.State.NotStored,
        onBack = onBack,
        onContinue = { name, target -> model.save(profile?.id, name, target) },
    )
}

@Composable
fun TargetScreen(
    isNew: Boolean,
    /** The target stays, only the name can change; [fixedWhy] says why. */
    fixed: Boolean,
    @StringRes fixedWhy: Int = R.string.setup_fixed,
    initialName: String,
    initialTarget: ApiTarget,
    platform: ApiTarget,
    allowHttp: Boolean,
    busy: Boolean,
    notStored: Boolean,
    onBack: () -> Unit,
    onContinue: (String, ApiTarget) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var custom by rememberSaveable { mutableStateOf(initialTarget.kind == ApiTarget.Kind.CUSTOM) }
    var url by rememberSaveable { mutableStateOf(if (initialTarget.kind == ApiTarget.Kind.CUSTOM) initialTarget.baseUrl else "") }
    // Errors show once the user wanted to go on, and then follow what is typed.
    var tried by rememberSaveable { mutableStateOf(false) }
    val parsed = TargetUrl.parse(url, allowHttp)

    fun next() {
        tried = true
        val target = if (fixed) initialTarget else if (custom) (parsed as? TargetUrl.Valid)?.let(ApiTarget::custom) else platform
        if (name.isNotBlank() && target != null) onContinue(name.trim(), target)
    }

    Column(Modifier.fillMaxSize()) {
        BackTopBar(stringResource(if (isNew) R.string.profile_new else if (fixed) R.string.setup_edit_title else R.string.setup_target_title), onBack)
        ScreenBody(Modifier.weight(1f)) {
            val intro = if (isNew) R.string.setup_target_intro_new else if (fixed) fixedWhy else R.string.setup_target_intro
            Text(stringResource(intro), style = AcTheme.type.small, color = AcTheme.colors.muted)
            if (notStored) AcBanner(R.drawable.ic_info, stringResource(R.string.error_phone_storage), modifier = Modifier.announced(), tone = Tone.BAD)
            AcField(
                label = stringResource(R.string.setup_name),
                value = name,
                onValue = { name = it.take(NAME_MAX) },
                error = if (tried && name.isBlank()) stringResource(R.string.setup_name_blank) else null,
                keyboard = KeyboardOptions(imeAction = ImeAction.Done),
            )
            if (fixed) return@ScreenBody
            SectionTitle(stringResource(R.string.setup_where))
            Option(
                selected = !custom,
                onSelect = { custom = false },
                lead = { Lead(Tone.PRIMARY) { AsancartMark(small = true, modifier = Modifier.width(28.dp)) } },
                title = stringResource(R.string.setup_platform),
                sub = stringResource(R.string.setup_platform_sub),
                badge = stringResource(R.string.setup_platform_badge),
            )
            Option(
                selected = custom,
                onSelect = { custom = true },
                lead = { LeadIcon(R.drawable.ic_code) },
                title = stringResource(R.string.setup_custom),
                sub = stringResource(R.string.setup_custom_sub),
            )
            if (custom) {
                AcField(
                    label = stringResource(R.string.setup_url),
                    value = url,
                    onValue = { url = it },
                    help = stringResource(R.string.setup_url_help),
                    error = if (tried) (parsed as? TargetUrl.Invalid)?.let { stringResource(text(it.reason)) } else null,
                    placeholder = "https://example.com",
                    ltr = true,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                )
            }
        }
        ScreenFoot { PrimaryButton(stringResource(if (fixed) R.string.setup_save else R.string.setup_continue), onClick = ::next, busy = busy) }
    }
}

private const val NAME_MAX = 60

@StringRes
private fun text(reason: TargetUrl.Reason): Int = when (reason) {
    TargetUrl.Reason.BLANK -> R.string.setup_url_blank
    TargetUrl.Reason.INVALID -> R.string.setup_url_invalid
    TargetUrl.Reason.HTTPS_REQUIRED -> R.string.setup_url_https
}

/** `.card.tap` with a radio mark: one of the two services. */
@Composable
private fun Option(selected: Boolean, onSelect: () -> Unit, lead: @Composable () -> Unit, title: String, sub: String, badge: String? = null) {
    val c = AcTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AcShapes.lg)
            .background(c.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) c.primary else c.line, AcShapes.lg)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioMark(selected)
        lead()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = AcTheme.type.title)
            Text(sub, style = AcTheme.type.small, color = c.muted)
            if (badge != null) AcPill(badge, Tone.OK, dot = false)
        }
    }
}
