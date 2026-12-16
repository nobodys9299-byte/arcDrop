package com.arcdrop.core.net

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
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
import okhttp3.Call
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
import java.io.IOException
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

data class OutgoingFile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val size: Long,
    val mime: String,
    val uri: Uri? = null,
    val file: File? = null
)

data class SendSingleResult(
    val transferId: String,
    val file: OutgoingFile,
    val sha256: String = "",
    val ok: Boolean,
    val cancelled: Boolean = false,
    val error: String? = null
)

class ArcDropClient(private val context: Context) {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val activeCalls = ConcurrentHashMap<String, Pair<Call, AtomicBoolean>>()

    private val fastSocketFactory = object : SocketFactory() {
        private val delegate = getDefault()
        private fun tune(s: Socket): Socket = s.apply {
            runCatching {
                tcpNoDelay = true
                sendBufferSize = 2 * 1024 * 1024
                receiveBufferSize = 2 * 1024 * 1024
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

    fun cancelTransfer(transferId: String): Boolean {
        val entry = activeCalls[transferId] ?: return false
        entry.second.set(true)
        runCatching { entry.first.cancel() }
        return true
    }

    fun cancelAll() {
        activeCalls.values.forEach { (call, flag) ->
            flag.set(true)
            runCatching { call.cancel() }
        }
    }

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

    data class SendSessionHandle(val sessionId: String, val uploadToken: String, val pairedToken: String? = null)

    suspend fun openSendSession(
        peer: PeerDevice,
        self: DeviceInfo,
        files: List<OutgoingFile>,
        token: String?,
        pin: String? = null
    ): SendSessionHandle = withContext(Dispatchers.IO) {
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
        var pairedToken: String? = null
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
                pairedToken = obj.get("pairedToken")?.asString ?: pairedToken
                reason = obj.get("reason")?.asString ?: reason
            }
        }

        if (status != "accepted" || uploadToken.isNullOrEmpty()) {
            throw IllegalStateException(
                reason?.takeIf { it.isNotBlank() }
                    ?: if (status == "pending") "Request timed out" else "Transfer declined"
            )
        }
        SendSessionHandle(sessionId, uploadToken!!, pairedToken)
    }

    suspend fun uploadSingleFile(
        peer: PeerDevice,
        session: SendSessionHandle,
        file: OutgoingFile,
        transferId: String = "out-${session.sessionId}-${file.id}",
        onProgress: (TransferProgress) -> Unit
    ): SendSingleResult = withContext(Dispatchers.IO) {
        val f = file
        val tid = transferId
        val cancelFlag = AtomicBoolean(false)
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

        val qs = "sessionId=${enc(session.sessionId)}&fileId=${enc(f.id)}&name=${enc(f.name)}&size=${f.size}&mime=${enc(f.mime)}&token=${enc(session.uploadToken)}"
        val body = object : RequestBody() {
            override fun contentType() = f.mime.toMediaType()
            override fun contentLength() = if (f.size > 0L) f.size else -1L
            override fun writeTo(sink: BufferedSink) {
                val rawStream = when {
                    f.file != null -> FileInputStream(f.file)
                    f.uri != null -> context.contentResolver.openInputStream(f.uri)
                    else -> null
                } ?: throw IllegalStateException("Cannot open ${f.name}")

                BufferedInputStream(rawStream, 1024 * 1024).use { ins ->
                    val buf = ByteArray(1024 * 1024)
                    var sent = 0L
                    var lastEmitMs = 0L
                    while (true) {
                        if (cancelFlag.get()) throw IOException("Cancelled by user")
                        val r = ins.read(buf)
                        if (r <= 0) break
                        sink.write(buf, 0, r)
                        sent += r
                        totalSent = sent
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastEmitMs >= 220L) {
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
            .header("X-ArcDrop-Token", session.uploadToken)
            .post(body)
            .build()

        val call = http.newCall(uploadReq)
        activeCalls[tid] = call to cancelFlag
        try {
            call.execute().use { res ->
                val obj = gson.fromJson(res.body?.string().orEmpty(), JsonObject::class.java)
                if (!res.isSuccessful || obj.get("ok")?.asBoolean != true) {
                    val err = obj.get("error")?.asString ?: "HTTP ${res.code}"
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
                            progress = if (f.size > 0) (totalSent.toFloat() / f.size).coerceIn(0f, 0.99f) else 0f,
                            status = "failed",
                            error = err,
                            retryAvailable = true
                        )
                    )
                    SendSingleResult(tid, f, ok = false, error = err)
                } else {
                    val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.02)
                    val finalSize = if (f.size > 0L) f.size else totalSent
                    val sha = obj.get("sha256")?.asString.orEmpty()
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
                    SendSingleResult(tid, f, sha256 = sha, ok = true)
                }
            }
        } catch (e: Exception) {
            val cancelled = cancelFlag.get() || call.isCanceled()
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
                    progress = if (f.size > 0) (totalSent.toFloat() / f.size).coerceIn(0f, 0.99f) else 0f,
                    status = if (cancelled) "cancelled" else "failed",
                    error = if (cancelled) "Cancelled" else (e.message ?: "Transfer interrupted"),
                    retryAvailable = true
                )
            )
            SendSingleResult(tid, f, ok = false, cancelled = cancelled, error = e.message)
        } finally {
            activeCalls.remove(tid)
        }
    }

