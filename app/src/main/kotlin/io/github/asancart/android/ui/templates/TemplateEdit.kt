package io.github.asancart.android.ui.templates

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.asancart.android.capture.CaptureService
import io.github.asancart.android.capture.TemplateDeleted
import io.github.asancart.android.capture.TemplateSaved
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.CustomTemplateForm
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.PortableRegex
import io.github.asancart.android.core.template.TemplateEngine
import io.github.asancart.android.core.template.TemplateResult
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.template.TemplateStatus
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * The form's errors, and what the template does with the phone's own SMS of its senders. Nothing of it
 * leaves this screen (DEC-003).
 */
class TemplateTrial(
    val form: CustomTemplateForm,
    val errors: List<TemplateSchema.Error>,
    /** The newest first; the one the template is made from before them. */
    val sms: List<IncomingSms>,
    /** One for each of [sms]; none while the form has errors. After a [tooSlow] one the others weren't tried. */
    val results: List<TemplateResult>,
    /** The pattern takes too long, on one of [sms] or on any: it can't be saved. */
    val tooSlow: Boolean,
    private val inbox: List<IncomingSms>?,
) {
    /**
     * Two deposits of [sms] have one reference, such as a card number: it can't be saved. The service takes them for
     * one deposit whatever their amounts are (REQ-PT-008), and every deposit after the first would be lost silently.
     */
    val referenceRepeats: Boolean = sms.zip(results).filter { (_, r) -> r.status == TemplateStatus.DEPOSIT && r.reference != null }
        .groupBy({ (_, r) -> r.reference!!.trim() }, { (s, _) -> s }).values
        .any { same -> same.sortedBy { it.receivedAt }.zipWithNext().any { (a, b) -> !a.same(b) } }

    /** It ended, on [form] and [inbox] as they are, and the template can be saved. */
    fun allows(form: CustomTemplateForm, inbox: List<IncomingSms>?): Boolean = !tooSlow && !referenceRepeats && inbox != null && this.form == form && this.inbox === inbox

    val deposits: Int get() = results.count { it.status == TemplateStatus.DEPOSIT }

    companion object {
        /** Enough to see whether withdrawals and OTPs are kept out, and quick on an old phone. */
        const val MAX = 50

        /** [stillWanted] is asked before each SMS; null when it says no. */
        fun of(
            form: CustomTemplateForm,
            inbox: List<IncomingSms>?,
            madeFrom: IncomingSms?,
            engine: TemplateEngine = DefaultTemplateEngine(),
            stillWanted: () -> Boolean = { true },
        ): TemplateTrial? {
            val checked = form.check()
            val senders = form.senderList
            val sms = (listOfNotNull(madeFrom) + inbox.orEmpty().filter { Normalizer.senderMatches(senders, it.sender) && !it.same(madeFrom) }).take(MAX)
            val template = when (checked) {
                is TemplateSchema.Result.Invalid -> return TemplateTrial(form, checked.errors, sms, emptyList(), tooSlow = false, inbox)
                is TemplateSchema.Result.Valid -> checked.template
            }
            var tooSlow = PortableRegex.compile(template.pattern, template.flags).size == null
            val results = ArrayList<TemplateResult>()
            for (s in sms) {
                if (tooSlow) break
                if (!stillWanted()) return null
                results += engine.run(template, s.body)
                tooSlow = results.last().gaveUp
            }
            return TemplateTrial(form, emptyList(), sms, results, tooSlow, inbox)
        }

        /**
         * One SMS, delivered twice or as the receiver's copy and the inbox's, by the rule the capture has: the same text of
         * one sender within 15 minutes. The same text later may be another deposit, as not every SMS has a balance or a date.
         */
        private fun IncomingSms.same(other: IncomingSms?) = other != null && body == other.body && Normalizer.senderMatches(listOf(sender), other.sender) &&
            Duration.between(receivedAt, other.receivedAt).abs() <= CaptureService.SAME_SMS_WINDOW
    }
}

/** The template editor's state. In memory only: a pattern made from an SMS has its words. */
class TemplateEditModel(
    /** Null: a new one. */
    val edited: ParserTemplate?,
    val madeFrom: IncomingSms?,
    private val readInbox: suspend () -> List<IncomingSms>?,
    private val store: suspend (body: String, replacing: String?) -> TemplateSaved,
    private val remove: suspend (name: String) -> TemplateDeleted,
) : ViewModel() {
    private val first = edited?.let(CustomTemplateForm::of) ?: madeFrom?.let { CustomTemplateForm.from(it.sender, it.body) } ?: CustomTemplateForm()
    var form by mutableStateOf(first)
        private set

    /** The user typed or chose something that isn't saved. */
    val unsaved: Boolean get() = form != first && !saved && !deleted

    /** Null until it was read. */
    var inbox by mutableStateOf<List<IncomingSms>?>(null)
        private set

    /** The inbox can't be read: no permission. */
    var inboxClosed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set

    /** How often save was pressed: from the first time on, every error is shown. */
    var tries by mutableIntStateOf(0)
        private set
    var refused by mutableStateOf<TemplateSaved?>(null)
        private set
    var notDeleted by mutableStateOf<TemplateDeleted?>(null)
        private set
    var saved by mutableStateOf(false)
        private set
    var deleted by mutableStateOf(false)
        private set

    fun change(to: CustomTemplateForm) {
        if (busy || saved) return
        form = to
        refused = null
    }

    fun loadInbox() {
        viewModelScope.launch {
            val rows = readInbox()
            inboxClosed = rows == null
            inbox = rows.orEmpty()
        }
    }

    /** [trial]: the last one that ended. The button is closed without a fitting one, but a letter may come between. */
    fun save(trial: TemplateTrial) {
        if (!trial.allows(form, inbox)) return
        tries++
        if (busy || saved || form.check() is TemplateSchema.Result.Invalid) return
        busy = true
        viewModelScope.launch {
            val r = store(form.body(), edited?.name)
            busy = false
            if (r == TemplateSaved.Ok) saved = true else refused = r
        }
    }

    fun delete() {
        val name = edited?.name ?: return
        if (busy || saved) return
        busy = true
        viewModelScope.launch {
            val r = remove(name)
            busy = false
            if (r == TemplateDeleted.Ok) deleted = true else notDeleted = r
        }
    }

    fun deleteAnswerRead() {
        notDeleted = null
    }
}
