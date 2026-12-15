package com.arcdrop.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

private fun fileBadgeInfo(name: String, mime: String): Pair<String, Color> {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/") || ext in listOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp") -> "IMG" to Color(0xFF06B6D4)
        mime.startsWith("video/") || ext in listOf("mp4", "mkv", "mov", "avi", "webm", "3gp") -> "VID" to Color(0xFF8B5CF6)
        mime.startsWith("audio/") || ext in listOf("mp3", "wav", "m4a", "flac", "ogg") -> "AUD" to Color(0xFFEC4899)
        ext == "pdf" || mime == "application/pdf" -> "PDF" to Color(0xFFF43F5E)
        ext in listOf("doc", "docx", "txt", "md") -> "DOC" to Color(0xFF3B82F6)
        ext in listOf("xls", "xlsx", "csv") -> "XLS" to Color(0xFF10B981)
        ext in listOf("zip", "rar", "7z", "tar", "gz") -> "ZIP" to Color(0xFFF59E0B)
        ext == "apk" -> "APK" to Color(0xFF22C55E)
        else -> (ext.take(3).uppercase().ifEmpty { "FILE" }) to Color(0xFF6366F1)
    }
}

object ThumbCache {
    private val safeKeyRegex = Regex("[^a-zA-Z0-9._-]")

    fun isImage(name: String, mime: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return mime.startsWith("image/", ignoreCase = true) ||
            ext in listOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")
    }

    fun isVideo(name: String, mime: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return mime.startsWith("video/", ignoreCase = true) ||
            ext in listOf("mp4", "mkv", "mov", "avi", "webm", "3gp")
    }

    fun isPdf(name: String, mime: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return mime.equals("application/pdf", ignoreCase = true) || ext == "pdf"
    }

    fun supportsThumb(name: String, mime: String): Boolean =
        isImage(name, mime) || isVideo(name, mime) || isPdf(name, mime)

    fun thumbFile(context: Context, key: String): File {
        val dir = File(context.filesDir, "thumbs")
        val clean = safeKeyRegex.replace(key, "_").take(80)
        return File(dir, "$clean.jpg")
    }

    fun cacheThumbnail(
        context: Context,
        key: String,
        fileName: String,
        mime: String,
        path: String = "",
        uri: Uri? = null,
        maxPx: Int = 180
    ): String? {
        if (key.isBlank() || !supportsThumb(fileName, mime)) return null
        val target = thumbFile(context, key)
        if (target.exists() && target.length() > 0L) return target.absolutePath
        val bytes = createJpegBytes(context, fileName, mime, path, uri, maxPx) ?: return null
        return runCatching {
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { it.write(bytes) }
            target.absolutePath
        }.getOrNull()
    }

