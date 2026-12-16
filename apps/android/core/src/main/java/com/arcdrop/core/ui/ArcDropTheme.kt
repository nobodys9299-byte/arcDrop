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
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.arcdrop.core.model.AppThemeMode
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

data class ArcPalette(
    val bg: Color,
    val bgTop: Color,
    val bgBottom: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val border: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val cyan: Color,
    val indigo: Color,
    val violet: Color,
    val success: Color,
    val danger: Color,
    val isLight: Boolean
)

private val DarkPalette = ArcPalette(
    bg = Color(0xFF090B12),
    bgTop = Color(0xFF0E1424),
    bgBottom = Color(0xFF0B0A16),
    surface = Color(0xFF111522),
    surfaceElevated = Color(0xFF181E30),
    border = Color(0xFF26304A),
    textPrimary = Color(0xFFF5F7FF),
    textMuted = Color(0xFF94A3B8),
    cyan = Color(0xFF22D3EE),
    indigo = Color(0xFF6366F1),
    violet = Color(0xFF8B5CF6),
    success = Color(0xFF10B981),
    danger = Color(0xFFF43F5E),
    isLight = false
)

private val LightPalette = ArcPalette(
    bg = Color(0xFFF4F6FB),
    bgTop = Color(0xFFE9F2FF),
    bgBottom = Color(0xFFF3EEFF),
    surface = Color(0xFFFFFFFF),
    surfaceElevated = Color(0xFFF8FAFF),
    border = Color(0xFFD5DDF0),
    textPrimary = Color(0xFF0F172A),
    textMuted = Color(0xFF475569),
    cyan = Color(0xFF0284C7),
    indigo = Color(0xFF4F46E5),
    violet = Color(0xFF7C3AED),
    success = Color(0xFF059669),
    danger = Color(0xFFE11D48),
    isLight = true
)

private val AmoledPalette = ArcPalette(
    bg = Color(0xFF000000),
    bgTop = Color(0xFF05070E),
    bgBottom = Color(0xFF000000),
    surface = Color(0xFF0A0D14),
    surfaceElevated = Color(0xFF121722),
    border = Color(0xFF222B3F),
    textPrimary = Color(0xFFFFFFFF),
    textMuted = Color(0xFF94A3B8),
    cyan = Color(0xFF22D3EE),
    indigo = Color(0xFF6366F1),
    violet = Color(0xFFA78BFA),
    success = Color(0xFF10B981),
    danger = Color(0xFFF43F5E),
    isLight = false
)

object ArcColors {
    private var palette by mutableStateOf(DarkPalette)

    val Bg: Color get() = palette.bg
    val BgTop: Color get() = palette.bgTop
    val BgBottom: Color get() = palette.bgBottom
    val Surface: Color get() = palette.surface
    val SurfaceElevated: Color get() = palette.surfaceElevated
    val Border: Color get() = palette.border
    val TextPrimary: Color get() = palette.textPrimary
    val TextMuted: Color get() = palette.textMuted
    val Cyan: Color get() = palette.cyan
    val Indigo: Color get() = palette.indigo
    val Violet: Color get() = palette.violet
    val Success: Color get() = palette.success
    val Danger: Color get() = palette.danger
    val IsLight: Boolean get() = palette.isLight

    val ArcGradient: Brush
        get() = Brush.linearGradient(colors = listOf(Cyan, Indigo, Violet))

    fun apply(mode: AppThemeMode) {
        val next = when (mode) {
            AppThemeMode.DARK -> DarkPalette
            AppThemeMode.LIGHT -> LightPalette
            AppThemeMode.AMOLED -> AmoledPalette
        }
        if (palette != next) {
            palette = next
        }
    }
}

@Composable
fun ArcDropTheme(
    mode: AppThemeMode = AppThemeMode.DARK,
    content: @Composable () -> Unit
) {
    ArcColors.apply(mode)
    val scheme = if (mode == AppThemeMode.LIGHT) {
        lightColorScheme(
            primary = ArcColors.Cyan,
            onPrimary = Color.White,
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
    } else {
        darkColorScheme(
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
    }
    MaterialTheme(
        colorScheme = scheme,
        content = content
    )
}

@Composable
fun ArcDropLogoMark(modifier: Modifier = Modifier, size: Dp = 44.dp) {
    val context = LocalContext.current
    val appIconBitmap = remember(context) {
        runCatching {
            val drawable = context.packageManager.getApplicationIcon(context.packageName)
            val px = 192
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, px, px)
            drawable.draw(canvas)
            bmp.asImageBitmap()
        }.getOrNull()
    }
    if (appIconBitmap != null) {
        Image(
            bitmap = appIconBitmap,
            contentDescription = "ArcDrop",
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(size * 0.24f))
        )
    } else {
        val c1 = ArcColors.Cyan
        val c2 = ArcColors.Indigo
        val c3 = ArcColors.Violet
        Canvas(modifier = modifier.size(size)) {
            val w = this.size.width
            val h = this.size.height
            val brush = Brush.linearGradient(
                colors = listOf(c1, c2, c3),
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
        }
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
            .border(2.dp, ArcColors.Cyan.copy(alpha = 0.55f), RoundedCornerShape(22.dp)),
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
