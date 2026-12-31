package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.StoredTemplate
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.23 (REQ-APP-002, REQ-APP-006, REQ-APP-007, REQ-APP-027): what a Card Binding may be. */
class BindingRulesTest {
    private val melli = Card("c1", "melli1", "6037********4821", "melli")
    private val melli2 = Card("c2", "melli2", "6037********9999", "melli")
    private val saman = Card("c3", "saman1", "6219********1111", "saman")

    private fun template(name: String, bank: String?) =
        StoredTemplate(name, bank, 1, bank == null, ParserTemplate(name = name, senderPatterns = listOf("700717"), pattern = "^x$", direction = Direction.Fixed(true), priority = 1))

    private val templates = listOf(template("melli-account", "melli"), template("saman-account", "saman"), template("mine", null))

    private fun profile(id: String, cards: List<Card>, vararg bindings: CardBinding, enabled: Boolean = false) =
        Profile(id, "name-$id", ApiTarget.platform("https://x.test"), Connection("d", "n", ShopRef("s", "s"), cards, listOf(Bank("melli", "ملی", emptyList()))), bindings.toList(), enabled = enabled)

    private fun bind(vararg keys: String, sender: String = "700717", template: String = "melli-account") = CardBinding(sender, template, keys.toList())

    private fun problem(p: Profile, b: CardBinding, others: List<Profile> = emptyList(), replaced: CardBinding? = null) = BindingRules.problem(p, b, replaced, listOf(p) + others, templates)

    @Test
    fun `one bank's Cards, its template or a custom one`() {
        val p = profile("a", listOf(melli, melli2, saman))
        assertNull(problem(p, bind("melli1", "melli2")))
        assertNull(problem(p, bind("melli1", template = "custom/mine")))
        assertNull(problem(p, bind("saman1", template = "saman-account")))
        assertEquals(BindingProblem.SeveralBanks, problem(p, bind("melli1", "saman1", template = "custom/mine")))
        assertEquals(BindingProblem.OtherBank("melli", setOf("saman")), problem(p, bind("saman1")))
        assertEquals(BindingProblem.Gone, problem(p, bind("melli1", template = "deleted")))
        assertEquals(BindingProblem.NoSender, problem(p, bind("melli1", sender = " \u200F")))
        // sms_bank_ids decides when the target sends it.
        assertNull(problem(profile("a", listOf(saman.copy(smsBankIds = listOf("saman", "melli")))), bind("saman1")))
        // A Card nothing is known of: not refused by the app alone.
        assertNull(problem(p, bind("unknown")))
    }

    @Test
    fun `the same sender and template twice in one Profile is refused, however the sender is written`() {
        val first = bind("melli1")
        val p = profile("a", listOf(melli, melli2), first)
        assertEquals(BindingProblem.SameSource(first), problem(p, bind("melli2", sender = "\u06F7\u06F0\u06F0\u06F7\u06F1\u06F7")))
        assertNull(problem(p, bind("melli2", template = "custom/mine")))
        assertNull(problem(p, bind("melli2", sender = "700718")))
        // Editing it is not a second one.
        assertNull(problem(p, bind("melli1", "melli2"), replaced = first))
    }

    @Test
    fun `two Profiles on one sender and template need a card number in common`() {
        val a = profile("a", listOf(melli))
        val other = profile("b", listOf(melli2), bind("melli2"))
        assertEquals(BindingProblem.NoSharedCard("name-b"), problem(a, bind("melli1"), listOf(other)))
        assertNull(problem(a, bind("melli1", template = "custom/mine"), listOf(other)))
        val shared = profile("c", listOf(melli.copy(cardKey = "elsewhere"), melli2), bind("elsewhere", "melli2"))
        assertNull(problem(a, bind("melli1"), listOf(shared)))
    }

    @Test
    fun `turning on is refused next to a Profile that is on and shares none (REQ-APP-027)`() {
        val a = profile("a", listOf(melli), bind("melli1"))
        val b = profile("b", listOf(melli2), bind("melli2"), enabled = true)
        assertEquals(setOf(ActivationBlocker.NO_SHARED_CARD), a.activationBlockers(true, listOf(a, b)))
        assertTrue(a.activationBlockers(true, listOf(a, b.copy(enabled = false))).isEmpty())
        assertEquals(setOf(ActivationBlocker.NO_CARD_BINDING, ActivationBlocker.SMS_PERMISSION_MISSING), profile("c", listOf(melli)).activationBlockers(false, listOf(a, b)))
    }

    @Test
    fun `a Binding made wrong later is shown for repair`() {
        val ok = bind("melli1")
        val wrong = bind("saman1")
        val gone = bind("left", template = "custom/mine")
        assertEquals(mapOf(wrong to BindingRepair.OTHER_BANK, gone to BindingRepair.CARD_GONE), BindingRules.repairs(profile("a", listOf(melli, saman), ok, wrong, gone), templates))
        // A template withdrawn, or none on the phone; not said while they aren't read yet.
        val withdrawn = bind("melli1", template = "was-here")
        assertEquals(mapOf(withdrawn to BindingRepair.NO_TEMPLATE), BindingRules.repairs(profile("a", listOf(melli), ok, withdrawn), templates))
        assertEquals(mapOf(ok to BindingRepair.NO_TEMPLATE), BindingRules.repairs(profile("a", listOf(melli), ok), emptyList()))
        assertTrue(BindingRules.repairs(profile("a", listOf(melli), ok), null).isEmpty())
        assertTrue(BindingRules.repairs(Profile("x", "x", ApiTarget.platform("https://x.test")), templates).isEmpty())
    }

    @Test
    fun `the editor saves in place, deletes, and turns a Profile without Bindings off`() {
        var fail = false
        val repo = object : ListProfileRepository(ApiTarget.platform("https://x.test"), { "a" }, listOf(profile("a", listOf(melli, melli2), bind("melli1"), bind("melli2", template = "custom/mine"), enabled = true))) {
            override fun persist(profiles: List<Profile>, removed: Set<String>) {
                if (fail) throw IOException("full")
            }
        }
        val editor = BindingEditor(repo, { templates })
        val (first, second) = repo.profiles.value.single().cardBindings
        val both = bind("melli1", "melli2")
        assertNull(editor.save("a", both, replaced = first))
        assertEquals(listOf(both, second), repo.profiles.value.single().cardBindings)
        assertIs<BindingProblem.SameSource>(editor.save("a", bind("melli1"), replaced = second))
        assertEquals(BindingProblem.Gone, editor.save("gone", both, null))
        fail = true
        assertEquals(BindingProblem.NotStored, editor.save("a", bind("melli1", sender = "1000"), null))
        fail = false
        assertNull(editor.delete("a", both))
        assertTrue(repo.profiles.value.single().enabled)
        assertNull(editor.delete("a", second))
        assertFalse(repo.profiles.value.single().enabled)
    }
}
