package io.github.asancart.android.ui.templates

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.capture.TemplateDeleted
import io.github.asancart.android.capture.TemplateSaved
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.template.CustomTemplateForm
import io.github.asancart.android.core.template.CustomTemplateForm.Mode
import io.github.asancart.android.core.template.TemplateResult
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.template.TemplateStatus
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcField
import io.github.asancart.android.ui.components.BackTopBar
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.KeyValues
import io.github.asancart.android.ui.components.Option
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.ScreenFoot
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.SecureScreen
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.profile.Ask
import io.github.asancart.android.ui.profile.DialogText
import io.github.asancart.android.ui.profile.Told
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * «قالب سفارشی» (design screen 15, DEC-014): the custom template [name], or a new one, made from the
 * unparsed SMS [smsId] if given (design C10). [onClose]: saved, deleted, or gone.
 */
@Composable
fun TemplateEditRoute(name: String?, smsId: String?, onClose: () -> Unit, onOpenPermissions: () -> Unit) {
    val capture = LocalAppContainer.current.capture
    val model = viewModel(key = "template:$smsId:$name") {
        TemplateEditModel(
            edited = capture.templates.value.firstOrNull { it.custom && it.name == name }?.template,
            madeFrom = capture.unparsed.value.firstOrNull { it.id == smsId }?.sms,
            readInbox = capture::recentInbox,
            store = capture::saveCustomTemplate,
            remove = capture::deleteCustomTemplate,
        )
    }
    val gone = name != null && model.edited == null
    LaunchedEffect(model.deleted, gone) { if (model.deleted || gone) onClose() }
    if (gone) return
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.loadInbox() }
    var askLeave by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = model.unsaved) { askLeave = true }
    val form = model.form
    val inbox = model.inbox
    // Off the main thread, and not for every letter: it runs the pattern on real SMS.
    val trial by produceState(remember { TemplateTrial(form, emptyList(), emptyList(), emptyList(), tooSlow = false, null) }, form, inbox) {
        delay(200)
        withContext(Dispatchers.Default) { TemplateTrial.of(form, inbox, model.madeFrom) { isActive } }?.let { value = it }
    }
    TemplateEditScreen(
        isNew = model.edited == null,
        form = form,
        trial = trial,
        tries = model.tries,
        inboxClosed = model.inboxClosed,
        refused = model.refused,
        busy = model.busy,
        canSave = trial.allows(form, inbox),
        actions = TemplateEditActions({ if (model.unsaved) askLeave = true else onClose() }, model::change, { model.save(trial) }, model::delete, onOpenPermissions),
    )
    // Saved meanwhile: nothing to lose any more.
    if (askLeave && model.unsaved) {
        Ask(
            title = stringResource(R.string.template_leave_ask),
            body = stringResource(R.string.template_leave_body),
            yes = stringResource(R.string.template_leave_yes),
            no = stringResource(R.string.template_leave_no),
            onYes = onClose,
            onNo = { askLeave = false },
        )
    }
    when (val r = model.notDeleted) {
        is TemplateDeleted.InUse -> Told(
            stringResource(R.string.template_in_use_title),
            stringResource(R.string.template_in_use_body, r.profiles.joinToString(stringResource(R.string.list_and)) { "«\u2068$it\u2069»" }),
            onRead = model::deleteAnswerRead,
        )
        TemplateDeleted.NotStored -> Told(stringResource(R.string.template_not_stored_title), stringResource(R.string.error_phone_storage), onRead = model::deleteAnswerRead)
        TemplateDeleted.Ok, null -> Unit
    }
    if (model.saved) {
        val unparsed by capture.unparsed.collectAsStateWithLifecycle()
        val waiting = remember { unparsed.count { it.reason != UnparsedReason.REPEATED && it.reason != UnparsedReason.OTHER_SHOP } }
        if (waiting == 0) {
            LaunchedEffect(Unit) { onClose() }
        } else {
            RereadOffer(waiting, onYes = { capture.reread(); onClose() }, onNo = onClose)
        }
    }
}

/** REQ-APP-015: saving a custom template offers to read the unparsed list again. */
@Composable
internal fun RereadOffer(count: Int, onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo,
        title = { Text(stringResource(R.string.template_saved_title), style = AcTheme.type.title) },
        text = { DialogText(stringResource(R.string.template_saved_body, PersianFormat.number(count.toLong()))) },
        confirmButton = { TextButton(onClick = onYes) { Text(stringResource(R.string.template_reread_yes), color = AcTheme.colors.primaryText) } },
        dismissButton = { TextButton(onClick = onNo) { Text(stringResource(R.string.template_reread_no), color = AcTheme.colors.muted) } },
        containerColor = AcTheme.colors.surface,
    )
}

class TemplateEditActions(
    val onBack: () -> Unit = {},
    val onChange: (CustomTemplateForm) -> Unit = {},
    val onSave: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onOpenPermissions: () -> Unit = {},
)

