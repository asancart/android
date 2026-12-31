package io.github.asancart.android.ui.templates

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.asancart.android.capture.TemplateDeleted
import io.github.asancart.android.capture.TemplateSaved
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.CustomTemplateForm
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.TemplateEngine
import io.github.asancart.android.core.template.TemplateResult
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.template.TemplateStatus
import kotlinx.coroutines.launch

/**
 * The form's errors, and what the template does with the phone's own SMS of its senders. Nothing of it
 * leaves this screen (DEC-003).
 */
class TemplateTrial(
    val form: CustomTemplateForm,
    val errors: List<TemplateSchema.Error>,
    /** The newest first; the one the template is made from before them. */
    val sms: List<IncomingSms>,
    /** One for each of [sms]; none while the form has errors. */
    val results: List<TemplateResult>,
) {
    val deposits: Int get() = results.count { it.status == TemplateStatus.DEPOSIT }

    companion object {
        /** Enough to see whether withdrawals and OTPs are kept out, and quick on an old phone. */
        const val MAX = 50

        fun of(form: CustomTemplateForm, inbox: List<IncomingSms>, madeFrom: IncomingSms?, engine: TemplateEngine = DefaultTemplateEngine()): TemplateTrial {
            val checked = form.check()
            val senders = form.senderList
            val sms = (listOfNotNull(madeFrom) + inbox.filter { Normalizer.senderMatches(senders, it.sender) && !it.same(madeFrom) }).take(MAX)
            return when (checked) {
                is TemplateSchema.Result.Invalid -> TemplateTrial(form, checked.errors, sms, emptyList())
                is TemplateSchema.Result.Valid -> TemplateTrial(form, emptyList(), sms, sms.map { engine.run(checked.template, it.body) })
            }
        }

        /** The receiver's copy and the inbox's of one SMS differ in time by seconds. */
        private fun IncomingSms.same(other: IncomingSms?) = other != null && body == other.body && Normalizer.senderMatches(listOf(sender), other.sender)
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
    var form by mutableStateOf(edited?.let(CustomTemplateForm::of) ?: madeFrom?.let { CustomTemplateForm.from(it.sender, it.body) } ?: CustomTemplateForm())
        private set
    var inbox by mutableStateOf<List<IncomingSms>>(emptyList())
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

    fun save() {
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
