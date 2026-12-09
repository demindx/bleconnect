package org.bleconnect.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Shared 24x24dp Material Symbols-inspired vector icon set matching `M3Icon`
 * on the Linux desktop companion without requiring extra icon dependencies.
 */
object BleConnectIcons {
    private val strokeBrush = SolidColor(Color.Black)

    private fun strokeIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

    val Overview: ImageVector by lazy {
        strokeIcon("Overview") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 11f)
                lineTo(12f, 4f)
                lineTo(20f, 11f)
                moveTo(6f, 10f)
                lineTo(6f, 19.5f)
                lineTo(18f, 19.5f)
                lineTo(18f, 10f)
                moveTo(10f, 19.5f)
                lineTo(10f, 14f)
                lineTo(14f, 14f)
                lineTo(14f, 19.5f)
            }
        }
    }

    val Commands: ImageVector by lazy {
        strokeIcon("Commands") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3.5f, 5f)
                lineTo(20.5f, 5f)
                lineTo(20.5f, 19f)
                lineTo(3.5f, 19f)
                close()
                moveTo(7.5f, 9.5f)
                lineTo(10.5f, 12f)
                lineTo(7.5f, 14.5f)
                moveTo(12.5f, 14.5f)
                lineTo(16.5f, 14.5f)
            }
        }
    }

    val Files: ImageVector by lazy {
        strokeIcon("Files") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3.5f, 6.5f)
                lineTo(9.5f, 6.5f)
                lineTo(11.5f, 9f)
                lineTo(20.5f, 9f)
                lineTo(20.5f, 18.5f)
                lineTo(3.5f, 18.5f)
                close()
            }
        }
    }

    val Devices: ImageVector by lazy {
        strokeIcon("Devices") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Laptop screen
                moveTo(3f, 6f)
                lineTo(14.5f, 6f)
                lineTo(14.5f, 15f)
                lineTo(3f, 15f)
                close()
                // Laptop base
                moveTo(2f, 17.5f)
                lineTo(13f, 17.5f)
                // Phone body
                moveTo(15.5f, 9f)
                lineTo(21f, 9f)
                lineTo(21f, 19f)
                lineTo(15.5f, 19f)
                close()
            }
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Outer ring approximation + inner circle
                moveTo(12f, 5f)
                arcTo(7f, 7f, 0f, true, true, 11.99f, 5f)
                moveTo(12f, 8.7f)
                arcTo(3.3f, 3.3f, 0f, true, true, 11.99f, 8.7f)
                // Gear ticks
                moveTo(12f, 2.5f); lineTo(12f, 5f)
                moveTo(12f, 19f); lineTo(12f, 21.5f)
                moveTo(2.5f, 12f); lineTo(5f, 12f)
                moveTo(19f, 12f); lineTo(21.5f, 12f)
                moveTo(5.3f, 5.3f); lineTo(7.1f, 7.1f)
                moveTo(16.9f, 16.9f); lineTo(18.7f, 18.7f)
                moveTo(18.7f, 5.3f); lineTo(16.9f, 7.1f)
                moveTo(7.1f, 16.9f); lineTo(5.3f, 18.7f)
            }
        }
    }

    val Bluetooth: ImageVector by lazy {
        strokeIcon("Bluetooth") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(7.5f, 7.5f)
                lineTo(16.5f, 16f)
                lineTo(12f, 20f)
                lineTo(12f, 4f)
                lineTo(16.5f, 8f)
                lineTo(7.5f, 16.5f)
            }
        }
    }

    val Clipboard: ImageVector by lazy {
        strokeIcon("Clipboard") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(9f, 4f)
                lineTo(15f, 4f)
                lineTo(15f, 7f)
                lineTo(9f, 7f)
                close()
                moveTo(6f, 5.5f)
                lineTo(9f, 5.5f)
                moveTo(15f, 5.5f)
                lineTo(18f, 5.5f)
                lineTo(18f, 20f)
                lineTo(6f, 20f)
                lineTo(6f, 5.5f)
                moveTo(9f, 11.5f); lineTo(15f, 11.5f)
                moveTo(9f, 15f); lineTo(13.5f, 15f)
            }
        }
    }

    val Bell: ImageVector by lazy {
        strokeIcon("Bell") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6f, 16.5f)
                lineTo(6.6f, 11f)
                curveTo(7f, 7.8f, 9f, 5.5f, 12f, 5.5f)
                curveTo(15f, 5.5f, 17f, 7.8f, 17.4f, 11f)
                lineTo(18f, 16.5f)
                moveTo(4.5f, 16.5f)
                lineTo(19.5f, 16.5f)
                moveTo(10.5f, 19.2f)
                lineTo(13.5f, 19.2f)
            }
        }
    }

    val Upload: ImageVector by lazy {
        strokeIcon("Upload") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 15.5f); lineTo(12f, 5.5f)
                moveTo(8f, 9.5f); lineTo(12f, 5.5f); lineTo(16f, 9.5f)
                moveTo(5f, 16f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 16f)
            }
        }
    }

    val Download: ImageVector by lazy {
        strokeIcon("Download") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 5.5f); lineTo(12f, 15.5f)
                moveTo(8f, 11.5f); lineTo(12f, 15.5f); lineTo(16f, 11.5f)
                moveTo(5f, 16f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 16f)
            }
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("Refresh") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(18.5f, 8.5f)
                arcTo(7f, 7f, 0f, true, false, 19f, 13.5f)
                moveTo(16f, 4.8f); lineTo(18.5f, 8.5f); lineTo(14.5f, 9.3f)
            }
        }
    }

    val Check: ImageVector by lazy {
        strokeIcon("Check") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 2.1f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(5.5f, 12.5f)
                lineTo(10f, 17f)
                lineTo(18.5f, 7.5f)
            }
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            path(
                stroke = strokeBrush,
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f)
                moveTo(17.5f, 6.5f); lineTo(6.5f, 17.5f)
            }
        }
    }
}
