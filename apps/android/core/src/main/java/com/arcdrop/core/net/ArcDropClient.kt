package com.arcdrop.core.net

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.arcdrop.core.model.DeviceInfo
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.model.RemoteFileItem
import com.arcdrop.core.model.TransferProgress
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

data class OutgoingFile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val size: Long,
    val mime: String,
    val uri: Uri? = null,
    val file: File? = null
)

class ArcDropClient(private val context: Context) {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val fastSocketFactory = object : SocketFactory() {
        private val delegate = getDefault()
        private fun tune(s: Socket): Socket = s.apply {
            runCatching {
                tcpNoDelay = true
                sendBufferSize = 1024 * 1024
                receiveBufferSize = 1024 * 1024
            }
        }
        override fun createSocket(): Socket = tune(delegate.createSocket())
        override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(address, port, localAddress, localPort))
    }

    private val http = OkHttpClient.Builder()
        .socketFactory(fastSocketFactory)
        .connectionPool(ConnectionPool(6, 30, TimeUnit.SECONDS))
        .retryOnConnectionFailure(true)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    fun describeUri(uri: Uri): OutgoingFile {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = 0L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx) ?: name
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx).coerceAtLeast(0L)
                }
            }
        }
        if (size <= 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
        }
        val safeName = NetUtils.sanitizeFilename(name)
        val mime = context.contentResolver.getType(uri) ?: NetUtils.guessMime(safeName)
        return OutgoingFile(name = safeName, size = size, mime = mime, uri = uri)
    }

    suspend fun probeHost(host: String, port: Int): PeerDevice = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("http://$host:$port/api/v1/info").get().build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("Device unreachable (${res.code})")
            val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
            if (obj.get("proto")?.asString != NetUtils.PROTO) {
                throw IllegalStateException("Not an ArcDrop device")
            }
            val id = obj.get("id").asString
            PeerDevice(
                id = id,
                name = obj.get("name")?.asString ?: "$host:$port",
                type = DeviceType.fromWire(obj.get("type")?.asString),
                platform = obj.get("platform")?.asString ?: "unknown",
                host = host,
                port = port,
                fingerprint = obj.get("fingerprint")?.asString ?: NetUtils.fingerprintOf(id),
                accepting = obj.get("accepting")?.asBoolean ?: true,
                manual = true
            )
        }
    }

    data class PairResult(val peer: PeerDevice, val token: String)

    suspend fun pairWithHost(host: String, port: Int, pin: String, self: DeviceInfo): PairResult = withContext(Dispatchers.IO) {
        val peer = probeHost(host, port)
        val payload = gson.toJson(mapOf("pin" to pin.trim(), "device" to self))
        val req = Request.Builder()
            .url("http://$host:$port/api/v1/pair")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { res ->
            val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
            if (!res.isSuccessful || obj.get("ok")?.asBoolean != true) {
                throw IllegalStateException(obj.get("error")?.asString ?: "Pairing failed (check PIN)")
            }
            val token = obj.get("token").asString
            PairResult(peer.copy(trusted = true), token)
        }
    }

    suspend fun sendClipboard(peer: PeerDevice, self: DeviceInfo, text: String, token: String?) = withContext(Dispatchers.IO) {
        val payload = gson.toJson(mapOf("from" to self, "text" to text, "token" to token))
        val req = Request.Builder()
            .url("http://${peer.host}:${peer.port}/api/v1/clipboard")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("Failed to send text (${res.code})")
        }
    }

    suspend fun sendFiles(
        peer: PeerDevice,
        self: DeviceInfo,
        files: List<OutgoingFile>,
        token: String?,
        pin: String? = null,
        onProgress: (TransferProgress) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        val sessionId = UUID.randomUUID().toString()
        val reqPayload = gson.toJson(
            mapOf(
                "sessionId" to sessionId,
                "from" to self,
                "token" to token,
                "pin" to pin,
                "files" to files.map {
                    mapOf("id" to it.id, "name" to it.name, "size" to it.size, "mime" to it.mime, "sha256" to "")
                }
            )
        )
        val initReq = Request.Builder()
            .url("http://${peer.host}:${peer.port}/api/v1/send-request")
            .post(reqPayload.toRequestBody(jsonMedia))
            .build()

        var status: String
        var uploadToken: String?
        var reason: String?
        http.newCall(initReq).execute().use { res ->
            val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
            status = obj.get("status")?.asString ?: "rejected"
            uploadToken = obj.get("uploadToken")?.asString
            reason = obj.get("reason")?.asString
        }

        val deadline = System.currentTimeMillis() + 65_000L
        while (status == "pending" && System.currentTimeMillis() < deadline) {
            delay(400)
            val pollReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/session/${enc(sessionId)}")
                .get()
                .build()
            http.newCall(pollReq).execute().use { res ->
                val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
                status = obj.get("status")?.asString ?: "rejected"
                uploadToken = obj.get("uploadToken")?.asString ?: uploadToken
                reason = obj.get("reason")?.asString ?: reason
            }
        }

        if (status != "accepted" || uploadToken.isNullOrEmpty()) {
            throw IllegalStateException(
                reason?.takeIf { it.isNotBlank() }
                    ?: if (status == "pending") "Request timed out" else "Transfer declined"
            )
        }

        val shas = mutableListOf<String>()
        for (f in files) {
            val tid = "out-$sessionId-${f.id}"
            val startNano = System.nanoTime()
            var totalSent = 0L
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "send",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = f.name,
                    totalBytes = f.size,
                    transferredBytes = 0,
                    speedBps = 0,
                    progress = 0f,
                    status = "active"
                )
            )

            val qs = "sessionId=${enc(sessionId)}&fileId=${enc(f.id)}&name=${enc(f.name)}&size=${f.size}&mime=${enc(f.mime)}&token=${enc(uploadToken!!)}"
            val body = object : RequestBody() {
                override fun contentType() = f.mime.toMediaType()
                override fun contentLength() = if (f.size > 0L) f.size else -1L
                override fun writeTo(sink: BufferedSink) {
                    val rawStream = when {
                        f.file != null -> FileInputStream(f.file)
                        f.uri != null -> context.contentResolver.openInputStream(f.uri)
                        else -> null
                    } ?: throw IllegalStateException("Cannot open ${f.name}")

                    BufferedInputStream(rawStream, 512 * 1024).use { ins ->
                        val buf = ByteArray(256 * 1024)
                        var sent = 0L
                        var lastEmitMs = 0L
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            sink.write(buf, 0, r)
                            sent += r
                            totalSent = sent
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 100L) {
                                val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.05)
                                onProgress(
                                    TransferProgress(
                                        id = tid,
                                        direction = "send",
                                        peerName = peer.name,
                                        peerType = peer.type,
                                        fileName = f.name,
                                        totalBytes = f.size,
                                        transferredBytes = sent,
                                        speedBps = (sent / elapsedSec).toLong(),
                                        progress = if (f.size > 0) (sent.toFloat() / f.size).coerceIn(0f, 0.99f) else 0.5f,
                                        status = "active",
                                        updatedAt = nowMs
                                    )
                                )
                                lastEmitMs = nowMs
                            }
                        }
                        sink.flush()
                    }
                }
            }

            val uploadReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/upload?$qs")
                .header("X-ArcDrop-Token", uploadToken!!)
                .post(body)
                .build()

            http.newCall(uploadReq).execute().use { res ->
                val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
                if (!res.isSuccessful || obj.get("ok")?.asBoolean != true) {
                    onProgress(
                        TransferProgress(
                            id = tid,
                            direction = "send",
                            peerName = peer.name,
                            peerType = peer.type,
                            fileName = f.name,
                            totalBytes = f.size,
                            transferredBytes = totalSent,
                            speedBps = 0,
                            progress = 0f,
                            status = "failed",
                            error = obj.get("error")?.asString ?: "HTTP ${res.code}"
                        )
                    )
                    throw IllegalStateException(obj.get("error")?.asString ?: "Upload failed (${res.code})")
                }
                shas.add(obj.get("sha256")?.asString.orEmpty())
            }

            val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.02)
            val finalSize = if (f.size > 0L) f.size else totalSent
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "send",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = f.name,
                    totalBytes = finalSize,
                    transferredBytes = finalSize,
                    speedBps = (finalSize / elapsedSec).toLong(),
                    progress = 1f,
                    status = "completed"
                )
            )
        }

        runCatching {
            val doneReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/session/${enc(sessionId)}/complete")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            http.newCall(doneReq).execute().close()
        }
        shas
    }

    suspend fun listPeerFiles(peer: PeerDevice, token: String?): List<RemoteFileItem> = withContext(Dispatchers.IO) {
        val qs = if (!token.isNullOrBlank()) "?token=${enc(token)}" else ""
        val builder = Request.Builder().url("http://${peer.host}:${peer.port}/api/v1/inbox$qs").get()
        if (!token.isNullOrBlank()) builder.header("X-ArcDrop-Token", token)
        http.newCall(builder.build()).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val obj = runCatching { gson.fromJson(raw, JsonObject::class.java) }.getOrNull() ?: JsonObject()
            if (!res.isSuccessful) {
                throw IllegalStateException(obj.get("error")?.asString ?: "Could not load files (${res.code})")
            }
            val arr = obj.getAsJsonArray("items") ?: return@withContext emptyList()
            val out = mutableListOf<RemoteFileItem>()
            for (i in 0 until arr.size()) {
                val it = arr[i].asJsonObject
                val id = it.get("id")?.asString ?: continue
                val name = NetUtils.sanitizeFilename(it.get("name")?.asString ?: "file")
                out.add(
                    RemoteFileItem(
                        id = id,
                        name = name,
                        size = (it.get("size")?.asLong ?: 0L).coerceAtLeast(0L),
                        mime = it.get("mime")?.asString ?: NetUtils.guessMime(name),
                        sha256 = it.get("sha256")?.asString.orEmpty(),
                        fromName = it.get("fromName")?.asString ?: peer.name,
                        receivedAt = it.get("receivedAt")?.asLong ?: 0L
                    )
                )
            }
            out
        }
    }

    suspend fun downloadPeerFile(
        peer: PeerDevice,
        item: RemoteFileItem,
        downloadDir: File,
        token: String?,
        onProgress: (TransferProgress) -> Unit
    ): InboxItem = withContext(Dispatchers.IO) {
        val tid = "pull-${UUID.randomUUID()}"
        val startNano = System.nanoTime()
        val qs = if (!token.isNullOrBlank()) "?token=${enc(token)}" else ""
        val builder = Request.Builder()
            .url("http://${peer.host}:${peer.port}/api/v1/download/${enc(item.id)}$qs")
            .get()
        if (!token.isNullOrBlank()) builder.header("X-ArcDrop-Token", token)

        val target = NetUtils.resolveUniqueFile(downloadDir, item.name)
        val part = File(target.parentFile, "${target.name}.part")
        var totalBytes = item.size
        var received = 0L

        onProgress(
            TransferProgress(
                id = tid,
                direction = "receive",
                peerName = peer.name,
                peerType = peer.type,
                fileName = target.name,
                totalBytes = totalBytes,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "active"
            )
        )

        try {
            val digest = MessageDigest.getInstance("SHA-256")
            http.newCall(builder.build()).execute().use { res ->
                if (!res.isSuccessful) {
                    throw IllegalStateException("Download failed (${res.code})")
                }
                val body = res.body ?: throw IllegalStateException("Empty response")
                if (totalBytes <= 0L && body.contentLength() > 0L) {
                    totalBytes = body.contentLength()
                }
                BufferedInputStream(body.byteStream(), 512 * 1024).use { ins ->
                    BufferedOutputStream(FileOutputStream(part), 512 * 1024).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var lastEmitMs = 0L
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            digest.update(buf, 0, r)
                            out.write(buf, 0, r)
                            received += r
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 100L) {
                                val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.05)
                                onProgress(
                                    TransferProgress(
                                        id = tid,
                                        direction = "receive",
                                        peerName = peer.name,
                                        peerType = peer.type,
                                        fileName = target.name,
                                        totalBytes = totalBytes,
                                        transferredBytes = received,
                                        speedBps = (received / elapsedSec).toLong(),
                                        progress = if (totalBytes > 0L) (received.toFloat() / totalBytes).coerceIn(0f, 0.99f) else 0.5f,
                                        status = "active",
                                        updatedAt = nowMs
                                    )
                                )
                                lastEmitMs = nowMs
                            }
                        }
                    }
                }
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            val sha = NetUtils.sha256Hex(digest)
            val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.02)
            val finalSize = if (totalBytes > 0L) totalBytes else received
            val nowMs = System.currentTimeMillis()
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "receive",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = target.name,
                    totalBytes = finalSize,
                    transferredBytes = received,
                    speedBps = (received / elapsedSec).toLong(),
                    progress = 1f,
                    status = "completed",
                    updatedAt = nowMs
                )
            )
            InboxItem(
                id = UUID.randomUUID().toString(),
                name = target.name,
                size = received,
                mime = item.mime,
                sha256 = sha,
                path = target.absolutePath,
                fromName = peer.name,
                fromType = peer.type.wire,
                receivedAt = nowMs
            )
        } catch (e: Exception) {
            part.delete()
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "receive",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = target.name,
                    totalBytes = totalBytes,
                    transferredBytes = received,
                    speedBps = 0,
                    progress = 0f,
                    status = "failed",
                    error = e.message
                )
            )
            throw e
        }
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
}
