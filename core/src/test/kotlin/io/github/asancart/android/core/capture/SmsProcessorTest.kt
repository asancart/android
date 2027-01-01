package io.github.asancart.android.core.capture

import kotlin.test.assertNull
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.ParserTemplate
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SmsProcessorTest {
    private val processor = SmsProcessor(DefaultTemplateEngine(), newReportId = { "r1" })
    private val t0 = Instant.parse("2026-11-12T10:00:00Z")

    private val deposit = ParserTemplate(
        name = "mellat-account",
        senderPatterns = listOf("Bank Mellat"),
        pattern = "^\u062D\u0633\u0627\u0628(?<account>\\d+)\\n(?<kind>\u0648\u0627\u0631\u06CC\u0632|\u0628\u0631\u062F\u0627\u0634\u062A)(?<amount>[\\d,]+)\\n\u0645\u0627\u0646\u062F\u0647[\\d,]+$",
        direction = Direction.Keyword(listOf("\u0648\u0627\u0631\u06CC\u0632"), listOf("\u0628\u0631\u062F\u0627\u0634\u062A")),
        priority = 10,
    )
    private val otp = ParserTemplate(
        name = "mellat-otp",
        senderPatterns = listOf("Bank Mellat"),
        pattern = "^[\\s\\S]*\u0631\u0645\u0632[\\s\\S]*$",
        direction = Direction.Fixed(deposit = false),
        priority = 900,
    )
    private fun official(t: ParserTemplate, bank: String = "mellat") = StoredTemplate("$bank/${t.name}", bank, 1, custom = false, template = t)
    private fun custom(t: ParserTemplate) = StoredTemplate("custom/${t.name}", null, 1, custom = true, template = t)
    private val templates = listOf(official(deposit), official(otp))

    private val mellat = Card("c1", "ck_mellat", "6104********1907", "mellat")

    private fun profile(
        id: String = "p1",
        enabled: Boolean = true,
        enabledAt: Instant? = t0.minusSeconds(60),
        bindings: List<CardBinding> = listOf(CardBinding("Bank Mellat", "mellat-account", listOf("ck_mellat"))),
        required: List<String> = emptyList(),
        cards: List<Card> = listOf(mellat),
        absent: List<Card> = emptyList(),
    ) = Profile(
        id = id,
        name = id,
        target = ApiTarget.platform("http://10.0.2.2:8080"),
        connection = Connection(
            deviceId = "d",
            deviceName = "phone",
            shop = ShopRef("s", "shop"),
            cards = cards,
            banks = listOf(Bank("mellat", "\u0628\u0627\u0646\u06A9 \u0645\u0644\u062A", required)),
            absentCards = absent,
        ),
        cardBindings = bindings,
        enabled = enabled,
        enabledAt = enabledAt,
    )

    private fun sms(body: String, sender: String = "BANK MELLAT", at: Instant = t0) = IncomingSms(sender, body, at)

    private val depositText = "\u062D\u0633\u0627\u06281122334455\n\u0648\u0627\u0631\u06CC\u06322,750,000\n\u0645\u0627\u0646\u062F\u064720,230,000"

    @Test
    fun `a deposit on a bound sender becomes one Transfer Report with the binding's Card Keys`() {
        val d = assertIs<CaptureDecision.Report>(processor.process(sms(depositText), listOf(profile()), templates).single())
        assertEquals("p1", d.profileId)
        assertEquals(listOf("ck_mellat"), d.report.cardKeys)
        assertEquals(2_750_000L, d.report.amount)
        assertEquals(t0, d.report.smsTime)
        assertEquals("r1", d.report.clientReportId)
    }

    @Test
    fun `withdrawals and OTPs are ignored, unknown layouts are kept`() {
        assertIs<CaptureDecision.Ignored>(processor.process(sms("\u062D\u0633\u0627\u06281\n\u0628\u0631\u062F\u0627\u0634\u062A5\n\u0645\u0627\u0646\u062F\u06479"), listOf(profile()), templates).single())
        assertIs<CaptureDecision.Ignored>(processor.process(sms("\u0631\u0645\u0632 \u0634\u0645\u0627 1234"), listOf(profile()), templates).single())
        val u = assertIs<CaptureDecision.Unparsed>(processor.process(sms("\u0648\u0627\u0631\u06CC\u0632 \u0634\u0628\u0627 2,000,000"), listOf(profile()), templates).single())
        assertEquals(UnparsedReason.NO_TEMPLATE_MATCHED, u.reason)
        assertEquals(listOf("mellat-account", "mellat-otp"), u.templatesTried)
    }

    @Test
    fun `a missing required field keeps the deposit in unparsed (REQ-DEV-056)`() {
        val u = assertIs<CaptureDecision.Unparsed>(processor.process(sms(depositText), listOf(profile(required = listOf("reference"))), templates).single())
        assertEquals(UnparsedReason.MISSING_REQUIRED_FIELD, u.reason)
    }

    @Test
    fun `off, turned on later, or not bound means nothing is kept`() {
        assertTrue(processor.process(sms(depositText), listOf(profile(enabled = false, enabledAt = null)), templates).isEmpty())
        assertTrue(processor.process(sms(depositText), listOf(profile(enabledAt = t0.plusSeconds(1))), templates).isEmpty())
        assertTrue(processor.process(sms(depositText), listOf(profile(bindings = emptyList())), templates).isEmpty())
    }

    @Test
    fun `each Profile that binds the sender decides on its own`() {
        val decisions = processor.process(sms(depositText), listOf(profile("p1"), profile("p2"), profile("p3", enabled = false)), templates)
        assertEquals(listOf("p1", "p2"), decisions.map { it.profileId })
    }

    @Test
    fun `no template for the sender is NO_TEMPLATES`() {
        assertEquals(UnparsedReason.NO_TEMPLATES, assertIs<CaptureDecision.Unparsed>(processor.process(sms(depositText), listOf(profile()), emptyList()).single()).reason)
    }

    @Test
    fun `re-read runs on the user's request even with the switch off`() {
        assertIs<CaptureDecision.Report>(processor.reread(sms(depositText), "p1", listOf(profile(enabled = false, enabledAt = null)), templates))
        assertEquals(UnparsedReason.NO_BINDING, assertIs<CaptureDecision.Unparsed>(processor.reread(sms(depositText), "p1", listOf(profile(bindings = emptyList())), templates)).reason)
    }

    @Test
    fun `the binding's custom template joins the sender's set`() {
        val custom = custom(deposit.copy(name = "my-mellat", senderPatterns = listOf("98999")))
        val binding = CardBinding("Bank Mellat", "custom/my-mellat", listOf("ck"))
        assertEquals(listOf("mellat-account", "mellat-otp", "my-mellat"), processor.templatesFor(binding, "Bank Mellat", templates + custom).map { it.name })
    }

    @Test
    fun `an official template with a custom one's name replaces it nowhere, nor the other way round`() {
        val mine = custom(deposit.copy(senderPatterns = listOf("98999"), priority = 50))
        val both = templates + mine
        fun reads(ref: String) = processor.templatesFor(CardBinding("5000", ref, listOf("ck")), "5000", both).single()
        assertEquals(mine, reads("custom/mellat-account"))
        assertEquals(templates[0], reads("mellat-account"))
    }

    @Test
    fun `a template that takes too long is left out, the others read on, and the SMS is never ignored`() {
        // More instructions than a match may have: it gives up on every text.
        val slow = custom(deposit.copy(name = "slow", pattern = "^(?<amount>\\d+)(?:(?:[ab]{100}){100})?$", direction = Direction.Fixed(deposit = true), priority = 1))
        val left = mutableListOf<String>()
        val processor = SmsProcessor(DefaultTemplateEngine { left += it }, newReportId = { "r1" })
        fun read(body: String, vararg more: StoredTemplate) = processor.process(sms(body), listOf(profile()), templates + more).single()

        assertEquals("mellat-account", assertIs<CaptureDecision.Report>(read(depositText, slow)).templateName)
        assertEquals(listOf("slow"), left)
        assertIs<CaptureDecision.Ignored>(read("\u0631\u0645\u0632 1234"))
        for (body in listOf("\u0631\u0645\u0632 1234", "something else")) {
            val u = assertIs<CaptureDecision.Unparsed>(read(body, slow))
            assertEquals(UnparsedReason.TEMPLATE_TOO_SLOW to "slow", u.reason to u.templateName)
        }
        // One that would come after the template that ignores has nothing to say.
        assertIs<CaptureDecision.Ignored>(read("\u0631\u0645\u0632 1234", slow.copy(template = slow.template.copy(priority = 1000))))
    }

    @Test
    fun `a text over 1,000 units goes to the unparsed list with that reason, 1,000 is read (REQ-DEV-058)`() {
        // The deposit text padded on its last line: the whitespace step leaves single spaces, the pattern's [\d,]+ ends it.
        val padded = sms(depositText + "0".repeat(1000 - depositText.length))
        assertEquals(1000, padded.body.length)
        val read = assertIs<CaptureDecision.Report>(processor.process(padded, listOf(profile()), templates).single())
        assertTrue(read.report.amount > 0)

        val over = sms(depositText + "0".repeat(1001 - depositText.length))
        val u = assertIs<CaptureDecision.Unparsed>(processor.process(over, listOf(profile()), templates).single())
        assertEquals(UnparsedReason.TEXT_TOO_LONG, u.reason)
        // Both templates were tried, neither ran its pattern: the OTP template, which takes any text with its keyword, too.
        assertEquals(listOf("mellat-account", "mellat-otp"), u.templatesTried)
        val otpOver = sms("\u0631\u0645\u0632 " + "1".repeat(1000))
        assertEquals(UnparsedReason.TEXT_TOO_LONG, assertIs<CaptureDecision.Unparsed>(processor.process(otpOver, listOf(profile()), templates).single()).reason)
        // A re-read keeps it, with the same reason.
        assertEquals(UnparsedReason.TEXT_TOO_LONG, assertIs<CaptureDecision.Unparsed>(processor.reread(over, "p1", listOf(profile()), templates)).reason)
    }

    // T4.23, T4.44: several Card Bindings, several Profiles, and the SMS's bank.

    private val saman = Card("c2", "ck_saman", "6219********1111", "saman")
    private val second = Card("c3", "ck_mellat2", "6104********2222", "mellat")
    private fun bind(vararg keys: String, sender: String = "Bank Mellat", template: String = "mellat-account") = CardBinding(sender, template, keys.toList())
    private fun report(d: CaptureDecision) = assertIs<CaptureDecision.Report>(d)
    private fun reason(d: CaptureDecision) = assertIs<CaptureDecision.Unparsed>(d).reason
    private fun one(p: Profile, t: List<StoredTemplate> = templates, text: String = depositText, sender: String = "BANK MELLAT") = processor.process(sms(text, sender), listOf(p), t).single()

    @Test
    fun `several Bindings of one Profile make one report with all their Cards (REQ-APP-006)`() {
        val own = custom(deposit.copy(name = "my-mellat", priority = 5))
        val p = profile(cards = listOf(mellat, second), bindings = listOf(bind("ck_mellat"), bind("ck_mellat2", "ck_mellat", template = "custom/my-mellat")))
        val d = report(one(p, templates + own))
        assertEquals(listOf("ck_mellat", "ck_mellat2"), d.report.cardKeys)
        assertNull(d.doubt)
    }

    @Test
    fun `Bindings that read it differently, or for Cards of two banks, send nothing and say so`() {
        // The second one's own template takes the balance for the amount.
        val wrong = custom(deposit.copy(name = "wrong", priority = 1, senderPatterns = listOf("98999"), pattern = deposit.pattern.replace("(?<amount>", "(?:").replace("[\\d,]+$", "(?<amount>[\\d,]+)$")))
        val differ = profile(cards = listOf(mellat, second), bindings = listOf(bind("ck_mellat"), bind("ck_mellat2", template = "custom/wrong")))
        assertEquals(UnparsedReason.AMBIGUOUS_BINDING, reason(one(differ, templates + wrong)))

        // Two banks behind one sender and one layout: each Binding is right by its own bank's template.
        val both = templates + official(deposit.copy(name = "saman-account"), "saman")
        val two = profile(cards = listOf(mellat, saman), bindings = listOf(bind("ck_mellat"), bind("ck_saman", template = "saman-account")))
        assertEquals(UnparsedReason.AMBIGUOUS_BINDING, reason(one(two, both)))
    }

    @Test
    fun `one wrong Binding never spoils a right one's report (REQ-APP-007)`() {
        val p = profile(cards = listOf(mellat, saman), bindings = listOf(bind("ck_saman"), bind("ck_mellat", template = "mellat-otp")))
        val d = report(one(p))
        assertEquals(listOf("ck_mellat"), d.report.cardKeys)
        assertNull(d.doubt)
    }

    @Test
    fun `another bank's template is reported and kept with that reason, before the required fields (REQ-APP-007)`() {
        val p = profile(cards = listOf(saman), bindings = listOf(bind("ck_saman")))
        assertEquals(UnparsedReason.OTHER_BANK, report(one(p)).doubt)
        val withField = p.copy(connection = p.connection!!.copy(banks = listOf(Bank("saman", "x", listOf("reference")))))
        assertEquals(UnparsedReason.OTHER_BANK, report(one(withField)).doubt)
        // The target says this Card gets Mellat's SMS too (sms_bank_ids, REQ-DEV-017).
        assertNull(report(one(profile(cards = listOf(saman.copy(smsBankIds = listOf("saman", "mellat"))), bindings = listOf(bind("ck_saman"))))).doubt)
        // sms_bank_ids counts, not bank_id, when it is there.
        assertEquals(UnparsedReason.OTHER_BANK, report(one(profile(cards = listOf(mellat.copy(smsBankIds = listOf("saman")))))).doubt)
        // A custom template has no bank (DEC-014).
        val own = listOf(custom(deposit))
        assertNull(report(one(p, own)).doubt)
    }

    @Test
    fun `a Card the last answer left out is still reported`() {
        // A disabled Card: its bank is known from before.
        val absent = report(one(profile(cards = emptyList(), absent = listOf(mellat))))
        assertEquals(listOf("ck_mellat"), absent.report.cardKeys)
        assertEquals(UnparsedReason.CARD_GONE, absent.doubt)
        assertEquals(UnparsedReason.OTHER_BANK, report(one(profile(cards = emptyList(), absent = listOf(saman), bindings = listOf(bind("ck_saman"))))).doubt)
        // Nothing known of it: sent, and kept for the user.
        assertEquals(UnparsedReason.BANK_UNKNOWN, report(one(profile(cards = emptyList()))).doubt)
        // One of two known and right.
        assertEquals(UnparsedReason.CARD_GONE, report(one(profile(bindings = listOf(bind("ck_mellat", "gone"))))).doubt)
    }

    @Test
    fun `the Cards' banks' and custom templates run first, another bank's only when none wins (REQ-DEV-053)`() {
        val samans = official(deposit.copy(name = "saman-account", priority = 1), "saman")
        val d = report(one(profile(), listOf(samans) + templates))
        assertEquals("mellat-account", d.templateName)
        assertNull(d.doubt)
        // Custom with a worse priority than the other bank's: still before it.
        val own = custom(deposit.copy(name = "own", priority = 900))
        assertEquals("own", report(one(profile(), listOf(samans, own))).templateName)
        // Only the other bank's reads it.
        val last = report(one(profile(), listOf(samans, official(otp))))
        assertEquals("saman-account", last.templateName)
        assertEquals(listOf("mellat-otp", "saman-account"), last.templatesTried)
        assertEquals(UnparsedReason.OTHER_BANK, last.doubt)
        // The Cards' banks not known: one order by priority.
        assertEquals("saman-account", report(one(profile(cards = emptyList()), listOf(samans) + templates)).templateName)
    }

    @Test
    fun `Profiles with no card number in common report nothing, and each says so (REQ-APP-006)`() {
        val a = profile("p1")
        val b = profile("p2", cards = listOf(second), bindings = listOf(bind("ck_mellat2")))
        assertEquals(listOf(UnparsedReason.SEVERAL_PROFILES, UnparsedReason.SEVERAL_PROFILES), processor.process(sms(depositText), listOf(a, b), templates).map(::reason))
        // The same card number under other keys: two targets of one Card.
        val same = profile("p3", cards = listOf(mellat.copy(cardKey = "other")), bindings = listOf(bind("other")))
        assertEquals(listOf("p1", "p3"), processor.process(sms(depositText), listOf(a, same), templates).map { report(it).profileId })
        // The other one off, or not reading a deposit: no conflict.
        report(processor.process(sms(depositText), listOf(a, b.copy(enabled = false)), templates).single())
        // A re-read asks the others that are on too, and works once they are apart.
        assertEquals(UnparsedReason.SEVERAL_PROFILES, reason(processor.reread(sms(depositText), "p1", listOf(a, b), templates)))
        assertEquals("p1", report(processor.reread(sms(depositText), "p1", listOf(a, b.copy(enabled = false)), templates)).profileId)
        // No number known on one side: they can't be shown to share one.
        val unknown = profile("p4", cards = emptyList())
        assertEquals(setOf(UnparsedReason.SEVERAL_PROFILES), processor.process(sms(depositText), listOf(a, unknown), templates).map(::reason).toSet())
    }

    @Test
    fun `a deposit from the bank's other sender is kept, nothing else of it is`() {
        val t = listOf(official(deposit.copy(senderPatterns = listOf("Bank Mellat", "9870"))), official(otp.copy(senderPatterns = listOf("Bank Mellat", "9870"))))
        assertEquals(UnparsedReason.OTHER_SENDER, reason(one(profile(), t, sender = "9870")))
        assertTrue(processor.process(sms("\u0631\u0645\u0632 1", "9870"), listOf(profile()), t).isEmpty())
        assertTrue(processor.process(sms("\u0633\u0644\u0627\u0645", "9870"), listOf(profile()), t).isEmpty())
        // Another bank's sender is not this Profile's business (DEC-003).
        assertTrue(processor.process(sms(depositText, "9870"), listOf(profile(cards = listOf(saman), bindings = listOf(bind("ck_saman")))), t).isEmpty())
        // Bound now, a re-read reports it.
        val bound = profile(bindings = listOf(bind("ck_mellat"), bind("ck_mellat", sender = "9870")))
        report(processor.reread(sms(depositText, "9870"), "p1", listOf(bound), t))
    }

    @Test
    fun `a deposit in the bank's layout is kept from a sender no template lists too`() {
        val kept = one(profile(), templates, sender = "+985000123") as CaptureDecision.Unparsed
        assertEquals(UnparsedReason.OTHER_SENDER, kept.reason)
        assertEquals("mellat-account", kept.templateName)
        // Can't tell the amount: a possible deposit.
        assertEquals(UnparsedReason.OTHER_SENDER, reason(one(profile(), templates, text = depositText.replace(Regex("(\u0648\u0627\u0631\u06CC\u0632)[\\d,]+"), "$1,,"), sender = "+985000123")))
        // Nothing is kept of a withdrawal, a code, a private text, or another bank's deposit (DEC-003).
        for (text in listOf(depositText.replace("\u0648\u0627\u0631\u06CC\u0632", "\u0628\u0631\u062F\u0627\u0634\u062A"), "\u0631\u0645\u0632 1", "\u0633\u0644\u0627\u0645")) {
            assertTrue(processor.process(sms(text, "+985000123"), listOf(profile()), templates).isEmpty())
        }
        assertTrue(processor.process(sms(depositText, "+985000123"), listOf(profile(cards = listOf(saman), bindings = listOf(bind("ck_saman", sender = "x")))), templates).isEmpty())
    }

    @Test
    fun `the same text again is a copy when it has a balance, else the user decides (T4_58)`() {
        val bare = deposit.copy(name = "bare", pattern = "^\u0648\u0627\u0631\u06CC\u0632(?<amount>[\\d,]+)$", direction = Direction.Fixed(deposit = true))
        val t = listOf(custom(bare), official(deposit))
        fun again(text: String): CaptureDecision.Unparsed? {
            val s = sms(text)
            return processor.process(s, listOf(profile()), t).single().let { processor.repeated(s, it) }
        }
        assertNull(again(depositText))
        // No template reads it, but its balance says enough.
        assertNull(again(depositText + "\nx"))
        val kept = again("\u0648\u0627\u0631\u06CC\u06322,750,000")!!
        assertEquals(UnparsedReason.REPEATED to "bare", kept.reason to kept.templateName)
        assertEquals(UnparsedReason.REPEATED, again("\u0648\u0627\u0631\u06CC\u0632 2 x")!!.reason)
        assertEquals(UnparsedReason.REPEATED, again("\u0648\u0627\u0631\u06CC\u06322,750,000\n\u0645\u0627\u0646\u062F\u0647: ***\n14:20")!!.reason)
        assertNull(processor.repeated(sms("\u0631\u0645\u0632 1"), CaptureDecision.Ignored("p1", "mellat-otp")))
    }

    @Test
    fun `the live check reads with the Binding being made only`() {
        val p = profile(cards = listOf(mellat, saman), bindings = emptyList(), enabled = false)
        assertNull(report(processor.preview(sms(depositText), p, bind("ck_mellat"), templates)!!).doubt)
        assertEquals(UnparsedReason.OTHER_BANK, report(processor.preview(sms(depositText), p, bind("ck_saman"), templates)!!).doubt)
    }
}
