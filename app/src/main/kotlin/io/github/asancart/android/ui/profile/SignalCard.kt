package io.github.asancart.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.asancart.android.R
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.ui.components.AcButton
import io.github.asancart.android.ui.components.AcCard
import io.github.asancart.android.ui.components.AcSwitch
import io.github.asancart.android.ui.components.ButtonKind
import io.github.asancart.android.ui.components.Option
import io.github.asancart.android.ui.components.announced
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.theme.AcTheme

/** The intervals to choose from, in seconds, inside REQ-DEV-003's 60..86400. */
internal val SIGNAL_INTERVALS = listOf(60, 300, 900, 1_800, 3_600, 21_600, 86_400)

/** REQ-APP-004: the periodic heartbeat, on or off, and how often. [onChange] is false when it wasn't stored. */
@Composable
internal fun SignalCard(setting: HeartbeatSetting, onChange: (HeartbeatSetting) -> Boolean) {
    val c = AcTheme.colors
    var choosing by rememberSaveable { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.signal_switch)
    AcCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = AcTheme.type.title)
                Text(stringResource(if (setting.enabled) R.string.signal_on_sub else R.string.signal_off_sub), style = AcTheme.type.small, color = c.muted)
            }
            AcSwitch(setting.enabled, { failed = !onChange(setting.copy(enabled = it)) }, enabled = true, description = title)
        }
        if (setting.enabled) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.signal_every, interval(setting.intervalSec)), style = AcTheme.type.bodyMedium, modifier = Modifier.weight(1f))
                AcButton(stringResource(R.string.signal_change), { choosing = true }, kind = ButtonKind.TEXT)
            }
        }
        if (failed) Text(stringResource(R.string.error_phone_storage), style = AcTheme.type.small, color = c.bad, modifier = Modifier.announced())
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.signal_interval_title), style = AcTheme.type.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.signal_interval_body), style = AcTheme.type.small)
                    for (s in (SIGNAL_INTERVALS + setting.intervalSec).distinct().sorted()) {
                        Option(
                            selected = s == setting.intervalSec,
                            onSelect = {
                                choosing = false
                                if (s != setting.intervalSec) failed = !onChange(setting.copy(intervalSec = s))
                            },
                            title = stringResource(R.string.signal_every, interval(s)),
                            sub = null,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel), color = c.muted) } },
            containerColor = c.surface,
        )
    }
}

@Composable
private fun interval(seconds: Int): String = when {
    seconds % 3_600 == 0 -> stringResource(R.string.since_hours, PersianFormat.number(seconds / 3_600L))
    seconds % 60 == 0 -> stringResource(R.string.since_minutes, PersianFormat.number(seconds / 60L))
    else -> stringResource(R.string.wait_seconds, PersianFormat.number(seconds.toLong()))
}
