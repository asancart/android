package io.github.asancart.android.ui.templates

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.asancart.android.R
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.template.TemplateSchema.Code

/**
 * What a refused custom Parser Template tells the user (REQ-DEV-043). The editor's fields can't make every
 * error; the others share one text.
 */
@Composable
fun TemplateSchema.Error.text(): String = when (code) {
    Code.NAME_FORMAT -> stringResource(R.string.template_error_name)
    Code.EMPTY -> if (path.startsWith("sender_patterns")) stringResource(R.string.template_error_senders) else stringResource(R.string.template_error_pattern)
    Code.TOO_LONG -> stringResource(R.string.template_error_too_long)
    Code.NOT_ANCHORED -> stringResource(R.string.template_error_not_anchored)
    Code.DIALECT -> stringResource(R.string.template_error_dialect, ltr(detail))
    Code.REGEX -> stringResource(R.string.template_error_regex)
    Code.AMOUNT_GROUP -> stringResource(R.string.template_error_amount)
    Code.UNKNOWN_GROUP -> stringResource(R.string.template_error_unknown_group, ltr(detail), ltr(TemplateSchema.CAPTURE_GROUPS.joinToString(", ")))
    Code.MISSING_GROUP -> stringResource(if (detail == "sign") R.string.template_error_sign else R.string.template_error_kind)
    Code.KEYWORD_EMPTY -> stringResource(R.string.template_error_incoming)
    Code.INTEGER -> stringResource(R.string.template_error_priority)
    else -> stringResource(R.string.template_error_other)
}

/** The editor's field an error belongs to; a missing group is written into the pattern. */
internal fun TemplateSchema.Error.field(): String = if (code == Code.MISSING_GROUP) "pattern" else path.substringBefore('[')

private fun ltr(s: String?) = "\u2066${s.orEmpty()}\u2069"
