package io.github.asancart.android.core.capture

import io.github.asancart.android.core.profile.BankFit
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.bankFit
import io.github.asancart.android.core.profile.numbers
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.TemplateEngine
import io.github.asancart.android.core.template.TemplateResult
import io.github.asancart.android.core.template.TemplateStatus
import io.github.asancart.android.core.template.byRef
import java.util.UUID

/**
 * What one SMS means for each Profile (REQ-APP-006, REQ-APP-007, REQ-APP-012, REQ-APP-015,
 * REQ-DEV-056). Pure: storage and Android capture live in the app.
 *
 * Every Profile that is on, and was on when the SMS arrived, reads it with the Card Bindings on its
 * sender, and says it once: one Transfer Report naming the Cards of the Bindings that read a deposit.
 * An SMS from no bank of the Profile's Cards is not the app's business and is not kept anywhere
 * (DEC-003). Any other one that isn't reported or ignored by a template ends in the unparsed list with
 * its reason; none is dropped without a trace.
 */
class SmsProcessor(
    private val engine: TemplateEngine,
    private val newReportId: () -> String = { UUID.randomUUID().toString() },
) {
    fun process(sms: IncomingSms, profiles: List<Profile>, templates: List<StoredTemplate>): List<CaptureDecision> =
        apart(profiles.filter { it.captures(sms.receivedAt) }.mapNotNull { p -> decide(sms, p, templates)?.let { p to it } })

    /**
     * REQ-APP-015 re-read of one unparsed SMS for its Profile [profileId], on the user's request:
     * DEPOSIT gives a Transfer Report with a new `client_report_id` and the original receive time;
     * IGNORED removes it; anything else keeps it with the new reason. [profiles]: all of them, as those
     * that are on take the same SMS (REQ-APP-006). This Profile's own switch is not checked: the SMS was
     * captured while it was on.
     */
    fun reread(sms: IncomingSms, profileId: String, profiles: List<Profile>, templates: List<StoredTemplate>): CaptureDecision {
        val taking = profiles.filter { it.id == profileId || it.captures(sms.receivedAt) }
        return apart(taking.mapNotNull { p -> decide(sms, p, templates)?.let { p to it } }).firstOrNull { it.profileId == profileId }
            ?: CaptureDecision.Unparsed(profileId, UnparsedReason.NO_BINDING, emptyList())
    }

    /**
     * The SMS came with the very text of another a moment ago. A deposit's text with a balance is a copy of the
     * same SMS, as a second deposit would have changed the balance; null then, and when a template ignores it.
     * Without a balance nobody can tell a copy from a second deposit but the user: it is kept for them, not
     * reported, as a copy that goes out would count one deposit twice (T4.58).
     */
    fun repeated(sms: IncomingSms, decision: CaptureDecision): CaptureDecision.Unparsed? = when {
        BALANCE.containsMatchIn(Normalizer.normalizeText(sms.body)) -> null
        decision is CaptureDecision.Report -> CaptureDecision.Unparsed(decision.profileId, UnparsedReason.REPEATED, decision.templatesTried, decision.templateName)
        decision is CaptureDecision.Unparsed -> decision.copy(reason = UnparsedReason.REPEATED)
        else -> null
    }

    /** What [profile] would do with [sms] if [binding] were its only one: Card Binding setup's live check (REQ-APP-025). */
    fun preview(sms: IncomingSms, profile: Profile, binding: CardBinding, templates: List<StoredTemplate>): CaptureDecision? =
        decide(sms, profile.copy(cardBindings = listOf(binding)), templates)

    /**
     * REQ-APP-006 across Profiles: reports of one SMS whose Cards share no number would count as two
     * deposits, so none of them goes out.
     */
    private fun apart(decisions: List<Pair<Profile, CaptureDecision>>): List<CaptureDecision> {
        val numbers = decisions.mapNotNull { (p, d) -> (d as? CaptureDecision.Report)?.let { p.id to p.connection.numbers(it.report.cardKeys) } }.toMap()
        return decisions.map { (p, d) ->
            val mine = numbers[p.id]
            if (d is CaptureDecision.Report && mine != null && numbers.any { (id, theirs) -> id != p.id && theirs.none(mine::contains) }) {
                CaptureDecision.Unparsed(p.id, UnparsedReason.SEVERAL_PROFILES, d.templatesTried, d.templateName)
            } else {
                d
            }
        }
    }

    /** One Card Binding's reading of the SMS. [tooSlow]: a template that gave up before one matched. */
    private class Reading(val binding: CardBinding, val outcome: TemplateResult?, val bankId: String?, val tried: List<String>, val tooLong: Boolean, val noTemplates: Boolean, val tooSlow: String?)

    private fun decide(sms: IncomingSms, profile: Profile, templates: List<StoredTemplate>): CaptureDecision? {
        val bindings = profile.cardBindings.filter { Normalizer.senderMatches(listOf(it.sender), sms.sender) }
        if (bindings.isEmpty()) return unbound(sms, profile, templates)
        val readings = bindings.map { read(sms, profile, it, templates) }
        val tried = readings.flatMap { it.tried }.distinct()
        val deposits = readings.filter { it.outcome?.status == TemplateStatus.DEPOSIT }
        if (deposits.isNotEmpty()) return deposit(sms, profile, deposits, tried)

        val unclear = readings.firstNotNullOfOrNull { r -> r.outcome?.takeIf { it.status != TemplateStatus.IGNORED } }
        val ignored = readings.firstNotNullOfOrNull { r -> r.outcome?.takeIf { it.status == TemplateStatus.IGNORED } }
        return when {
            unclear != null -> CaptureDecision.Unparsed(
                profile.id,
                if (unclear.status == TemplateStatus.BAD_AMOUNT) UnparsedReason.BAD_AMOUNT else UnparsedReason.DIRECTION_UNKNOWN,
                tried,
                unclear.templateName,
            )
            // Before "ignored": the one that gave up may have read a deposit.
            readings.any { it.tooSlow != null } -> CaptureDecision.Unparsed(profile.id, UnparsedReason.TEMPLATE_TOO_SLOW, tried, readings.firstNotNullOf { it.tooSlow })
            ignored != null -> CaptureDecision.Ignored(profile.id, ignored.templateName)
            // REQ-DEV-058: no template ran on a text over the cap, so that is the reason, not a new layout.
            readings.any { it.tooLong } -> CaptureDecision.Unparsed(profile.id, UnparsedReason.TEXT_TOO_LONG, tried)
            readings.all { it.noTemplates } -> CaptureDecision.Unparsed(profile.id, UnparsedReason.NO_TEMPLATES, tried)
            else -> CaptureDecision.Unparsed(profile.id, UnparsedReason.NO_TEMPLATE_MATCHED, tried)
        }
    }

    /** One report for every Binding that read a deposit (REQ-APP-006); where some fit the SMS's bank, only theirs (REQ-APP-007). */
    private fun deposit(sms: IncomingSms, profile: Profile, deposits: List<Reading>, tried: List<String>): CaptureDecision {
        val connection = profile.connection
        val fits = deposits.associateWith { connection.bankFit(it.binding.cardKeys, it.bankId) }
        val right = deposits.filter { fits[it] == BankFit.RIGHT }
        val used = right.ifEmpty { deposits }
        val first = used.first().outcome!!
        fun unparsed(reason: UnparsedReason) = CaptureDecision.Unparsed(profile.id, reason, tried, first.templateName)

        val keys = used.flatMap { it.binding.cardKeys }.distinct()
        val references = used.mapNotNull { it.outcome!!.reference }.distinct()
        // Read differently, or Cards of several banks, which every target refuses as one item (REQ-DEV-012).
        if (used.map { it.outcome!!.amount }.distinct().size > 1 || references.size > 1 || keys.mapNotNull { connection?.knownCard(it)?.bankId }.distinct().size > 1) {
            return unparsed(UnparsedReason.AMBIGUOUS_BINDING)
        }
        val current = connection?.cards.orEmpty().map { it.cardKey }.toSet()
        val doubt = when {
            right.isEmpty() -> if (fits.containsValue(BankFit.UNKNOWN)) UnparsedReason.BANK_UNKNOWN else UnparsedReason.OTHER_BANK
            keys.any { it !in current } -> UnparsedReason.CARD_GONE
            else -> null
        }
        // The bank comes before the required fields: a report in doubt goes out without them (REQ-APP-007).
        if (right.isNotEmpty() && used.all { it.outcome!!.missingRequired.isNotEmpty() }) return unparsed(UnparsedReason.MISSING_REQUIRED_FIELD)
        return CaptureDecision.Report(
            profile.id,
            first.templateName,
            TransferReport(
                clientReportId = newReportId(),
                cardKeys = keys,
                amount = first.amount!!,
                smsTime = sms.receivedAt,
                reference = references.firstOrNull(),
                // Also of a wrong one: only the target's answer tells the Shop. A custom template has none.
                bankId = used.firstNotNullOfOrNull { it.bankId },
            ),
            doubt,
            tried,
        )
    }

    /**
     * REQ-DEV-053 for one Binding: its custom templates and those of its Cards' banks first; other
     * banks' templates only when none of these wins, as two banks may share a sender and a layout.
     */
    private fun read(sms: IncomingSms, profile: Profile, binding: CardBinding, templates: List<StoredTemplate>): Reading {
        val set = templatesFor(binding, sms.sender, templates)
        val banks = binding.cardKeys.mapNotNull { profile.connection?.knownCard(it) }.flatMap { it.smsBanks }.toSet()
        val (own, others) = if (banks.isEmpty()) set to emptyList() else set.partition { it.bankId == null || it.bankId in banks }
        val required = requiredFields(profile, binding)
        val tried = mutableListOf<String>()
        var tooLong = false
        var tooSlow: String? = null
        for (part in listOf(own, others)) {
            if (part.isEmpty()) continue
            // Without the sender: [templatesFor] has chosen by it, and the Binding's own template runs for a
            // sender its patterns don't list, which the engine would refuse.
            val r = engine.runSet(part.map { it.template }, sms.body, requiredFields = required)
            tried += r.order.map { part[it].name }
            tooLong = tooLong || r.results.any { it.textTooLong }
            if (tooSlow == null) tooSlow = r.order.takeWhile { it != r.winner }.firstOrNull { r.results[it].gaveUp }?.let { part[it].name }
            r.winner?.let { return Reading(binding, r.results[it], part[it].bankId, tried, tooLong, noTemplates = false, tooSlow) }
        }
        return Reading(binding, null, null, tried, tooLong, noTemplates = set.isEmpty(), tooSlow)
    }

    /**
     * An SMS on no bound sender: a bank can send from more than one, also from one its templates don't list
     * yet (REQ-DEV-041 `sender_patterns`), and a deposit from there must not vanish. When an official
     * template of a bound Card's bank reads it as a deposit, or can't tell, it is kept for the user to bind;
     * of anything else nothing is kept. The templates that list the sender go first.
     */
    private fun unbound(sms: IncomingSms, profile: Profile, templates: List<StoredTemplate>): CaptureDecision? {
        val banks = profile.cardBindings.flatMap { it.cardKeys }.mapNotNull { profile.connection?.knownCard(it) }.flatMap { it.smsBanks }.toSet()
        val (listed, others) = templates.filter { it.bankId in banks }.partition { Normalizer.senderMatches(it.template.senderPatterns, sms.sender) }
        val tried = mutableListOf<String>()
        for (part in listOf(listed, others)) {
            val r = engine.runSet(part.map { it.template }, sms.body)
            tried += r.order.map { part[it].name }
            val won = r.outcome ?: continue
            if (won.status == TemplateStatus.IGNORED) return null
            return CaptureDecision.Unparsed(profile.id, UnparsedReason.OTHER_SENDER, tried, won.templateName)
        }
        return null
    }

    /**
     * REQ-DEV-053 "a sender's templates": every template whose `sender_patterns` match the SMS
     * sender (official ones in stored order, then custom ones), plus the binding's own template when
     * its senders don't list this sender (a custom template picked for the binding).
     */
    fun templatesFor(binding: CardBinding, sender: String, templates: List<StoredTemplate>): List<StoredTemplate> {
        val forSender = templates.filter { Normalizer.senderMatches(it.template.senderPatterns, sender) }
        val own = templates.byRef(binding.templateName)
        return if (own != null && own !in forSender) forSender + own else forSender
    }

    /** DEC-011: the Bank Registry fields of the binding's bank, from Pair or Refresh Cards. */
    private fun requiredFields(profile: Profile, binding: CardBinding): List<String> {
        val connection = profile.connection ?: return emptyList()
        val bankIds = binding.cardKeys.mapNotNull(connection::knownCard).map { it.bankId }.toSet()
        return connection.banks.filter { it.id in bankIds }.flatMap { it.requiredFields }.distinct()
    }

    private companion object {
        /** «مانده» or «موجودی» with its number, as every official deposit template has. */
        val BALANCE = Regex("(?:مانده|موجودی)[ :*,\\-]{0,10}\\d")
    }
}

