package com.example.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight vector icons replacing the ~22 MB material-icons-extended artifact.
 * Keeps Phoenix APK compact while preserving crisp Material 3 iconography.
 */
object PhoenixIcons {
    private val FillBrush = SolidColor(Color.Black)

    private inline fun icon(
        name: String,
        autoMirror: Boolean = false,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
        autoMirror = autoMirror,
    ).apply(block).build()

    val Shield: ImageVector by lazy {
        icon("Shield") {
            path(fill = FillBrush) {
                moveTo(12f, 2f)
                lineTo(4f, 5.5f)
                verticalLineTo(11f)
                curveTo(4f, 16.55f, 7.41f, 21.74f, 12f, 23f)
                curveTo(16.59f, 21.74f, 20f, 16.55f, 20f, 11f)
                verticalLineTo(5.5f)
                close()
            }
        }
    }

    val ShieldOutlined: ImageVector by lazy {
        icon("ShieldOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 2.8f)
                lineTo(4.8f, 6f)
                verticalLineTo(11f)
                curveTo(4.8f, 15.9f, 7.9f, 20.4f, 12f, 21.7f)
                curveTo(16.1f, 20.4f, 19.2f, 15.9f, 19.2f, 11f)
                verticalLineTo(6f)
                close()
            }
        }
    }

    val Security: ImageVector by lazy {
        icon("Security") {
            path(fill = FillBrush, pathFillType = PathFillType.EvenOdd) {
                moveTo(12f, 2f)
                lineTo(4f, 5.5f)
                verticalLineTo(11f)
                curveTo(4f, 16.55f, 7.41f, 21.74f, 12f, 23f)
                curveTo(16.59f, 21.74f, 20f, 16.55f, 20f, 11f)
                verticalLineTo(5.5f)
                close()
                moveTo(12f, 4.2f)
                lineTo(18f, 6.8f)
                verticalLineTo(11f)
                curveTo(18f, 15.3f, 15.4f, 19.3f, 12f, 20.7f)
                verticalLineTo(12f)
                horizontalLineTo(6f)
                verticalLineTo(6.8f)
                close()
            }
        }
    }

    val Hub: ImageVector by lazy {
        icon("Hub") {
            path(fill = FillBrush) {
                // Center node
                moveTo(12f, 9f)
                arcTo(3f, 3f, 0f, true, true, 11.99f, 9f)
                close()
                // Top node
                moveTo(12f, 2f)
                arcTo(2.2f, 2.2f, 0f, true, true, 11.99f, 2f)
                close()
                // Bottom-left node
                moveTo(5f, 16.5f)
                arcTo(2.2f, 2.2f, 0f, true, true, 4.99f, 16.5f)
                close()
                // Bottom-right node
                moveTo(19f, 16.5f)
                arcTo(2.2f, 2.2f, 0f, true, true, 18.99f, 16.5f)
                close()
            }
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 6f)
                lineTo(12f, 9.5f)
                moveTo(9.8f, 13.6f)
                lineTo(6.4f, 17f)
                moveTo(14.2f, 13.6f)
                lineTo(17.6f, 17f)
            }
        }
    }

    val HubOutlined: ImageVector by lazy {
        icon("HubOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 9.5f)
                arcTo(2.5f, 2.5f, 0f, true, true, 11.99f, 9.5f)
                close()
                moveTo(12f, 3f)
                arcTo(1.7f, 1.7f, 0f, true, true, 11.99f, 3f)
                close()
                moveTo(5.2f, 16.8f)
                arcTo(1.7f, 1.7f, 0f, true, true, 5.19f, 16.8f)
                close()
                moveTo(18.8f, 16.8f)
                arcTo(1.7f, 1.7f, 0f, true, true, 18.79f, 16.8f)
                close()
                moveTo(12f, 6.4f)
                lineTo(12f, 9.5f)
                moveTo(9.8f, 13.6f)
                lineTo(6.5f, 17f)
                moveTo(14.2f, 13.6f)
                lineTo(17.5f, 17f)
            }
        }
    }

    val Apps: ImageVector by lazy {
        icon("Apps") {
            path(fill = FillBrush) {
                val coords = listOf(4f, 10f, 16f)
                for (y in coords) {
                    for (x in coords) {
                        moveTo(x, y)
                        horizontalLineToRelative(4f)
                        verticalLineToRelative(4f)
                        horizontalLineToRelative(-4f)
                        close()
                    }
                }
            }
        }
    }

    val AppsOutlined: ImageVector by lazy {
        icon("AppsOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 1.6f, strokeLineJoin = StrokeJoin.Round) {
                val coords = listOf(4.5f, 10.25f, 16f)
                for (y in coords) {
                    for (x in coords) {
                        moveTo(x, y)
                        horizontalLineToRelative(3.5f)
                        verticalLineToRelative(3.5f)
                        horizontalLineToRelative(-3.5f)
                        close()
                    }
                }
            }
        }
    }

    val Terminal: ImageVector by lazy {
        icon("Terminal") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(3f, 5f)
                horizontalLineTo(21f)
                verticalLineTo(19f)
                horizontalLineTo(3f)
                close()
                moveTo(7f, 10f)
                lineTo(10.5f, 13f)
                lineTo(7f, 16f)
                moveTo(12.5f, 16f)
                horizontalLineTo(17f)
            }
        }
    }

    val TerminalOutlined: ImageVector by lazy {
        icon("TerminalOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(3.5f, 5.5f)
                horizontalLineTo(20.5f)
                verticalLineTo(18.5f)
                horizontalLineTo(3.5f)
                close()
                moveTo(7.5f, 10f)
                lineTo(10.5f, 12.8f)
                lineTo(7.5f, 15.5f)
                moveTo(12.5f, 15.5f)
                horizontalLineTo(16.5f)
            }
        }
    }

    val Router: ImageVector by lazy {
        icon("Router") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 14f)
                horizontalLineTo(20f)
                verticalLineTo(20f)
                horizontalLineTo(4f)
                close()
                moveTo(16f, 14f)
                lineTo(16f, 9f)
                moveTo(13f, 7.5f)
                curveTo(14.7f, 5.8f, 17.3f, 5.8f, 19f, 7.5f)
                moveTo(11f, 5.2f)
                curveTo(13.8f, 2.4f, 18.2f, 2.4f, 21f, 5.2f)
                moveTo(7.5f, 17f)
                horizontalLineTo(8.5f)
                moveTo(11.5f, 17f)
                horizontalLineTo(12.5f)
            }
        }
    }

    val Language: ImageVector by lazy {
        icon("Language") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 2.5f)
                arcTo(9.5f, 9.5f, 0f, true, true, 11.99f, 2.5f)
                close()
                moveTo(2.8f, 12f)
                horizontalLineTo(21.2f)
                moveTo(12f, 2.5f)
                curveTo(15.2f, 5.8f, 15.2f, 18.2f, 12f, 21.5f)
                moveTo(12f, 2.5f)
                curveTo(8.8f, 5.8f, 8.8f, 18.2f, 12f, 21.5f)
            }
        }
    }

    val Public: ImageVector by lazy { Language }

    val DarkMode: ImageVector by lazy {
        icon("DarkMode") {
            path(fill = FillBrush) {
                moveTo(12.3f, 3.1f)
                curveTo(7.7f, 3.3f, 4f, 7.1f, 4f, 11.8f)
                curveTo(4f, 16.7f, 8f, 20.7f, 12.9f, 20.7f)
                curveTo(16.6f, 20.7f, 19.7f, 18.4f, 21f, 15.2f)
                curveTo(19.9f, 15.7f, 18.7f, 15.9f, 17.4f, 15.9f)
                curveTo(12.9f, 15.9f, 9.2f, 12.2f, 9.2f, 7.7f)
                curveTo(9.2f, 5.9f, 9.8f, 4.3f, 12.3f, 3.1f)
                close()
            }
        }
    }

    val Timer: ImageVector by lazy {
        icon("Timer") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(9f, 2.5f)
                horizontalLineTo(15f)
                moveTo(12f, 5.5f)
                arcTo(8f, 8f, 0f, true, true, 11.99f, 5.5f)
                close()
                moveTo(12f, 9f)
                verticalLineTo(13.5f)
                lineTo(15f, 15f)
            }
        }
    }

    val PowerSettingsNew: ImageVector by lazy {
        icon("PowerSettingsNew") {
            path(stroke = FillBrush, strokeLineWidth = 2.4f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 3f)
                verticalLineTo(12f)
                moveTo(17.6f, 6.4f)
                arcTo(8f, 8f, 0f, true, true, 6.4f, 6.4f)
            }
        }
    }

    val ContentCopy: ImageVector by lazy {
        icon("ContentCopy") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(9f, 7f)
                horizontalLineTo(19f)
                verticalLineTo(20f)
                horizontalLineTo(9f)
                close()
                moveTo(15f, 7f)
                verticalLineTo(4f)
                horizontalLineTo(5f)
                verticalLineTo(17f)
                horizontalLineTo(9f)
            }
        }
    }

    val Code: ImageVector by lazy {
        icon("Code") {
            path(stroke = FillBrush, strokeLineWidth = 2.1f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(8.5f, 7f)
                lineTo(3.5f, 12f)
                lineTo(8.5f, 17f)
                moveTo(15.5f, 7f)
                lineTo(20.5f, 12f)
                lineTo(15.5f, 17f)
            }
        }
    }

    val FileOpen: ImageVector by lazy {
        icon("FileOpen") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(6f, 3f)
                horizontalLineTo(14f)
                lineTo(19f, 8f)
                verticalLineTo(20f)
                horizontalLineTo(6f)
                close()
                moveTo(14f, 3f)
                verticalLineTo(8f)
                horizontalLineTo(19f)
                moveTo(12f, 16f)
                verticalLineTo(11f)
                moveTo(9.5f, 13.5f)
                lineTo(12f, 11f)
                lineTo(14.5f, 13.5f)
            }
        }
    }

    val DeleteSweep: ImageVector by lazy {
        icon("DeleteSweep") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 7f)
                horizontalLineTo(14f)
                moveTo(6f, 7f)
                verticalLineTo(19f)
                horizontalLineTo(12f)
                verticalLineTo(7f)
                moveTo(7.5f, 4.5f)
                horizontalLineTo(10.5f)
                moveTo(15.5f, 10f)
                horizontalLineTo(21f)
                moveTo(15.5f, 14f)
                horizontalLineTo(19.5f)
                moveTo(15.5f, 18f)
                horizontalLineTo(18f)
            }
        }
    }

    val DeleteOutline: ImageVector by lazy {
        icon("DeleteOutline") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(5f, 6.5f)
                horizontalLineTo(19f)
                moveTo(9f, 4f)
                horizontalLineTo(15f)
                moveTo(7f, 6.5f)
                verticalLineTo(19.5f)
                horizontalLineTo(17f)
                verticalLineTo(6.5f)
                moveTo(10f, 10f)
                verticalLineTo(16f)
                moveTo(14f, 10f)
                verticalLineTo(16f)
            }
        }
    }

    val Visibility: ImageVector by lazy {
        icon("Visibility") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(2.5f, 12f)
                curveTo(5f, 7.2f, 8.5f, 5.5f, 12f, 5.5f)
                curveTo(15.5f, 5.5f, 19f, 7.2f, 21.5f, 12f)
                curveTo(19f, 16.8f, 15.5f, 18.5f, 12f, 18.5f)
                curveTo(8.5f, 18.5f, 5f, 16.8f, 2.5f, 12f)
                close()
                moveTo(12f, 9.2f)
                arcTo(2.8f, 2.8f, 0f, true, true, 11.99f, 9.2f)
                close()
            }
        }
    }

    val VisibilityOff: ImageVector by lazy {
        icon("VisibilityOff") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(3f, 3f)
                lineTo(21f, 21f)
                moveTo(4.5f, 8.8f)
                curveTo(3.6f, 9.8f, 2.9f, 10.9f, 2.5f, 12f)
                curveTo(5f, 16.8f, 8.5f, 18.5f, 12f, 18.5f)
                curveTo(13.6f, 18.5f, 15.2f, 18.1f, 16.6f, 17.3f)
                moveTo(9.8f, 5.8f)
                curveTo(10.5f, 5.6f, 11.2f, 5.5f, 12f, 5.5f)
                curveTo(15.5f, 5.5f, 19f, 7.2f, 21.5f, 12f)
                curveTo(20.8f, 13.3f, 20f, 14.4f, 19f, 15.3f)
            }
        }
    }

    val NetworkCheck: ImageVector by lazy {
        icon("NetworkCheck") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(4f, 16f)
                arcTo(9f, 9f, 0f, false, true, 20f, 16f)
                moveTo(7.5f, 16f)
                arcTo(5.5f, 5.5f, 0f, false, true, 16.5f, 16f)
                moveTo(12f, 16f)
                lineTo(15.5f, 11.5f)
            }
        }
    }

    val OpenInNew: ImageVector by lazy {
        icon("OpenInNew", autoMirror = true) {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(14f, 4f)
                horizontalLineTo(20f)
                verticalLineTo(10f)
                moveTo(11f, 13f)
                lineTo(20f, 4f)
                moveTo(18f, 14f)
                verticalLineTo(19f)
                horizontalLineTo(5f)
                verticalLineTo(6f)
                horizontalLineTo(10f)
            }
        }
    }

    val Dns: ImageVector by lazy {
        icon("Dns") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 4f)
                horizontalLineTo(20f)
                verticalLineTo(10f)
                horizontalLineTo(4f)
                close()
                moveTo(4f, 14f)
                horizontalLineTo(20f)
                verticalLineTo(20f)
                horizontalLineTo(4f)
                close()
                moveTo(7.5f, 7f)
                horizontalLineTo(8.5f)
                moveTo(7.5f, 17f)
                horizontalLineTo(8.5f)
            }
        }
    }

    val Stop: ImageVector by lazy {
        icon("Stop") {
            path(fill = FillBrush) {
                moveTo(6f, 6f)
                horizontalLineTo(18f)
                verticalLineTo(18f)
                horizontalLineTo(6f)
                close()
            }
        }
    }

    val Radar: ImageVector by lazy {
        icon("Radar") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
                close()
                moveTo(12f, 7f)
                arcTo(5f, 5f, 0f, true, true, 11.99f, 7f)
                close()
                moveTo(12f, 12f)
                lineTo(18.5f, 6.5f)
            }
        }
    }

    val Android: ImageVector by lazy {
        icon("Android") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(6f, 16f)
                horizontalLineTo(18f)
                verticalLineTo(13f)
                curveTo(18f, 9.7f, 15.3f, 7f, 12f, 7f)
                curveTo(8.7f, 7f, 6f, 9.7f, 6f, 13f)
                close()
                moveTo(8.5f, 7.8f)
                lineTo(6.8f, 5f)
                moveTo(15.5f, 7.8f)
                lineTo(17.2f, 5f)
                moveTo(9.5f, 12f)
                horizontalLineTo(10f)
                moveTo(14f, 12f)
                horizontalLineTo(14.5f)
            }
        }
    }

    val ErrorOutline: ImageVector by lazy {
        icon("ErrorOutline") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 2.8f)
                arcTo(9.2f, 9.2f, 0f, true, true, 11.99f, 2.8f)
                close()
                moveTo(12f, 7.5f)
                verticalLineTo(13f)
                moveTo(12f, 16.5f)
                horizontalLineTo(12.01f)
            }
        }
    }

    val ArrowDownward: ImageVector by lazy {
        icon("ArrowDownward") {
            path(stroke = FillBrush, strokeLineWidth = 2.1f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 4f)
                verticalLineTo(19f)
                moveTo(6f, 13.5f)
                lineTo(12f, 19.5f)
                lineTo(18f, 13.5f)
            }
        }
    }

    val ArrowUpward: ImageVector by lazy {
        icon("ArrowUpward") {
            path(stroke = FillBrush, strokeLineWidth = 2.1f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 20f)
                verticalLineTo(5f)
                moveTo(6f, 10.5f)
                lineTo(12f, 4.5f)
                lineTo(18f, 10.5f)
            }
        }
    }

    val Link: ImageVector by lazy {
        icon("Link") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(10f, 13f)
                arcTo(5f, 5f, 0f, false, false, 17.5f, 13.5f)
                lineTo(19.5f, 11.5f)
                arcTo(4.5f, 4.5f, 0f, false, false, 13.1f, 5.1f)
                lineTo(11.5f, 6.7f)
                moveTo(14f, 11f)
                arcTo(5f, 5f, 0f, false, false, 6.5f, 10.5f)
                lineTo(4.5f, 12.5f)
                arcTo(4.5f, 4.5f, 0f, false, false, 10.9f, 18.9f)
                lineTo(12.5f, 17.3f)
            }
        }
    }

    val Tune: ImageVector by lazy {
        icon("Tune") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(4f, 7f)
                horizontalLineTo(10f)
                moveTo(14f, 7f)
                horizontalLineTo(20f)
                moveTo(12f, 5f)
                verticalLineTo(9f)
                moveTo(4f, 12f)
                horizontalLineTo(14f)
                moveTo(18f, 12f)
                horizontalLineTo(20f)
                moveTo(16f, 10f)
                verticalLineTo(14f)
                moveTo(4f, 17f)
                horizontalLineTo(7f)
                moveTo(11f, 17f)
                horizontalLineTo(20f)
                moveTo(9f, 15f)
                verticalLineTo(19f)
            }
        }
    }

    val Settings: ImageVector by lazy {
        icon("Settings") {
            path(fill = FillBrush, pathFillType = PathFillType.EvenOdd) {
                moveTo(19.4f, 13f)
                curveTo(19.44f, 12.67f, 19.46f, 12.34f, 19.46f, 12f)
                curveTo(19.46f, 11.66f, 19.44f, 11.33f, 19.4f, 11f)
                lineTo(21.45f, 9.4f)
                curveTo(21.64f, 9.25f, 21.69f, 8.98f, 21.57f, 8.76f)
                lineTo(19.63f, 5.4f)
                curveTo(19.51f, 5.18f, 19.25f, 5.1f, 19.02f, 5.18f)
                lineTo(16.6f, 6.15f)
                curveTo(16.1f, 5.77f, 15.55f, 5.44f, 14.96f, 5.2f)
                lineTo(14.59f, 2.63f)
                curveTo(14.55f, 2.39f, 14.34f, 2.2f, 14.09f, 2.2f)
                horizontalLineTo(9.91f)
                curveTo(9.66f, 2.2f, 9.45f, 2.39f, 9.41f, 2.63f)
                lineTo(9.04f, 5.2f)
                curveTo(8.45f, 5.44f, 7.9f, 5.77f, 7.4f, 6.15f)
                lineTo(4.98f, 5.18f)
                curveTo(4.75f, 5.1f, 4.49f, 5.18f, 4.37f, 5.4f)
                lineTo(2.43f, 8.76f)
                curveTo(2.31f, 8.98f, 2.36f, 9.25f, 2.55f, 9.4f)
                lineTo(4.6f, 11f)
                curveTo(4.56f, 11.33f, 4.54f, 11.66f, 4.54f, 12f)
                curveTo(4.54f, 12.34f, 4.56f, 12.67f, 4.6f, 13f)
                lineTo(2.55f, 14.6f)
                curveTo(2.36f, 14.75f, 2.31f, 15.02f, 2.43f, 15.24f)
                lineTo(4.37f, 18.6f)
                curveTo(4.49f, 18.82f, 4.75f, 18.9f, 4.98f, 18.82f)
                lineTo(7.4f, 17.85f)
                curveTo(7.9f, 18.23f, 8.45f, 18.56f, 9.04f, 18.8f)
                lineTo(9.41f, 21.37f)
                curveTo(9.45f, 21.61f, 9.66f, 21.8f, 9.91f, 21.8f)
                horizontalLineTo(14.09f)
                curveTo(14.34f, 21.8f, 14.55f, 21.61f, 14.59f, 21.37f)
                lineTo(14.96f, 18.8f)
                curveTo(15.55f, 18.56f, 16.1f, 18.23f, 16.6f, 17.85f)
                lineTo(19.02f, 18.82f)
                curveTo(19.25f, 18.9f, 19.51f, 18.82f, 19.63f, 18.6f)
                lineTo(21.57f, 15.24f)
                curveTo(21.69f, 15.02f, 21.64f, 14.75f, 21.45f, 14.6f)
                close()
                moveTo(12f, 8.5f)
                arcTo(3.5f, 3.5f, 0f, true, true, 11.99f, 8.5f)
                close()
            }
        }
    }

    val SettingsOutlined: ImageVector by lazy {
        icon("SettingsOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 1.85f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 8.6f)
                arcTo(3.4f, 3.4f, 0f, true, true, 11.99f, 8.6f)
                close()
                moveTo(19.2f, 12.9f)
                lineTo(21f, 14.3f)
                lineTo(19.2f, 17.4f)
                lineTo(17.1f, 16.6f)
                curveTo(16.5f, 17.1f, 15.8f, 17.5f, 15f, 17.8f)
                lineTo(14.6f, 20f)
                horizontalLineTo(9.4f)
                lineTo(9f, 17.8f)
                curveTo(8.2f, 17.5f, 7.5f, 17.1f, 6.9f, 16.6f)
                lineTo(4.8f, 17.4f)
                lineTo(3f, 14.3f)
                lineTo(4.8f, 12.9f)
                curveTo(4.7f, 12.3f, 4.7f, 11.7f, 4.8f, 11.1f)
                lineTo(3f, 9.7f)
                lineTo(4.8f, 6.6f)
                lineTo(6.9f, 7.4f)
                curveTo(7.5f, 6.9f, 8.2f, 6.5f, 9f, 6.2f)
                lineTo(9.4f, 4f)
                horizontalLineTo(14.6f)
                lineTo(15f, 6.2f)
                curveTo(15.8f, 6.5f, 16.5f, 6.9f, 17.1f, 7.4f)
                lineTo(19.2f, 6.6f)
                lineTo(21f, 9.7f)
                lineTo(19.2f, 11.1f)
                curveTo(19.3f, 11.7f, 19.3f, 12.3f, 19.2f, 12.9f)
                close()
            }
        }
    }

    val LightMode: ImageVector by lazy {
        icon("LightMode") {
            path(stroke = FillBrush, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 7.5f)
                arcTo(4.5f, 4.5f, 0f, true, true, 11.99f, 7.5f)
                close()
                moveTo(12f, 2.2f)
                verticalLineTo(4.4f)
                moveTo(12f, 19.6f)
                verticalLineTo(21.8f)
                moveTo(2.2f, 12f)
                horizontalLineTo(4.4f)
                moveTo(19.6f, 12f)
                horizontalLineTo(21.8f)
                moveTo(5.1f, 5.1f)
                lineTo(6.6f, 6.6f)
                moveTo(17.4f, 17.4f)
                lineTo(18.9f, 18.9f)
                moveTo(18.9f, 5.1f)
                lineTo(17.4f, 6.6f)
                moveTo(6.6f, 17.4f)
                lineTo(5.1f, 18.9f)
            }
        }
    }

    val Palette: ImageVector by lazy {
        icon("Palette") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 3f)
                curveTo(7f, 3f, 3f, 7f, 3f, 12f)
                curveTo(3f, 17f, 7f, 21f, 12f, 21f)
                curveTo(13.4f, 21f, 14.5f, 19.9f, 14.5f, 18.5f)
                curveTo(14.5f, 17.9f, 14.3f, 17.3f, 13.9f, 16.9f)
                curveTo(13.5f, 16.5f, 13.3f, 16f, 13.3f, 15.4f)
                curveTo(13.3f, 14.3f, 14.2f, 13.4f, 15.3f, 13.4f)
                horizontalLineTo(17.5f)
                curveTo(19.4f, 13.4f, 21f, 11.8f, 21f, 9.9f)
                curveTo(21f, 6.1f, 17f, 3f, 12f, 3f)
                close()
            }
            path(fill = FillBrush) {
                moveTo(7.5f, 11.5f)
                arcTo(1.2f, 1.2f, 0f, true, true, 7.49f, 11.5f)
                close()
                moveTo(9.5f, 7.8f)
                arcTo(1.2f, 1.2f, 0f, true, true, 9.49f, 7.8f)
                close()
                moveTo(14.2f, 7.8f)
                arcTo(1.2f, 1.2f, 0f, true, true, 14.19f, 7.8f)
                close()
                moveTo(17f, 10.2f)
                arcTo(1.2f, 1.2f, 0f, true, true, 16.99f, 10.2f)
                close()
            }
        }
    }

    val Bolt: ImageVector by lazy {
        icon("Bolt") {
            path(fill = FillBrush) {
                moveTo(13.2f, 2.5f)
                lineTo(5.2f, 13.2f)
                horizontalLineTo(11.3f)
                lineTo(10.4f, 21.5f)
                lineTo(18.8f, 10.8f)
                horizontalLineTo(12.7f)
                close()
            }
        }
    }

    val CloudUpload: ImageVector by lazy {
        icon("CloudUpload") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(7f, 18f)
                horizontalLineTo(17.5f)
                curveTo(19.7f, 18f, 21.5f, 16.2f, 21.5f, 14f)
                curveTo(21.5f, 12f, 20f, 10.3f, 18f, 10f)
                curveTo(17.3f, 6.9f, 14.5f, 4.8f, 11.3f, 5f)
                curveTo(8.3f, 5.2f, 5.8f, 7.4f, 5.3f, 10.4f)
                curveTo(3.4f, 10.9f, 2.2f, 12.6f, 2.5f, 14.6f)
                curveTo(2.8f, 16.6f, 4.7f, 18f, 7f, 18f)
                close()
                moveTo(12f, 16f)
                verticalLineTo(10.2f)
                moveTo(9.4f, 12.6f)
                lineTo(12f, 10f)
                lineTo(14.6f, 12.6f)
            }
        }
    }

    val BrightnessAuto: ImageVector by lazy {
        icon("BrightnessAuto") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
                close()
                moveTo(9.2f, 15.5f)
                lineTo(12f, 8.2f)
                lineTo(14.8f, 15.5f)
                moveTo(10.2f, 13.4f)
                horizontalLineTo(13.8f)
            }
        }
    }

    val AutoAwesome: ImageVector by lazy {
        icon("AutoAwesome") {
            path(fill = FillBrush) {
                // Primary 4-point star
                moveTo(10f, 3f)
                lineTo(11.9f, 8.1f)
                lineTo(17f, 10f)
                lineTo(11.9f, 11.9f)
                lineTo(10f, 17f)
                lineTo(8.1f, 11.9f)
                lineTo(3f, 10f)
                lineTo(8.1f, 8.1f)
                close()
                // Secondary accent star (bottom-right)
                moveTo(18f, 13.5f)
                lineTo(19.1f, 16.4f)
                lineTo(22f, 17.5f)
                lineTo(19.1f, 18.6f)
                lineTo(18f, 21.5f)
                lineTo(16.9f, 18.6f)
                lineTo(14f, 17.5f)
                lineTo(16.9f, 16.4f)
                close()
                // Tiny sparkle (top-right)
                moveTo(18.5f, 3.5f)
                lineTo(19.2f, 5.3f)
                lineTo(21f, 6f)
                lineTo(19.2f, 6.7f)
                lineTo(18.5f, 8.5f)
                lineTo(17.8f, 6.7f)
                lineTo(16f, 6f)
                lineTo(17.8f, 5.3f)
                close()
            }
        }
    }

    val Ghost: ImageVector by lazy {
        icon("Ghost") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                // Classic friendly ghost body silhouette with scalloped bottom
                moveTo(5f, 19.5f)
                verticalLineTo(10.5f)
                curveTo(5f, 6.35f, 8.13f, 3f, 12f, 3f)
                curveTo(15.87f, 3f, 19f, 6.35f, 19f, 10.5f)
                verticalLineTo(19.5f)
                lineTo(16.7f, 17.5f)
                lineTo(14.3f, 19.5f)
                lineTo(12f, 17.5f)
                lineTo(9.7f, 19.5f)
                lineTo(7.3f, 17.5f)
                close()
            }
            path(fill = FillBrush) {
                // Left eye
                moveTo(9.5f, 9.8f)
                arcTo(1.25f, 1.25f, 0f, true, true, 9.49f, 9.8f)
                close()
                // Right eye
                moveTo(14.5f, 9.8f)
                arcTo(1.25f, 1.25f, 0f, true, true, 14.49f, 9.8f)
                close()
            }
        }
    }

    val PowerOff: ImageVector by lazy {
        icon("PowerOff") {
            path(stroke = FillBrush, strokeLineWidth = 2.1f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 3f)
                verticalLineTo(10.5f)
                moveTo(17.6f, 6.4f)
                arcTo(8f, 8f, 0f, true, true, 6.4f, 6.4f)
                moveTo(4f, 4f)
                lineTo(20f, 20f)
            }
        }
    }

    val DoubleHop: ImageVector by lazy {
        icon("DoubleHop") {
            path(stroke = FillBrush, strokeLineWidth = 1.95f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                // Top diamond layer (Hop 2)
                moveTo(12f, 2.8f)
                lineTo(20.5f, 7.6f)
                lineTo(12f, 12.4f)
                lineTo(3.5f, 7.6f)
                close()
                // Middle layer (Hop 1)
                moveTo(3.5f, 12.2f)
                lineTo(12f, 17f)
                lineTo(20.5f, 12.2f)
                // Base tunnel layer
                moveTo(3.5f, 16.4f)
                lineTo(12f, 21.2f)
                lineTo(20.5f, 16.4f)
            }
        }
    }

    val Help: ImageVector by lazy {
        icon("Help") {
            path(fill = FillBrush, pathFillType = PathFillType.EvenOdd) {
                moveTo(12f, 2.2f)
                arcTo(9.8f, 9.8f, 0f, true, true, 11.99f, 2.2f)
                close()
            }
            path(stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(9.4f, 9.2f)
                curveTo(9.7f, 7.7f, 10.9f, 6.8f, 12.3f, 7f)
                curveTo(13.8f, 7.2f, 14.8f, 8.4f, 14.6f, 9.8f)
                curveTo(14.4f, 11.1f, 12.9f, 11.6f, 12.2f, 12.5f)
                verticalLineTo(13.6f)
                moveTo(12.2f, 16.8f)
                horizontalLineTo(12.22f)
            }
        }
    }

    val HelpOutlined: ImageVector by lazy {
        icon("HelpOutlined") {
            path(stroke = FillBrush, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 2.6f)
                arcTo(9.4f, 9.4f, 0f, true, true, 11.99f, 2.6f)
                close()
                moveTo(9.5f, 9.2f)
                curveTo(9.8f, 7.8f, 11f, 7f, 12.3f, 7.2f)
                curveTo(13.7f, 7.4f, 14.6f, 8.5f, 14.4f, 9.8f)
                curveTo(14.2f, 11f, 12.8f, 11.6f, 12.1f, 12.4f)
                verticalLineTo(13.5f)
                moveTo(12.1f, 16.7f)
                horizontalLineTo(12.12f)
            }
        }
    }
}
