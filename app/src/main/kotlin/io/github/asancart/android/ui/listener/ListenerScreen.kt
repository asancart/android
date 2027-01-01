package io.github.asancart.android.ui.listener

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.capture.CaptureDecision
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.profile.BindingProblem
import io.github.asancart.android.core.profile.BindingRepair
import io.github.asancart.android.core.profile.BindingRules
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.ui.capture.explanation
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcField
import io.github.asancart.android.ui.components.AcIcon
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.KeyValues
import io.github.asancart.android.ui.components.Option
import io.github.asancart.android.ui.components.PrimaryButton
import io.github.asancart.android.ui.components.Screen
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.ScreenFoot
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.SecureScreen
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.permissions.PermissionStatus
import io.github.asancart.android.ui.permissions.rememberSmsRequest
import io.github.asancart.android.ui.profile.Ask
import io.github.asancart.android.ui.profile.bankName
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * «شنونده کارت» (design C5, REQ-APP-002, REQ-APP-025): one Card Binding of [profile], at [place] in its
 * list, or a new one, for the Card with [cardId] if given. [onClose]: saved, deleted, or gone.
 */
@Composable
fun ListenerRoute(profile: Profile, place: Int?, cardId: String?, onClose: () -> Unit, onOpenPermissions: () -> Unit) {
    val container = LocalAppContainer.current
    val capture = container.capture
    val templates by capture.templates.collectAsStateWithLifecycle()
    val model = viewModel(key = "listener:${profile.id}:$place:$cardId") {
        val binding = place?.let(profile.cardBindings::getOrNull)
        val key = profile.connection?.cards?.firstOrNull { it.cardId == cardId }?.cardKey
        // One whose template became another bank's, or is gone, opens with the right one suggested (REQ-APP-007).
        val wrong = binding != null && BindingRules.repairs(profile, capture.loadedTemplates.value)[binding] in setOf(BindingRepair.OTHER_BANK, BindingRepair.NO_TEMPLATE)
        ListenerModel(
            replaced = binding,
            initial = if (binding != null) ListenerInput(binding.cardKeys, binding.sender, binding.templateName.takeUnless { wrong }) else ListenerInput(listOfNotNull(key)),
            readInbox = capture::recentInbox,
            store = { b, old -> container.bindings.let { editor -> withContext(Dispatchers.IO) { editor.save(profile.id, b, old) } } },
            remove = { b -> container.bindings.let { editor -> withContext(Dispatchers.IO) { editor.delete(profile.id, b) } } },
        )
    }
    val gone = (place != null && model.replaced == null) || profile.connection == null
    LaunchedEffect(model.done, gone) { if (model.done || gone) onClose() }
    LaunchedEffect(Unit) { if (capture.templates.value.isEmpty()) capture.refreshTemplates() }
    val context = LocalContext.current
    fun locked() = PermissionStatus.read(context, container.settings).smsLocked
    var smsLocked by remember { mutableStateOf(locked()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        smsLocked = locked()
        model.loadInbox()
    }
    val askSms = rememberSmsRequest { granted ->
        smsLocked = locked()
        if (granted) model.loadInbox() else model.chooseByHand()
    }
    val connection = profile.connection ?: return
    val input = model.input
    val inbox = model.inbox.orEmpty()
    // Off the main thread: it runs the templates on real SMS.
    val view by produceState<ListenerView?>(null, input, profile, templates, inbox) {
        value = withContext(Dispatchers.Default) {
            ListenerView.of(input, profile, templates, inbox) { sms, b -> capture.preview(sms, profile, b) }
        }
    }
    if (!model.loaded) return
    ListenerScreen(
        connection = connection,
        isNew = model.replaced == null,
        isLast = profile.cardBindings.size == 1 && profile.enabled,
        view = view ?: return,
        // What is on the screen follows what was chosen; saved is only what was shown.
        current = view?.input == input,
        input = input,
        typing = model.typing,
        inboxClosed = model.inboxClosed,
        smsLocked = smsLocked,
        byHand = model.byHand,
        problem = model.problem,
        busy = model.busy,
        actions = ListenerActions(
            onBack = onClose,
            onCard = { model.toggleCard(it, profile) },
            onSender = model::chooseSender,
            onType = model::typeSender,
            onTemplate = model::chooseTemplate,
            onRefreshTemplates = { capture.refreshTemplates() },
            onAskSms = { if (smsLocked) onOpenPermissions() else askSms() },
            onByHand = model::chooseByHand,
            onSave = model::save,
            onDelete = model::delete,
        ),
    )
}

class ListenerActions(
    val onBack: () -> Unit = {},
    val onCard: (String) -> Unit = {},
    val onSender: (String) -> Unit = {},
    val onType: (String) -> Unit = {},
    val onTemplate: (String) -> Unit = {},
    val onRefreshTemplates: () -> Unit = {},
    /** The system's question, or when it doesn't ask any more the page that says what to do. */
    val onAskSms: () -> Unit = {},
    val onByHand: () -> Unit = {},
    val onSave: (CardBinding) -> Unit = {},
    val onDelete: () -> Unit = {},
)

@Composable
fun ListenerScreen(
    connection: Connection,
    isNew: Boolean,
    /** Deleting it turns the Profile off. */
    isLast: Boolean,
    view: ListenerView,
    current: Boolean,
    input: ListenerInput,
    typing: Boolean,
    inboxClosed: Boolean,
    /** Android refuses the SMS permission without asking (REQ-APP-026). */
    smsLocked: Boolean,
    /** The senders are shown also without the permission. */
    byHand: Boolean,
    problem: BindingProblem?,
    busy: Boolean,
    actions: ListenerActions,
) {
    // It shows a real SMS with its balance.
    SecureScreen()
    val scroll = rememberScrollState()
    var tried by rememberSaveable { mutableStateOf(false) }
    var askDelete by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(problem) { if (problem != null) scroll.animateScrollTo(0) }
    val scope = rememberCoroutineScope()
    var sendersAt by remember { mutableIntStateOf(0) }
    fun showSenders() {
        scope.launch { scroll.animateScrollTo(sendersAt) }
    }

    Screen(stringResource(if (isNew) R.string.listener_new else R.string.listener_title), actions.onBack) {
        ScreenBody(Modifier.weight(1f), scroll) {
            if (problem != null) AcBanner(R.drawable.ic_info, stringResource(R.string.listener_error_title), Modifier.announced(), Tone.BAD, describe(problem, connection))
            Cards(connection, input.cardKeys, actions.onCard)
            if (tried && input.cardKeys.isEmpty()) Wrong(R.string.listener_error_card)
            if (input.cardKeys.isNotEmpty()) {
                Box(Modifier.onPlaced { sendersAt = it.positionInParent().y.roundToInt() }) { SectionTitle(stringResource(R.string.listener_sender)) }
                if (tried && view.sender == null) Wrong(R.string.listener_error_sender)
                Senders(view, typing, input.sender.orEmpty(), inboxClosed, smsLocked, byHand, actions)
                if (view.sender != null) {
                    Template(view, chosen = input.templateName != null, actions)
                    Check(view, connection)
                }
            }
            if (!isNew) {
                AcButton(stringResource(R.string.listener_delete), { askDelete = true }, Modifier.fillMaxWidth(), kind = ButtonKind.DANGER, icon = R.drawable.ic_trash, enabled = !busy)
            }
        }
        ScreenFoot {
            // Always in view beside the button: with many Cards or large text the sender itself is screens away.
            // The keyboard is there for the sender only, and leaves no room on a small phone.
            val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            if (input.cardKeys.isNotEmpty() && !keyboard) SenderLine(view.sender, onClick = ::showSenders)
            PrimaryButton(
                stringResource(R.string.listener_save),
                onClick = {
                    tried = true
                    when {
                        input.cardKeys.isEmpty() -> scope.launch { scroll.animateScrollTo(0) }
                        view.sender == null -> showSenders()
                        current -> view.binding?.let(actions.onSave)
                    }
                },
                busy = busy,
            )
        }
    }
    if (askDelete) {
        val lines = listOfNotNull(
            stringResource(R.string.listener_delete_body, connection.cardsText(input.cardKeys)),
            if (isLast) stringResource(R.string.listener_delete_last) else null,
        )
        Ask(
            title = stringResource(R.string.listener_delete_ask),
            body = lines.joinToString("\n\n"),
            yes = stringResource(R.string.remove_yes),
            onYes = {
                askDelete = false
                actions.onDelete()
            },
            onNo = { askDelete = false },
        )
    }
}

@Composable
private fun Wrong(text: Int) = Text(stringResource(text), style = AcTheme.type.small, color = AcTheme.colors.bad, modifier = Modifier.announced())

/** Above "save": the sender it saves with. A tap leads to it. */
@Composable
private fun SenderLine(sender: String?, onClick: () -> Unit) {
    val c = AcTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(AcShapes.md).clickable(onClickLabel = stringResource(R.string.listener_foot_open), role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val color = if (sender == null) c.warn else c.ink
        AcIcon(R.drawable.ic_sms, tint = color, size = 20.dp)
        Text(
            if (sender == null) stringResource(R.string.listener_foot_none) else stringResource(R.string.listener_foot_sender, "\u2066$sender\u2069"),
            style = AcTheme.type.bodyMedium,
            color = color,
            modifier = Modifier.weight(1f),
        )
        AcIcon(R.drawable.ic_chev, tint = c.muted)
    }
}

/** More Cards than this are folded once one is chosen, so that the sender isn't far below. */
private const val CARDS_SHOWN = 3

/** The Shop's Cards, and the Binding's own ones that the Shop doesn't list any more, to take off. */
@Composable
private fun Cards(connection: Connection, chosen: List<String>, onCard: (String) -> Unit) {
    SectionTitle(stringResource(R.string.listener_cards))
    var all by rememberSaveable { mutableStateOf(chosen.isEmpty()) }
    val absent = chosen.filter { key -> connection.cards.none { it.cardKey == key } }
    val keys = connection.cards.map { it.cardKey } + absent
    val shown = if (all || keys.size <= CARDS_SHOWN || chosen.isEmpty()) keys else keys.filter { it in chosen }
    for (key in shown) {
        val card = connection.knownCard(key)
        CardChoice(
            title = card?.let { connection.bankName(it) } ?: stringResource(R.string.listener_unknown_card),
            sub = card?.let { PersianFormat.card(it.maskedNumber) },
            note = if (key in absent) stringResource(R.string.listener_card_absent) else null,
            checked = key in chosen,
        ) { onCard(key) }
    }
    if (connection.cards.groupBy { it.bankId }.any { it.value.size > 1 }) {
        Text(stringResource(R.string.listener_cards_help), style = AcTheme.type.small, color = AcTheme.colors.muted)
    }
    val rest = keys.size - shown.size
    if (rest > 0) AcButton(stringResource(R.string.listener_more_cards, PersianFormat.number(rest.toLong())), { all = true }, kind = ButtonKind.TEXT)
}

@Composable
private fun CardChoice(title: String, sub: String?, note: String?, checked: Boolean, onToggle: () -> Unit) {
    val c = AcTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AcShapes.lg)
            .background(c.surface)
            .border(if (checked) 2.dp else 1.dp, if (checked) c.primary else c.line, AcShapes.lg)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val box = RoundedCornerShape(6.dp)
        Box(
            Modifier.size(22.dp).clip(box).background(if (checked) c.primary else c.surface).border(2.dp, if (checked) c.primary else c.muted, box),
            contentAlignment = Alignment.Center,
        ) { if (checked) AcIcon(R.drawable.ic_check, tint = c.onPrimary, size = 16.dp) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = AcTheme.type.title)
            if (sub != null) Text(sub, style = AcTheme.type.mono, color = c.muted)
            if (note != null) Text(note, style = AcTheme.type.small, color = c.warn)
        }
    }
}

