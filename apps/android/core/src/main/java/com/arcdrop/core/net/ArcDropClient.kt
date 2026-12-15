package com.arcdrop.core.net

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.arcdrop.core.model.DeviceInfo
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.model.TransferProgress
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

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
    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    fun describeUri(uri: Uri): OutgoingFile {
        var name = "file"
        var size = 0L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0) size = c.getLong(sIdx).coerceAtLeast(0L)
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
            .post(object : RequestBody() {
                override fun contentType() = jsonMedia
                override fun writeTo(sink: BufferedSink) { sink.writeUtf8(payload) }
            })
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
        val payload = gson.toJson(
            mapOf(
                "from" to self,
                "text" to text,
                "token" to token
            )
        )
        val req = Request.Builder()
            .url("http://${peer.host}:${peer.port}/api/v1/clipboard")
            .post(object : RequestBody() {
                override fun contentType() = jsonMedia
                override fun writeTo(sink: BufferedSink) { sink.writeUtf8(payload) }
            })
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
            .post(object : RequestBody() {
                override fun contentType() = jsonMedia
                override fun writeTo(sink: BufferedSink) { sink.writeUtf8(reqPayload) }
            })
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
            delay(500)
            val pollReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/session/${URLEncoder.encode(sessionId, "UTF-8")}")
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
            throw IllegalStateException(reason?.takeIf { it.isNotBlank() } ?: if (status == "pending") "Request timed out" else "Transfer declined")
        }

        val shas = mutableListOf<String>()
        for (f in files) {
            val tid = "out-$sessionId-${f.id}"
            val startAt = System.currentTimeMillis()
            val qs = "sessionId=${enc(sessionId)}&fileId=${enc(f.id)}&name=${enc(f.name)}&size=${f.size}&mime=${enc(f.mime)}&token=${enc(uploadToken!!)}"
            val body = object : RequestBody() {
                override fun contentType() = f.mime.toMediaType()
                override fun contentLength() = if (f.size > 0L) f.size else -1L
                override fun writeTo(sink: BufferedSink) {
                    val stream = when {
                        f.file != null -> FileInputStream(f.file)
                        f.uri != null -> context.contentResolver.openInputStream(f.uri)
                        else -> null
                    } ?: throw IllegalStateException("Cannot open ${f.name}")

                    stream.use { ins ->
                        val buf = ByteArray(64 * 1024)
                        var sent = 0L
                        var lastEmit = 0L
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            sink.write(buf, 0, r)
                            sent += r
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                val elapsed = ((now - startAt).coerceAtLeast(50L)) / 1000.0
                                onProgress(
                                    TransferProgress(
                                        id = tid,
                                        direction = "send",
                                        peerName = peer.name,
                                        peerType = peer.type,
                                        fileName = f.name,
                                        totalBytes = f.size,
                                        transferredBytes = sent,
                                        speedBps = (sent / elapsed).toLong(),
                                        progress = if (f.size > 0) (sent.toFloat() / f.size).coerceIn(0f, 0.99f) else 0.5f,
                                        status = "active",
                                        updatedAt = now
                                    )
                                )
                                lastEmit = now
                            }
                        }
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
                            transferredBytes = 0,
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

            val elapsed = ((System.currentTimeMillis() - startAt).coerceAtLeast(50L)) / 1000.0
            onProgress(
                TransferProgress(
                    id = tid,
                    direction = "send",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = f.name,
                    totalBytes = f.size,
                    transferredBytes = f.size,
                    speedBps = (f.size / elapsed).toLong(),
                    progress = 1f,
                    status = "completed"
                )
            )
        }

        // Notify completion best-effort
        runCatching {
            val doneReq = Request.Builder()
                .url("http://${peer.host}:${peer.port}/api/v1/session/${enc(sessionId)}/complete")
                .post(object : RequestBody() {
                    override fun contentType() = jsonMedia
                    override fun writeTo(sink: BufferedSink) { sink.writeUtf8("{}") }
                })
                .build()
            http.newCall(doneReq).execute().close()
        }
        shas
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
}