/** One SMS's meaning for one Profile. */
sealed interface CaptureDecision {
    val profileId: String

    /** DEPOSIT: queue [report] for the Profile's target (REQ-APP-013). */
    data class Report(
        override val profileId: String,
        val templateName: String,
        val report: TransferReport,
        /**
         * The report goes out, and the SMS also stays in the unparsed list with this reason (REQ-APP-007):
         * the Cards may be wrong, and only the user can tell.
         */
        val doubt: UnparsedReason? = null,
        val templatesTried: List<String> = emptyList(),
    ) : CaptureDecision

    /** IGNORED: a withdrawal, OTP, warning or bank credit; dropped. */
    data class Ignored(override val profileId: String, val templateName: String) : CaptureDecision

    /** Kept in the local "unparsed" list (REQ-APP-015), never dropped silently. */
    data class Unparsed(
        override val profileId: String,
        val reason: UnparsedReason,
        /** Template names in the order they were tried. */
        val templatesTried: List<String>,
        /** The template that matched but couldn't produce a report, if any. */
        val templateName: String? = null,
    ) : CaptureDecision
}

/** Why a bound-sender SMS is in the unparsed list. */
enum class UnparsedReason {
    /** No template matched the whole text: a new or changed bank layout. */
    NO_TEMPLATE_MATCHED,

