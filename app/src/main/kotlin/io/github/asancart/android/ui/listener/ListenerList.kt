package io.github.asancart.android.ui.listener

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.BindingRepair
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.ui.components.AcBanner
import io.github.asancart.android.ui.components.AcPill
import io.github.asancart.android.ui.components.ListGroup
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.profile.bankName
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone

/** «بانک ملی · ۴۸۲۱»: the Cards of a Binding, as short as they can be told apart. */
@Composable
internal fun Connection.cardsText(keys: List<String>): String {
    val unknown = stringResource(R.string.listener_unknown_card)
    val cards = keys.mapNotNull(::knownCard)
    if (cards.isEmpty()) return unknown
    return cards.map { bankName(it) }.distinct().joinToString("، ") + " · " + cards.joinToString("، ") { PersianFormat.digits(it.maskedNumber.takeLast(4)) }
}

/**
 * The Profile's Card Bindings, and its Cards that have none yet: every Card of the Shop has a row, so
 * one that nobody listens for is seen (REQ-APP-024). [onOpen] gets the Binding's place in the Profile's
 * list, [onNew] the Card's id.
 */
@Composable
fun ListenerList(connection: Connection, bindings: List<CardBinding>, repairs: Map<CardBinding, BindingRepair>, onOpen: (Int) -> Unit, onNew: (String) -> Unit) {
    val bound = bindings.flatMap { it.cardKeys }.toSet()
    val unbound = connection.cards.filter { it.cardKey !in bound }
    if (bindings.isEmpty() && unbound.isEmpty()) {
        AcBanner(R.drawable.ic_info, stringResource(R.string.cards_none_title), tone = Tone.INFO, body = stringResource(R.string.cards_none_body))
        return
    }
    ListGroup {
        bindings.forEachIndexed { i, b ->
            val repair = repairs[b]
            Row(
                title = connection.cardsText(b.cardKeys),
                sub = stringResource(R.string.listener_row_sender, "\u2066${b.sender}\u2069"),
                state = stringResource(if (repair == null) R.string.listener_ready else R.string.listener_repair),
                tone = if (repair == null) Tone.OK else Tone.WARN,
                note = when (repair) {
                    BindingRepair.OTHER_BANK -> stringResource(R.string.listener_repair_bank)
                    BindingRepair.CARD_GONE -> stringResource(R.string.listener_repair_gone)
                    BindingRepair.NO_TEMPLATE -> stringResource(R.string.listener_repair_template)
                    null -> null
                },
                divider = i > 0,
            ) { onOpen(i) }
        }
        unbound.forEachIndexed { i, card ->
            Row(
                title = connection.bankName(card),
                sub = PersianFormat.card(card.maskedNumber),
                state = stringResource(R.string.listener_none),
                tone = Tone.NEUTRAL,
                note = null,
                divider = i > 0 || bindings.isNotEmpty(),
            ) { onNew(card.cardId) }
        }
    }
}

@Composable
private fun Row(title: String, sub: String, state: String, tone: Tone, note: String?, divider: Boolean, onClick: () -> Unit) {
    val c = AcTheme.colors
    if (divider) HorizontalDivider(thickness = 1.dp, color = c.line)
    Column(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = AcTheme.type.bodyMedium, modifier = Modifier.weight(1f))
            AcPill(state, tone)
        }
        Text(sub, style = AcTheme.type.small, color = c.muted)
        if (note != null) Text(note, style = AcTheme.type.small, color = c.warn)
    }
}