@Composable
private fun Senders(view: ListenerView, typing: Boolean, typed: String, inboxClosed: Boolean, smsLocked: Boolean, byHand: Boolean, actions: ListenerActions) {
    if (inboxClosed) {
        AcBanner(R.drawable.ic_eyeoff, stringResource(R.string.listener_ask_title), body = stringResource(if (smsLocked) R.string.listener_ask_locked else R.string.listener_ask_body))
        AcButton(stringResource(if (smsLocked) R.string.blocker_sms_open else R.string.perm_allow), actions.onAskSms, Modifier.fillMaxWidth(), kind = ButtonKind.TONAL)
        if (!byHand) {
            AcButton(stringResource(R.string.listener_by_hand), actions.onByHand, Modifier.fillMaxWidth(), kind = ButtonKind.TEXT)
            return
        }
    }
    if (view.senders.isNotEmpty()) {
        Text(stringResource(if (view.suggested != null) R.string.listener_sender_hint else R.string.listener_sender_by_hand), style = AcTheme.type.small, color = AcTheme.colors.muted, modifier = if (byHand) Modifier.announced() else Modifier)
    }
    // The Binding's own sender, when it isn't one of the suggested ones.
    val own = view.sender?.takeIf { !typing && view.senders.none { s -> same(s.sender, it) } }
    if (own != null) Option(selected = true, onSelect = { actions.onSender(own) }, title = "\u2066$own\u2069", sub = null)
    for (s in view.senders) {
        Option(
            selected = !typing && same(s.sender, view.sender),
            onSelect = { actions.onSender(s.sender) },
            title = "\u2066${s.sender}\u2069",
            sub = when {
                inboxClosed -> null
                s.count > 0 -> stringResource(R.string.listener_sender_count, PersianFormat.number(s.count.toLong()))
                else -> stringResource(R.string.listener_sender_count_none)
            },
            badge = if (s.sender == view.suggested) stringResource(R.string.listener_sender_suggested) else null,
        )
    }
    Option(selected = typing, onSelect = { if (!typing) actions.onType("") }, title = stringResource(R.string.listener_sender_other), sub = null)
    if (typing) {
        AcField(
            label = stringResource(R.string.listener_sender_field),
            value = typed,
            onValue = { actions.onType(it.take(SENDER_MAX)) },
            help = stringResource(R.string.listener_sender_field_help),
            ltr = true,
            keyboard = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        )
    }
}

