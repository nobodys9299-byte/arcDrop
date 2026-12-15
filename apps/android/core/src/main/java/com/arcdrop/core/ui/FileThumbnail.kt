package com.arcdrop.core.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private fun fileBadgeInfo(name: String, mime: String): Pair<String, Color> {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/") || ext in listOf("jpg", "jpeg", "png", "webp", "gif", "heic") -> "IMG" to Color(0xFF06B6D4)
        mime.startsWith("video/") || ext in listOf("mp4", "mkv", "mov", "avi", "webm") -> "VID" to Color(0xFF8B5CF6)
        mime.startsWith("audio/") || ext in listOf("mp3", "wav", "m4a", "flac", "ogg") -> "AUD" to Color(0xFFEC4899)
        ext == "pdf" || mime == "application/pdf" -> "PDF" to Color(0xFFF43F5E)
        ext in listOf("doc", "docx", "txt", "md") -> "DOC" to Color(0xFF3B82F6)
        ext in listOf("xls", "xlsx", "csv") -> "XLS" to Color(0xFF10B981)
        ext in listOf("zip", "rar", "7z", "tar", "gz") -> "ZIP" to Color(0xFFF59E0B)
        ext == "apk" -> "APK" to Color(0xFF22C55E)
        else -> (ext.take(3).uppercase().ifEmpty { "FILE" }) to Color(0xFF6366F1)
    }
}

@Composable
fun FileThumbnail(
    fileName: String,
    mime: String,
    localPath: String = "",
    remoteBytes: ByteArray? = null,
    size: Dp = 44.dp
) {
    val context = LocalContext.current
    var bitmap by remember(localPath, remoteBytes) { mutableStateOf<Bitmap?>(null) }
    val (label, accent) = remember(fileName, mime) { fileBadgeInfo(fileName, mime) }

    LaunchedEffect(localPath, remoteBytes) {
        bitmap = withContext(Dispatchers.IO) {
            if (remoteBytes != null && remoteBytes.isNotEmpty()) {
                return@withContext runCatching { BitmapFactory.decodeByteArray(remoteBytes, 0, remoteBytes.size) }.getOrNull()
            }
            if (localPath.isNotBlank() && (mime.startsWith("image/") || label == "IMG")) {
                return@withContext runCatching {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    if (localPath.startsWith("content://")) {
                        context.contentResolver.openInputStream(Uri.parse(localPath))?.use {
                            BitmapFactory.decodeStream(it, null, opts)
                        }
                    } else if (File(localPath).exists()) {
                        BitmapFactory.decodeFile(localPath, opts)
                    }
                    val sample = maxOf(1, maxOf(opts.outWidth, opts.outHeight) / 140)
                    val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    if (localPath.startsWith("content://")) {
                        context.contentResolver.openInputStream(Uri.parse(localPath))?.use {
                            BitmapFactory.decodeStream(it, null, decOpts)
                        }
                    } else if (File(localPath).exists()) {
                        BitmapFactory.decodeFile(localPath, decOpts)
                    } else null
                }.getOrNull()
            }
            null
        }
    }

    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.16f))
            .border(1.dp, accent.copy(alpha = 0.42f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = fileName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(label, color = accent, fontSize = if (label.length >= 4) 9.sp else 11.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}
