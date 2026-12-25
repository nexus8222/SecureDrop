package com.securedrop.lan.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Ultra-lightweight custom 24dp rounded vector icon library (~8 KB after R8).
 * Replaces material-icons-extended (~30,000 classes) so 1.5 GB RAM Android 9 TVs stay blazing fast.
 */
object SdIcons {
    private fun vec(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.strokePath(d: String, strokeWidth: Float = 2f) {
        // Not used directly; we use explicit builder DSL below for zero runtime parser cost.
    }

    val ShieldBolt: ImageVector by lazy {
        vec("ShieldBolt") {
            path(fill = SolidColor(Color.White), pathFillType = PathFillType.EvenOdd) {
                moveTo(12f, 2f); lineTo(20f, 5.5f); lineTo(20f, 11.5f)
                curveTo(20f, 16.5f, 16.5f, 20.5f, 12f, 22f)
                curveTo(7.5f, 20.5f, 4f, 16.5f, 4f, 11.5f)
                lineTo(4f, 5.5f); close()
                moveTo(12.6f, 6.5f); lineTo(8.5f, 12.8f); lineTo(11.6f, 12.8f)
                lineTo(10.9f, 17.5f); lineTo(15.6f, 11.1f); lineTo(12.3f, 11.1f); close()
            }
        }
    }

    val Radar: ImageVector by lazy {
        vec("Radar") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 3f); arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                moveTo(12f, 7f); arcTo(5f, 5f, 0f, true, true, 7f, 12f)
                moveTo(12f, 12f); lineTo(18f, 6f)
            }
            path(fill = SolidColor(Color.White)) {
                moveTo(12f, 10.5f); arcTo(1.5f, 1.5f, 0f, true, true, 11.99f, 10.5f); close()
            }
        }
    }

    val Send: ImageVector by lazy {
        vec("Send") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 19f); lineTo(12f, 5f)
                moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f)
            }
        }
    }

    val Receive: ImageVector by lazy {
        vec("Receive") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 5f); lineTo(12f, 19f)
                moveTo(6f, 13f); lineTo(12f, 19f); lineTo(18f, 13f)
            }
        }
    }

    val Tv: ImageVector by lazy {
        vec("Tv") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 6f); lineTo(20f, 6f); lineTo(20f, 16f); lineTo(4f, 16f); close()
                moveTo(8f, 20f); lineTo(16f, 20f)
                moveTo(12f, 16f); lineTo(12f, 20f)
            }
        }
    }

    val Folder: ImageVector by lazy {
        vec("Folder") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(3f, 7f); lineTo(3f, 18f); lineTo(21f, 18f); lineTo(21f, 9f)
                lineTo(12f, 9f); lineTo(10f, 6f); lineTo(3f, 6f); close()
            }
        }
    }

    val Chat: ImageVector by lazy {
        vec("Chat") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 16f); lineTo(9f, 16f); lineTo(4f, 20f); close()
            }
        }
    }

    val Lab: ImageVector by lazy {
        vec("Lab") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(9f, 3f); lineTo(15f, 3f)
                moveTo(10f, 3f); lineTo(10f, 9f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(14f, 9f); lineTo(14f, 3f)
            }
        }
    }

    val Settings: ImageVector by lazy {
        vec("Settings") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 9f); arcTo(3f, 3f, 0f, true, true, 11.99f, 9f); close()
                moveTo(12f, 3f); lineTo(12f, 5f); moveTo(12f, 19f); lineTo(12f, 21f)
                moveTo(3f, 12f); lineTo(5f, 12f); moveTo(19f, 12f); lineTo(21f, 12f)
                moveTo(5.6f, 5.6f); lineTo(7.1f, 7.1f); moveTo(16.9f, 16.9f); lineTo(18.4f, 18.4f)
                moveTo(18.4f, 5.6f); lineTo(16.9f, 7.1f); moveTo(7.1f, 16.9f); lineTo(5.6f, 18.4f)
            }
        }
    }

    val Lock: ImageVector by lazy {
        vec("Lock") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(6f, 11f); lineTo(18f, 11f); lineTo(18f, 20f); lineTo(6f, 20f); close()
                moveTo(8f, 11f); lineTo(8f, 8f); arcTo(4f, 4f, 0f, false, true, 16f, 8f); lineTo(16f, 11f)
            }
        }
    }

    val QrCode: ImageVector by lazy {
        vec("QrCode") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 4f); lineTo(10f, 4f); lineTo(10f, 10f); lineTo(4f, 10f); close()
                moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f); lineTo(14f, 10f); close()
                moveTo(4f, 14f); lineTo(10f, 14f); lineTo(10f, 20f); lineTo(4f, 20f); close()
                moveTo(14f, 14f); lineTo(17f, 14f); moveTo(20f, 14f); lineTo(20f, 20f); lineTo(14f, 20f)
            }
        }
    }

    val Bolt: ImageVector by lazy {
        vec("Bolt") {
            path(fill = SolidColor(Color.White)) {
                moveTo(13f, 2f); lineTo(5f, 13.5f); lineTo(11.2f, 13.5f)
                lineTo(10.2f, 22f); lineTo(19f, 10.5f); lineTo(12.8f, 10.5f); close()
            }
        }
    }

    val Play: ImageVector by lazy {
        vec("Play") {
            path(fill = SolidColor(Color.White)) {
                moveTo(7f, 5f); lineTo(19f, 12f); lineTo(7f, 19f); close()
            }
        }
    }

    val Refresh: ImageVector by lazy {
        vec("Refresh") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(20f, 12f); arcTo(8f, 8f, 0f, true, true, 17.6f, 6.3f)
                moveTo(20f, 4f); lineTo(20f, 9f); lineTo(15f, 9f)
            }
        }
    }

    val Bell: ImageVector by lazy {
        vec("Bell") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(6f, 16f); lineTo(18f, 16f); lineTo(17f, 10f)
                arcTo(5f, 5f, 0f, false, false, 7f, 10f); close()
                moveTo(10f, 19f); arcTo(2f, 2f, 0f, false, false, 14f, 19f)
            }
        }
    }

    val Sparkles: ImageVector by lazy {
        vec("Sparkles") {
            path(fill = SolidColor(Color.White)) {
                moveTo(12f, 2f); lineTo(14.2f, 9.8f); lineTo(22f, 12f)
                lineTo(14.2f, 14.2f); lineTo(12f, 22f); lineTo(9.8f, 14.2f)
                lineTo(2f, 12f); lineTo(9.8f, 9.8f); close()
            }
        }
    }

    val Copy: ImageVector by lazy {
        vec("Copy") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round) {
                moveTo(9f, 9f); lineTo(19f, 9f); lineTo(19f, 19f); lineTo(9f, 19f); close()
                moveTo(5f, 15f); lineTo(5f, 5f); lineTo(15f, 5f)
            }
        }
    }

    val Trash: ImageVector by lazy {
        vec("Trash") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 7f); lineTo(20f, 7f)
                moveTo(9f, 4f); lineTo(15f, 4f)
                moveTo(6f, 7f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 7f)
            }
        }
    }

    val Server: ImageVector by lazy {
        vec("Server") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 10f); lineTo(4f, 10f); close()
                moveTo(4f, 14f); lineTo(20f, 14f); lineTo(20f, 19f); lineTo(4f, 19f); close()
                moveTo(7.5f, 7.5f); lineTo(7.6f, 7.5f)
                moveTo(7.5f, 16.5f); lineTo(7.6f, 16.5f)
            }
        }
    }

    val User: ImageVector by lazy {
        vec("User") {
            path(stroke = SolidColor(Color.White), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 5f); arcTo(3.5f, 3.5f, 0f, true, true, 11.99f, 5f); close()
                moveTo(5f, 20f); curveTo(5f, 15.8f, 8.2f, 14f, 12f, 14f)
                curveTo(15.8f, 14f, 19f, 15.8f, 19f, 20f)
            }
        }
    }
}