private const val SENDER_MAX = 40

private fun same(a: String, b: String?) = b != null && Normalizer.senderMatches(listOf(a), b)

@Composable
private fun Template(view: ListenerView, chosen: Boolean, actions: ListenerActions) {
    var open by rememberSaveable { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.listener_template))
    val template = view.template
    if (template == null) {
        AcBanner(R.drawable.ic_info, stringResource(R.string.listener_template_none_title), body = stringResource(R.string.listener_template_none_body))
        AcButton(stringResource(R.string.listener_template_refresh), actions.onRefreshTemplates, Modifier.fillMaxWidth(), icon = R.drawable.ic_refresh)
        return
    }
    if (open) {
        for (t in view.templates) {
            Option(selected = t == template, onSelect = { actions.onTemplate(t.ref) }, title = "\u2066${t.name}\u2069", sub = kind(t, chosen = true))
        }
        return
    }
    AcCard {
        Text("\u2066${template.name}\u2069", style = AcTheme.type.bodyMedium)
        Text(kind(template, chosen), style = AcTheme.type.small, color = AcTheme.colors.muted)
        if (view.templates.size > 1) AcButton(stringResource(R.string.listener_template_change), { open = true }, kind = ButtonKind.TEXT)
    }
}

@Composable
private fun kind(t: StoredTemplate, chosen: Boolean): String =
    stringResource(if (t.custom) R.string.listener_template_custom else if (chosen) R.string.listener_template_official_chosen else R.string.listener_template_official)

