package com.arcdrop.core.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight inline vector icons so we never bundle the 15 MB material-icons-extended JAR.
 */
object ArcIcons {
    private fun strokeIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply(block).build()

    private fun ImageVector.Builder.stroke(d: ImageVector.Builder.() -> Unit) = d()

    private fun linePath(builder: ImageVector.Builder, build: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) {
        builder.path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = build
        )
    }

    private fun fillPath(builder: ImageVector.Builder, build: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) {
        builder.path(fill = SolidColor(Color.White), pathBuilder = build)
    }

    val Send: ImageVector by lazy {
        strokeIcon("Send") {
            linePath(this) {
                moveTo(22f, 2f); lineTo(11f, 13f)
                moveTo(22f, 2f); lineTo(15f, 22f); lineTo(11f, 13f); lineTo(2f, 9f); close()
            }
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("Refresh") {
            linePath(this) {
                moveTo(21f, 12f); arcToRelative(9f, 9f, 0f, true, true, -2.6f, -6.4f)
                moveTo(21f, 3f); lineTo(21f, 9f); lineTo(15f, 9f)
            }
        }
    }

    val QrCode: ImageVector by lazy {
        strokeIcon("QrCode") {
            linePath(this) {
                moveTo(3f, 3f); lineTo(10f, 3f); lineTo(10f, 10f); lineTo(3f, 10f); close()
                moveTo(14f, 3f); lineTo(21f, 3f); lineTo(21f, 10f); lineTo(14f, 10f); close()
                moveTo(3f, 14f); lineTo(10f, 14f); lineTo(10f, 21f); lineTo(3f, 21f); close()
                moveTo(14f, 14f); lineTo(17f, 14f); lineTo(17f, 17f); lineTo(14f, 17f); close()
                moveTo(20f, 14f); lineTo(20f, 20f); lineTo(14f, 20f)
            }
        }
    }

    val QrScanner: ImageVector by lazy {
        strokeIcon("QrScanner") {
            linePath(this) {
                moveTo(3f, 8f); lineTo(3f, 5f); lineTo(5f, 3f); lineTo(8f, 3f)
                moveTo(16f, 3f); lineTo(19f, 3f); lineTo(21f, 5f); lineTo(21f, 8f)
                moveTo(21f, 16f); lineTo(21f, 19f); lineTo(19f, 21f); lineTo(16f, 21f)
                moveTo(8f, 21f); lineTo(5f, 21f); lineTo(3f, 19f); lineTo(3f, 16f)
                moveTo(7f, 12f); lineTo(17f, 12f)
            }
        }
    }

    val History: ImageVector by lazy {
        strokeIcon("History") {
            linePath(this) {
                moveTo(3f, 12f); arcToRelative(9f, 9f, 0f, true, false, 3f, -6.7f); lineTo(3f, 8f)
                moveTo(3f, 3f); lineTo(3f, 8f); lineTo(8f, 8f)
                moveTo(12f, 7f); lineTo(12f, 12f); lineTo(15f, 14f)
            }
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            linePath(this) {
                moveTo(12f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, -8f)
                moveTo(12f, 2f); lineTo(12f, 4f)
                moveTo(12f, 20f); lineTo(12f, 22f)
                moveTo(2f, 12f); lineTo(4f, 12f)
                moveTo(20f, 12f); lineTo(22f, 12f)
                moveTo(4.9f, 4.9f); lineTo(6.3f, 6.3f)
                moveTo(17.7f, 17.7f); lineTo(19.1f, 19.1f)
                moveTo(19.1f, 4.9f); lineTo(17.7f, 6.3f)
                moveTo(6.3f, 17.7f); lineTo(4.9f, 19.1f)
            }
        }
    }

    val Upload: ImageVector by lazy {
        strokeIcon("Upload") {
            linePath(this) {
                moveTo(12f, 16f); lineTo(12f, 4f)
                moveTo(7f, 9f); lineTo(12f, 4f); lineTo(17f, 9f)
                moveTo(4f, 17f); lineTo(4f, 20f); lineTo(20f, 20f); lineTo(20f, 17f)
            }
        }
    }

    val Download: ImageVector by lazy {
        strokeIcon("Download") {
            linePath(this) {
                moveTo(12f, 4f); lineTo(12f, 16f)
                moveTo(7f, 11f); lineTo(12f, 16f); lineTo(17f, 11f)
                moveTo(4f, 17f); lineTo(4f, 20f); lineTo(20f, 20f); lineTo(20f, 17f)
            }
        }
    }

    val Spark: ImageVector by lazy {
        strokeIcon("Spark") {
            linePath(this) {
                moveTo(12f, 3f); lineTo(14.5f, 9.5f); lineTo(21f, 12f); lineTo(14.5f, 14.5f)
                lineTo(12f, 21f); lineTo(9.5f, 14.5f); lineTo(3f, 12f); lineTo(9.5f, 9.5f); close()
            }
        }
    }

    val CheckCircle: ImageVector by lazy {
        strokeIcon("CheckCircle") {
            linePath(this) {
                moveTo(12f, 2f); arcToRelative(10f, 10f, 0f, true, false, 0f, 20f); arcToRelative(10f, 10f, 0f, true, false, 0f, -20f)
                moveTo(8f, 12.5f); lineTo(11f, 15.5f); lineTo(16.5f, 9.5f)
            }
        }
    }

    val Tv: ImageVector by lazy {
        strokeIcon("Tv") {
            linePath(this) {
                moveTo(2f, 5f); lineTo(22f, 5f); lineTo(22f, 17f); lineTo(2f, 17f); close()
                moveTo(8f, 21f); lineTo(16f, 21f)
                moveTo(12f, 17f); lineTo(12f, 21f)
            }
        }
    }

    val Desktop: ImageVector by lazy {
        strokeIcon("Desktop") {
            linePath(this) {
                moveTo(3f, 4f); lineTo(21f, 4f); lineTo(21f, 16f); lineTo(3f, 16f); close()
                moveTo(2f, 20f); lineTo(22f, 20f)
            }
        }
    }

    val Phone: ImageVector by lazy {
        strokeIcon("Phone") {
            linePath(this) {
                moveTo(6f, 2f); lineTo(18f, 2f); lineTo(18f, 22f); lineTo(6f, 22f); close()
                moveTo(11f, 18f); lineTo(13f, 18f)
            }
        }
    }

    val Devices: ImageVector by lazy {
        strokeIcon("Devices") {
            linePath(this) {
                moveTo(2f, 5f); lineTo(16f, 5f); lineTo(16f, 15f); lineTo(2f, 15f); close()
                moveTo(1f, 18f); lineTo(13f, 18f)
                moveTo(16f, 9f); lineTo(22f, 9f); lineTo(22f, 20f); lineTo(16f, 20f); close()
            }
        }
    }

    val Folder: ImageVector by lazy {
        strokeIcon("Folder") {
            linePath(this) {
                moveTo(3f, 6f); lineTo(9f, 6f); lineTo(11f, 8f); lineTo(21f, 8f)
                lineTo(21f, 19f); lineTo(3f, 19f); close()
            }
        }
    }

    val OpenInNew: ImageVector by lazy {
        strokeIcon("OpenInNew") {
            linePath(this) {
                moveTo(14f, 3f); lineTo(21f, 3f); lineTo(21f, 10f)
                moveTo(10f, 14f); lineTo(21f, 3f)
                moveTo(19f, 13f); lineTo(19f, 20f); lineTo(4f, 20f); lineTo(4f, 5f); lineTo(11f, 5f)
            }
        }
    }

    val Copy: ImageVector by lazy {
        strokeIcon("Copy") {
            linePath(this) {
                moveTo(9f, 9f); lineTo(20f, 9f); lineTo(20f, 20f); lineTo(9f, 20f); close()
                moveTo(5f, 15f); lineTo(4f, 15f); lineTo(4f, 4f); lineTo(15f, 4f); lineTo(15f, 5f)
            }
        }
    }

    val Delete: ImageVector by lazy {
        strokeIcon("Delete") {
            linePath(this) {
                moveTo(3f, 6f); lineTo(21f, 6f)
                moveTo(8f, 6f); lineTo(8f, 4f); lineTo(16f, 4f); lineTo(16f, 6f)
                moveTo(6f, 6f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 6f)
            }
        }
    }

    val Play: ImageVector by lazy {
        strokeIcon("Play") {
            fillPath(this) {
                moveTo(7f, 5f); lineTo(19f, 12f); lineTo(7f, 19f); close()
            }
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            linePath(this) {
                moveTo(6f, 6f); lineTo(18f, 18f)
                moveTo(18f, 6f); lineTo(6f, 18f)
            }
        }
    }

    val Sun: ImageVector by lazy {
        strokeIcon("Sun") {
            linePath(this) {
                moveTo(12f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, 8f); arcToRelative(4f, 4f, 0f, true, false, 0f, -8f)
                moveTo(12f, 2f); lineTo(12f, 4f)
                moveTo(12f, 20f); lineTo(12f, 22f)
                moveTo(2f, 12f); lineTo(4f, 12f)
                moveTo(20f, 12f); lineTo(22f, 12f)
            }
        }
    }
}
