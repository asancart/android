package io.github.asancart.android.ui.templates

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.asancart.android.R
import io.github.asancart.android.capture.TemplatesCheck
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcIcon
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.BigTopBar
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.LeadIcon
import io.github.asancart.android.ui.components.ListGroup
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.SectionTitle
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone
import java.time.Instant

/** A bank's official templates. */
private class BankGroup(val id: String, val name: String, val own: Boolean, val templates: List<StoredTemplate>)

/**
 * Templates (design screen 14, REQ-APP-003): the official Parser Templates on the phone by bank, those of
 * the user's Cards first, with their last refresh, and the custom ones (DEC-014).
 */
@Composable
fun TemplatesScreen(
    templates: List<StoredTemplate>,
    check: TemplatesCheck,
    profiles: List<Profile>,
    onRefresh: () -> Unit,
    onOpenCustom: (name: String) -> Unit,
    onNew: () -> Unit,
    now: Instant = Instant.now(),
) {
    val (custom, official) = templates.partition { it.custom }
    Column(Modifier.fillMaxSize()) {
        BigTopBar(stringResource(R.string.templates_title))
        ScreenBody {
            Status(official.size, check, onRefresh, now)
            if (official.isNotEmpty()) Official(groups(official, profiles))
            SectionTitle(stringResource(R.string.templates_section_custom))
            if (custom.isEmpty()) {
                Text(stringResource(R.string.templates_custom_none), style = AcTheme.type.small, color = AcTheme.colors.muted)
            } else {
                ListGroup {
                    custom.forEachIndexed { i, t -> CustomRow(t, divider = i > 0) { onOpenCustom(t.name) } }
                }
            }
            AcButton(stringResource(R.string.templates_new), onNew, Modifier.fillMaxWidth(), icon = R.drawable.ic_plus)
        }
    }
}

@Composable
private fun groups(official: List<StoredTemplate>, profiles: List<Profile>): List<BankGroup> {
    val connections = profiles.mapNotNull { it.connection }
    val own = connections.flatMap { it.cards }.flatMap { it.smsBanks }.toSet()
    val names = connections.flatMap { it.banks }.associate { it.id to it.name }
    val other = stringResource(R.string.bank_other)
    return official.groupBy { it.bankId.orEmpty() }
        .map { (id, list) -> BankGroup(id, names[id] ?: knownBankName(id)?.let { stringResource(it) } ?: other, id in own, list) }
        .sortedWith(compareBy({ !it.own }, { it.name }))
}

@Composable
private fun Status(count: Int, check: TemplatesCheck, onRefresh: () -> Unit, now: Instant) {
    val c = AcTheme.colors
    val at = check.at?.let { stringResource(R.string.templates_checked, TimeFormat.smsTime(LocalContext.current, it, now)) }
    AcCard(flat = true) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val tone = if (check.failed) Tone.WARN else if (count > 0) Tone.OK else Tone.INFO
            LeadIcon(if (tone == Tone.OK) R.drawable.ic_check else R.drawable.ic_info, tone)
            Column(Modifier.weight(1f).announced()) {
                Text(if (count > 0) stringResource(R.string.templates_official_count, PersianFormat.number(count.toLong())) else stringResource(R.string.templates_official_none_title), style = AcTheme.type.title)
                if (check.failed) Text(stringResource(R.string.templates_refresh_failed), style = AcTheme.type.small, color = c.warn)
                Text(at ?: stringResource(R.string.templates_official_none_body), style = AcTheme.type.caption, color = c.muted)
                if (at != null) Text(stringResource(R.string.templates_auto), style = AcTheme.type.caption, color = c.muted)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AcButton(
                stringResource(if (check.running) R.string.templates_refreshing else R.string.templates_refresh),
                onRefresh, Modifier.weight(1f), icon = R.drawable.ic_refresh, enabled = !check.running,
            )
            if (check.running) CircularProgressIndicator(Modifier.size(20.dp), color = c.primary, strokeWidth = 2.5.dp)
        }
    }
}

/** The banks of the user's Cards; the others behind a button, unless there are no Cards yet. */
@Composable
private fun Official(groups: List<BankGroup>) {
    val own = groups.filter { it.own }
    val others = groups - own.toSet()
    var all by rememberSaveable { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.templates_section_official))
    val shown = if (own.isEmpty() || all) groups else own
    ListGroup { shown.forEachIndexed { i, g -> Bank(g, divider = i > 0) } }
    if (own.isNotEmpty() && others.isNotEmpty() && !all) {
        AcButton(stringResource(R.string.templates_other_banks, PersianFormat.number(others.size.toLong())), { all = true }, kind = ButtonKind.TEXT)
    }
}

@Composable
private fun Bank(g: BankGroup, divider: Boolean) {
    var open by rememberSaveable(g.id) { mutableStateOf(false) }
    val c = AcTheme.colors
    val state = stringResource(if (open) R.string.state_open else R.string.state_closed)
    if (divider) HorizontalDivider(thickness = 1.dp, color = c.line)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button) { open = !open }
            .semantics { stateDescription = state }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(g.name, style = AcTheme.type.bodyMedium)
            Text(stringResource(R.string.templates_bank_count, PersianFormat.number(g.templates.size.toLong())), style = AcTheme.type.small, color = c.muted)
        }
        AcIcon(R.drawable.ic_chev, Modifier.rotate(if (open) -90f else 0f), tint = c.muted)
    }
    if (open) {
        for (t in g.templates) {
            HorizontalDivider(thickness = 1.dp, color = c.line)
            TemplateRow(t, stringResource(R.string.template_version, PersianFormat.digits(t.version.toString())))
        }
    }
}

@Composable
private fun CustomRow(t: StoredTemplate, divider: Boolean, onOpen: () -> Unit) {
    if (divider) HorizontalDivider(thickness = 1.dp, color = AcTheme.colors.line)
    TemplateRow(t, "\u2066${t.template.senderPatterns.joinToString(", ")}\u2069", Modifier.clickable(role = Role.Button, onClick = onOpen)) {
        AcIcon(R.drawable.ic_chev, tint = AcTheme.colors.muted)
    }
}

/** The name, what the template is for, and [sub]. The kind stands under the name: a long name needs the line at large text. */
@Composable
private fun TemplateRow(t: StoredTemplate, sub: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("\u2066${t.name}\u2069", style = AcTheme.type.mono)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AcPill(stringResource(if (t.template.isIgnore) R.string.template_ignores else R.string.template_reads), if (t.template.isIgnore) Tone.NEUTRAL else Tone.INFO, dot = false)
                Text(sub, style = AcTheme.type.small, color = AcTheme.colors.muted)
            }
        }
        trailing()
    }
}
