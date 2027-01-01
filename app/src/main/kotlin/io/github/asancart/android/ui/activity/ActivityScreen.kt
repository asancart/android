package io.github.asancart.android.ui.activity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.asancart.android.R
import io.github.asancart.android.capture.SentReport
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.sending.SendAgain
import io.github.asancart.android.ui.capture.label
import io.github.asancart.android.ui.components.AcIcon
import io.github.asancart.android.ui.components.Choice
import io.github.asancart.android.ui.components.LeadIcon
import io.github.asancart.android.ui.components.ListGroup
import io.github.asancart.android.ui.components.Screen
import io.github.asancart.android.ui.components.ScreenBody
import io.github.asancart.android.ui.components.UnderlineTabs
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.format.TimeFormat
import io.github.asancart.android.ui.profile.DialogText
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.theme.Tone

enum class ActivityTab { SENT, QUEUE, UNPARSED }

/**
 * Activity (design screen 12): sent Transfer Reports with each target's answer (T4.4), the queue
 * (REQ-APP-014) and unparsed SMS (REQ-APP-015). Amounts in rials; never an SMS text in the first two.
 */
@Composable
fun ActivityScreen(
    tab: ActivityTab,
    onTab: (ActivityTab) -> Unit,
    unparsed: List<UnparsedSms>,
    onOpenUnparsed: (String) -> Unit,
    onRereadAll: () -> Unit,
    sent: List<SentReport> = emptyList(),
    queued: List<TransferReport> = emptyList(),
    again: SendAgain = SendAgain.NOTHING,
    onSendAgain: () -> Unit = {},
) {
    var ask by rememberSaveable { mutableStateOf(false) }
    if (ask) {
        SendAgainQuestion(
            onYes = {
                ask = false
                onSendAgain()
            },
            onNo = { ask = false },
        )
    }
    Screen(stringResource(R.string.activity_title)) {
        UnderlineTabs(
            choices = listOf(
                Choice(ActivityTab.SENT, stringResource(R.string.activity_tab_sent)),
                Choice(ActivityTab.QUEUE, stringResource(R.string.activity_tab_queue)),
                Choice(ActivityTab.UNPARSED, unparsedTabLabel(unparsed.size)),
            ),
            selected = tab,
            onSelect = onTab,
        )
        ScreenBody(Modifier.padding(top = 10.dp)) {
            when (tab) {
                ActivityTab.SENT ->
                    if (sent.isEmpty()) {
                        Empty(stringResource(R.string.activity_sent_empty))
                    } else {
                        // Above the list, which can have 200 rows.
                        if (again != SendAgain.NOTHING) {
                            val running = again == SendAgain.RUNNING
                            ListAction(stringResource(if (running) R.string.activity_sending_again else R.string.activity_send_again), enabled = !running) { ask = true }
                        }
                        ListGroup { sent.forEachIndexed { i, r -> SentRow(r, divider = i > 0) } }
                    }
                ActivityTab.QUEUE ->
                    if (queued.isEmpty()) {
                        Empty(stringResource(R.string.activity_queue_empty))
                    } else {
                        ListGroup { queued.forEachIndexed { i, r -> QueuedRow(r, divider = i > 0) } }
                    }
                ActivityTab.UNPARSED -> {
                    Text(stringResource(R.string.activity_unparsed_intro), style = AcTheme.type.small, color = AcTheme.colors.muted)
                    if (unparsed.isEmpty()) {
                        Empty(stringResource(R.string.activity_unparsed_empty))
                    } else {
                        ListGroup {
                            unparsed.forEachIndexed { i, u -> UnparsedRow(u, divider = i > 0, onClick = { onOpenUnparsed(u.id) }) }
                        }
                        ListAction(stringResource(R.string.activity_reread_all), onClick = onRereadAll)
                    }
                }
            }
        }
    }
}

@Composable
private fun ListAction(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (enabled) AcTheme.colors.primaryText else AcTheme.colors.muted
    // Its text changes while the reports go: whoever pressed it hears that.
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().then(if (enabled) Modifier else Modifier.announced()), enabled = enabled) {
        AcIcon(R.drawable.ic_refresh, tint = color)
        Text(text, style = AcTheme.type.button, color = color, modifier = Modifier.padding(start = 8.dp))
    }
}

