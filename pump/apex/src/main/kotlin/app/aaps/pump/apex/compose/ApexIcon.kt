package app.aaps.pump.apex.compose

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** The Apex plugin icon: a rounded square with the letter A. Drawn by the JetFoxy/AAPS_fork owner
 * for their Apex plugin (core/ui IcPluginApex), taken here as it is. */
val ApexIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "ApexIcon",
        defaultWidth = 48.dp,
        defaultHeight = 48.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.4f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(8f, 3.5f)
            lineTo(16f, 3.5f)
            quadTo(20.5f, 3.5f, 20.5f, 8f)
            lineTo(20.5f, 16f)
            quadTo(20.5f, 20.5f, 16f, 20.5f)
            lineTo(8f, 20.5f)
            quadTo(3.5f, 20.5f, 3.5f, 16f)
            lineTo(3.5f, 8f)
            quadTo(3.5f, 3.5f, 8f, 3.5f)
            close()
        }
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(8.4f, 17f)
            lineTo(12f, 7f)
            lineTo(15.6f, 17f)
            moveTo(9.8f, 13.4f)
            lineTo(14.2f, 13.4f)
        }
    }.build()
}
