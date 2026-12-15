package com.arcdrop.core.net

import android.net.Uri
import android.webkit.MimeTypeMap
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.PairPayload
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

object NetUtils {
    const val PROTO = "arcdrop/1"
    const val MULTICAST_GROUP = "239.255.42.99"
    const val DISCOVERY_PORT = 45821
    const val DEFAULT_HTTP_PORT = 45820
    const val MAX_FILE_SIZE_BYTES = 20L * 1024L * 1024L * 1024L // 20 GB

    private val random = SecureRandom()
    private val reservedWindows = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$", RegexOption.IGNORE_CASE)

    fun sanitizeFilename(input: String?): String {
        var name = (input ?: "").replace("\u0000", "")
        name = name.replace('\\', '/').substringAfterLast('/')
        name = name.replace(Regex("[\\x00-\\x1f\\x7f<>:\"/\\\\|?*]"), "_")
        name = name.trimStart('.').trimEnd('.', ' ').trim()
        if (name.isEmpty() || name == "." || name == "..") {
            name = "arcdrop-file"
        }
        if (reservedWindows.matches(name)) {
            name = "_$name"
        }
        if (name.length > 180) {
            val dot = name.lastIndexOf('.')
            val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
            name = name.take(180 - ext.length) + ext
        }
        return name
    }

    fun resolveUniqueFile(dir: File, rawName: String): File {
        dir.mkdirs()
        val safe = sanitizeFilename(rawName)
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var candidate = File(dir, safe)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    fun safeEqual(a: String?, b: String?): Boolean {
        val ba = (a ?: "").toByteArray(Charsets.UTF_8)
        val bb = (b ?: "").toByteArray(Charsets.UTF_8)
        if (ba.isEmpty() || ba.size != bb.size) return false
        return MessageDigest.isEqual(ba, bb)
    }

    fun generatePin(): String = (1000 + random.nextInt(9000)).toString()

    fun generateToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun fingerprintOf(id: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02X".format(it) }
    }

    data class LocalNet(val address: String, val broadcast: String)

    fun getLocalNetworks(): List<LocalNet> {
        val result = mutableListOf<LocalNet>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.hostAddress.orEmpty().startsWith("169.254.")) {
                        val bcast = ia.broadcast?.hostAddress ?: "255.255.255.255"
                        result.add(LocalNet(addr.hostAddress.orEmpty(), bcast))
                    }
                }
            }
        }
        return result
    }

    fun getPrimaryIp(): String = getLocalNetworks().firstOrNull()?.address ?: "127.0.0.1"

    fun buildPairUri(host: String, port: Int, id: String, pin: String, name: String, type: DeviceType, fingerprint: String): String {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        return "arcdrop://pair?host=${enc(host)}&port=$port&id=${enc(id)}&pin=${enc(pin)}&name=${enc(name)}&type=${enc(type.wire)}&fp=${enc(fingerprint)}"
    }

    fun parsePairUri(raw: String): PairPayload? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("arcdrop://")) return null
        return runCatching {
            val uri = Uri.parse(trimmed)
            val host = uri.getQueryParameter("host") ?: return null
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: DEFAULT_HTTP_PORT
            PairPayload(
                host = host,
                port = port,
                id = uri.getQueryParameter("id").orEmpty(),
                pin = uri.getQueryParameter("pin").orEmpty(),
                name = uri.getQueryParameter("name") ?: "$host:$port",
                type = DeviceType.fromWire(uri.getQueryParameter("type")),
                fingerprint = uri.getQueryParameter("fp").orEmpty()
            )
        }.getOrNull()
    }

    fun guessMime(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return when (ext) {
            "mkv" -> "video/x-matroska"
            "apk" -> "application/vnd.android.package-archive"
            "json" -> "application/json"
            "md" -> "text/markdown"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble() / 1024.0
        var i = 0
        while (v >= 1024.0 && i < units.size - 1) {
            v /= 1024.0
            i++
        }
        return when {
            v >= 100 -> String.format(Locale.US, "%.0f %s", v, units[i])
            v >= 10 -> String.format(Locale.US, "%.1f %s", v, units[i])
            else -> String.format(Locale.US, "%.2f %s", v, units[i])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec.coerceAtLeast(0L))}/s"

    fun formatEta(remainingBytes: Long, bytesPerSec: Long): String {
        if (bytesPerSec <= 0L || remainingBytes <= 0L) return ""
        val sec = (remainingBytes / bytesPerSec).coerceAtLeast(1L)
        return when {
            sec < 60L -> "${sec}s left"
            sec < 3600L -> "${sec / 60L}m ${sec % 60L}s left"
            else -> "${sec / 3600L}h ${(sec % 3600L) / 60L}m left"
        }
    }

    fun sha256Hex(digest: MessageDigest): String =
        digest.digest().joinToString("") { "%02x".format(it) }
}
