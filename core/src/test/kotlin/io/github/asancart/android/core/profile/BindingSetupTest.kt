package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import io.github.asancart.android.core.template.StoredTemplate
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** REQ-APP-025: the sender and the Parser Template that Card Binding setup suggests. */
class BindingSetupTest {
    private val setup = BindingSetup()
    private val card = Card("c1", "k1", "6037********4821", "melli")

    private fun template(name: String, bank: String?, word: String, priority: Int = 10, senders: List<String> = listOf("700717"), deposit: Boolean = true) =
        StoredTemplate(name, bank, 1, bank == null, ParserTemplate(name = name, senderPatterns = senders, pattern = "^$word (?<amount>\\d+)$", direction = Direction.Fixed(deposit), priority = priority))

    private val account = template("melli-account", "melli", "in")
    private val interest = template("melli-interest", "melli", "interest", priority = 5)
    private val otp = template("melli-otp", "melli", "code", deposit = false)
    private val saman = template("saman-account", "saman", "in", senders = listOf("Saman", "700717"))
    private val mine = template("mine", null, "own", senders = listOf("1000"))
    private val all = listOf(account, interest, otp, saman, mine)

    private fun sms(body: String, sender: String = "700717") = IncomingSms(sender, body, Instant.EPOCH)

    @Test
    fun `senders of the Cards' bank from the inbox, the busiest first, however they are written`() {
        val two = listOf(account, template("melli-new", "melli", "x", senders = listOf("BankMelli")), saman)
        val inbox = listOf(sms("a", "BankMelli"), sms("b", "+98 700717"), sms("c"), sms("d", "\u06F7\u06F0\u06F0\u06F7\u06F1\u06F7"), sms("e", "Mother"), sms("f", "Saman"))
        assertEquals(listOf(SenderSuggestion("700717", 2), SenderSuggestion("BankMelli", 1)), setup.senders(listOf(card), two, inbox))
    }

    @Test
    fun `with none in the inbox, the ones the official templates list`() {
        assertEquals(listOf(SenderSuggestion("700717", 0)), setup.senders(listOf(card), all, listOf(sms("x", "Mother"))))
        assertEquals(emptyList(), setup.senders(emptyList(), all, listOf(sms("x"))))
    }

    @Test
    fun `sms_bank_ids adds the banks this Card's SMS can come from`() {
        val either = card.copy(smsBankIds = listOf("melli", "saman"))
        assertEquals(listOf("700717", "Saman"), setup.senders(listOf(either), all, emptyList()).map { it.sender })
        assertEquals(listOf(account, interest, saman, mine), setup.templates(listOf(either), "700717", all))
    }

    @Test
    fun `the bank's templates and custom ones to choose from, none that only ignores`() {
        assertEquals(listOf(account, interest, mine), setup.templates(listOf(card), "700717", all))
        // A sender no official template lists, typed by the user.
        assertEquals(listOf(account, interest, mine), setup.templates(listOf(card), "0912", all))
    }

    @Test
    fun `the template that reads the newest deposit is picked, else the first by priority`() {
        val choices = listOf(account, interest, mine)
        assertEquals(account, setup.pick(choices, listOf(sms("code 1"), sms("in 5"), sms("interest 6"))))
        assertEquals(interest, setup.pick(choices, listOf(sms("something new"))))
        assertNull(setup.pick(emptyList(), listOf(sms("in 5"))))
    }
}