/** REQ-APP-025: the newest SMS of the sender, and what would be sent for it. Nothing is sent from here. */
@Composable
private fun Check(view: ListenerView, connection: Connection) {
    if (view.binding == null) return
    val context = LocalContext.current
    val c = AcTheme.colors
    SectionTitle(stringResource(R.string.listener_check))
    val sms = view.sms
    if (sms == null) {
        Text(stringResource(R.string.listener_check_none), style = AcTheme.type.small, color = c.muted)
        return
    }
    AcCard {
        Text(TimeFormat.smsTime(context, sms.receivedAt), style = AcTheme.type.caption, color = c.muted)
        Text(
            sms.body,
            style = AcTheme.type.small.copy(lineHeight = AcTheme.type.body.lineHeight),
            modifier = Modifier.fillMaxWidth().clip(AcShapes.md).background(c.surface2).padding(horizontal = 12.dp, vertical = 10.dp),
        )
        Text(stringResource(R.string.listener_check_local), style = AcTheme.type.caption, color = c.muted)
        when (val d = view.decision) {
            is CaptureDecision.Report -> {
                if (d.doubt == null) {
                    AcBanner(R.drawable.ic_check, stringResource(R.string.listener_check_ok), tone = Tone.OK)
                } else {
                    Text(stringResource(doubtText(d.doubt!!)), style = AcTheme.type.small, color = c.warn)
                }
                Text(stringResource(R.string.listener_check_sent), style = AcTheme.type.bodyMedium)
                val rows = listOfNotNull(
                    stringResource(R.string.kv_amount) to stringResource(R.string.amount_rials, PersianFormat.number(d.report.amount)),
                    stringResource(R.string.kv_time) to TimeFormat.smsTime(context, d.report.smsTime),
                    stringResource(R.string.kv_card) to connection.cardsText(d.report.cardKeys),
                    d.report.bankId?.let { stringResource(R.string.kv_bank) to connection.bankText(it) },
                    d.report.reference?.let { stringResource(R.string.kv_reference) to "\u2066$it\u2069" },
                )
                KeyValues(*rows.toTypedArray())
                Text(stringResource(R.string.listener_check_not_sent), style = AcTheme.type.small, color = c.muted)
            }
            is CaptureDecision.Unparsed -> Text(stringResource(d.reason.explanation()), style = AcTheme.type.small, color = c.warn)
            is CaptureDecision.Ignored, null -> Text(stringResource(R.string.listener_check_ignored), style = AcTheme.type.small)
        }
    }
}

