package io.github.asancart.android.ui.components

import io.github.asancart.android.ui.theme.Tone
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.github.asancart.android.ui.theme.AcShapes
import io.github.asancart.android.ui.theme.AcTheme

/**
 * `.fld`: a label, a one-line field ([lines] more than 1: one that grows) and a help or error line.
 * [ltr]: codes and addresses, written left to right in a Persian screen.
 */
@Composable
fun AcField(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    modifier: Modifier = Modifier,
    help: String? = null,
    error: String? = null,
    placeholder: String? = null,
    ltr: Boolean = false,
    lines: Int = 1,
    enabled: Boolean = true,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    actions: KeyboardActions = KeyboardActions.Default,
) {
    val c = AcTheme.colors
    val text = if (ltr) {
        AcTheme.type.body.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr, textAlign = TextAlign.Left)
    } else {
        AcTheme.type.body
    }
    val source = remember { MutableInteractionSource() }
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = c.ink, unfocusedTextColor = c.ink, errorTextColor = c.ink, disabledTextColor = c.muted,
        focusedContainerColor = c.surface, unfocusedContainerColor = c.surface, errorContainerColor = c.surface, disabledContainerColor = c.surface2,
        focusedBorderColor = c.primary, unfocusedBorderColor = c.muted.copy(alpha = 0.55f), errorBorderColor = c.bad, disabledBorderColor = c.line,
        cursorColor = c.primary, errorCursorColor = c.bad,
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        // The label and the help stand inside the field as the system sees it: a screen reader says them with what was
        // typed, once. A description of a field that can be typed in isn't passed on, and the field had no name (T10.58).
        BasicTextField(
            value = value,
            onValueChange = onValue,
            enabled = enabled,
            singleLine = lines == 1,
            minLines = lines,
            textStyle = text.copy(color = if (enabled) c.ink else c.muted),
            cursorBrush = SolidColor(if (error != null) c.bad else c.primary),
            keyboardOptions = keyboard,
            keyboardActions = actions,
            interactionSource = source,
            modifier = Modifier.fillMaxWidth().semantics { if (error != null) error(error) },
        ) { typed ->
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(label, style = AcTheme.type.section, color = c.muted, modifier = Modifier.padding(horizontal = 4.dp))
                Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = OutlinedTextFieldDefaults.MinHeight), propagateMinConstraints = true) {
                    OutlinedTextFieldDefaults.DecorationBox(
                        value = value,
                        innerTextField = typed,
                        enabled = enabled,
                        singleLine = lines == 1,
                        visualTransformation = VisualTransformation.None,
                        interactionSource = source,
                        isError = error != null,
                        placeholder = placeholder?.let { { Text(it, style = text, color = c.muted, modifier = Modifier.fillMaxWidth()) } },
                        colors = colors,
                        container = { OutlinedTextFieldDefaults.Container(enabled, error != null, source, colors = colors, shape = AcShapes.tile) },
                    )
                }
                if (help != null && error == null) Line(help, c.muted)
            }
        }
        // Said when it appears, and by the field as its error.
        if (error != null) Line(error, c.bad, Modifier.announced())
    }
}

@Composable
private fun Line(text: String, color: Color, modifier: Modifier = Modifier) = Text(text, style = AcTheme.type.caption, color = color, modifier = modifier.padding(horizontal = 4.dp))

/** Read out when it appears or changes: an error or a result the user is waiting for. */
fun Modifier.announced(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }

/** `.radio`: the mark of a choice; the row around it is what is tapped. */
@Composable
fun RadioMark(on: Boolean) {
    val c = AcTheme.colors
    Box(Modifier.size(20.dp).border(2.dp, if (on) c.primary else c.muted, CircleShape), contentAlignment = Alignment.Center) {
        if (on) Box(Modifier.size(10.dp).clip(CircleShape).background(c.primary))
    }
}

/** `.card.tap` with a radio mark: one of a few choices. */
@Composable
fun Option(selected: Boolean, onSelect: () -> Unit, title: String, sub: String?, badge: String? = null, lead: @Composable () -> Unit = {}) {
    val c = AcTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AcShapes.lg)
            .background(c.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) c.primary else c.line, AcShapes.lg)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioMark(selected)
        lead()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = AcTheme.type.title)
            if (sub != null) Text(sub, style = AcTheme.type.small, color = c.muted)
            if (badge != null) AcPill(badge, Tone.OK, dot = false)
        }
    }
}

/** `.kv`: a label and its value per line. */
@Composable
fun KeyValues(vararg rows: Pair<String, String>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, v) in rows) {
            Row(Modifier.fillMaxWidth().heightIn(min = 22.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(k, style = AcTheme.type.small, color = AcTheme.colors.muted, modifier = Modifier.weight(0.38f))
                Text(v, style = AcTheme.type.small, modifier = Modifier.weight(0.62f))
            }
        }
    }
}

/**
 * While shown, the screen is left out of screenshots, screen recordings and the picture the app
 * switcher keeps (T4.22): a one-time pairing code, or an SMS with its balance.
 */
@Composable
fun SecureScreen() {
    val window = LocalContext.current.findActivity()?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/** The activity a composable is shown in, or null (previews, tests without one). */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
