package io.github.asancart.android.core.template

import io.github.asancart.android.core.template.CustomTemplateForm.Mode
import io.github.asancart.android.core.template.TemplateSchema.Code
import io.github.asancart.android.core.template.fixtures.RegexDialectCases
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** T4.51: what the template editor's fields make, and that it refuses what the server and the admin panel refuse. */
class CustomTemplateFormTest {
    private val sms = "بانك ملي ايران\nانتقال:۲۵,000,000+\nحساب:10000 (اصلی)\nمانده:198,088,329\n0820-14:21"
    private val good = CustomTemplateForm(
        name = "my-melli", senders = "700717، Bank Melli,\n+98 700717 ", pattern = "^بانک ملی ایران\\nانتقال:(?<amount>[\\d,]+)(?<sign>[+-])\\nحساب:\\d+ \\(اصلی\\)\\nمانده:[\\d,]+\\n\\d+-\\d+:\\d+$",
        mode = Mode.SIGN, priority = "۵۰",
    )

    private fun CustomTemplateForm.template() = assertIs<TemplateSchema.Result.Valid>(check(), check().toString()).template

    private fun CustomTemplateForm.errors() = (check() as? TemplateSchema.Result.Invalid)?.errors.orEmpty().map { it.path to it.code }

    @Test
    fun `the fields make a template that reads the SMS`() {
        val t = good.template()
        assertEquals(listOf("700717", "Bank Melli", "+98 700717"), t.senderPatterns)
        assertEquals(50, t.priority)
        val r = DefaultTemplateEngine().run(t, sms, "700717")
        assertEquals(TemplateStatus.DEPOSIT to 25_000_000L, r.status to r.amount)
        assertEquals(250_000_000L, DefaultTemplateEngine().run(good.copy(toman = true).template(), sms).amount)
    }

    @Test
    fun `a template opened and saved unchanged stays the same`() {
        val keyword = good.copy(mode = Mode.KEYWORD, pattern = "^(?<kind>\\S+) (?<amount>\\d+)$", incoming = "واریز، انتقال", outgoing = "برداشت", toman = true, flags = "is", normalize = NormalizeFlags(punctuation = false))
        for (t in listOf(good, keyword, good.copy(mode = Mode.FIXED)).map { it.template() }) assertEquals(t, CustomTemplateForm.of(t).template())
        assertEquals(Direction.Keyword(listOf("واریز", "انتقال"), listOf("برداشت")), keyword.template().direction)
    }

    @Test
    fun `line breaks typed into the pattern are line breaks of the SMS`() {
        val t = good.copy(pattern = good.pattern.replace("\\n", "\n") + "\n").template()
        assertEquals(good.template().pattern, t.pattern)
    }

    @Test
    fun `each field that is wrong is named`() {
        assertEquals(
            listOf("name" to Code.NAME_FORMAT, "sender_patterns" to Code.EMPTY, "pattern" to Code.EMPTY, "priority" to Code.INTEGER),
            CustomTemplateForm(priority = "").errors(),
        )
        assertEquals(listOf("name" to Code.NAME_FORMAT), good.copy(name = "My Melli").errors())
        assertEquals(listOf("pattern" to Code.AMOUNT_GROUP, "direction" to Code.MISSING_GROUP), good.copy(pattern = "^x$").errors())
        assertEquals(listOf("direction.in" to Code.KEYWORD_EMPTY), good.copy(mode = Mode.KEYWORD, pattern = "^(?<kind>\\S+) (?<amount>\\d+)$", incoming = " ، ").errors())
        for (p in listOf("1001", "-1", "1.5", "ده")) assertEquals(listOf("priority" to Code.INTEGER), good.copy(priority = p).errors(), p)
        assertEquals(listOf("pattern" to Code.TOO_LONG), good.copy(mode = Mode.FIXED, pattern = "^" + "x".repeat(2_000) + "$").errors())
    }

    /** The cases the server and the admin panel run too (REQ-DEV-041): the editor's check gives the same answers. */
    @Test
    fun `the shared dialect cases are refused and allowed as elsewhere`() {
        val cases = Json.parseToJsonElement(RegexDialectCases.resource()).jsonObject
        fun errors(pattern: String, flags: String = "") = (good.copy(mode = Mode.FIXED, pattern = pattern, flags = flags).check() as? TemplateSchema.Result.Invalid)?.errors.orEmpty()
        var n = 0
        for (c in cases.getValue("refused").jsonArray.map { it.jsonObject }) {
            val pattern = c.getValue("pattern").jsonPrimitive.content
            // The editor trims the field and writes line breaks as \n; such a case can't be typed.
            if (pattern != pattern.trim() || '\n' in pattern || '\r' in pattern) continue
            assertEquals(c.getValue("tokens").jsonArray.map { it.jsonPrimitive.content }, errors(pattern).filter { it.code == Code.DIALECT }.map { it.detail }, pattern)
            n++
        }
        assertTrue(n > 150, "$n refused cases")
        for (c in cases.getValue("regex").jsonArray.map { it.jsonObject }) {
            val pattern = c.getValue("pattern").jsonPrimitive.content
            assertTrue(errors(pattern).any { it.code == Code.REGEX }, pattern)
        }
        for (c in cases.getValue("allowed").jsonArray.map { it.jsonObject }) {
            val pattern = c.getValue("pattern").jsonPrimitive.content
            assertTrue(errors(pattern, c["flags"]?.jsonPrimitive?.content.orEmpty()).none { it.code == Code.DIALECT || it.code == Code.REGEX }, pattern)
        }
    }

    @Test
    fun `made from an SMS it reads that SMS once the amount is marked`() {
        val form = CustomTemplateForm.from(" 700717 ", sms).copy(name = "mine")
        assertEquals(listOf("pattern" to Code.AMOUNT_GROUP), form.errors(), "the user must say which number is the amount")
        assertFalse(Regex("[0-9]{2}").containsMatchIn(form.pattern), "no number of the SMS is kept")
        val marked = form.copy(pattern = form.pattern.replaceFirst("[\\d,]+", "(?<amount>[\\d,]+)"))
        assertEquals(25_000_000L, DefaultTemplateEngine().run(marked.template(), sms, "700717").amount)
        // Every sign a pattern gives a meaning to.
        val odd = "a.b*c+d?e(f)g[h]i{j}k|l^m\$n\\o/p-q 5,000 ریال"
        val t = CustomTemplateForm.from("x", odd).copy(name = "odd").let { it.copy(pattern = it.pattern.replace("[\\d,]+", "(?<amount>[\\d,]+)")) }.template()
        assertEquals(5_000L, DefaultTemplateEngine().run(t, odd).amount)
    }

    @Test
    fun `its text isn't printed`() {
        assertFalse("ملی" in CustomTemplateForm.from("700717", sms).toString())
    }
}
