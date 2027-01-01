package io.github.asancart.android.ui.capture

import androidx.annotation.StringRes
import io.github.asancart.android.R
import io.github.asancart.android.core.capture.UnparsedReason

/** Short label for the list, and the plain-words reason for the detail screen (design C10). */
@StringRes
fun UnparsedReason.label(): Int = when (this) {
    UnparsedReason.NO_TEMPLATE_MATCHED -> R.string.reason_short_no_match
    UnparsedReason.TEMPLATE_TOO_SLOW -> R.string.reason_short_too_slow
    UnparsedReason.BAD_AMOUNT -> R.string.reason_short_bad_amount
    UnparsedReason.DIRECTION_UNKNOWN -> R.string.reason_short_direction
    UnparsedReason.MISSING_REQUIRED_FIELD -> R.string.reason_short_missing_field
    UnparsedReason.AMBIGUOUS_BINDING -> R.string.reason_short_ambiguous
    UnparsedReason.NO_TEMPLATES -> R.string.reason_short_no_templates
    UnparsedReason.NO_BINDING -> R.string.reason_short_no_binding
    UnparsedReason.TEXT_TOO_LONG -> R.string.reason_short_text_too_long
    UnparsedReason.SEVERAL_PROFILES -> R.string.reason_short_several_profiles
    UnparsedReason.OTHER_SENDER -> R.string.reason_short_other_sender
    UnparsedReason.OTHER_BANK -> R.string.reason_short_other_bank
    UnparsedReason.BANK_UNKNOWN -> R.string.reason_short_bank_unknown
    UnparsedReason.CARD_GONE -> R.string.reason_short_card_gone
    UnparsedReason.REPEATED -> R.string.reason_short_repeated
    UnparsedReason.REFUSED -> R.string.reason_short_refused
    UnparsedReason.OTHER_SHOP -> R.string.reason_short_other_shop
}

@StringRes
fun UnparsedReason.explanation(): Int = when (this) {
    UnparsedReason.NO_TEMPLATE_MATCHED -> R.string.reason_no_match
    UnparsedReason.TEMPLATE_TOO_SLOW -> R.string.reason_too_slow
    UnparsedReason.BAD_AMOUNT -> R.string.reason_bad_amount
    UnparsedReason.DIRECTION_UNKNOWN -> R.string.reason_direction
    UnparsedReason.MISSING_REQUIRED_FIELD -> R.string.reason_missing_field
    UnparsedReason.AMBIGUOUS_BINDING -> R.string.reason_ambiguous
    UnparsedReason.NO_TEMPLATES -> R.string.reason_no_templates
    UnparsedReason.NO_BINDING -> R.string.reason_no_binding
    UnparsedReason.TEXT_TOO_LONG -> R.string.reason_text_too_long
    UnparsedReason.SEVERAL_PROFILES -> R.string.reason_several_profiles
    UnparsedReason.OTHER_SENDER -> R.string.reason_other_sender
    UnparsedReason.OTHER_BANK -> R.string.reason_other_bank
    UnparsedReason.BANK_UNKNOWN -> R.string.reason_bank_unknown
    UnparsedReason.CARD_GONE -> R.string.reason_card_gone
    UnparsedReason.REPEATED -> R.string.reason_repeated
    UnparsedReason.REFUSED -> R.string.reason_refused
    UnparsedReason.OTHER_SHOP -> R.string.reason_other_shop
}
