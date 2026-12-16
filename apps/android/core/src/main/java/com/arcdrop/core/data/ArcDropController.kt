package com.arcdrop.core.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.arcdrop.core.ui.ThumbCache
import com.arcdrop.core.model.AppThemeMode
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.ClipboardItem
import com.arcdrop.core.model.DeviceInfo
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.HistoryEntry
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.model.IncomingSession
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.model.RemoteFileItem
import com.arcdrop.core.model.ToastEvent
import com.arcdrop.core.model.TransferProgress
import com.arcdrop.core.model.TrustedDevice
import com.arcdrop.core.net.ArcDropClient
import com.arcdrop.core.net.ArcDropServer
import com.arcdrop.core.net.LanDiscovery
import com.arcdrop.core.net.NetUtils
import com.arcdrop.core.net.OutgoingFile
import com.arcdrop.core.service.ArcDropTransferService
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ArcDropController(
    context: Context,
    private val deviceType: DeviceType,
    private val platformName: String,
    defaultName: String
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("arcdrop_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = ArcDropClient(appContext)

    private val peersMap = ConcurrentHashMap<String, PeerDevice>()
    private val trustedMap = ConcurrentHashMap<String, TrustedDevice>()
    private val transfersMap = ConcurrentHashMap<String, TransferProgress>()
    private val transferSeqMap = ConcurrentHashMap<String, Long>()
    private val transferSeq = AtomicLong(0L)
    private val cancelledQueuedIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var appInForeground: Boolean = true
    @Volatile
    private var keepAliveUntilMs: Long = System.currentTimeMillis() + ArcDropTransferService.KEEP_ALIVE_MS
    @Volatile
    private var lastTransferPublishMs: Long = 0L
    private var bgWakeLock: PowerManager.WakeLock? = null
    private var bgWifiLock: WifiManager.WifiLock? = null
    private val knownHostsMap = ConcurrentHashMap<String, Pair<String, Int>>()

    private val queueChannel = Channel<QueuedJob>(Channel.UNLIMITED)
    private val sharedUrisById = ConcurrentHashMap<String, Uri>()
    private val mediaCatalogMap = ConcurrentHashMap<String, Pair<InboxItem, Uri?>>()
    private val sendRetryMap = ConcurrentHashMap<String, Pair<PeerDevice, OutgoingFile>>()
    private val pullRetryMap = ConcurrentHashMap<String, Pair<PeerDevice, RemoteFileItem>>()
    private val pendingQueue = java.util.concurrent.ConcurrentLinkedQueue<IncomingSession>()

    private class SendBatch(
        val peer: PeerDevice,
        val files: List<OutgoingFile>,
        val token: String?,
        val remaining: AtomicInteger,
        val okCount: AtomicInteger = AtomicInteger(0),
        @Volatile var session: ArcDropClient.SendSessionHandle? = null,
        @Volatile var failedReason: String? = null
    )

    private sealed class QueuedJob {
        abstract val transferId: String
        data class SendJob(
            override val transferId: String,
            val batch: SendBatch,
            val file: OutgoingFile
        ) : QueuedJob()
        data class ReceiveJob(
            override val transferId: String,
            val peer: PeerDevice,
            val item: RemoteFileItem,
            val token: String?
        ) : QueuedJob()
    }

    private val deviceId: String = prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("device_id", it).apply()
    }
    private val fingerprint: String = NetUtils.fingerprintOf(deviceId)
    private val appDownloadFolder: File = File(
        appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
        "ArcDrop"
    ).apply { mkdirs() }
    @Volatile
    private var downloadFolder: File = resolveInitialDownloadDir()
    @Volatile
    private var customTreeUri: Uri? = prefs.getString("download_tree_uri", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    private fun resolveInitialDownloadDir(): File {
        val saved = prefs.getString("download_dir", null)
        if (!saved.isNullOrBlank()) {
            val f = File(saved)
            if (runCatching { f.mkdirs(); f.exists() && f.canWrite() }.getOrDefault(false)) return f
        }
        return appDownloadFolder
    }

    private fun displayDownloadLocation(): String {
        val tree = customTreeUri
        if (tree != null) {
            return prefs.getString("download_tree_label", null) ?: (tree.lastPathSegment ?: tree.toString())
        }
        return downloadFolder.absolutePath
    }

    private val _state = MutableStateFlow(
        ArcDropState(
            deviceId = deviceId,
            deviceName = prefs.getString("device_name", null) ?: defaultName.ifBlank { Build.MODEL ?: "ArcDrop Device" },
            deviceType = deviceType,
            pin = prefs.getString("pin", null) ?: NetUtils.generatePin().also {
                prefs.edit().putString("pin", it).apply()
            },
            fingerprint = fingerprint,
            accepting = prefs.getBoolean("accepting", true),
            autoAccept = prefs.getBoolean("auto_accept", deviceType == DeviceType.TV),
            autoAcceptTrusted = prefs.getBoolean("auto_accept_trusted", true),
            themeMode = AppThemeMode.fromWire(prefs.getString("theme_mode", "dark")),
            downloadDir = displayDownloadLocation(),
            inbox = loadList("inbox_json"),
            history = loadList("history_json"),
            clipboard = loadList("clipboard_json")
        )
    )
    val state: StateFlow<ArcDropState> = _state.asStateFlow()

    private val server = ArcDropServer(object : ArcDropServer.Callbacks {
        override fun selfInfo(): DeviceInfo = buildSelfInfo()
        override fun currentPin(): String = _state.value.pin
        override fun isAutoAccept(): Boolean = _state.value.autoAccept
        override fun isAccepting(): Boolean = _state.value.accepting
        override fun isAuthorized(fromId: String?, pin: String?, token: String?, fromFingerprint: String?): Boolean {
            if (!pin.isNullOrBlank() && NetUtils.safeEqual(pin, _state.value.pin)) return true
            val trusted = fromId?.let { trustedMap[it] } ?: return false
            if (!token.isNullOrBlank() && NetUtils.safeEqual(token, trusted.token)) return true
            if (_state.value.autoAcceptTrusted) {
                if (fromFingerprint.isNullOrBlank() || trusted.fingerprint.isBlank() ||
                    NetUtils.safeEqual(fromFingerprint, trusted.fingerprint)) {
                    return true
                }
            }
            return false
        }

        override fun isTokenValid(token: String?): Boolean {
            if (token.isNullOrBlank()) return false
            return trustedMap.values.any { NetUtils.safeEqual(token, it.token) }
        }

        override fun onPairedDevice(
            id: String,
            name: String,
            type: String,
            platform: String,
            fingerprint: String,
            token: String
        ) {
            saveTrusted(TrustedDevice(id, name, type, platform, fingerprint, token))
            toast("Paired with $name")
        }

        override fun onFileSentViaDownload(item: InboxItem, remoteHost: String, receiverName: String?, receiverType: String?) {
            val matchedPeer = peersMap.values.firstOrNull { it.host == remoteHost }
            val resolvedName = receiverName?.takeIf { it.isNotBlank() } ?: matchedPeer?.name ?: remoteHost.ifBlank { "Nearby Device" }
            val resolvedType = receiverType?.takeIf { it.isNotBlank() } ?: matchedPeer?.type?.wire ?: DeviceType.MOBILE.wire
            val histId = UUID.randomUUID().toString()
            val cachedThumb = ThumbCache.cacheThumbnail(
                context = appContext,
                key = histId,
                fileName = item.name,
                mime = item.mime,
                path = item.path
            )
            val entry = HistoryEntry(
                id = histId,
                direction = "send",
                fileName = item.name,
                size = item.size,
                peerName = resolvedName,
                peerType = resolvedType,
                path = item.path,
                mime = item.mime,
                thumbPath = cachedThumb,
                sha256 = item.sha256,
                status = "completed",
                timestamp = System.currentTimeMillis()
            )
            _state.update { s ->
                val newHistory = (listOf(entry) + s.history).take(120)
                saveList("history_json", newHistory)
                s.copy(history = newHistory)
            }
        }

        override fun downloadDir(): File = downloadFolder

        override fun openUploadDestination(rawName: String, mime: String): ArcDropServer.UploadDestination {
            val safe = NetUtils.sanitizeFilename(rawName)
            val tree = customTreeUri
            if (tree != null) {
                val created = runCatching {
                    val parentDoc = if (DocumentsContract.isDocumentUri(appContext, tree)) {
                        tree
                    } else {
                        val docId = DocumentsContract.getTreeDocumentId(tree)
                        DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                    }
                    DocumentsContract.createDocument(appContext.contentResolver, parentDoc, mime, safe)
                }.getOrNull()
                if (created != null) {
                    val os: java.io.OutputStream? = appContext.contentResolver.openOutputStream(created)
                    if (os != null) {
                        val nonNullOs: java.io.OutputStream = os
                        return object : ArcDropServer.UploadDestination {
                            override val savedName: String = safe
                            override val savedPath: String = created.toString()
                            override val outputStream: java.io.OutputStream = nonNullOs
                            override fun commit() {}
                            override fun abort() {
                                runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, created) }
                            }
                        }
                    }
                }
            }
            val target = NetUtils.resolveUniqueFile(downloadFolder, safe)
            val part = File(target.parentFile, "${target.name}.part")
            val os = java.io.FileOutputStream(part)
            return object : ArcDropServer.UploadDestination {
                override val savedName = target.name
                override val savedPath = target.absolutePath
                override val outputStream = os
                override fun commit() {
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                }
                override fun abort() {
                    part.delete()
                }
            }
        }

        override fun inboxItems(): List<InboxItem> = _state.value.inbox

        override fun remoteCatalogItems(): List<RemoteFileItem> {
            val out = mutableListOf<RemoteFileItem>()
            val seenNames = HashSet<String>()
            // 1. Always include ArcDrop inbox & manually shared files first
            for (it in _state.value.inbox) {
                val key = "${it.name}:${it.size}"
                if (seenNames.add(key)) {
                    out.add(
                        RemoteFileItem(
                            id = it.id,
                            name = it.name,
                            size = it.size,
                            mime = it.mime,
                            sha256 = it.sha256,
                            fromName = it.fromName,
                            receivedAt = it.receivedAt,
                            hasThumb = ThumbCache.supportsThumb(it.name, it.mime)
                        )
                    )
                }
            }
            // 2. On TV, automatically include photos, videos, audio, and Downloads on the TV
            if (deviceType == DeviceType.TV) {
                val scanned = scanTvDeviceFiles(120)
                for (rf in scanned) {
                    val key = "${rf.name}:${rf.size}"
                    if (seenNames.add(key)) {
                        out.add(rf)
                    }
                }
            }
            return out.take(150)
        }

        override fun openDownloadStream(id: String): Pair<InboxItem, java.io.InputStream>? {
            val item = _state.value.inbox.firstOrNull { it.id == id }
            if (item != null) {
                val sharedUri = sharedUrisById[id]
                if (sharedUri != null) {
                    val stream = runCatching { appContext.contentResolver.openInputStream(sharedUri) }.getOrNull() ?: return null
                    return item to stream
                }
                if (item.path.startsWith("content://")) {
                    val stream = runCatching { appContext.contentResolver.openInputStream(Uri.parse(item.path)) }.getOrNull() ?: return null
                    return item to stream
                }
                val file = File(item.path)
                if (!file.exists()) return null
                return item to java.io.FileInputStream(file)
            }
            val media = mediaCatalogMap[id] ?: return null
            val (meta, uri) = media
            if (uri != null) {
                val stream = runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull() ?: return null
                return meta to stream
            }
            val file = File(meta.path)
            if (!file.exists()) return null
            return meta to java.io.FileInputStream(file)
        }

        override fun loadThumbnailBytes(id: String): ByteArray? {
            val inbox = _state.value.inbox.firstOrNull { it.id == id }
            if (inbox != null) {
                val uri = sharedUrisById[id] ?: if (inbox.path.startsWith("content://")) Uri.parse(inbox.path) else null
                return createJpegThumb(inbox.name, inbox.path, uri, inbox.mime)
            }
            val media = mediaCatalogMap[id] ?: return null
            return createJpegThumb(media.first.name, media.first.path, media.second, media.first.mime)
        }

        override fun onSessionCreated(session: IncomingSession, autoAccepted: Boolean) {
            if (autoAccepted) {
                enqueueIncomingPreview(session)
            } else {
                pendingQueue.add(session)
                _state.update { it.copy(pendingRequest = pendingQueue.peek()) }
            }
        }

        override fun onSessionCompleted(session: IncomingSession) {
            val prefix = "in-${session.sessionId}-"
            val now = System.currentTimeMillis()
            var changed = false
            transfersMap.entries.forEach { (id, t) ->
                if (id.startsWith(prefix) && t.status == "queued") {
                    transfersMap[id] = t.copy(
                        status = "cancelled",
                        error = "Skipped",
                        updatedAt = now
                    )
                    changed = true
                }
            }
            if (changed) publishTransfers()
            toast("Received ${session.receivedCount} file(s) from ${session.fromName}")
        }

        override fun onTransferProgress(progress: TransferProgress) {
            transfersMap[progress.id] = progress
            publishTransfers()
        }

        override fun onFileReceived(item: InboxItem) {
            val cachedThumb = ThumbCache.cacheThumbnail(
                context = appContext,
                key = item.id,
                fileName = item.name,
                mime = item.mime,
                path = item.path
            )
            _state.update { s ->
                val newInbox = (listOf(item) + s.inbox).take(200)
                val newHistory = (listOf(
                    HistoryEntry(
                        id = item.id,
                        direction = "receive",
                        fileName = item.name,
                        size = item.size,
                        peerName = item.fromName,
                        peerType = item.fromType,
                        path = item.path,
                        mime = item.mime,
                        thumbPath = cachedThumb,
                        sha256 = item.sha256,
                        status = "completed",
                        timestamp = item.receivedAt
                    )
                ) + s.history).take(120)
                saveList("inbox_json", newInbox)
                saveList("history_json", newHistory)
                s.copy(inbox = newInbox, history = newHistory)
            }
        }

        override fun onClipboardReceived(item: ClipboardItem) {
            val normalized = item.copy(direction = "receive")
            _state.update { s ->
                val newClip = (listOf(normalized) + s.clipboard).take(80)
                saveList("clipboard_json", newClip)
                s.copy(clipboard = newClip, latestToast = ToastEvent(message = "Text received from ${normalized.fromName}"))
            }
        }
    })

    private val discovery = LanDiscovery(
        context = appContext,
        selfProvider = { buildSelfInfo() },
        isTrusted = { trustedMap.containsKey(it) },
        onPeerSeen = { peer ->
            knownHostsMap[peer.id] = peer.host to peer.port
            saveKnownHosts()
            peersMap[peer.id] = peer.copy(trusted = trustedMap.containsKey(peer.id))
            publishPeers()
        },
        onPeerBye = { id ->
            peersMap.remove(id)
            publishPeers()
        }
    )

    private var started = false

    init {
        loadList<TrustedDevice>("trusted_json").forEach { trustedMap[it.id] = it }
        loadKnownHosts()
        _state.update { it.copy(trustedDevices = trustedMap.values.toList()) }
        startQueueWorker()
        startKeepAliveWatcher()
    }

    private fun loadKnownHosts() {
        val raw = prefs.getString("known_hosts_json", null) ?: return
        runCatching {
            val type = TypeToken.getParameterized(Map::class.java, String::class.java, String::class.java).type
            val map = gson.fromJson<Map<String, String>>(raw, type) ?: return
            map.forEach { (id, hp) ->
                val parts = hp.split(":")
                val port = parts.getOrNull(1)?.toIntOrNull() ?: NetUtils.DEFAULT_HTTP_PORT
                if (parts[0].isNotBlank()) knownHostsMap[id] = parts[0] to port
            }
        }
    }

    private fun saveKnownHosts() {
        runCatching {
            val map = knownHostsMap.entries.take(20).associate { it.key to "${it.value.first}:${it.value.second}" }
            prefs.edit().putString("known_hosts_json", gson.toJson(map)).apply()
        }
    }

    fun setAppInForeground(foreground: Boolean) {
        appInForeground = foreground
        keepAliveUntilMs = System.currentTimeMillis() + ArcDropTransferService.KEEP_ALIVE_MS
        if (foreground) {
            discovery.triggerDiscover()
        }
        syncBackgroundKeepAlive()
    }

    private fun startKeepAliveWatcher() {
        scope.launch {
            while (true) {
                delay(15_000L)
                syncBackgroundKeepAlive()
            }
        }
    }

    private fun acquireSilentLocks() {
        runCatching {
            if (bgWakeLock == null) {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                bgWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arcdrop:bg_keepalive").apply {
                    setReferenceCounted(false)
                }
            }
            bgWakeLock?.acquire(7 * 60 * 1000L)
        }
        runCatching {
            if (bgWifiLock == null) {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                bgWifiLock = wm.createWifiLock(mode, "arcdrop:bg_wifi").apply {
                    setReferenceCounted(false)
                }
            }
            if (bgWifiLock?.isHeld == false) bgWifiLock?.acquire()
        }
    }

    private fun releaseSilentLocks() {
        runCatching { if (bgWakeLock?.isHeld == true) bgWakeLock?.release() }
        runCatching { if (bgWifiLock?.isHeld == true) bgWifiLock?.release() }
    }

    private fun syncBackgroundKeepAlive() {
        val list = _state.value.transfers
        val activeItems = list.filter { it.status == "active" }
        val queuedCount = list.count { it.status == "queued" }
        val isTransferring = activeItems.isNotEmpty() || queuedCount > 0
        val now = System.currentTimeMillis()
        if (isTransferring || appInForeground) {
            keepAliveUntilMs = now + ArcDropTransferService.KEEP_ALIVE_MS
        }
        // Only show the visible foreground notification while transferring/queued!
        ArcDropTransferService.syncTransfers(
            context = appContext,
            active = activeItems.firstOrNull(),
            queuedCount = queuedCount,
            activeCount = activeItems.size
        )
        // Silently hold CPU + Wi-Fi lock for 6+ minutes after locking/backgrounding (no permanent idle notification!)
        if (!isTransferring && (appInForeground || now < keepAliveUntilMs)) {
            acquireSilentLocks()
        } else if (!isTransferring && now >= keepAliveUntilMs) {
            releaseSilentLocks()
        }
    }

    private fun startQueueWorker() {
        scope.launch {
            for (job in queueChannel) {
                if (cancelledQueuedIds.remove(job.transferId)) {
                    if (job is QueuedJob.SendJob) {
                        finishBatchSlot(job.batch)
                    }
                    continue
                }
                when (job) {
                    is QueuedJob.SendJob -> executeSendJob(job)
                    is QueuedJob.ReceiveJob -> executeReceiveJob(job)
                }
            }
        }
    }

    private suspend fun executeSendJob(job: QueuedJob.SendJob) {
        val batch = job.batch
        val peer = batch.peer
        val file = job.file
        try {
            if (batch.failedReason != null) {
                transfersMap[job.transferId] = TransferProgress(
                    id = job.transferId,
                    direction = "send",
                    peerName = peer.name,
                    peerType = peer.type,
                    fileName = file.name,
                    totalBytes = file.size,
                    transferredBytes = 0,
                    speedBps = 0,
                    progress = 0f,
                    status = "failed",
                    error = batch.failedReason,
                    retryAvailable = true,
                    updatedAt = System.currentTimeMillis()
                )
                publishTransfers()
                recordSendHistory(peer, file, "", "failed")
                return
            }
            val session = batch.session ?: run {
                val created = client.openSendSession(peer, buildSelfInfo(), batch.files, batch.token)
                created.pairedToken?.takeIf { it.isNotBlank() }?.let { tok ->
                    saveTrusted(
                        TrustedDevice(
                            id = peer.id,
                            name = peer.name,
                            type = peer.type.wire,
                            platform = peer.platform,
                            fingerprint = peer.fingerprint.ifEmpty { NetUtils.fingerprintOf(peer.id) },
                            token = tok
                        )
                    )
                }
                batch.session = created
                created
            }
            // Check again in case user cancelled while waiting for handshake approval
            if (cancelledQueuedIds.remove(job.transferId)) {
                return
            }
            val res = client.uploadSingleFile(peer, session, file, job.transferId) { prog ->
                transfersMap[prog.id] = prog
                publishTransfers(force = prog.status != "active")
            }
            if (res.ok) batch.okCount.incrementAndGet()
            val status = if (res.ok) "completed" else if (res.cancelled) "cancelled" else "failed"
            recordSendHistory(peer, file, res.sha256, status)
        } catch (e: Exception) {
            val reason = e.message ?: "Send failed"
            if (batch.session == null) {
                batch.failedReason = reason
                toast(reason, isError = true)
            }
            transfersMap[job.transferId] = TransferProgress(
                id = job.transferId,
                direction = "send",
                peerName = peer.name,
                peerType = peer.type,
                fileName = file.name,
                totalBytes = file.size,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "failed",
                error = reason,
                retryAvailable = true,
                updatedAt = System.currentTimeMillis()
            )
            publishTransfers()
            recordSendHistory(peer, file, "", "failed")
        } finally {
            finishBatchSlot(batch)
        }
    }

    private suspend fun finishBatchSlot(batch: SendBatch) {
        if (batch.remaining.decrementAndGet() == 0) {
            val sess = batch.session
            if (sess != null) {
                client.completeSendSession(batch.peer, sess.sessionId)
            }
            val ok = batch.okCount.get()
            val total = batch.files.size
            if (batch.failedReason == null && total > 0) {
                if (ok == total) {
                    toast("Sent $ok file(s) to ${batch.peer.name}")
                } else {
                    toast("Sent $ok / $total — tap Resend on stopped file(s)", isError = true)
                }
            }
        }
    }

    private fun recordSendHistory(peer: PeerDevice, file: OutgoingFile, sha256: String, status: String) {
        val histId = UUID.randomUUID().toString()
        val pathStr = file.file?.absolutePath ?: (file.uri?.toString().orEmpty())
        val cachedThumb = ThumbCache.cacheThumbnail(
            context = appContext,
            key = histId,
            fileName = file.name,
            mime = file.mime,
            path = pathStr,
            uri = file.uri
        )
        val entry = HistoryEntry(
            id = histId,
            direction = "send",
            fileName = file.name,
            size = file.size,
            peerName = peer.name,
            peerType = peer.type.wire,
            path = pathStr,
            mime = file.mime,
            thumbPath = cachedThumb,
            sha256 = sha256,
            status = status,
            timestamp = System.currentTimeMillis()
        )
        _state.update { s ->
            val newHistory = (listOf(entry) + s.history).take(120)
            saveList("history_json", newHistory)
            s.copy(history = newHistory)
        }
    }

    private suspend fun executeReceiveJob(job: QueuedJob.ReceiveJob) {
        try {
            val saved = client.downloadPeerFile(
                peer = job.peer,
                item = job.item,
                downloadDir = downloadFolder,
                customTreeUri = customTreeUri,
                token = job.token,
                self = buildSelfInfo(),
                onTransferRegistered = { tid -> pullRetryMap[tid] = job.peer to job.item },
                transferId = job.transferId
            ) { prog ->
                transfersMap[prog.id] = prog
                publishTransfers(force = prog.status != "active")
            }
            val cachedThumb = ThumbCache.cacheThumbnail(
                context = appContext,
                key = saved.id,
                fileName = saved.name,
                mime = saved.mime,
                path = saved.path
            )
            _state.update { s ->
                val newInbox = (listOf(saved) + s.inbox).take(200)
                val newHistory = (listOf(
                    HistoryEntry(
                        id = saved.id,
                        direction = "receive",
                        fileName = saved.name,
                        size = saved.size,
                        peerName = job.peer.name,
                        peerType = job.peer.type.wire,
                        path = saved.path,
                        mime = saved.mime,
                        thumbPath = cachedThumb,
                        sha256 = saved.sha256,
                        status = "completed",
                        timestamp = saved.receivedAt
                    )
                ) + s.history).take(120)
                saveList("inbox_json", newInbox)
                saveList("history_json", newHistory)
                s.copy(inbox = newInbox, history = newHistory)
            }
        } catch (e: Exception) {
            // downloadPeerFile already emitted failed/cancelled TransferProgress
        }
    }

    fun start() {
        if (started) return
        started = true
        scope.launch {
            val port = server.start(NetUtils.DEFAULT_HTTP_PORT)
            val ip = NetUtils.getPrimaryIp()
            _state.update {
                it.copy(
                    host = ip,
                    port = port,
                    serverReady = true,
                    pairUri = NetUtils.buildPairUri(ip, port, deviceId, it.pin, it.deviceName, deviceType, fingerprint)
                )
            }
            discovery.start()
            var tick = 0
            while (started) {
                delay(3000)
                tick++
                val now = System.currentTimeMillis()
                var changed = false
                val it = peersMap.entries.iterator()
                while (it.hasNext()) {
                    val p = it.next().value
                    if (!p.manual && now - p.lastSeen > 35_000L) {
                        it.remove()
                        changed = true
                    }
                }
                if (changed) publishPeers()
                val curIp = NetUtils.getPrimaryIp()
                if (curIp != _state.value.host) {
                    refreshSelfNetwork(curIp)
                    discovery.triggerDiscover()
                }
                // Direct unicast HTTP ping every ~6s keeps devices paired even if router/hotspot drops UDP multicast
                if (tick % 2 == 0) {
                    knownHostsMap.values.take(6).forEach { (host, port) ->
                        scope.launch {
                            runCatching {
                                val probed = client.probeHost(host, port)
                                if (probed.id != deviceId) {
                                    peersMap[probed.id] = probed.copy(
                                        trusted = trustedMap.containsKey(probed.id),
                                        manual = false,
                                        lastSeen = System.currentTimeMillis()
                                    )
                                    publishPeers()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        started = false
        discovery.stop()
        server.stop()
    }

    fun triggerDiscovery() {
        discovery.triggerDiscover()
        toast("Scanning Wi-Fi for devices…")
    }

    fun buildSelfInfo(): DeviceInfo {
        val s = _state.value
        return DeviceInfo(
            proto = NetUtils.PROTO,
            id = deviceId,
            name = s.deviceName,
            type = deviceType.wire,
            platform = platformName,
            port = server.boundPort,
            host = s.host,
            fingerprint = fingerprint,
            accepting = s.accepting,
            autoAccept = s.autoAccept
        )
    }

    private fun refreshSelfNetwork(ip: String = NetUtils.getPrimaryIp()) {
        _state.update {
            it.copy(
                host = ip,
                pairUri = NetUtils.buildPairUri(ip, server.boundPort, deviceId, it.pin, it.deviceName, deviceType, fingerprint)
            )
        }
    }

    fun updateDeviceName(name: String) {
        val clean = name.trim().take(48)
        if (clean.isEmpty()) return
        prefs.edit().putString("device_name", clean).apply()
        _state.update {
            it.copy(
                deviceName = clean,
                pairUri = NetUtils.buildPairUri(it.host, server.boundPort, deviceId, it.pin, clean, deviceType, fingerprint)
            )
        }
        discovery.sendAnnounce()
        toast("Name updated to $clean")
    }

    fun setAccepting(accepting: Boolean) {
        prefs.edit().putBoolean("accepting", accepting).apply()
        _state.update { it.copy(accepting = accepting) }
        discovery.sendAnnounce()
    }

    fun setAutoAccept(autoAccept: Boolean) {
        prefs.edit().putBoolean("auto_accept", autoAccept).apply()
        _state.update { it.copy(autoAccept = autoAccept) }
    }

    fun setAutoAcceptTrusted(autoAcceptTrusted: Boolean) {
        prefs.edit().putBoolean("auto_accept_trusted", autoAcceptTrusted).apply()
        _state.update { it.copy(autoAcceptTrusted = autoAcceptTrusted) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString("theme_mode", mode.wire).apply()
        _state.update { it.copy(themeMode = mode) }
    }

    fun setDownloadDir(usePublicDownloads: Boolean) {
        customTreeUri = null
        prefs.edit().remove("download_tree_uri").remove("download_tree_label").apply()
        val target = if (usePublicDownloads) {
            val pub = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ArcDrop")
            val ok = runCatching { pub.mkdirs(); pub.exists() && pub.canWrite() }.getOrDefault(false)
            if (ok) pub else {
                toast("Public Downloads not writable — keeping App folder (use Choose Folder)", isError = true)
                appDownloadFolder
            }
        } else {
            appDownloadFolder
        }
        downloadFolder = target
        prefs.edit().putString("download_dir", target.absolutePath).apply()
        _state.update { it.copy(downloadDir = target.absolutePath) }
        toast("Download folder: ${target.absolutePath}")
    }

    fun setCustomDownloadTree(treeUri: Uri) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            appContext.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
        val baseLabel = runCatching {
            DocumentsContract.getTreeDocumentId(treeUri).replace(':', '/')
        }.getOrDefault(treeUri.lastPathSegment ?: "Selected")

        // Automatically reuse or create an "ArcDrop" subfolder inside the chosen folder (without nesting ArcDrop/ArcDrop)
        val alreadyArcDrop = baseLabel.endsWith("/ArcDrop", ignoreCase = true) || baseLabel.equals("ArcDrop", ignoreCase = true)
        val effectiveUri = if (alreadyArcDrop) treeUri else (findOrCreateArcDropChild(treeUri) ?: treeUri)
        val finalLabel = if (alreadyArcDrop) baseLabel else "${baseLabel.trimEnd('/')}/ArcDrop"

        customTreeUri = effectiveUri
        prefs.edit()
            .putString("download_tree_uri", effectiveUri.toString())
            .putString("download_tree_label", finalLabel)
            .apply()
        _state.update { it.copy(downloadDir = finalLabel) }
        toast("Saving received files to: $finalLabel")
    }

    private fun findOrCreateArcDropChild(treeUri: Uri): Uri? = runCatching {
        val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: continue
                if (name.equals("ArcDrop", ignoreCase = true) && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val existingId = c.getString(0)
                    return@runCatching DocumentsContract.buildDocumentUriUsingTree(treeUri, existingId)
                }
            }
        }
        val parentDoc = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        DocumentsContract.createDocument(appContext.contentResolver, parentDoc, DocumentsContract.Document.MIME_TYPE_DIR, "ArcDrop")
    }.getOrNull()

    fun fetchPeerThumb(peer: PeerDevice, id: String, onDone: (ByteArray?) -> Unit) {
        scope.launch {
            val bytes = client.fetchThumbnailBytes(peer, id, trustedMap[peer.id]?.token)
            withContext(Dispatchers.Main) { onDone(bytes) }
        }
    }

    private fun scanTvDeviceFiles(maxItems: Int): List<RemoteFileItem> {
        val list = mutableListOf<RemoteFileItem>()
        // Scan MediaStore.Files for images, videos, audio, PDFs, APKs, docs, zips
        runCatching {
            val collection = MediaStore.Files.getContentUri("external")
            val proj = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
            val sort = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            appContext.contentResolver.query(collection, proj, "${MediaStore.Files.FileColumns.SIZE} > 0", null, sort)?.use { c ->
                while (c.moveToNext() && list.size < maxItems) {
                    val rowId = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    val size = c.getLong(2)
                    val mime = c.getString(3) ?: NetUtils.guessMime(name)
                    val modified = c.getLong(4) * 1000L
                    val mediaType = c.getInt(5)
                    val contentUri = when (mediaType) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId)
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rowId)
                        MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> android.content.ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, rowId)
                        else -> android.content.ContentUris.withAppendedId(collection, rowId)
                    }
                    val id = "tvmedia-$rowId"
                    val item = InboxItem(
                        id = id,
                        name = NetUtils.sanitizeFilename(name),
                        size = size,
                        mime = mime,
                        sha256 = "",
                        path = contentUri.toString(),
                        fromName = _state.value.deviceName,
                        fromType = DeviceType.TV.wire,
                        receivedAt = modified
                    )
                    mediaCatalogMap[id] = item to contentUri
                    list.add(
                        RemoteFileItem(
                            id = id,
                            name = item.name,
                            size = size,
                            mime = mime,
                            fromName = item.fromName,
                            receivedAt = modified,
                            hasThumb = ThumbCache.supportsThumb(item.name, mime)
                        )
                    )
                }
            }
        }
        // Also check readable files directly inside public Downloads folder
        runCatching {
            val pubDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (pubDl.exists() && pubDl.isDirectory) {
                pubDl.listFiles()?.filter { it.isFile && it.canRead() && !it.name.startsWith(".") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(40)
                    ?.forEach { f ->
                        if (list.size < maxItems) {
                            val id = "tvdl-${f.name}-${f.length()}"
                            val mime = NetUtils.guessMime(f.name)
                            val item = InboxItem(
                                id = id,
                                name = NetUtils.sanitizeFilename(f.name),
                                size = f.length(),
                                mime = mime,
                                sha256 = "",
                                path = f.absolutePath,
                                fromName = _state.value.deviceName,
                                fromType = DeviceType.TV.wire,
                                receivedAt = f.lastModified()
                            )
                            mediaCatalogMap[id] = item to null
                            list.add(
                                RemoteFileItem(
                                    id = id,
                                    name = item.name,
                                    size = item.size,
                                    mime = mime,
                                    fromName = item.fromName,
                                    receivedAt = item.receivedAt,
                                    hasThumb = ThumbCache.supportsThumb(item.name, mime)
                                )
                            )
                        }
                    }
            }
        }
        return list
    }

    private fun createJpegThumb(fileName: String, path: String, uri: Uri?, mime: String): ByteArray? =
        ThumbCache.createJpegBytes(
            context = appContext,
            fileName = fileName,
            mime = mime,
            path = path,
            uri = uri,
            maxPx = 180
        )

    fun deleteHistoryEntry(id: String) {
        _state.update { s ->
            val updated = s.history.filterNot { it.id == id }
            saveList("history_json", updated)
            s.copy(history = updated)
        }
    }

    fun cancelTransfer(transferId: String) {
        val prev = transfersMap[transferId]
        if (prev?.status == "queued") {
            cancelledQueuedIds.add(transferId)
            if (transferId.startsWith("in-")) {
                server.cancelQueuedUpload(transferId)
            }
            transfersMap[transferId] = prev.copy(
                status = "cancelled",
                error = "Cancelled",
                retryAvailable = sendRetryMap.containsKey(transferId) || pullRetryMap.containsKey(transferId),
                updatedAt = System.currentTimeMillis()
            )
            publishTransfers()
            return
        }
        if (!client.cancelTransfer(transferId)) {
            server.cancelUpload(transferId)
        }
        transfersMap[transferId]?.let { cur ->
            if (cur.status == "active" || cur.status == "queued") {
                transfersMap[transferId] = cur.copy(
                    status = "cancelled",
                    error = "Cancelled",
                    retryAvailable = sendRetryMap.containsKey(transferId) || pullRetryMap.containsKey(transferId),
                    updatedAt = System.currentTimeMillis()
                )
                publishTransfers()
            }
        }
    }

    fun cancelAllTransfers() {
        val now = System.currentTimeMillis()
        transfersMap.entries.forEach { (id, t) ->
            if (t.status == "queued") {
                cancelledQueuedIds.add(id)
                if (id.startsWith("in-")) {
                    server.cancelQueuedUpload(id)
                }
                transfersMap[id] = t.copy(
                    status = "cancelled",
                    error = "Cancelled",
                    retryAvailable = sendRetryMap.containsKey(id) || pullRetryMap.containsKey(id),
                    updatedAt = now
                )
            }
        }
        client.cancelAll()
        server.cancelAllUploads()
        transfersMap.entries.forEach { (id, t) ->
            if (t.status == "active") {
                transfersMap[id] = t.copy(
                    status = "cancelled",
                    error = "Cancelled",
                    retryAvailable = sendRetryMap.containsKey(id) || pullRetryMap.containsKey(id),
                    updatedAt = now
                )
            }
        }
        publishTransfers()
        toast("Cancelled active & queued transfers")
    }

    fun retryTransfer(transferId: String) {
        sendRetryMap[transferId]?.let { (peer, file) ->
            transfersMap.remove(transferId)
            transferSeqMap.remove(transferId)
            cancelledQueuedIds.remove(transferId)
            publishTransfers()
            enqueueSendOutgoing(peer, listOf(file))
            return
        }
        pullRetryMap[transferId]?.let { (peer, item) ->
            transfersMap.remove(transferId)
            transferSeqMap.remove(transferId)
            cancelledQueuedIds.remove(transferId)
            publishTransfers()
            receiveFilesFromPeer(peer, listOf(item))
            return
        }
        toast("Original file is no longer available to resend", isError = true)
    }

    fun retryAllFailed() {
        val retryIds = transfersMap.values
            .filter { (it.status == "failed" || it.status == "cancelled") && it.retryAvailable }
            .map { it.id }
        if (retryIds.isEmpty()) return
        val sends = retryIds.mapNotNull { sendRetryMap[it] }
        val pulls = retryIds.mapNotNull { pullRetryMap[it] }
        retryIds.forEach {
            transfersMap.remove(it)
            transferSeqMap.remove(it)
            cancelledQueuedIds.remove(it)
        }
        publishTransfers()
        sends.groupBy { it.first.id }.values.forEach { group ->
            val peer = group.first().first
            val files = group.map { it.second }
            enqueueSendOutgoing(peer, files)
        }
        pulls.groupBy { it.first.id }.values.forEach { group ->
            val peer = group.first().first
            val items = group.map { it.second }
            receiveFilesFromPeer(peer, items)
        }
    }

    fun addSharedFilesFromDevice(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            var added = 0
            val newItems = mutableListOf<InboxItem>()
            val now = System.currentTimeMillis()
            for (uri in uris) {
                val info = client.describeUri(uri)
                // Copy into local ArcDrop folder so Mobile/Desktop can download reliably even after restart
                val target = NetUtils.resolveUniqueFile(downloadFolder, info.name)
                val copied = runCatching {
                    appContext.contentResolver.openInputStream(uri)?.use { ins ->
                        java.io.BufferedOutputStream(java.io.FileOutputStream(target), 512 * 1024).use { out ->
                            ins.copyTo(out, 256 * 1024)
                        }
                    } ?: return@runCatching false
                    true
                }.getOrDefault(false)
                val id = UUID.randomUUID().toString()
                if (copied) {
                    newItems.add(
                        InboxItem(
                            id = id,
                            name = target.name,
                            size = target.length(),
                            mime = info.mime,
                            sha256 = "",
                            path = target.absolutePath,
                            fromName = "Shared from ${_state.value.deviceName}",
                            fromType = deviceType.wire,
                            receivedAt = now
                        )
                    )
                    added++
                } else {
                    sharedUrisById[id] = uri
                    newItems.add(
                        InboxItem(
                            id = id,
                            name = info.name,
                            size = info.size,
                            mime = info.mime,
                            sha256 = "",
                            path = uri.toString(),
                            fromName = "Shared from ${_state.value.deviceName}",
                            fromType = deviceType.wire,
                            receivedAt = now
                        )
                    )
                    added++
                }
            }
            if (newItems.isNotEmpty()) {
                _state.update { s ->
                    val merged = (newItems + s.inbox).take(200)
                    saveList("inbox_json", merged)
                    s.copy(inbox = merged)
                }
                toast("Added $added file(s) ready to receive on Mobile/PC")
            }
        }
    }

    fun fetchPeerFiles(peer: PeerDevice, onDone: (Result<List<RemoteFileItem>>) -> Unit) {
        scope.launch {
            val res = runCatching {
                client.listPeerFiles(peer, trustedMap[peer.id]?.token)
            }
            withContext(Dispatchers.Main) { onDone(res) }
        }
    }

    fun receiveFilesFromPeer(peer: PeerDevice, items: List<RemoteFileItem>, onDone: (Result<Int>) -> Unit = {}) {
        if (items.isEmpty()) return
        val token = trustedMap[peer.id]?.token
        val now = System.currentTimeMillis()
        for (rf in items) {
            val tid = "pull-${UUID.randomUUID()}"
            pullRetryMap[tid] = peer to rf
            transferSeqMap[tid] = transferSeq.incrementAndGet()
            transfersMap[tid] = TransferProgress(
                id = tid,
                direction = "receive",
                peerName = peer.name,
                peerType = peer.type,
                fileName = rf.name,
                totalBytes = rf.size,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "queued",
                retryAvailable = true,
                updatedAt = now
            )
            queueChannel.trySend(QueuedJob.ReceiveJob(tid, peer, rf, token))
        }
        publishTransfers()
        toast("Queued ${items.size} file(s) from ${peer.name}")
        onDone(Result.success(items.size))
    }

    fun rotatePin() {
        val newPin = NetUtils.generatePin()
        prefs.edit().putString("pin", newPin).apply()
        _state.update {
            it.copy(
                pin = newPin,
                pairUri = NetUtils.buildPairUri(it.host, server.boundPort, deviceId, newPin, it.deviceName, deviceType, fingerprint)
            )
        }
        toast("Pairing PIN rotated")
    }

    fun removeTrusted(id: String) {
        trustedMap.remove(id)
        saveList("trusted_json", trustedMap.values.toList())
        peersMap[id]?.let { peersMap[id] = it.copy(trusted = false) }
        _state.update { it.copy(trustedDevices = trustedMap.values.toList()) }
        publishPeers()
    }

    fun clearHistory() {
        saveList<HistoryEntry>("history_json", emptyList())
        _state.update { it.copy(history = emptyList()) }
    }

    fun clearClipboard() {
        saveList<ClipboardItem>("clipboard_json", emptyList())
        _state.update { it.copy(clipboard = emptyList()) }
    }

    fun deleteClipboardItem(id: String) {
        _state.update { s ->
            val updated = s.clipboard.filterNot { it.id == id }
            saveList("clipboard_json", updated)
            s.copy(clipboard = updated)
        }
    }

    private fun enqueueIncomingPreview(session: IncomingSession) {
        val now = System.currentTimeMillis()
        for (f in session.files) {
            val tid = "in-${session.sessionId}-${f.id}"
            if (transfersMap.containsKey(tid)) continue
            transferSeqMap[tid] = transferSeq.incrementAndGet()
            transfersMap[tid] = TransferProgress(
                id = tid,
                direction = "receive",
                peerName = session.fromName,
                peerType = session.fromType,
                fileName = f.name,
                totalBytes = f.size,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "queued",
                retryAvailable = false,
                updatedAt = now
            )
        }
        publishTransfers()
    }

    fun respondToPending(accept: Boolean, trustSender: Boolean) {
        val current = pendingQueue.poll() ?: return
        val newToken = if (accept && trustSender) {
            trustedMap[current.fromId]?.token ?: NetUtils.generateToken()
        } else null
        server.respondToSession(current.sessionId, accept, newToken)
        if (accept) {
            enqueueIncomingPreview(current)
        }
        if (accept && trustSender && newToken != null) {
            saveTrusted(
                TrustedDevice(
                    id = current.fromId,
                    name = current.fromName,
                    type = current.fromType.wire,
                    platform = current.fromPlatform,
                    fingerprint = current.fromFingerprint.ifEmpty { NetUtils.fingerprintOf(current.fromId) },
                    token = newToken
                )
            )
        }
        _state.update { it.copy(pendingRequest = pendingQueue.peek()) }
    }

    fun pairByUriOrManual(
        host: String,
        port: Int,
        pin: String,
        onDone: (Result<PeerDevice>) -> Unit = {}
    ) {
        scope.launch {
            val result = runCatching {
                val res = client.pairWithHost(host.trim(), port, pin.trim(), buildSelfInfo())
                saveTrusted(
                    TrustedDevice(
                        id = res.peer.id,
                        name = res.peer.name,
                        type = res.peer.type.wire,
                        platform = res.peer.platform,
                        fingerprint = res.peer.fingerprint,
                        token = res.token
                    )
                )
                peersMap[res.peer.id] = res.peer
                publishPeers()
                toast("Connected to ${res.peer.name}")
                res.peer
            }
            if (result.isFailure) {
                toast(result.exceptionOrNull()?.message ?: "Pairing failed", isError = true)
            }
            withContext(Dispatchers.Main) { onDone(result) }
        }
    }

    fun clearTransfers() {
        val removed = transfersMap.entries.filter { it.value.status != "active" && it.value.status != "queued" }.map { it.key }
        removed.forEach {
            transfersMap.remove(it)
            transferSeqMap.remove(it)
        }
        publishTransfers()
    }

    fun sendUris(peer: PeerDevice, uris: List<Uri>, onDone: (Result<Unit>) -> Unit = {}) {
        if (uris.isEmpty()) return
        scope.launch {
            val result = runCatching {
                uris.forEach { uri ->
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                val outgoing = uris.map { client.describeUri(it) }
                enqueueSendOutgoing(peer, outgoing)
            }
            withContext(Dispatchers.Main) { onDone(result) }
        }
    }

    fun sendFiles(peer: PeerDevice, files: List<File>, onDone: (Result<Unit>) -> Unit = {}) {
        if (files.isEmpty()) return
        scope.launch {
            val result = runCatching {
                val outgoing = files.filter { it.exists() && it.isFile }.map {
                    val safe = NetUtils.sanitizeFilename(it.name)
                    OutgoingFile(name = safe, size = it.length(), mime = NetUtils.guessMime(safe), file = it)
                }
                enqueueSendOutgoing(peer, outgoing)
            }
            withContext(Dispatchers.Main) { onDone(result) }
        }
    }

    private fun enqueueSendOutgoing(peer: PeerDevice, outgoing: List<OutgoingFile>) {
        if (outgoing.isEmpty()) throw IllegalStateException("No readable files selected")
        val token = trustedMap[peer.id]?.token
        val batchId = UUID.randomUUID().toString()
        val batch = SendBatch(
            peer = peer,
            files = outgoing,
            token = token,
            remaining = AtomicInteger(outgoing.size)
        )
        val now = System.currentTimeMillis()
        val wasBusy = transfersMap.values.any { it.status == "active" || it.status == "queued" }
        for (f in outgoing) {
            val tid = "out-$batchId-${f.id}"
            sendRetryMap[tid] = peer to f
            transferSeqMap[tid] = transferSeq.incrementAndGet()
            transfersMap[tid] = TransferProgress(
                id = tid,
                direction = "send",
                peerName = peer.name,
                peerType = peer.type,
                fileName = f.name,
                totalBytes = f.size,
                transferredBytes = 0,
                speedBps = 0,
                progress = 0f,
                status = "queued",
                retryAvailable = true,
                updatedAt = now
            )
            queueChannel.trySend(QueuedJob.SendJob(tid, batch, f))
        }
        publishTransfers()
        if (wasBusy) {
            toast("Added ${outgoing.size} file(s) to queue for ${peer.name}")
        } else {
            toast("Sending ${outgoing.size} file(s) to ${peer.name} (1 at a time)…")
        }
    }

    fun sendClipboard(peer: PeerDevice, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        scope.launch {
            runCatching {
                client.sendClipboard(peer, buildSelfInfo(), clean, trustedMap[peer.id]?.token)
            }.onSuccess {
                val sentItem = ClipboardItem(
                    id = UUID.randomUUID().toString(),
                    text = clean.take(16_000),
                    fromName = peer.name,
                    fromType = peer.type.wire,
                    isUrl = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(clean),
                    receivedAt = System.currentTimeMillis(),
                    direction = "send"
                )
                _state.update { s ->
                    val newClip = (listOf(sentItem) + s.clipboard).take(80)
                    saveList("clipboard_json", newClip)
                    s.copy(clipboard = newClip)
                }
                toast("Sent text to ${peer.name}")
            }.onFailure {
                toast(it.message ?: "Failed to send text", isError = true)
            }
        }
    }

    fun consumeToast() {
        _state.update { it.copy(latestToast = null) }
    }

    private fun saveTrusted(dev: TrustedDevice) {
        trustedMap[dev.id] = dev
        saveList("trusted_json", trustedMap.values.toList())
        peersMap[dev.id]?.let { peersMap[dev.id] = it.copy(trusted = true) }
        _state.update { it.copy(trustedDevices = trustedMap.values.toList()) }
        publishPeers()
    }

    private fun publishPeers() {
        val list = peersMap.values.sortedBy { it.name.lowercase() }
        _state.update { it.copy(peers = list) }
    }

    private fun publishTransfers(force: Boolean = true) {
        val now = System.currentTimeMillis()
        if (!force && now - lastTransferPublishMs < 200L) return
        lastTransferPublishMs = now
        val list = transfersMap.values.sortedWith(
            compareBy<TransferProgress> {
                when (it.status) {
                    "active" -> 0
                    "queued" -> 1
                    "failed", "cancelled" -> 2
                    else -> 3
                }
            }.thenBy {
                if (it.status == "queued") (transferSeqMap[it.id] ?: it.updatedAt) else -it.updatedAt
            }
        )
        _state.update { it.copy(transfers = list) }
        syncBackgroundKeepAlive()
    }

    private fun toast(message: String, isError: Boolean = false) {
        _state.update { it.copy(latestToast = ToastEvent(message = message, isError = isError)) }
    }

    private inline fun <reified T> loadList(key: String): List<T> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return runCatching {
            val type = TypeToken.getParameterized(List::class.java, T::class.java).type
            gson.fromJson<List<T>>(raw, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun <T> saveList(key: String, list: List<T>) {
        prefs.edit().putString(key, gson.toJson(list)).apply()
    }
}
