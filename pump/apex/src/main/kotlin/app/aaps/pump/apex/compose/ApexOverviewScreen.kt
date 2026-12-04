package app.aaps.pump.apex.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.compose.preference.CollapsibleCardSectionContent
import app.aaps.core.ui.compose.preference.ProvidePreferenceTheme
import app.aaps.core.ui.compose.pump.PumpInfoRow
import app.aaps.core.ui.compose.pump.PumpOverviewScreen
import app.aaps.core.ui.compose.statusLevelToColor
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.pump.apex.R
import app.aaps.pump.apex.basal.ExactBasalMode

/**
 * The pump screen: the status card AAPS draws, then the driver's blocks. State and the pump are
 * always open; the statistics and the rarely used button and switch fold away. The actions go to
 * the toolbar, put there by the content around this screen, so the row along the bottom is given
 * nothing to draw. Refreshing is a pull on the screen.
 */
@Composable
internal fun ApexOverviewScreen(viewModel: ApexOverviewViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val screen by viewModel.screenState.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = viewModel::refresh,
        modifier = Modifier.fillMaxSize()
    ) {
        PumpOverviewScreen(
            state = uiState.copy(primaryActions = emptyList(), managementActions = emptyList()),
            customContent = { ApexBlocks(viewModel, screen) }
        )
    }
}

@Composable
private fun ApexBlocks(viewModel: ApexOverviewViewModel, screen: ApexScreenState) {
    var statisticsOpen by rememberSaveable { mutableStateOf(false) }
    var moreOpen by rememberSaveable { mutableStateOf(false) }
    val exactBasal by viewModel.exactBasal.collectAsStateWithLifecycle()
    // The house section cards read their styling from a composition local that only the plugin
    // preferences screen provides by itself, so this screen provides it.
    ProvidePreferenceTheme {
        Column {
            if (screen.pumpChosen) {
                CollapsibleCardSectionContent(
                    title = TextRef.AndroidRes(R.string.apex_section_state),
                    expanded = true,
                    onToggle = {},
                    icon = Icons.Filled.BatteryStd,
                    collapsible = false
                ) { InfoRows(screen.stateRows) }
                CollapsibleCardSectionContent(
                    title = TextRef.AndroidRes(R.string.apex_section_pump),
                    expanded = true,
                    onToggle = {},
                    icon = Icons.Filled.Info,
                    collapsible = false
                ) { InfoRows(screen.pumpRows) }
                CollapsibleCardSectionContent(
                    title = TextRef.AndroidRes(R.string.apex_section_statistics),
                    summaryItems = listOf(daySummary(screen.day)),
                    expanded = statisticsOpen,
                    onToggle = { statisticsOpen = !statisticsOpen },
                    icon = Icons.Filled.BarChart
                ) { DayTableView(screen.day, exactOn = exactBasal != ExactBasalMode.OFF) }
            }
            CollapsibleCardSectionContent(
                title = TextRef.AndroidRes(R.string.apex_section_more),
                expanded = moreOpen,
                onToggle = { moreOpen = !moreOpen },
                icon = Icons.Filled.Tune
            ) { MoreContent(viewModel, screen.pumpChosen) }
        }
    }
}

/** Label on the left, value on the right, a thin line between rows: as AAPS draws its own pump rows. */
@Composable
private fun InfoRows(rows: List<PumpInfoRow>) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.medium)) {
        rows.forEachIndexed { index, row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = row.value,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = statusLevelToColor(row.level),
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1.2f)
                )
            }
            if (index < rows.lastIndex) {
                HorizontalDivider(modifier = Modifier.padding(vertical = AapsSpacing.medium), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

private const val NOTE_ALPHA = 0.75f

/** An explanation under a value or a setting: smaller than the text it explains, in italics, so it reads as a note. */
@Composable
internal fun NoteText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontStyle = FontStyle.Italic,
        fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NOTE_ALPHA)
    )
}