@Composable
fun TemplateEditScreen(
    isNew: Boolean,
    form: CustomTemplateForm,
    trial: TemplateTrial,
    /** How often save was pressed: from the first time on, errors are shown. */
    tries: Int,
    inboxClosed: Boolean,
    refused: TemplateSaved?,
    busy: Boolean,
    /** The trial of the form as it stands has ended, and found nothing against it ([TemplateTrial.allows]). */
    canSave: Boolean,
    actions: TemplateEditActions,
) {
    // It shows real SMS with their balances.
    SecureScreen()
    val scroll = rememberScrollState()
    var askDelete by rememberSaveable { mutableStateOf(false) }
    // The trial lags behind the typing; an error that was just put right must not stay.
    val errors = if (tries > 0) remember(form) { (form.check() as? TemplateSchema.Result.Invalid)?.errors.orEmpty() } else emptyList()

    @Composable
    fun wrong(vararg fields: String): String? = errors.filter { it.field() in fields }.map { it.text() }.distinct().joinToString("\n").ifEmpty { null }

    // Save was pressed at the foot; the errors are above.
    LaunchedEffect(tries, refused) { if (tries > 0 && (errors.isNotEmpty() || refused != null)) scroll.animateScrollTo(0) }
    val ltr = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)

    Column(Modifier.fillMaxSize()) {
        BackTopBar(stringResource(if (isNew) R.string.templates_new else R.string.template_edit_title), actions.onBack)
        ScreenBody(Modifier.weight(1f), scroll) {
            when {
                refused == TemplateSaved.NotStored -> AcBanner(R.drawable.ic_info, stringResource(R.string.template_not_stored_title), Modifier.announced(), Tone.BAD, stringResource(R.string.error_phone_storage))
                errors.isNotEmpty() -> AcBanner(R.drawable.ic_info, stringResource(R.string.template_not_saved), Modifier.announced(), Tone.BAD, wrong("schema_version", "flags", "normalize", "amount_unit", "direction.mode", "direction.value", ""))
            }
            Text(stringResource(R.string.template_edit_intro), style = AcTheme.type.small, color = AcTheme.colors.muted)
            AcField(
                label = stringResource(R.string.template_name),
                value = form.name,
                onValue = { actions.onChange(form.copy(name = it.lowercase().take(NAME_MAX))) },
                help = stringResource(if (isNew) R.string.template_name_help else R.string.template_name_fixed),
                error = if (refused == TemplateSaved.NameTaken) stringResource(R.string.template_error_name_taken) else wrong("name"),
                ltr = true,
                enabled = isNew && !busy,
                keyboard = ltr,
            )
            AcField(
                label = stringResource(R.string.template_senders),
                value = form.senders,
                onValue = { actions.onChange(form.copy(senders = it)) },
                help = stringResource(R.string.template_senders_help),
                error = wrong("sender_patterns"),
                ltr = true,
                enabled = !busy,
                keyboard = KeyboardOptions(autoCorrectEnabled = false),
            )
            AcField(
                label = stringResource(R.string.template_pattern),
                value = form.pattern,
                onValue = { actions.onChange(form.copy(pattern = it)) },
                help = stringResource(R.string.template_pattern_help),
                // At once: save is closed meanwhile, and this says why.
                error = when {
                    refused == TemplateSaved.TooSlow || (trial.tooSlow && trial.form.pattern == form.pattern) -> stringResource(R.string.template_error_too_slow)
                    trial.referenceRepeats && trial.form.pattern == form.pattern && trial.form.senders == form.senders -> stringResource(R.string.template_error_reference_repeats)
                    else -> wrong("pattern")
                },
                ltr = true,
                lines = 4,
                enabled = !busy,
                keyboard = KeyboardOptions(autoCorrectEnabled = false),
            )

            SectionTitle(stringResource(R.string.template_direction))
            for ((mode, title, sub) in MODES) Option(form.mode == mode, { actions.onChange(form.copy(mode = mode)) }, stringResource(title), stringResource(sub))
            if (form.mode == Mode.KEYWORD) {
                AcField(stringResource(R.string.template_incoming), form.incoming, { actions.onChange(form.copy(incoming = it)) }, help = stringResource(R.string.template_incoming_help), error = wrong("direction.in"), enabled = !busy)
                AcField(stringResource(R.string.template_outgoing), form.outgoing, { actions.onChange(form.copy(outgoing = it)) }, help = stringResource(R.string.template_outgoing_help), error = wrong("direction.out"), enabled = !busy)
            }

            SectionTitle(stringResource(R.string.template_unit))
            Option(!form.toman, { actions.onChange(form.copy(toman = false)) }, stringResource(R.string.template_unit_rial), null)
            Option(form.toman, { actions.onChange(form.copy(toman = true)) }, stringResource(R.string.template_unit_toman), stringResource(R.string.template_unit_toman_sub))
            AcField(
                label = stringResource(R.string.template_priority),
                value = form.priority,
                onValue = { actions.onChange(form.copy(priority = it.take(4))) },
                help = stringResource(R.string.template_priority_help),
                error = wrong("priority"),
                ltr = true,
                enabled = !busy,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
            )

            Trial(trial, inboxClosed, actions.onOpenPermissions)
            if (!isNew) AcButton(stringResource(R.string.template_delete), { askDelete = true }, Modifier.fillMaxWidth(), kind = ButtonKind.DANGER, icon = R.drawable.ic_trash, enabled = !busy)
        }
        ScreenFoot { PrimaryButton(stringResource(R.string.template_save), actions.onSave, enabled = canSave, busy = busy) }
    }
    if (askDelete) {
        Ask(
            title = stringResource(R.string.template_delete_ask),
            body = stringResource(R.string.template_delete_body),
            yes = stringResource(R.string.remove_yes),
            onYes = {
                askDelete = false
                actions.onDelete()
            },
            onNo = { askDelete = false },
        )
    }
}

