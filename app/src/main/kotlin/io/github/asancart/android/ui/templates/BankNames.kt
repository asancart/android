package io.github.asancart.android.ui.templates

import androidx.annotation.StringRes
import io.github.asancart.android.R

/**
 * The names of the banks that have official Parser Templates. The target names only the banks of the Shop's
 * Cards, and a template comes with its bank's id alone, which is nothing to read; for one that isn't here
 * either the screen says «بانک دیگر».
 */
@StringRes
internal fun knownBankName(bankId: String): Int? = when (bankId) {
    "blu" -> R.string.bank_blu
    "keshavarzi" -> R.string.bank_keshavarzi
    "khavarmianeh" -> R.string.bank_khavarmianeh
    "maskan" -> R.string.bank_maskan
    "mellat" -> R.string.bank_mellat
    "melli" -> R.string.bank_melli
    "parsian" -> R.string.bank_parsian
    "pasargad" -> R.string.bank_pasargad
    "refah" -> R.string.bank_refah
    "resalat" -> R.string.bank_resalat
    "saderat" -> R.string.bank_saderat
    "saman" -> R.string.bank_saman
    "sepah" -> R.string.bank_sepah
    "sina" -> R.string.bank_sina
    "tejarat" -> R.string.bank_tejarat
    else -> null
}