    /** A template took too long on it and was left out ([TemplateResult.gaveUp]); no other one read a deposit. */
    TEMPLATE_TOO_SLOW,

    /** Matched, but the amount is not a positive integer (REQ-DEV-054). */
    BAD_AMOUNT,

    /** Matched, but the sign or keyword is in neither list (REQ-DEV-055). */
    DIRECTION_UNKNOWN,

    /** A deposit without a field the bank requires (REQ-DEV-056, DEC-011). */
    MISSING_REQUIRED_FIELD,

    /** Several Card Bindings of the Profile read it, differently or for Cards of several banks: no one report fits. */
    AMBIGUOUS_BINDING,

    /** No template for this sender on the phone yet. */
    NO_TEMPLATES,

    /** On re-read: the Profile no longer has a binding for this sender. */
    NO_BINDING,

    /** The normalized text is over 1,000 UTF-16 units: no template runs on it (REQ-DEV-058). */
    TEXT_TOO_LONG,

    /** Profiles that are on read it for different cards, so it was reported under none (REQ-APP-006). */
    SEVERAL_PROFILES,

    /** A deposit from another sender of a bound Card's bank; no Card Binding has this sender. */
    OTHER_SENDER,

    /** Reported, but the template that read it is another bank's than the Cards' (REQ-APP-007). */
    OTHER_BANK,

    /** Reported, but the bank of a Card isn't known (REQ-APP-007). */
    BANK_UNKNOWN,

    /** Reported, but a Card isn't in the Shop's last Cards answer; the target may refuse it. */
    CARD_GONE,

    /** The same text, without a balance, came a moment before: a second deposit, or the same SMS twice (T4.58). */
    REPEATED,

    /** Reported with nothing in doubt, and the target refused it. Until its answer the entry isn't shown. */
    REFUSED,

    /**
     * It came for a Shop that the Profile isn't paired with any more. The one of now never gets it, neither its report,
     * if one still waits, nor by reading it again; the first one does when the Profile is paired with it again. Never
     * stored: it follows from the Shop the Profile has now, and the reason it had comes back with the Shop.
     */
    OTHER_SHOP,
}