    fun createJpegBytes(
        context: Context,
        fileName: String,
        mime: String,
        path: String = "",
        uri: Uri? = null,
        maxPx: Int = 180
    ): ByteArray? = runCatching {
        val bmp = decodeBitmap(context, fileName, mime, path, uri, maxPx) ?: return@runCatching null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 76, out)
        out.toByteArray()
    }.getOrNull()

    fun decodeBitmap(
        context: Context,
        fileName: String,
        mime: String,
        path: String = "",
        uri: Uri? = null,
        maxPx: Int = 180
    ): Bitmap? {
        val resolvedUri = uri ?: if (path.startsWith("content://")) runCatching { Uri.parse(path) }.getOrNull() else null
        return when {
            isImage(fileName, mime) -> decodeImageThumb(context, path, resolvedUri, maxPx)
            isVideo(fileName, mime) -> decodeVideoThumb(context, path, resolvedUri, maxPx)
            isPdf(fileName, mime) -> decodePdfThumb(context, path, resolvedUri, maxPx)
            else -> null
        }
    }

    private fun decodeImageThumb(context: Context, path: String, uri: Uri?, maxPx: Int): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } else if (path.isNotBlank() && File(path).exists()) {
            BitmapFactory.decodeFile(path, opts)
        } else {
            return@runCatching null
        }
        val maxDim = maxOf(opts.outWidth, opts.outHeight)
        val sample = if (maxDim > maxPx) maxOf(1, maxDim / maxPx) else 1
        val dec = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, dec) }
        } else {
            BitmapFactory.decodeFile(path, dec)
        }
        scaleDownIfNeeded(bmp, maxPx)
    }.getOrNull()

    private fun decodeVideoThumb(context: Context, path: String, uri: Uri?, maxPx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null) {
            val loaded = runCatching { context.contentResolver.loadThumbnail(uri, Size(maxPx, maxPx), null) }.getOrNull()
            if (loaded != null) return scaleDownIfNeeded(loaded, maxPx)
        }
        val retriever = MediaMetadataRetriever()
        val frame = try {
            when {
                uri != null -> retriever.setDataSource(context, uri)
                path.isNotBlank() && !path.startsWith("content://") && File(path).exists() -> retriever.setDataSource(path)
                else -> return null
            }
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        if (frame != null) return scaleDownIfNeeded(frame, maxPx)
        if (path.isNotBlank() && !path.startsWith("content://") && File(path).exists()) {
            @Suppress("DEPRECATION")
            val mini = runCatching {
                ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
            }.getOrNull()
            return scaleDownIfNeeded(mini, maxPx)
        }
        return null
    }

    private fun decodePdfThumb(context: Context, path: String, uri: Uri?, maxPx: Int): Bitmap? {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        return try {
            pfd = when {
                uri != null -> context.contentResolver.openFileDescriptor(uri, "r")
                path.isNotBlank() && !path.startsWith("content://") && File(path).exists() ->
                    ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
                else -> null
            } ?: return null
            renderer = PdfRenderer(pfd)
            if (renderer.pageCount <= 0) return null
            page = renderer.openPage(0)
            val pw = page.width.coerceAtLeast(1)
            val ph = page.height.coerceAtLeast(1)
            val scale = maxPx.toFloat() / maxOf(pw, ph).toFloat()
            val tw = (pw * scale).toInt().coerceAtLeast(1)
            val th = (ph * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(android.graphics.Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { page?.close() }
            runCatching { renderer?.close() }
            runCatching { pfd?.close() }
        }
    }

    private fun scaleDownIfNeeded(bmp: Bitmap?, maxPx: Int): Bitmap? {
        if (bmp == null) return null
        val maxDim = maxOf(bmp.width, bmp.height)
        if (maxDim <= maxPx) return bmp
        val ratio = maxPx.toFloat() / maxDim.toFloat()
        val w = (bmp.width * ratio).toInt().coerceAtLeast(1)
        val h = (bmp.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bmp, w, h, true) }.getOrDefault(bmp)
    }
}

@Composable
fun FileThumbnail(
    fileName: String,
    mime: String,
    localPath: String = "",
    thumbKey: String = "",
    thumbPath: String? = null,
    remoteBytes: ByteArray? = null,
    size: Dp = 44.dp
) {
    val context = LocalContext.current
    var bitmap by remember(localPath, thumbKey, thumbPath, remoteBytes) { mutableStateOf<Bitmap?>(null) }
    val (label, accent) = remember(fileName, mime) { fileBadgeInfo(fileName, mime) }

    LaunchedEffect(localPath, thumbKey, thumbPath, remoteBytes) {
        bitmap = withContext(Dispatchers.IO) {
            if (remoteBytes != null && remoteBytes.isNotEmpty()) {
                return@withContext runCatching { BitmapFactory.decodeByteArray(remoteBytes, 0, remoteBytes.size) }.getOrNull()
            }
            if (!thumbPath.isNullOrBlank()) {
                val f = File(thumbPath)
                if (f.exists() && f.length() > 0L) {
                    val cached = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                    if (cached != null) return@withContext cached
                }
            }
            if (thumbKey.isNotBlank()) {
                val f = ThumbCache.thumbFile(context, thumbKey)
                if (f.exists() && f.length() > 0L) {
                    val cached = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                    if (cached != null) return@withContext cached
                }
            }
            if (localPath.isNotBlank() && ThumbCache.supportsThumb(fileName, mime)) {
                val decoded = ThumbCache.decodeBitmap(context, fileName, mime, localPath, maxPx = 180)
                if (decoded != null && thumbKey.isNotBlank()) {
                    runCatching {
                        val target = ThumbCache.thumbFile(context, thumbKey)
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out ->
                            decoded.compress(Bitmap.CompressFormat.JPEG, 76, out)
                        }
                    }
                }
                return@withContext decoded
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
            if (label == "VID" || label == "PDF") {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(2.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 3.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = if (label == "VID") "▶" else "PDF",
                        color = if (label == "VID") Color.White else Color(0xFFFF8A9B),
                        fontSize = 7.sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = 8.sp
                    )
                }
            }
        } else {
            Text(label, color = accent, fontSize = if (label.length >= 4) 9.sp else 11.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}
