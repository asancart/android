package io.github.asancart.android.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasText

/** The text field with [label]: the label is a part of it, as a screen reader says it. */
fun SemanticsNodeInteractionsProvider.field(label: String): SemanticsNodeInteraction = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and hasText(label))