    suspend fun completeSendSession(peer: PeerDevice, sessionId: String) = withContext(Dispatchers.IO) {
        runCatching {
            val doneReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/session/${enc(sessionId)}/complete")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            http.newCall(doneReq).execute().close()
        }
    }

    /**
     * Requests a session and uploads every file independently so cancelling/failing one file
     * marks that item with retry support without breaking the rest of the batch.
     */
    suspend fun sendFiles(
        peer: PeerDevice,
        self: DeviceInfo,
        files: List<OutgoingFile>,
        token: String?,
        pin: String? = null,
        onTransferRegistered: (String, OutgoingFile) -> Unit = { _, _ -> },
        onProgress: (TransferProgress) -> Unit
    ): List<SendSingleResult> = withContext(Dispatchers.IO) {
        val session = openSendSession(peer, self, files, token, pin)
        val results = mutableListOf<SendSingleResult>()
        for (f in files) {
            val tid = "out-${session.sessionId}-${f.id}"
            onTransferRegistered(tid, f)
            results.add(uploadSingleFile(peer, session, f, tid, onProgress))
        }
        completeSendSession(peer, session.sessionId)
        results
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
                        receivedAt = it.get("receivedAt")?.asLong ?: 0L,
                        hasThumb = it.get("hasThumb")?.asBoolean ?: false
                    )
                )
            }
            out
        }
    }

    suspend fun fetchThumbnailBytes(peer: PeerDevice, id: String, token: String?): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val qs = if (!token.isNullOrBlank()) "?token=${enc(token)}" else ""
            val builder = Request.Builder().url("http://${peer.host}:${peer.port}/api/v1/thumb/${enc(id)}$qs").get()
            if (!token.isNullOrBlank()) builder.header("X-ArcDrop-Token", token)
            http.newCall(builder.build()).execute().use { res ->
                if (res.isSuccessful) res.body?.bytes() else null
            }
        }.getOrNull()
    }

    suspend fun downloadPeerFile(
        peer: PeerDevice,
        item: RemoteFileItem,
        downloadDir: File,
        customTreeUri: Uri?,
        token: String?,
        self: DeviceInfo? = null,
        onTransferRegistered: (String) -> Unit = {},
        transferId: String = "pull-${UUID.randomUUID()}",
        onProgress: (TransferProgress) -> Unit
    ): InboxItem = withContext(Dispatchers.IO) {
        val tid = transferId
        onTransferRegistered(tid)
        val cancelFlag = AtomicBoolean(false)
        val startNano = System.nanoTime()
        val qs = if (!token.isNullOrBlank()) "?token=${enc(token)}" else ""
        val builder = Request.Builder()
            .url("http://${peer.host}:${peer.port}/api/v1/download/${enc(item.id)}$qs")
            .get()
        if (!token.isNullOrBlank()) builder.header("X-ArcDrop-Token", token)
        if (self != null) {
            builder.header("X-ArcDrop-From-Name", enc(self.name))
            builder.header("X-ArcDrop-From-Type", self.type)
        }

        var totalBytes = item.size
        var received = 0L
        var savedName = NetUtils.sanitizeFilename(item.name)
        var savedPath = ""
        var createdDocUri: Uri? = null
        var partFile: File? = null
        var targetFile: File? = null

        onProgress(
            TransferProgress(
                id = tid,
                direction = "receive",
                peerName = peer.name,
                peerType = peer.type,
                fileName = savedName,
                totalBytes = totalBytes,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "active"
            )
        )

        val call = http.newCall(builder.build())
        activeCalls[tid] = call to cancelFlag
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            call.execute().use { res ->
                if (!res.isSuccessful) throw IllegalStateException("Download failed (${res.code})")
                val body = res.body ?: throw IllegalStateException("Empty response")
                if (totalBytes <= 0L && body.contentLength() > 0L) totalBytes = body.contentLength()

                val rawOut = if (customTreeUri != null) {
                    val parentDoc = if (DocumentsContract.isDocumentUri(context, customTreeUri)) {
                        customTreeUri
                    } else {
                        val docId = DocumentsContract.getTreeDocumentId(customTreeUri)
                        DocumentsContract.buildDocumentUriUsingTree(customTreeUri, docId)
                    }
                    val created = DocumentsContract.createDocument(context.contentResolver, parentDoc, item.mime, savedName)
                        ?: throw IllegalStateException("Cannot create file in chosen folder")
                    createdDocUri = created
                    savedPath = created.toString()
                    context.contentResolver.openOutputStream(created)
                        ?: throw IllegalStateException("Cannot open chosen folder stream")
                } else {
                    val t = NetUtils.resolveUniqueFile(downloadDir, savedName)
                    targetFile = t
                    savedName = t.name
                    val p = File(t.parentFile, "${t.name}.part")
                    partFile = p
                    savedPath = t.absolutePath
                    FileOutputStream(p)
                }

                BufferedInputStream(body.byteStream(), 1024 * 1024).use { ins ->
                    BufferedOutputStream(rawOut, 1024 * 1024).use { out ->
                        val buf = ByteArray(1024 * 1024)
                        var lastEmitMs = 0L
                        while (true) {
                            if (cancelFlag.get()) throw IOException("Cancelled by user")
                            val r = ins.read(buf)
                            if (r <= 0) break
                            digest.update(buf, 0, r)
                            out.write(buf, 0, r)
                            received += r
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 220L) {
                                val elapsedSec = ((System.nanoTime() - startNano) / 1_000_000_000.0).coerceAtLeast(0.05)
                                onProgress(
                                    TransferProgress(
                                        id = tid,
                                        direction = "receive",
                                        peerName = peer.name,
                                        peerType = peer.type,
                                        fileName = savedName,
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

            if (partFile != null && targetFile != null) {
                if (!partFile!!.renameTo(targetFile!!)) {
                    partFile!!.copyTo(targetFile!!, overwrite = true)
                    partFile!!.delete()
                }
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
                    fileName = savedName,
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
                name = savedName,
                size = received,
                mime = item.mime,
                sha256 = sha,
                path = savedPath,
                fromName = peer.name,
                fromType = peer.type.wire,
                receivedAt = nowMs
            )
        } catch (e: Exception) {
            partFile?.delete()
            createdDocUri?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            val cancelled = cancelFlag.get() || call.isCanceled()
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "receive",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = savedName,
                    totalBytes = totalBytes,
                    transferredBytes = received,
                    speedBps = 0,
                    progress = if (totalBytes > 0L) (received.toFloat() / totalBytes).coerceIn(0f, 0.99f) else 0f,
                    status = if (cancelled) "cancelled" else "failed",
                    error = if (cancelled) "Cancelled" else (e.message ?: "Download interrupted"),
                    retryAvailable = true
                )
            )
            throw e
        } finally {
            activeCalls.remove(tid)
        }
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
}
