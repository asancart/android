package io.github.asancart.android.core.profile

import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * What a Persian keyboard makes of text that must be Latin (a pairing code, an address): Persian and
 * Arabic-Indic digits and full-width characters become ASCII, any dash becomes `-`, and invisible
 * format characters (direction marks, ZWNJ, ZWSP) go. Everything else stays as typed (T4.22).
 */
internal fun foldTyped(input: String): String = buildString(input.length) {
    for (c in input) {
        when {
            c in '\u06F0'..'\u06F9' -> append('0' + (c - '\u06F0'))
            c in '\u0660'..'\u0669' -> append('0' + (c - '\u0660'))
            c in '\uFF01'..'\uFF5E' -> append('!' + (c - '\uFF01'))
            c in '\u2010'..'\u2015' || c == '\u2212' || c == '\u0640' -> append('-')
            Character.getType(c) == Character.FORMAT.toInt() -> Unit
            else -> append(c)
        }
    }
}

/**
 * The one-time pairing code as the user typed it (REQ-APP-023, F-04). The Platform folds only the case
 * of a code, so `۲۳۴۵-…` typed on a Persian keyboard would be refused (T4.3 QA, qa-40); the app folds
 * the rest before Pair.
 *
 * The Platform's code is `XXXX-XXXX` (dashboard-api.md Devices), so for it spaces and dashes don't
 * matter and a code of another length is told apart from one the server refuses. Another service's
 * code can have any form (DEC-010): only what no code holds, spaces and invisible characters, is dropped.
 */
object PairingCode {
    sealed interface Result

    /** [toString] leaves the code out: it is a secret until it is used (REQ-OPS-003). */
    class Valid(val code: String) : Result {
        override fun equals(other: Any?): Boolean = other is Valid && other.code == code

        override fun hashCode(): Int = code.hashCode()

        override fun toString(): String = "Valid(<redacted>)"
    }

    data class Invalid(val reason: Reason) : Result

    enum class Reason {
        /** Nothing typed. */
        BLANK,

        /** The Platform's code has Latin letters and digits only. */
        CHARACTERS,

        /** The Platform's code has [PLATFORM_LENGTH] letters and digits. */
        LENGTH,
    }

    /** Letters and digits of a Platform code, the dash not counted. */
    const val PLATFORM_LENGTH = 8

    fun parse(input: String, target: ApiTarget.Kind): Result {
        val text = foldTyped(input).filterNot { it.isWhitespace() }
        if (text.isEmpty()) return Invalid(Reason.BLANK)
        if (target != ApiTarget.Kind.PLATFORM) return Valid(text)
        val code = text.filterNot { it == '-' }.map { if (it in 'a'..'z') it - 32 else it }.joinToString("")
        return when {
            code.isEmpty() -> Invalid(Reason.BLANK)
            code.any { it !in 'A'..'Z' && it !in '0'..'9' } -> Invalid(Reason.CHARACTERS)
            code.length != PLATFORM_LENGTH -> Invalid(Reason.LENGTH)
            else -> Valid(code.take(4) + "-" + code.drop(4))
        }
    }
}

/**
 * `device_name` (REQ-DEV-001): 1..100 characters on one line, with a letter in it, and none of the
 * characters REQ-DAPI-016 refuses, so the target never answers 422 for a name the app let through.
 */
object DeviceName {
    const val MAX = 100

    /** ZWNJ, ZWJ, LRM, RLM, ALM: the format characters REQ-DAPI-016 takes. */
    private val ALLOWED_FORMAT = setOf(0x200C, 0x200D, 0x200E, 0x200F, 0x061C)

    /** [input] as it can be sent, or null when no letter is left. */
    fun clean(input: String): String? {
        val out = StringBuilder()
        var count = 0
        var i = 0
        val text = input.trim { it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }
        while (i < text.length && count < MAX) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when (Character.getType(cp)) {
                Character.CONTROL.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> out.append(' ')
                Character.SURROGATE.toInt() -> continue
                Character.FORMAT.toInt() -> if (cp in ALLOWED_FORMAT) out.appendCodePoint(cp) else continue
                else -> out.appendCodePoint(cp)
            }
            count++
        }
        val name = out.toString().trim()
        return name.takeIf { n -> n.codePoints().anyMatch(Character::isLetter) }
    }

    /**
     * The name offered first: the phone's model (REQ-APP-023), or `Android` in front of one with no letter,
     * and this phone's [tag], so two phones of one model differ in the dashboard (T4.56).
     */
    fun default(model: String?, tag: String): String {
        val name = clean(model.orEmpty()) ?: clean("Android ${model.orEmpty()}") ?: "Android"
        return name.take(MAX - 1 - tag.length).trim() + " " + tag
    }

    /** A new tag: four letters and digits that aren't easily mistaken for each other. */
    fun newTag(random: Random = SecureRandom().asKotlinRandom()): String = (1..4).map { TAG[random.nextInt(TAG.length)] }.joinToString("")

    private const val TAG = "ACDEFHJKLMNPQRTUVWXY34679"
}
