package io.github.asancart.android.ui.templates

import androidx.annotation.StringRes
import io.github.asancart.android.R
import io.github.asancart.android.core.template.TemplateSchema

/** What a refused custom Parser Template tells the user (REQ-DEV-043). */
@StringRes
fun TemplateSchema.Error.text(): Int = when (code) {
    TemplateSchema.Code.TOO_LONG -> R.string.template_error_too_long
    else -> R.string.template_error_other
}