private val MODES = listOf(
    Triple(Mode.FIXED, R.string.template_mode_fixed, R.string.template_mode_fixed_sub),
    Triple(Mode.SIGN, R.string.template_mode_sign, R.string.template_mode_sign_sub),
    Triple(Mode.KEYWORD, R.string.template_mode_keyword, R.string.template_mode_keyword_sub),
)
private const val NAME_MAX = 60

/** What the template reads in the phone's own SMS of its senders. Nothing is sent from here (DEC-003). */
@Composable
private fun Trial(trial: TemplateTrial, inboxClosed: Boolean, onOpenPermissions: () -> Unit) {
    val c = AcTheme.colors
    SectionTitle(stringResource(R.string.template_trial))
    if (inboxClosed) {
        AcBanner(R.drawable.ic_eyeoff, stringResource(R.string.listener_no_read_title), body = stringResource(R.string.template_trial_no_read))
        AcButton(stringResource(R.string.blocker_sms_open), onOpenPermissions, Modifier.fillMaxWidth())
    }
    if (trial.sms.isEmpty()) {
        if (!inboxClosed) Text(stringResource(R.string.template_trial_none), style = AcTheme.type.small, color = c.muted)
        return
    }
    val context = LocalContext.current
    var at by remember(trial.sms) { mutableIntStateOf(0) }
    val sms = trial.sms.getOrNull(at) ?: return
    if (trial.results.size > 1) {
        Text(
            stringResource(R.string.template_trial_count, PersianFormat.number(trial.results.size.toLong()), PersianFormat.number(trial.deposits.toLong())),
            style = AcTheme.type.small,
        )
    }
    AcCard {
        Text(TimeFormat.smsTime(context, sms.receivedAt), style = AcTheme.type.caption, color = c.muted)
        Text(
            sms.body,
            style = AcTheme.type.small.copy(lineHeight = AcTheme.type.body.lineHeight),
            modifier = Modifier.fillMaxWidth().clip(AcShapes.md).background(c.surface2).padding(horizontal = 12.dp, vertical = 10.dp),
        )
        Text(stringResource(R.string.listener_check_local), style = AcTheme.type.caption, color = c.muted)
        Result(trial.results.getOrNull(at))
        if (trial.sms.size > 1) {
            AcButton(stringResource(if (at < trial.sms.lastIndex) R.string.template_trial_older else R.string.template_trial_first), { at = if (at < trial.sms.lastIndex) at + 1 else 0 }, kind = ButtonKind.TEXT)
        }
    }
}

@Composable
private fun Result(r: TemplateResult?) {
    val c = AcTheme.colors
    if (r?.status == TemplateStatus.DEPOSIT) {
        AcBanner(R.drawable.ic_check, stringResource(R.string.template_result_deposit), tone = Tone.OK)
        val rows = listOfNotNull(
            stringResource(R.string.kv_amount) to stringResource(R.string.amount_rials, PersianFormat.number(r.amount!!)),
            r.reference?.let { stringResource(R.string.kv_reference) to "\u2066$it\u2069" },
        )
        KeyValues(*rows.toTypedArray())
        Text(stringResource(R.string.template_result_deposit_check), style = AcTheme.type.small, color = c.muted)
        return
    }
    val text = when {
        r == null -> R.string.template_result_errors
        r.status == TemplateStatus.IGNORED -> R.string.template_result_out
        r.status == TemplateStatus.DIRECTION_UNKNOWN -> R.string.template_result_direction
        r.status == TemplateStatus.BAD_AMOUNT -> R.string.template_result_amount
        r.gaveUp -> R.string.template_result_too_slow
        r.textTooLong -> R.string.template_result_too_long
        else -> R.string.template_result_no_match
    }
    Text(stringResource(text), style = AcTheme.type.small, color = if (r == null || r.status == TemplateStatus.IGNORED) c.ink else c.warn)
}
