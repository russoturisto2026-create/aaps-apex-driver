package app.aaps.pump.apex.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.compose.StatusLevel
import app.aaps.core.ui.compose.statusLevelToColor
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.pump.apex.R
import app.aaps.pump.apex.protocol.ApexProtocol
import kotlin.math.abs

/** What the folded statistics block says in its header: the gap of the whole day, or that there is none yet. */
internal fun daySummary(day: DayTable?): TextRef {
    val pump = day?.total?.pumpUnits ?: return TextRef.AndroidRes(R.string.apex_day_account_none)
    return TextRef.AndroidRes(R.string.apex_day_summary, listOf(pump - day.total.aapsUnits, day.fromText, day.atText))
}

/**
 * Today by AAPS and by the pump, by part, at the moment of the last heartbeat. A gap of a pump step
 * or more is drawn in the warning colour, so it is seen at a glance. The note on a basal gap shows only
 * with the exact mode off ([exactOn] false): it is the way to close the gap.
 */
@Composable
internal fun DayTableView(day: DayTable?, exactOn: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.medium),
        verticalArrangement = Arrangement.spacedBy(AapsSpacing.small)
    ) {
        if (day == null) {
            Text(stringResource(R.string.apex_day_account_none), style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        Text(
            text = stringResource(R.string.apex_day_validated, day.validatedText),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = stringResource(R.string.apex_day_title, day.fromText, day.atText),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            HeaderCell("", LABEL_WEIGHT)
            HeaderCell(stringResource(R.string.apex_day_column_aaps), 1f)
            HeaderCell(stringResource(R.string.apex_day_column_pump), 1f)
            HeaderCell(stringResource(R.string.apex_day_column_difference), 1f)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        DayRow(stringResource(R.string.apex_day_bolus), day.bolus, bold = false)
        DayRow(stringResource(R.string.apex_day_basal), day.basal, bold = false)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        DayRow(stringResource(R.string.apex_day_total), day.total, bold = true)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AccuracyRow(day.total)
        // The note points to the exact mode: with it on, there is nothing to point to.
        if (!exactOn) NoteText(stringResource(R.string.apex_day_accuracy_note))
    }
}

/**
 * How close the pump came to what AAPS counts for the day: 100 % less the gap of the total, as a
 * share of the AAPS total.
 */
@Composable
private fun AccuracyRow(total: DayLine) {
    val pump = total.pumpUnits
    val accuracy = if (pump == null || total.aapsUnits <= 0.0) null else 100.0 * (1.0 - abs(pump - total.aapsUnits) / total.aapsUnits)
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.apex_day_accuracy),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = accuracy?.let { stringResource(R.string.apex_day_percent, it) } ?: stringResource(R.string.apex_value_none),
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false
        )
    }
}

private const val LABEL_WEIGHT = 1.1f

@Composable
private fun RowScope.HeaderCell(text: String, weight: Float) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.weight(weight)
    )
}

@Composable
private fun DayRow(label: String, line: DayLine, bold: Boolean) {
    // Figures of one width, so the columns stay in line when a number changes.
    val tableNumbers = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    val weight = if (bold) FontWeight.Bold else FontWeight.Normal
    val none = stringResource(R.string.apex_value_none)
    val gap = line.pumpUnits?.let { it - line.aapsUnits }
    // The AAPS side is already on the pump's steps, so a real gap is a whole step; half a step is the edge.
    val apart = gap != null && abs(gap) >= ApexProtocol.HALF_STEP
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = tableNumbers, fontWeight = weight, maxLines = 1, softWrap = false, modifier = Modifier.weight(LABEL_WEIGHT))
        Text(
            text = stringResource(R.string.apex_day_units, line.aapsUnits),
            style = tableNumbers,
            fontWeight = weight,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = line.pumpUnits?.let { stringResource(R.string.apex_day_units, it) } ?: none,
            style = tableNumbers,
            fontWeight = weight,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = if (gap == null) none else if (apart) stringResource(R.string.apex_day_gap, gap) else stringResource(R.string.apex_day_no_gap),
            style = tableNumbers,
            fontWeight = if (apart) FontWeight.Bold else weight,
            color = if (apart) statusLevelToColor(StatusLevel.WARNING) else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f)
        )
    }
}
