package app.aaps.pump.apex.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Balance
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Vaccines
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.data.format.NumberFormat
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.decimalPlaces
import app.aaps.core.keys.step
import app.aaps.core.ui.compose.LocalPreferences
import app.aaps.core.ui.compose.SliderWithButtons
import app.aaps.core.ui.compose.unitLabel
import app.aaps.core.ui.compose.valueFormat
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.R
import app.aaps.pump.apex.basal.ExactBasalMode
import app.aaps.pump.apex.protocol.ApexProtocol

@Composable
internal fun MoreContent(viewModel: ApexOverviewViewModel, pumpChosen: Boolean) {
    val exactBasal by viewModel.exactBasal.collectAsStateWithLifecycle()
    val heartbeatPeriod by viewModel.heartbeatPeriod.collectAsStateWithLifecycle()
    val refillEvent by viewModel.refillEvent.collectAsStateWithLifecycle()
    val pumpLimits by viewModel.pumpLimits.collectAsStateWithLifecycle()
    val exactOn = exactBasal != ExactBasalMode.OFF
    var periodOpen by rememberSaveable { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = AapsSpacing.medium)) {
        SettingRow(
            icon = Icons.Filled.Balance,
            title = stringResource(R.string.apex_exact_basal_title),
            note = stringResource(if (exactOn) R.string.apex_exact_basal_on_note else R.string.apex_exact_basal_off_note),
            onClick = { viewModel.setExactBasal(if (exactOn) ExactBasalMode.OFF else ExactBasalMode.HEARTBEAT) }
        ) {
            Switch(checked = exactOn, onCheckedChange = { viewModel.setExactBasal(if (it) ExactBasalMode.HEARTBEAT else ExactBasalMode.OFF) })
        }
        SettingDivider()
        SettingRow(
            icon = Icons.Filled.MonitorHeart,
            title = stringResource(R.string.apex_heartbeat_period_title),
            note = null,
            onClick = { periodOpen = true }
        ) {
            Text(
                text = stringResource(R.string.apex_heartbeat_period_value, heartbeatPeriod),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        SettingDivider()
        // The same keys as the AAPS safety and loop settings: a change here is a change there. The pump follows at the next heartbeat.
        LimitSlider(Icons.Filled.Vaccines, stringResource(R.string.apex_max_bolus_title), DoubleKey.SafetyMaxBolus)
        LimitSlider(Icons.Filled.Speed, stringResource(R.string.apex_max_basal_title), DoubleKey.ApsMaxBasal)
        Column(modifier = Modifier.padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.small)) { LimitsNote(pumpLimits) }
        SettingDivider()
        SettingRow(
            icon = Icons.Filled.WaterDrop,
            title = stringResource(R.string.apex_refill_event_title),
            note = stringResource(if (refillEvent) R.string.apex_refill_event_on_note else R.string.apex_refill_event_off_note),
            onClick = { viewModel.setRefillEvent(!refillEvent) }
        ) {
            Switch(checked = refillEvent, onCheckedChange = viewModel::setRefillEvent)
        }
        SettingDivider()
        Button(
            onClick = viewModel::setupForAaps,
            enabled = pumpChosen && viewModel.canSetUpForAaps(),
            modifier = Modifier.fillMaxWidth().padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.small)
        ) {
            Text(stringResource(R.string.apex_setup_for_aaps), style = MaterialTheme.typography.labelMedium)
        }
    }
    if (periodOpen) {
        PeriodDialog(
            current = heartbeatPeriod,
            onPick = { viewModel.setHeartbeatPeriod(it); periodOpen = false },
            onDismiss = { periodOpen = false }
        )
    }
}

/** A setting: its icon, its title and its control on one line, and under the title a note set apart in smaller italics. */
@Composable
private fun SettingRow(icon: ImageVector, title: String, note: String?, onClick: () -> Unit, control: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.large),
        verticalArrangement = Arrangement.spacedBy(AapsSpacing.small)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(ICON_SIZE))
            Spacer(modifier = Modifier.width(ICON_GAP))
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            control()
        }
        // The note starts under the title, not under the icon.
        if (note != null) Column(modifier = Modifier.padding(start = ICON_SIZE + ICON_GAP)) { NoteText(note) }
    }
}

private val ICON_SIZE = AapsSpacing.xxLarge
private val ICON_GAP = AapsSpacing.extraLarge

@Composable
private fun SettingDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.small), color = MaterialTheme.colorScheme.outlineVariant)
}

/**
 * A limit of AAPS as a slider, the way AAPS shows its own: the value is AAPS's preference itself.
 * The slider ends at [PUMP_LIMIT_MAX], above which the pump takes no limit; a higher value AAPS
 * already holds stays reachable.
 */
@Composable
private fun LimitSlider(icon: ImageVector, title: String, key: DoubleKey) {
    val preferences = LocalPreferences.current
    var value by remember { mutableDoubleStateOf(preferences.get(key)) }
    val unitType = key.unitType
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.medium)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(ICON_SIZE))
            Spacer(modifier = Modifier.width(ICON_GAP))
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        SliderWithButtons(
            value = value,
            onValueChange = { preferences.put(key, it); value = it },
            valueRange = key.min..maxOf(PUMP_LIMIT_MAX, value),
            step = unitType.step(),
            showValue = true,
            valueFormatRef = unitType.valueFormat(),
            valueFormat = NumberFormat.withDecimals(unitType.decimalPlaces()),
            unitLabel = unitType.unitLabel(),
            dialogLabel = title
        )
    }
}

/** The heartbeat periods to pick from. */
@Composable
private fun PeriodDialog(current: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apex_heartbeat_period_title)) },
        text = {
            Column {
                ApexConst.HEARTBEAT_PERIODS.forEach { minutes ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onPick(minutes) }.padding(vertical = AapsSpacing.medium),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = minutes == current, onClick = { onPick(minutes) })
                        Text(stringResource(R.string.apex_heartbeat_period_value, minutes))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }
    )
}

/** The highest maximum bolus and maximum basal the pump takes, U and U/h. */
private const val PUMP_LIMIT_MAX = 25.0

/** What the pump holds against AAPS's maximum bolus and basal. */
@Composable
private fun LimitsNote(pump: Pair<Double, Double>?) {
    val preferences = LocalPreferences.current
    val bolus = preferences.get(DoubleKey.SafetyMaxBolus)
    val basal = preferences.get(DoubleKey.ApsMaxBasal)
    val text = when {
        pump == null -> stringResource(R.string.apex_limits_note_unknown)
        ApexProtocol.sameDose(pump.first, bolus) && ApexProtocol.sameDose(pump.second, basal) -> stringResource(R.string.apex_limits_note_same, pump.first, pump.second)
        else -> stringResource(R.string.apex_limits_note_differ, pump.first, pump.second)
    }
    NoteText(text)
}