/** Why a report made with this Card Binding could be refused. The unparsed list's texts say that it was sent, and nothing is sent here. */
private fun doubtText(reason: UnparsedReason): Int = when (reason) {
    UnparsedReason.CARD_GONE -> R.string.listener_check_card_gone
    UnparsedReason.BANK_UNKNOWN -> R.string.listener_check_bank_unknown
    else -> R.string.listener_check_other_bank
}

/** A bank's name. The phone knows only those of its Shops' Cards, and a bank's id is nothing to read. */
@Composable
private fun Connection.bankText(bankId: String): String = banks.firstOrNull { it.id == bankId }?.name ?: stringResource(R.string.bank_other)

/** Why it can't be saved, in words, and what to do (REQ-APP-002, REQ-APP-006, REQ-APP-007). */
@Composable
internal fun describe(p: BindingProblem, connection: Connection): String = when (p) {
    BindingProblem.NoSender -> stringResource(R.string.listener_error_sender)
    BindingProblem.SeveralBanks -> stringResource(R.string.listener_error_several_banks)
    is BindingProblem.SameSource -> stringResource(R.string.listener_error_same, connection.cardsText(p.other.cardKeys))
    is BindingProblem.OtherBank -> stringResource(R.string.listener_error_other_bank, connection.bankText(p.templateBank), p.cardBanks.map { connection.bankText(it) }.distinct().joinToString("، "))
    is BindingProblem.NoSharedCard -> stringResource(R.string.listener_error_no_shared, p.profileName)
    BindingProblem.Gone -> stringResource(R.string.listener_error_gone)
    BindingProblem.NotStored -> stringResource(R.string.error_phone_storage)
}
