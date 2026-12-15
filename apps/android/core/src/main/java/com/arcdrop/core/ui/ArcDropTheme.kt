package com.arcdrop.core.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object ArcColors {
    val Bg = Color(0xFF090B12)
    val Surface = Color(0xFF111522)
    val SurfaceElevated = Color(0xFF181E30)
    val Border = Color(0xFF26304A)
    val TextPrimary = Color(0xFFF5F7FF)
    val TextMuted = Color(0xFF94A3B8)
    val Cyan = Color(0xFF22D3EE)
    val Indigo = Color(0xFF6366F1)
    val Violet = Color(0xFF8B5CF6)
    val Success = Color(0xFF10B981)
    val Danger = Color(0xFFF43F5E)

    val ArcGradient = Brush.linearGradient(
        colors = listOf(Cyan, Indigo, Violet)
    )
}

private val ArcColorScheme = darkColorScheme(
    primary = ArcColors.Cyan,
    onPrimary = ArcColors.Bg,
    secondary = ArcColors.Indigo,
    onSecondary = Color.White,
    tertiary = ArcColors.Violet,
    background = ArcColors.Bg,
    onBackground = ArcColors.TextPrimary,
    surface = ArcColors.Surface,
    onSurface = ArcColors.TextPrimary,
    surfaceVariant = ArcColors.SurfaceElevated,
    onSurfaceVariant = ArcColors.TextMuted,
    outline = ArcColors.Border,
    error = ArcColors.Danger
)

@Composable
fun ArcDropTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ArcColorScheme,
        content = content
    )
}

@Composable
fun ArcDropLogoMark(modifier: Modifier = Modifier, size: Dp = 44.dp) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val brush = Brush.linearGradient(
            colors = listOf(ArcColors.Cyan, ArcColors.Indigo, ArcColors.Violet),
            start = Offset(w * 0.12f, h * 0.5f),
            end = Offset(w * 0.88f, h * 0.5f)
        )
        drawArc(
            brush = brush,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.18f, h * 0.18f),
            size = Size(w * 0.64f, h * 0.64f),
            style = Stroke(width = w * 0.095f, cap = StrokeCap.Round)
        )
        drawCircle(color = ArcColors.Cyan, radius = w * 0.085f, center = Offset(w * 0.18f, h * 0.50f))
        drawCircle(color = ArcColors.Violet, radius = w * 0.085f, center = Offset(w * 0.82f, h * 0.50f))
        val drop = Path().apply {
            moveTo(w * 0.50f, h * 0.49f)
            cubicTo(w * 0.62f, h * 0.49f, w * 0.68f, h * 0.58f, w * 0.68f, h * 0.67f)
            cubicTo(w * 0.68f, h * 0.77f, w * 0.57f, h * 0.86f, w * 0.50f, h * 0.91f)
            cubicTo(w * 0.43f, h * 0.86f, w * 0.32f, h * 0.77f, w * 0.32f, h * 0.67f)
            cubicTo(w * 0.32f, h * 0.58f, w * 0.38f, h * 0.49f, w * 0.50f, h * 0.49f)
            close()
        }
        drawPath(path = drop, brush = brush)
    }
}

fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
    if (content.isBlank()) return null
    return runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        val dark = 0xFF090B12.toInt()
        val light = 0xFFFFFFFF.toInt()
        for (y in 0 until sizePx) {
            val offset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[offset + x] = if (matrix.get(x, y)) dark else light
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }.getOrNull()
}

@Composable
fun QrCodeCard(content: String, size: Dp = 220.dp) {
    val bmp = remember(content) { generateQrBitmap(content, 512) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(22.dp))
            .background(Color.White)
            .border(2.dp, ArcColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(22.dp)),
        contentAlignment = Alignment.Center
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "ArcDrop Pairing QR Code",
                modifier = Modifier.size(size - 20.dp)
            )
        }
    }
}
