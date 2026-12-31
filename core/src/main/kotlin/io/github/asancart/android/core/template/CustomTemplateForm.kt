package io.github.asancart.android.core.template

import io.github.asancart.android.core.sms.Normalizer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The template editor's fields as typed (DEC-014, design screen 15). [body] is the schema v1 JSON they make;
 * whether it is right is [TemplateSchema]'s to say, the check the server and the admin panel make too.
 *
 * There is no ignore template here (`direction` fixed `out`): one that is too wide would drop deposits
 * without a trace, while an SMS nothing reads stays in the unparsed list.
 */
data class CustomTemplateForm(
    val name: String = "",
    /** Separated by commas or line breaks, as are [incoming] and [outgoing]. */
    val senders: String = "",
    val pattern: String = "",
    val mode: Mode = Mode.FIXED,
    val incoming: String = "",
    val outgoing: String = "",
    val toman: Boolean = false,
    val priority: String = DEFAULT_PRIORITY.toString(),
    /** Not on the screen: kept from the template that is edited. */
    val flags: String = "",
    val normalize: NormalizeFlags = NormalizeFlags(),
) {
    enum class Mode { FIXED, SIGN, KEYWORD }

    val senderList: List<String> get() = list(senders)

    fun body(): String = json().toString()

    private fun json(): JsonObject = buildJsonObject {
        put("schema_version", TemplateSchema.SCHEMA_VERSION)
        put("name", name.trim())
        putJsonArray("sender_patterns") { senderList.forEach { add(it) } }
        // The defaults stay out, as in the official ones.
        if (normalize != NormalizeFlags()) {
            putJsonObject("normalize") {
                put("bidi_controls", normalize.bidiControls)
                put("arabic_letters", normalize.arabicLetters)
                put("digits", normalize.digits)
                put("punctuation", normalize.punctuation)
                put("whitespace", normalize.whitespace)
                put("drop_blank_lines", normalize.dropBlankLines)
            }
        }
        // A line break typed into the field means one in the SMS.
        put("pattern", pattern.trim().replace("\r\n", "\n").replace("\n", "\\n"))
        if (flags.isNotEmpty()) put("flags", flags)
        putJsonObject("direction") {
            when (mode) {
                Mode.FIXED -> {
                    put("mode", "fixed")
                    put("value", "in")
                }
                Mode.SIGN -> put("mode", "sign")
                Mode.KEYWORD -> {
                    put("mode", "keyword")
                    putJsonArray("in") { list(incoming).forEach { add(it) } }
                    putJsonArray("out") { list(outgoing).forEach { add(it) } }
                }
            }
        }
        put("amount_unit", if (toman) "toman" else "rial")
        // Not a number: as typed, so the schema refuses it.
        val p = Normalizer.normalizeDigits(priority.trim())
        put("priority", p.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(p))
    }

    fun check(): TemplateSchema.Result = TemplateSchema.validate(json())

    /** SMS text can be in a pattern: never printed. */
    override fun toString(): String = "CustomTemplateForm(name=$name, mode=$mode, pattern=<${pattern.length} chars>)"

    companion object {
        /** After the official deposit templates (10, 20), before the ones that ignore by a word (800, 900). */
        const val DEFAULT_PRIORITY = 50

        private val SEPARATORS = charArrayOf(',', '\u060C', '\n')

        private fun list(typed: String): List<String> = typed.split(*SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }

        /** To edit [t], a custom template. */
        fun of(t: ParserTemplate): CustomTemplateForm {
            val d = t.direction
            return CustomTemplateForm(
                name = t.name,
                senders = t.senderPatterns.joinToString(", "),
                pattern = t.pattern,
                mode = when (d) {
                    is Direction.Fixed -> Mode.FIXED
                    Direction.Sign -> Mode.SIGN
                    is Direction.Keyword -> Mode.KEYWORD
                },
                incoming = (d as? Direction.Keyword)?.incoming.orEmpty().joinToString("\u060C "),
                outgoing = (d as? Direction.Keyword)?.outgoing.orEmpty().joinToString("\u060C "),
                toman = t.amountUnit == AmountUnit.TOMAN,
                priority = t.priority.toString(),
                flags = t.flags,
                normalize = t.normalize,
            )
        }

        /**
         * A start for a template that reads an SMS like [text] from [sender]: its words as they are, and any
         * number where it has one. Which number is the amount is left to the user: taking the balance for it
         * would report a payment nobody made.
         */
        fun from(sender: String, text: String): CustomTemplateForm = CustomTemplateForm(senders = sender.trim(), pattern = start(Normalizer.normalizeText(text)))

        private val NUMBER = Regex("[0-9][0-9,]*")
        private const val ESCAPED = "\\.()[]{}*+?|^$"

        private fun start(text: String): String {
            fun plain(s: String) = buildString {
                for (c in s) when (c) {
                    '\n' -> append("\\n")
                    in ESCAPED -> append('\\').append(c)
                    else -> append(c)
                }
            }
            val out = StringBuilder("^")
            var at = 0
            for (n in NUMBER.findAll(text)) {
                out.append(plain(text.substring(at, n.range.first))).append(if (',' in n.value) "[\\d,]+" else "\\d+")
                at = n.range.last + 1
            }
            return out.append(plain(text.substring(at))).append('$').toString()
        }
    }
}
