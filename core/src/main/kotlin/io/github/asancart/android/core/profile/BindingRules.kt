package io.github.asancart.android.core.profile

import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.byRef

/** Whether an official Parser Template reads SMS of a bank these Cards' SMS can come from (REQ-APP-007). */
enum class BankFit {
    /** The template's bank is in [io.github.asancart.android.core.deviceapi.Card.smsBanks] of at least one of the Cards. */
    RIGHT,

    /** Every Card's banks are known, and it is none of them. */
    WRONG,

    /** Not among the known ones, and nothing is known of at least one Card. */
    UNKNOWN,
}

/** [templateBank] null: a custom template, which has no bank and is never checked (DEC-014). */
fun Connection?.bankFit(cardKeys: List<String>, templateBank: String?): BankFit {
    if (templateBank == null) return BankFit.RIGHT
    val cards = cardKeys.map { this?.knownCard(it) }
    return when {
        cards.any { it != null && templateBank in it.smsBanks } -> BankFit.RIGHT
        cards.any { it == null } -> BankFit.UNKNOWN
        else -> BankFit.WRONG
    }
}

/** Same sender (REQ-DEV-051) and Parser Template: two such Card Bindings can't be told apart by an SMS. */
fun CardBinding.sameSource(other: CardBinding): Boolean = templateName == other.templateName && Normalizer.senderMatches(listOf(sender), other.sender)

/** The card numbers of [cardKeys] as the target shows them, the only form the phone has. */
internal fun Connection?.numbers(cardKeys: List<String>): Set<String> = cardKeys.mapNotNull { this?.knownCard(it)?.maskedNumber }.toSet()

/** Why a Card Binding can't be saved (REQ-APP-002, REQ-APP-006, REQ-APP-007). */
sealed interface BindingProblem {
    data object NoSender : BindingProblem

    /** Its Cards are at different banks. */
    data object SeveralBanks : BindingProblem

    /** Another Binding of the Profile has this sender and template: the Card belongs into that one. */
    data class SameSource(val other: CardBinding) : BindingProblem

    /** The official template is [templateBank]'s; the Cards' SMS come from [cardBanks]. */
    data class OtherBank(val templateBank: String, val cardBanks: Set<String>) : BindingProblem

    /** Another Profile binds this sender and template and names none of these card numbers. */
    data class NoSharedCard(val profileName: String) : BindingProblem

    /** The Profile or the template is gone. */
    data object Gone : BindingProblem

    /** The phone couldn't write it down. */
    data object NotStored : BindingProblem
}

/** What a saved Card Binding needs from the user; it keeps working meanwhile (REQ-APP-007, REQ-APP-030). */
enum class BindingRepair {
    /** Its official template isn't right for its Cards any more. */
    OTHER_BANK,

    /** One of its Cards isn't in the target's last Cards answer. */
    CARD_GONE,

    /** Its template isn't on the phone: withdrawn, or none has arrived. Another one may still read its SMS. */
    NO_TEMPLATE,
}

object BindingRules {
    /** Null: [binding] can be saved in [profile], in place of [replaced] if given. */
    fun problem(profile: Profile, binding: CardBinding, replaced: CardBinding?, profiles: List<Profile>, templates: List<StoredTemplate>): BindingProblem? {
        if (Normalizer.normalizeSender(binding.sender).isEmpty()) return BindingProblem.NoSender
        val connection = profile.connection ?: return BindingProblem.Gone
        val template = templates.byRef(binding.templateName) ?: return BindingProblem.Gone
        val cards = binding.cardKeys.mapNotNull(connection::knownCard)
        if (cards.map { it.bankId }.toSet().size > 1) return BindingProblem.SeveralBanks
        profile.cardBindings.firstOrNull { it != replaced && it.sameSource(binding) }?.let { return BindingProblem.SameSource(it) }
        if (connection.bankFit(binding.cardKeys, template.bankId) == BankFit.WRONG) {
            return BindingProblem.OtherBank(template.bankId!!, cards.flatMap { it.smsBanks }.toSet())
        }
        return conflict(profile.copy(cardBindings = listOf(binding)), profiles)?.let { BindingProblem.NoSharedCard(it.name) }
    }

    /**
     * REQ-APP-006 across Profiles: the first of [others] with a Card Binding on the same sender and
     * template as one of [profile]'s and no card number in common. Asked when a Binding is saved,
     * against every Profile, and when a Profile is turned on, against those that are on.
     */
    fun conflict(profile: Profile, others: List<Profile>): Profile? = others.firstOrNull { other ->
        other.id != profile.id && profile.cardBindings.any { mine ->
            val numbers = profile.connection.numbers(mine.cardKeys)
            other.cardBindings.any { it.sameSource(mine) && other.connection.numbers(it.cardKeys).none(numbers::contains) }
        }
    }

    /** [profile]'s Card Bindings that a Cards or template refresh, or pairing again, made wrong. [templates] null: not read yet. */
    fun repairs(profile: Profile, templates: List<StoredTemplate>?): Map<CardBinding, BindingRepair> {
        val connection = profile.connection ?: return emptyMap()
        val current = connection.cards.map { it.cardKey }.toSet()
        return buildMap {
            for (b in profile.cardBindings) {
                val template = templates?.byRef(b.templateName)
                if (b.cardKeys.any { it !in current }) put(b, BindingRepair.CARD_GONE)
                else if (connection.bankFit(b.cardKeys, template?.bankId) == BankFit.WRONG) put(b, BindingRepair.OTHER_BANK)
                else if (templates != null && template == null) put(b, BindingRepair.NO_TEMPLATE)
            }
        }
    }
}

/** Saves and deletes Card Bindings, each checked against the Profiles as they are at that moment. */
class BindingEditor(
    private val profiles: ProfileRepository,
    private val templates: () -> List<StoredTemplate>,
    private val events: EventSink = EventSink { _, _ -> },
) {
    /** Null when saved. [replaced]: the Binding being edited; one that is gone meanwhile is saved as a new one. */
    @Synchronized
    fun save(profileId: String, binding: CardBinding, replaced: CardBinding?): BindingProblem? {
        val all = profiles.profiles.value
        val profile = all.firstOrNull { it.id == profileId } ?: return BindingProblem.Gone
        BindingRules.problem(profile, binding, replaced, all, templates())?.let {
            events.event("binding_refused", "profile_id" to profileId, "why" to it.javaClass.simpleName)
            return it
        }
        return stored {
            profiles.update(profileId) { p ->
                val at = p.cardBindings.indexOf(replaced)
                p.copy(cardBindings = if (at < 0) p.cardBindings + binding else p.cardBindings.toMutableList().also { it[at] = binding })
            } ?: return BindingProblem.Gone
            events.event("binding_saved", "profile_id" to profileId, "template" to binding.templateName, "cards" to binding.cardKeys.size)
        }
    }

    /**
     * Deletes [binding]. A Profile that is on with no Binding left would drop every SMS without a word,
     * so deleting the last one turns it off (REQ-APP-027).
     */
    @Synchronized
    fun delete(profileId: String, binding: CardBinding): BindingProblem? = stored {
        profiles.update(profileId) { p ->
            val left = p.cardBindings - binding
            if (left.isEmpty()) p.copy(cardBindings = left, enabled = false, enabledAt = null) else p.copy(cardBindings = left)
        }
        events.event("binding_deleted", "profile_id" to profileId)
    }

    private inline fun stored(write: () -> Unit): BindingProblem? = try {
        write()
        null
    } catch (e: Exception) {
        events.event("binding_not_stored", "reason" to e.javaClass.simpleName)
        BindingProblem.NotStored
    }
}
