package app.aaps.pump.apex.compose

import androidx.compose.runtime.Immutable
import app.aaps.core.ui.compose.pump.PumpInfoRow

/** What the screen asks the content around it to do. */
sealed class ApexOverviewEvent {

    /** Open the pump selection screen. */
    data object StartScan : ApexOverviewEvent()
}

/** The driver's own blocks of the screen, under the status card AAPS draws. */
@Immutable
class ApexScreenState(
    /** Last connection, last bolus, battery, reservoir. */
    val stateRows: List<PumpInfoRow> = emptyList(),
    /** Basal, temporary basal, the pump's state, the link, serial, firmware, driver. */
    val pumpRows: List<PumpInfoRow> = emptyList(),
    val day: DayTable? = null,
    val pumpChosen: Boolean = false
)
