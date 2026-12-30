package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.TemplateEngine
import io.github.asancart.android.core.template.TemplateStatus

/** A sender the inbox or the bank's official Parser Templates know. [count]: its SMS in the inbox part that was read. */
data class SenderSuggestion(val sender: String, val count: Int)

/**
 * What Card Binding setup suggests (REQ-APP-025): senders from the bank's official `sender_patterns`,
 * and the Parser Template that reads the newest deposit from the chosen one.
 */
class BindingSetup(private val engine: TemplateEngine = DefaultTemplateEngine()) {
    /** Senders in [inbox] that the official templates of [cards]' banks list, the busiest first; with none there, the listed ones. */
    fun senders(cards: List<Card>, templates: List<StoredTemplate>, inbox: List<IncomingSms>): List<SenderSuggestion> {
        val patterns = official(cards, templates).flatMap { it.template.senderPatterns }
        val found = inbox.filter { Normalizer.senderMatches(patterns, it.sender) }
            .groupBy { Normalizer.normalizeSender(it.sender) }.values
            .map { SenderSuggestion(it.first().sender, it.size) }
            .sortedByDescending { it.count }
        return found.ifEmpty { patterns.distinctBy(Normalizer::normalizeSender).map { SenderSuggestion(it, 0) } }
    }

    /**
     * The templates to choose from for [sender]: the banks' official ones for it, or all of theirs when
     * they don't list it, then the custom ones. One that only ignores SMS (OTP, notices) isn't a choice.
     */
    fun templates(cards: List<Card>, sender: String, templates: List<StoredTemplate>): List<StoredTemplate> {
        val own = official(cards, templates).filter(::readsDeposits)
        val listed = own.filter { Normalizer.senderMatches(it.template.senderPatterns, sender) }
        return listed.ifEmpty { own } + templates.filter { it.custom && readsDeposits(it) }
    }

    /** The one of [choices] that reads the newest deposit in [fromSender] (newest first), else the first by priority. */
    fun pick(choices: List<StoredTemplate>, fromSender: List<IncomingSms>): StoredTemplate? {
        for (sms in fromSender) {
            val r = engine.runSet(choices.map { it.template }, sms.body)
            if (r.outcome?.status == TemplateStatus.DEPOSIT) return choices[r.winner!!]
        }
        return choices.minByOrNull { it.template.priority }
    }

    private fun official(cards: List<Card>, templates: List<StoredTemplate>): List<StoredTemplate> {
        val banks = cards.flatMap { it.smsBanks }.toSet()
        return templates.filter { !it.custom && it.bankId in banks }
    }

    private fun readsDeposits(t: StoredTemplate) = t.template.direction != Direction.Fixed(deposit = false)
}
