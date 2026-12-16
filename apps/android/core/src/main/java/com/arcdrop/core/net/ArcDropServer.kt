package com.arcdrop.core.net

import com.arcdrop.core.model.ClipboardItem
import com.arcdrop.core.model.DeviceInfo
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.model.IncomingSession
import com.arcdrop.core.model.RemoteFileItem
import com.arcdrop.core.model.TransferFileSpec
import com.arcdrop.core.model.TransferProgress
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin HTTP/1.1 streaming server implementing the ArcDrop LAN Protocol v1.
 * Supports cancelable streaming, Content-Length & chunked bodies, and custom SAF destinations.
 */
class ArcDropServer(
    private val callbacks: Callbacks
) {
    interface UploadDestination {
        val savedName: String
        val savedPath: String
        val outputStream: OutputStream
        fun commit()
        fun abort()
    }

    interface Callbacks {
        fun selfInfo(): DeviceInfo
        fun currentPin(): String
        fun isAutoAccept(): Boolean
        fun isAccepting(): Boolean
        fun isAuthorized(fromId: String?, pin: String?, token: String?, fromFingerprint: String? = null): Boolean
        fun isTokenValid(token: String?): Boolean
        fun onPairedDevice(id: String, name: String, type: String, platform: String, fingerprint: String, token: String)
        fun onFileSentViaDownload(item: InboxItem, remoteHost: String, receiverName: String?, receiverType: String?) {}
        fun downloadDir(): File
        fun openUploadDestination(rawName: String, mime: String): UploadDestination
        fun inboxItems(): List<InboxItem>
        fun remoteCatalogItems(): List<RemoteFileItem> = inboxItems().map {
            RemoteFileItem(
                id = it.id,
                name = it.name,
                size = it.size,
                mime = it.mime,
                sha256 = it.sha256,
                fromName = it.fromName,
                receivedAt = it.receivedAt,
                hasThumb = it.mime.startsWith("image/") || it.mime.startsWith("video/")
            )
        }
        fun openDownloadStream(id: String): Pair<InboxItem, InputStream>?
        fun loadThumbnailBytes(id: String): ByteArray? = null
        fun onSessionCreated(session: IncomingSession, autoAccepted: Boolean)
        fun onSessionCompleted(session: IncomingSession)
        fun onTransferProgress(progress: TransferProgress)
        fun onFileReceived(item: InboxItem)
        fun onClipboardReceived(item: ClipboardItem)
    }

    private val gson = Gson()
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private val sessions = ConcurrentHashMap<String, IncomingSession>()
    private val activeUploads = ConcurrentHashMap<String, Pair<Socket, AtomicBoolean>>()
    private val cancelledQueuedUploads = ConcurrentHashMap.newKeySet<String>()

    fun cancelQueuedUpload(transferId: String) {
        cancelledQueuedUploads.add(transferId)
    }

    fun cancelUpload(transferId: String): Boolean {
        val entry = activeUploads[transferId] ?: return false
        entry.second.set(true)
        runCatching { entry.first.close() }
        return true
    }

    fun cancelAllUploads() {
        activeUploads.values.forEach { (sock, flag) ->
            flag.set(true)
            runCatching { sock.close() }
        }
    }

    @Volatile
    var boundPort: Int = NetUtils.DEFAULT_HTTP_PORT
        private set

    fun start(preferredPort: Int = NetUtils.DEFAULT_HTTP_PORT): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        var ss: ServerSocket? = null
        for (port in preferredPort..(preferredPort + 10)) {
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = 1024 * 1024
                    bind(InetSocketAddress("0.0.0.0", port))
                }
                boundPort = port
                break
            } catch (_: Exception) {
                ss?.close()
                ss = null
            }
        }
        val active = ss ?: ServerSocket(0).also { boundPort = it.localPort }
        serverSocket = active

        executor.execute {
            while (running.get()) {
                try {
                    val client = active.accept()
                    client.soTimeout = 120_000
                    runCatching {
                        client.tcpNoDelay = true
                        client.receiveBufferSize = 2 * 1024 * 1024
                        client.sendBufferSize = 2 * 1024 * 1024
                    }
                    executor.execute { handleConnection(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return boundPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor.shutdownNow()
    }

    fun respondToSession(sessionId: String, accept: Boolean, pairedToken: String? = null): IncomingSession? {
        val session = sessions[sessionId] ?: return null
        if (session.status != "pending") return null
        if (accept && !pairedToken.isNullOrBlank()) {
            session.pairedToken = pairedToken
        }
        session.status = if (accept) "accepted" else "rejected"
        session.reason = if (accept) null else "Declined by receiver"
        return session
    }

    private fun handleConnection(socket: Socket) {
        socket.use { s ->
            val input = BufferedInputStream(s.getInputStream(), 1024 * 1024)
            val output = s.getOutputStream()
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                val resp = "HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\nAccess-Control-Allow-Headers: Content-Type, X-ArcDrop-Token\r\nConnection: close\r\n\r\n"
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")

            try {
                route(method, path, query, headers, input, output, s)
            } catch (e: Exception) {
                runCatching { sendJson(output, 500, mapOf("ok" to false, "error" to (e.message ?: "Server error"))) }
            }
        }
    }

    private fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        socket: Socket
    ) {
        if (method == "GET" && path == "/api/v1/info") {
            sendJson(output, 200, callbacks.selfInfo())
            return
        }

        if (method == "POST" && path == "/api/v1/pair") {
            val body = readJson(input, headers)
            val pin = body.get("pin")?.asString
            if (!NetUtils.safeEqual(pin, callbacks.currentPin())) {
                sendJson(output, 403, mapOf("ok" to false, "error" to "Invalid pairing PIN"))
                return
            }
            val dev = body.getAsJsonObject("device") ?: run {
                sendJson(output, 400, mapOf("ok" to false, "error" to "Missing device"))
                return
            }
            val devId = dev.get("id")?.asString ?: return sendJson(output, 400, mapOf("ok" to false, "error" to "Missing device id"))
            val devName = (dev.get("name")?.asString ?: "Device").take(48)
            val devType = dev.get("type")?.asString ?: "mobile"
            val devPlatform = dev.get("platform")?.asString ?: "unknown"
            val fp = dev.get("fingerprint")?.asString ?: NetUtils.fingerprintOf(devId)
            val token = NetUtils.generateToken()
            callbacks.onPairedDevice(devId, devName, devType, devPlatform, fp, token)
            sendJson(output, 200, mapOf("ok" to true, "token" to token, "device" to callbacks.selfInfo()))
            return
        }

        if (method == "POST" && path == "/api/v1/send-request") {
            if (!callbacks.isAccepting()) {
                sendJson(output, 200, mapOf("status" to "rejected", "reason" to "Receiver paused incoming files"))
                return
            }
            val body = readJson(input, headers)
            val sessionId = body.get("sessionId")?.asString ?: UUID.randomUUID().toString()
            val from = body.getAsJsonObject("from")
            val fromId = from?.get("id")?.asString ?: UUID.randomUUID().toString()
            val fromName = (from?.get("name")?.asString ?: "Nearby Device").take(48)
            val fromType = DeviceType.fromWire(from?.get("type")?.asString)
            val fromPlatform = from?.get("platform")?.asString ?: "unknown"
            val fromFp = from?.get("fingerprint")?.asString ?: ""

            val filesJson = body.getAsJsonArray("files")
            val files = mutableListOf<TransferFileSpec>()
            if (filesJson != null) {
                for (i in 0 until filesJson.size()) {
                    val f = filesJson[i].asJsonObject
                    val size = (f.get("size")?.asLong ?: 0L).coerceAtLeast(0L)
                    if (size > NetUtils.MAX_FILE_SIZE_BYTES) {
                        sendJson(output, 413, mapOf("status" to "rejected", "reason" to "File exceeds 20 GB limit"))
                        return
                    }
                    val fname = NetUtils.sanitizeFilename(f.get("name")?.asString)
                    files.add(
                        TransferFileSpec(
                            id = f.get("id")?.asString ?: "f${i + 1}",
                            name = fname,
                            size = size,
                            mime = f.get("mime")?.asString ?: NetUtils.guessMime(fname),
                            sha256 = f.get("sha256")?.asString.orEmpty()
                        )
                    )
                }
            }
            if (files.isEmpty()) {
                sendJson(output, 400, mapOf("status" to "rejected", "reason" to "No files provided"))
                return
            }

            val authorized = callbacks.isAuthorized(fromId, body.get("pin")?.asString, body.get("token")?.asString, fromFp)
            val autoAccept = authorized || callbacks.isAutoAccept()
            val uploadToken = NetUtils.generateToken()
            val session = IncomingSession(
                sessionId = sessionId,
                fromId = fromId,
                fromName = fromName,
                fromType = fromType,
                fromPlatform = fromPlatform,
                fromFingerprint = fromFp,
                files = files,
                totalBytes = files.sumOf { it.size },
                status = if (autoAccept) "accepted" else "pending",
                uploadToken = uploadToken
            )
            sessions[sessionId] = session
            callbacks.onSessionCreated(session, autoAccept)

            if (autoAccept) {
                sendJson(output, 200, mapOf("status" to "accepted", "sessionId" to sessionId, "uploadToken" to uploadToken))
            } else {
                sendJson(output, 200, mapOf("status" to "pending", "sessionId" to sessionId))
            }
            return
        }

        if (method == "GET" && path.startsWith("/api/v1/session/")) {
            val sid = URLDecoder.decode(path.removePrefix("/api/v1/session/"), "UTF-8")
            val session = sessions[sid]
            if (session == null) {
                sendJson(output, 404, mapOf("status" to "rejected", "reason" to "Session not found"))
            } else if (session.status == "accepted") {
                val resp = mutableMapOf<String, Any>("status" to "accepted", "uploadToken" to session.uploadToken)
                session.pairedToken?.takeIf { it.isNotBlank() }?.let { resp["pairedToken"] = it }
                sendJson(output, 200, resp)
            } else {
                sendJson(output, 200, mapOf("status" to session.status, "reason" to (session.reason ?: "")))
            }
            return
        }

        if (method == "POST" && path.startsWith("/api/v1/session/") && path.endsWith("/complete")) {
            val sid = URLDecoder.decode(path.removePrefix("/api/v1/session/").removeSuffix("/complete"), "UTF-8")
            sessions[sid]?.let {
                it.status = "completed"
                callbacks.onSessionCompleted(it)
            }
            sendJson(output, 200, mapOf("ok" to true))
            return
        }

        if (method == "POST" && path == "/api/v1/upload") {
            handleUpload(query, headers, input, output, socket)
            return
        }

        if (method == "POST" && path == "/api/v1/clipboard") {
            val body = readJson(input, headers)
            val text = body.get("text")?.asString?.trim().orEmpty()
            if (text.isEmpty()) {
                sendJson(output, 400, mapOf("ok" to false, "error" to "Empty text"))
                return
            }
            val from = body.getAsJsonObject("from")
            val item = ClipboardItem(
                id = UUID.randomUUID().toString(),
                text = text.take(16_000),
                fromName = (from?.get("name")?.asString ?: "Nearby Device").take(48),
                fromType = from?.get("type")?.asString ?: "mobile",
                isUrl = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(text),
                receivedAt = System.currentTimeMillis()
            )
            callbacks.onClipboardReceived(item)
            sendJson(output, 200, mapOf("ok" to true, "id" to item.id))
            return
        }

        if (method == "GET" && path == "/api/v1/inbox") {
            val token = query["token"] ?: headers["x-arcdrop-token"]
            if (!callbacks.isAccepting() || (!callbacks.isAutoAccept() && !callbacks.isTokenValid(token))) {
                sendJson(output, 403, mapOf("ok" to false, "error" to "Connect/pair with PIN first to receive files"))
                return
            }
            val publicItems = callbacks.remoteCatalogItems().map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "size" to it.size,
                    "mime" to it.mime,
                    "sha256" to it.sha256,
                    "fromName" to it.fromName,
                    "receivedAt" to it.receivedAt,
                    "hasThumb" to it.hasThumb
                )
            }
            sendJson(output, 200, mapOf("items" to publicItems))
            return
        }

        if (method == "GET" && path.startsWith("/api/v1/thumb/")) {
            val token = query["token"] ?: headers["x-arcdrop-token"]
            if (!callbacks.isAccepting() || (!callbacks.isAutoAccept() && !callbacks.isTokenValid(token))) {
                sendJson(output, 403, mapOf("ok" to false, "error" to "Unauthorized"))
                return
            }
            val id = URLDecoder.decode(path.removePrefix("/api/v1/thumb/"), "UTF-8")
            val jpeg = callbacks.loadThumbnailBytes(id)
            if (jpeg == null || jpeg.isEmpty()) {
                sendJson(output, 404, mapOf("ok" to false, "error" to "No thumbnail"))
                return
            }
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: image/jpeg\r\n")
                append("Content-Length: ${jpeg.size}\r\n")
                append("Cache-Control: max-age=300\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(jpeg)
            output.flush()
            return
        }

        if (method == "GET" && path.startsWith("/api/v1/download/")) {
            val token = query["token"] ?: headers["x-arcdrop-token"]
            if (!callbacks.isAccepting() || (!callbacks.isAutoAccept() && !callbacks.isTokenValid(token))) {
                sendJson(output, 403, mapOf("ok" to false, "error" to "Connect/pair with PIN first to receive files"))
                return
            }
            val id = URLDecoder.decode(path.removePrefix("/api/v1/download/"), "UTF-8")
            val opened = callbacks.openDownloadStream(id)
            if (opened == null) {
                sendJson(output, 404, mapOf("ok" to false, "error" to "File not found"))
                return
            }
            val (item, stream) = opened
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${item.mime}\r\n")
                if (item.size > 0L) append("Content-Length: ${item.size}\r\n")
                append("Content-Disposition: attachment; filename=\"${NetUtils.sanitizeFilename(item.name)}\"\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            BufferedInputStream(stream, 1024 * 1024).use { it.copyTo(output, 1024 * 1024) }
            output.flush()
            val rxName = headers["x-arcdrop-from-name"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            val rxType = headers["x-arcdrop-from-type"]
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
            callbacks.onFileSentViaDownload(item, remoteIp, rxName, rxType)
            return
        }

        sendJson(output, 404, mapOf("ok" to false, "error" to "Not found"))
    }

    private fun handleUpload(
        query: Map<String, String>,
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        socket: Socket
    ) {
        val sessionId = query["sessionId"].orEmpty()
        val fileId = query["fileId"] ?: UUID.randomUUID().toString()
        val rawName = query["name"] ?: "file"
        val declaredSize = (query["size"]?.toLongOrNull() ?: headers["content-length"]?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
        val mime = query["mime"] ?: NetUtils.guessMime(rawName)
        val token = query["token"] ?: headers["x-arcdrop-token"].orEmpty()

        val session = sessions[sessionId]
        if (session == null || session.status != "accepted" || !NetUtils.safeEqual(token, session.uploadToken)) {
            sendJson(output, 403, mapOf("ok" to false, "error" to "Unauthorized upload session"))
            return
        }

        val transferId = "in-$sessionId-$fileId"
        if (cancelledQueuedUploads.remove(transferId)) {
            sendJson(output, 409, mapOf("ok" to false, "error" to "Cancelled by receiver"))
            return
        }
        val dest = callbacks.openUploadDestination(rawName, mime)
        val cancelFlag = AtomicBoolean(false)
        activeUploads[transferId] = socket to cancelFlag
        val startedAt = System.nanoTime()
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastEmitMs = 0L

        callbacks.onTransferProgress(
            TransferProgress(
                id = transferId,
                direction = "receive",
                peerName = session.fromName,
                peerType = session.fromType,
                fileName = dest.savedName,
                totalBytes = declaredSize,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "active"
            )
        )

        try {
            BufferedOutputStream(dest.outputStream, 1024 * 1024).use { out ->
                val onBytes: (ByteArray, Int) -> Unit = { buf, len ->
                    if (cancelFlag.get()) throw IllegalStateException("Cancelled by user")
                    received += len
                    if (received > NetUtils.MAX_FILE_SIZE_BYTES) {
                        throw IllegalStateException("File exceeded 20 GB limit")
                    }
                    digest.update(buf, 0, len)
                    out.write(buf, 0, len)
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastEmitMs >= 220L) {
                        val elapsedSec = ((System.nanoTime() - startedAt) / 1_000_000_000.0).coerceAtLeast(0.05)
                        callbacks.onTransferProgress(
                            TransferProgress(
                                id = transferId,
                                direction = "receive",
                                peerName = session.fromName,
                                peerType = session.fromType,
                                fileName = dest.savedName,
                                totalBytes = declaredSize,
                                transferredBytes = received,
                                speedBps = (received / elapsedSec).toLong(),
                                progress = if (declaredSize > 0) (received.toFloat() / declaredSize).coerceIn(0f, 0.99f) else 0.5f,
                                status = "active",
                                updatedAt = nowMs
                            )
                        )
                        lastEmitMs = nowMs
                    }
                }

                when {
                    isChunked -> copyChunked(input, onBytes)
                    contentLength >= 0L -> copyFixed(input, contentLength, onBytes)
                    else -> copyUntilEof(input, onBytes)
                }
            }
            if (cancelFlag.get()) throw IllegalStateException("Cancelled by user")
            dest.commit()
        } catch (e: Exception) {
            runCatching { dest.abort() }
            val cancelled = cancelFlag.get()
            callbacks.onTransferProgress(
                TransferProgress(
                    id = transferId,
                    direction = "receive",
                    peerName = session.fromName,
                    peerType = session.fromType,
                    fileName = dest.savedName,
                    totalBytes = declaredSize,
                    transferredBytes = received,
                    speedBps = 0,
                    progress = if (declaredSize > 0) (received.toFloat() / declaredSize).coerceIn(0f, 0.99f) else 0f,
                    status = if (cancelled) "cancelled" else "failed",
                    error = if (cancelled) "Cancelled" else e.message
                )
            )
            runCatching { sendJson(output, 500, mapOf("ok" to false, "error" to (e.message ?: "Upload failed"))) }
            return
        } finally {
            activeUploads.remove(transferId)
        }

        val sha = NetUtils.sha256Hex(digest)
        val nowMs = System.currentTimeMillis()
        val elapsedSec = ((System.nanoTime() - startedAt) / 1_000_000_000.0).coerceAtLeast(0.02)
        session.receivedCount++

        callbacks.onTransferProgress(
            TransferProgress(
                id = transferId,
                direction = "receive",
                peerName = session.fromName,
                peerType = session.fromType,
                fileName = dest.savedName,
                totalBytes = if (declaredSize > 0) declaredSize else received,
                transferredBytes = received,
                speedBps = (received / elapsedSec).toLong(),
                progress = 1f,
                status = "completed",
                updatedAt = nowMs
            )
        )

        val item = InboxItem(
            id = UUID.randomUUID().toString(),
            name = dest.savedName,
            size = received,
            mime = mime,
            sha256 = sha,
            path = dest.savedPath,
            fromName = session.fromName,
            fromType = session.fromType.wire,
            receivedAt = nowMs
        )
        callbacks.onFileReceived(item)

        sendJson(
            output,
            200,
            mapOf(
                "ok" to true,
                "fileId" to fileId,
                "savedName" to dest.savedName,
                "size" to received,
                "sha256" to sha,
                "path" to dest.savedPath
            )
        )
    }

    private fun copyFixed(input: InputStream, length: Long, onBytes: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(1024 * 1024)
        var remaining = length
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, toRead)
            if (read <= 0) break
            onBytes(buf, read)
            remaining -= read
        }
    }

    private fun copyUntilEof(input: InputStream, onBytes: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(1024 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            onBytes(buf, read)
        }
    }

    private fun copyChunked(input: InputStream, onBytes: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(1024 * 1024)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (chunkSize == 0) {
                readAsciiLine(input)
                break
            }
            var remaining = chunkSize
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                onBytes(buf, read)
                remaining -= read
            }
            readAsciiLine(input)
        }
    }

    private fun readJson(input: InputStream, headers: Map<String, String>): JsonObject {
        val maxJson = 4 * 1024 * 1024
        val out = ByteArrayOutputStream()
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull()

        if (isChunked) {
            copyChunked(input) { buf, len ->
                if (out.size() + len <= maxJson) out.write(buf, 0, len)
            }
        } else if (contentLength != null && contentLength > 0L) {
            copyFixed(input, contentLength.coerceAtMost(maxJson.toLong())) { buf, len ->
                out.write(buf, 0, len)
            }
        } else {
            return JsonObject()
        }

        val text = out.toString("UTF-8")
        if (text.isBlank()) return JsonObject()
        return runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull() ?: JsonObject()
    }

    private fun sendJson(output: OutputStream, status: Int, payload: Any) {
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val bytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("X-ArcDrop-Proto: ${NetUtils.PROTO}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
