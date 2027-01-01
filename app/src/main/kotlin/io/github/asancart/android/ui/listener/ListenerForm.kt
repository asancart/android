package io.github.asancart.android.ui.listener

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.asancart.android.core.capture.CaptureDecision
import io.github.asancart.android.core.profile.BindingProblem
import io.github.asancart.android.core.profile.BindingSetup
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.SenderSuggestion
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.byRef
import kotlinx.coroutines.launch

/** What the user chose; null: what setup suggests, or nothing when it has nothing to go by. */
data class ListenerInput(val cardKeys: List<String>, val sender: String? = null, val templateName: String? = null)

/** The form as it stands for [input]: the suggestions, the Card Binding it would save, and what that would do with a real SMS. */
class ListenerView(
    val input: ListenerInput,
    val senders: List<SenderSuggestion>,
    /** The one of [senders] that the phone has SMS of. Without any the app can't tell which is right, so none is marked or chosen (T4.76). */
    val suggested: String?,
    val sender: String?,
    val templates: List<StoredTemplate>,
    val template: StoredTemplate?,
    /** Null while a Card, a sender or a template is missing. */
    val binding: CardBinding?,
    /** The newest SMS of the sender that isn't ignored (an OTP says nothing), else the newest. */
    val sms: IncomingSms?,
    val decision: CaptureDecision?,
) {
    companion object {
        /** [inbox] newest first. [preview] is the capture's own reading of an SMS (REQ-APP-025). */
        fun of(
            input: ListenerInput,
            profile: Profile,
            templates: List<StoredTemplate>,
            inbox: List<IncomingSms>,
            setup: BindingSetup = BindingSetup(),
            preview: (IncomingSms, CardBinding) -> CaptureDecision?,
        ): ListenerView {
            val cards = input.cardKeys.mapNotNull { profile.connection?.knownCard(it) }
            val senders = setup.senders(cards, templates, inbox)
            val suggested = senders.firstOrNull()?.takeIf { it.count > 0 }?.sender
            val sender = (input.sender ?: suggested)?.trim()?.ifEmpty { null }
            val fromSender = if (sender == null) emptyList() else inbox.filter { Normalizer.senderMatches(listOf(sender), it.sender) }
            // A Binding's own template stays in the list, also when it isn't its bank's any more.
            val choices = setup.templates(cards, sender.orEmpty(), templates).let { list ->
                val own = templates.byRef(input.templateName)
                if (own == null || own in list) list else list + own
            }
            val template = choices.byRef(input.templateName) ?: setup.pick(choices, fromSender)
            val binding = if (input.cardKeys.isEmpty() || sender == null || template == null) null else CardBinding(sender, template.ref, input.cardKeys)
            val read = if (binding == null) emptyList() else fromSender.take(CHECKED).map { it to preview(it, binding) }
            val shown = read.firstOrNull { it.second !is CaptureDecision.Ignored } ?: read.firstOrNull()
            return ListenerView(input, senders, suggested, sender, choices, template, binding, shown?.first ?: fromSender.firstOrNull(), shown?.second)
        }

        /** The newest SMS of a sender that are read to find one to show. */
        private const val CHECKED = 20
    }
}

/** The form of one Card Binding, over a rotation; saves and deletes once. */
class ListenerModel(
    /** The Binding being edited; null: a new one. */
    val replaced: CardBinding?,
    initial: ListenerInput,
    private val readInbox: suspend () -> List<IncomingSms>?,
    private val store: suspend (CardBinding, CardBinding?) -> BindingProblem?,
    private val remove: suspend (CardBinding) -> BindingProblem?,
) : ViewModel() {
    var input by mutableStateOf(initial)
        private set

    /** The user types the sender. */
    var typing by mutableStateOf(false)
        private set

    /** Newest first; null while it is read, or when it can't be ([inboxClosed]). */
    var inbox by mutableStateOf<List<IncomingSms>?>(null)
        private set
    var inboxClosed by mutableStateOf(false)
        private set

    /** Without the permission: the user chooses the sender all the same. An existing Binding has one already. */
    var byHand by mutableStateOf(replaced != null)
        private set

    /** The inbox was read, or can't be: before that nothing can be said of the senders. */
    val loaded: Boolean get() = inbox != null || inboxClosed
    var problem by mutableStateOf<BindingProblem?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var done by mutableStateOf(false)
        private set

    /** Also when the screen is back: the permission may have been given meanwhile. */
    fun loadInbox() {
        viewModelScope.launch {
            val read = readInbox()
            inboxClosed = read == null
            inbox = read
        }
    }

    private fun change(new: ListenerInput) {
        input = new
        problem = null
    }

    /** A Card of another bank starts over: one Binding is for one bank (REQ-APP-002). */
    fun toggleCard(key: String, profile: Profile) {
        fun bank(k: String) = profile.connection?.knownCard(k)?.bankId
        val keys = input.cardKeys
        change(
            when {
                key in keys -> input.copy(cardKeys = keys - key)
                keys.any { bank(it) != null && bank(it) != bank(key) } || keys.isEmpty() -> ListenerInput(listOf(key)).also { typing = false }
                else -> input.copy(cardKeys = keys + key)
            },
        )
    }

    fun chooseByHand() {
        byHand = true
    }

    fun chooseSender(sender: String) {
        typing = false
        change(input.copy(sender = sender, templateName = null))
    }

    fun typeSender(sender: String) {
        typing = true
        change(input.copy(sender = sender, templateName = null))
    }

    /** [ref]: [StoredTemplate.ref]. */
    fun chooseTemplate(ref: String) = change(input.copy(templateName = ref))

    fun save(binding: CardBinding) = act { store(binding, replaced) }

    fun delete() {
        replaced?.let { b -> act { remove(b) } }
    }

    private fun act(write: suspend () -> BindingProblem?) {
        if (busy || done) return
        busy = true
        viewModelScope.launch {
            problem = write()
            done = problem == null
            busy = false
        }
    }
}