/** T4.73: the second way, when the service doesn't ask by itself. */
@Composable
internal fun SendAgainQuestion(onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo,
        title = { Text(stringResource(R.string.send_again_ask), style = AcTheme.type.title) },
        text = { DialogText(stringResource(R.string.send_again_body)) },
        confirmButton = { TextButton(onClick = onYes) { Text(stringResource(R.string.send_again_yes), color = AcTheme.colors.primaryText) } },
        dismissButton = { TextButton(onClick = onNo) { Text(stringResource(R.string.cancel), color = AcTheme.colors.muted) } },
        containerColor = AcTheme.colors.surface,
    )
}

@Composable
private fun unparsedTabLabel(count: Int): String {
    val label = stringResource(R.string.activity_tab_unparsed)
    return if (count > 0) "$label ${PersianFormat.number(count.toLong())}" else label
}

@Composable
private fun UnparsedRow(u: UnparsedSms, divider: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    if (divider) HorizontalDivider(thickness = 1.dp, color = AcTheme.colors.line)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadIcon(R.drawable.ic_sms, Tone.WARN)
        Column(Modifier.weight(1f)) {
            // The SMS text stays on this phone (DEC-003); showing it here is local.
            Text(previewLine(u.body), style = AcTheme.type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "\u2066${u.sender}\u2069 · ${TimeFormat.smsTime(context, u.receivedAt)} · ${stringResource(u.reason.label())}",
                style = AcTheme.type.small,
                color = AcTheme.colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AcIcon(R.drawable.ic_chev, tint = AcTheme.colors.muted)
    }
}

@Composable
private fun SentRow(r: SentReport, divider: Boolean) {
    val context = LocalContext.current
    val (icon, tone, result) = when (r.result) {
        ReportResult.Outcome.ACCEPTED -> Triple(R.drawable.ic_check, Tone.OK, stringResource(R.string.sent_result_accepted))
        ReportResult.Outcome.DUPLICATE -> Triple(R.drawable.ic_info, Tone.INFO, stringResource(R.string.sent_result_duplicate))
        ReportResult.Outcome.REJECTED -> Triple(R.drawable.ic_info, Tone.BAD, stringResource(R.string.sent_result_rejected) + (rejectReason(r.reason)?.let { " · " + stringResource(it) } ?: ""))
    }
    ReportRow(icon, tone, r.amount, stringResource(R.string.sent_row_detail, TimeFormat.smsTime(context, r.smsTime), result), divider)
}

@Composable
private fun QueuedRow(r: TransferReport, divider: Boolean) {
    val context = LocalContext.current
    ReportRow(R.drawable.ic_send, Tone.WARN, r.amount, stringResource(R.string.sent_row_detail, TimeFormat.smsTime(context, r.smsTime), stringResource(R.string.queue_row_waiting)), divider)
}

@Composable
private fun ReportRow(icon: Int, tone: Tone, amount: Long, detail: String, divider: Boolean) {
    if (divider) HorizontalDivider(thickness = 1.dp, color = AcTheme.colors.line)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadIcon(icon, tone)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.amount_rials, PersianFormat.number(amount)), style = AcTheme.type.bodyMedium)
            Text(detail, style = AcTheme.type.small, color = AcTheme.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The target's REJECTED reason (device-api.md) in Persian; an unknown one shows nothing more. */
private fun rejectReason(reason: String?): Int? = when (reason) {
    "UNKNOWN_CARD_KEY" -> R.string.rejected_unknown_card
    "MIXED_BANKS" -> R.string.rejected_mixed_banks
    "WRONG_BANK" -> R.string.rejected_wrong_bank
    "MISSING_REFERENCE" -> R.string.rejected_missing_reference
    "INVALID_AMOUNT" -> R.string.rejected_invalid_amount
    "INVALID_ITEM" -> R.string.rejected_invalid_item
    else -> null
}

/** The first line after a bank-name header, as in the design. */
private fun previewLine(body: String): String {
    val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
    return lines.getOrNull(1) ?: lines.firstOrNull().orEmpty()
}

@Composable
private fun Empty(text: String) {
    Text(
        text,
        style = AcTheme.type.small,
        color = AcTheme.colors.muted,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
    )
}
