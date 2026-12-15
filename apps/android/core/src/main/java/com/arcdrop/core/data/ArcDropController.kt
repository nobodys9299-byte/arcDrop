package com.arcdrop.core.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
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
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    private val sharedUrisById = ConcurrentHashMap<String, Uri>()
    private val sendRetryMap = ConcurrentHashMap<String, Pair<PeerDevice, OutgoingFile>>()
    private val pullRetryMap = ConcurrentHashMap<String, Pair<PeerDevice, RemoteFileItem>>()
    private val pendingQueue = java.util.concurrent.ConcurrentLinkedQueue<IncomingSession>()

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
        override fun isAuthorized(fromId: String?, pin: String?, token: String?): Boolean {
            if (!pin.isNullOrBlank() && NetUtils.safeEqual(pin, _state.value.pin)) return true
            val trusted = fromId?.let { trustedMap[it] }
            if (trusted != null && !token.isNullOrBlank() && NetUtils.safeEqual(token, trusted.token)) return true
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

        override fun downloadDir(): File = downloadFolder

        override fun openUploadDestination(rawName: String, mime: String): ArcDropServer.UploadDestination {
            val safe = NetUtils.sanitizeFilename(rawName)
            val tree = customTreeUri
            if (tree != null) {
                val created = runCatching {
                    val docId = DocumentsContract.getTreeDocumentId(tree)
                    val parentDoc = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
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

        override fun openDownloadStream(id: String): Pair<InboxItem, java.io.InputStream>? {
            val item = _state.value.inbox.firstOrNull { it.id == id } ?: return null
            val sharedUri = sharedUrisById[id]
            if (sharedUri != null) {
                val stream = runCatching { appContext.contentResolver.openInputStream(sharedUri) }.getOrNull()
                    ?: return null
                return item to stream
            }
            if (item.path.startsWith("content://")) {
                val stream = runCatching { appContext.contentResolver.openInputStream(Uri.parse(item.path)) }.getOrNull()
                    ?: return null
                return item to stream
            }
            val file = File(item.path)
            if (!file.exists()) return null
            return item to java.io.FileInputStream(file)
        }

        override fun onSessionCreated(session: IncomingSession, autoAccepted: Boolean) {
            if (!autoAccepted) {
                pendingQueue.add(session)
                _state.update { it.copy(pendingRequest = pendingQueue.peek()) }
            }
        }

        override fun onSessionCompleted(session: IncomingSession) {
            toast("Received ${session.receivedCount} file(s) from ${session.fromName}")
        }

        override fun onTransferProgress(progress: TransferProgress) {
            transfersMap[progress.id] = progress
            publishTransfers()
        }

        override fun onFileReceived(item: InboxItem) {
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
            _state.update { s ->
                val newClip = (listOf(item) + s.clipboard).take(50)
                saveList("clipboard_json", newClip)
                s.copy(clipboard = newClip, latestToast = ToastEvent(message = "Text received from ${item.fromName}"))
            }
        }
    })

    private val discovery = LanDiscovery(
        context = appContext,
        selfProvider = { buildSelfInfo() },
        isTrusted = { trustedMap.containsKey(it) },
        onPeerSeen = { peer ->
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
        _state.update { it.copy(trustedDevices = trustedMap.values.toList()) }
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
            while (started) {
                delay(2500)
                val now = System.currentTimeMillis()
                var changed = false
                val it = peersMap.entries.iterator()
                while (it.hasNext()) {
                    val p = it.next().value
                    if (!p.manual && now - p.lastSeen > 12_000L) {
                        it.remove()
                        changed = true
                    }
                }
                if (changed) publishPeers()
                val curIp = NetUtils.getPrimaryIp()
                if (curIp != _state.value.host) {
                    refreshSelfNetwork(curIp)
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
        customTreeUri = treeUri
        val label = runCatching {
            val id = DocumentsContract.getTreeDocumentId(treeUri)
            id.replace(':', '/')
        }.getOrDefault(treeUri.lastPathSegment ?: "Custom folder")
        prefs.edit()
            .putString("download_tree_uri", treeUri.toString())
            .putString("download_tree_label", label)
            .apply()
        _state.update { it.copy(downloadDir = label) }
        toast("Saving received files to: $label")
    }

    fun deleteHistoryEntry(id: String) {
        _state.update { s ->
            val updated = s.history.filterNot { it.id == id }
            saveList("history_json", updated)
            s.copy(history = updated)
        }
    }

    fun cancelTransfer(transferId: String) {
        if (!client.cancelTransfer(transferId)) {
            server.cancelUpload(transferId)
        }
        transfersMap[transferId]?.let { prev ->
            if (prev.status == "active") {
                transfersMap[transferId] = prev.copy(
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
        client.cancelAll()
        server.cancelAllUploads()
        val now = System.currentTimeMillis()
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
        toast("Cancelled active transfers")
    }

    fun retryTransfer(transferId: String) {
        sendRetryMap[transferId]?.let { (peer, file) ->
            transfersMap.remove(transferId)
            publishTransfers()
            scope.launch { runCatching { sendOutgoing(peer, listOf(file)) } }
            return
        }
        pullRetryMap[transferId]?.let { (peer, item) ->
            transfersMap.remove(transferId)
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
        retryIds.forEach { transfersMap.remove(it) }
        publishTransfers()
        sends.groupBy { it.first.id }.values.forEach { group ->
            val peer = group.first().first
            val files = group.map { it.second }
            scope.launch { runCatching { sendOutgoing(peer, files) } }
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
        scope.launch {
            val res = runCatching {
                val token = trustedMap[peer.id]?.token
                toast("Receiving ${items.size} file(s) from ${peer.name}…")
                var count = 0
                for (rf in items) {
                    val saved = client.downloadPeerFile(
                        peer = peer,
                        item = rf,
                        downloadDir = downloadFolder,
                        customTreeUri = customTreeUri,
                        token = token,
                        onTransferRegistered = { tid -> pullRetryMap[tid] = peer to rf }
                    ) { prog ->
                        transfersMap[prog.id] = prog
                        publishTransfers()
                    }
                    _state.update { s ->
                        val newInbox = (listOf(saved) + s.inbox).take(200)
                        val newHistory = (listOf(
                            HistoryEntry(
                                id = saved.id,
                                direction = "receive",
                                fileName = saved.name,
                                size = saved.size,
                                peerName = peer.name,
                                peerType = peer.type.wire,
                                path = saved.path,
                                mime = saved.mime,
                                sha256 = saved.sha256,
                                status = "completed",
                                timestamp = saved.receivedAt
                            )
                        ) + s.history).take(120)
                        saveList("inbox_json", newInbox)
                        saveList("history_json", newHistory)
                        s.copy(inbox = newInbox, history = newHistory)
                    }
                    count++
                }
                toast("Received $count file(s) from ${peer.name}")
                count
            }
            if (res.isFailure) {
                toast(res.exceptionOrNull()?.message ?: "Receive failed", isError = true)
            }
            withContext(Dispatchers.Main) { onDone(res) }
        }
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

    fun respondToPending(accept: Boolean, trustSender: Boolean) {
        val current = pendingQueue.poll() ?: return
        server.respondToSession(current.sessionId, accept)
        if (accept && trustSender) {
            saveTrusted(
                TrustedDevice(
                    id = current.fromId,
                    name = current.fromName,
                    type = current.fromType.wire,
                    platform = current.fromPlatform,
                    fingerprint = current.fromFingerprint.ifEmpty { NetUtils.fingerprintOf(current.fromId) },
                    token = NetUtils.generateToken()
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
        transfersMap.entries.removeIf { it.value.status != "active" }
        publishTransfers()
    }

    fun sendUris(peer: PeerDevice, uris: List<Uri>, onDone: (Result<Unit>) -> Unit = {}) {
        if (uris.isEmpty()) return
        scope.launch {
            val result = runCatching {
                val outgoing = uris.map { client.describeUri(it) }
                sendOutgoing(peer, outgoing)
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
                sendOutgoing(peer, outgoing)
            }
            withContext(Dispatchers.Main) { onDone(result) }
        }
    }

    private suspend fun sendOutgoing(peer: PeerDevice, outgoing: List<OutgoingFile>) {
        if (outgoing.isEmpty()) throw IllegalStateException("No readable files selected")
        val token = trustedMap[peer.id]?.token
        toast("Sending ${outgoing.size} file(s) to ${peer.name}…")
        try {
            val results = client.sendFiles(
                peer = peer,
                self = buildSelfInfo(),
                files = outgoing,
                token = token,
                onTransferRegistered = { tid, f -> sendRetryMap[tid] = peer to f }
            ) { prog ->
                transfersMap[prog.id] = prog
                publishTransfers()
            }
            val now = System.currentTimeMillis()
            val added = results.map { r ->
                HistoryEntry(
                    id = UUID.randomUUID().toString(),
                    direction = "send",
                    fileName = r.file.name,
                    size = r.file.size,
                    peerName = peer.name,
                    peerType = peer.type.wire,
                    path = r.file.file?.absolutePath ?: (r.file.uri?.toString().orEmpty()),
                    mime = r.file.mime,
                    sha256 = r.sha256,
                    status = if (r.ok) "completed" else if (r.cancelled) "cancelled" else "failed",
                    timestamp = now
                )
            }
            _state.update { s ->
                val newHistory = (added + s.history).take(120)
                saveList("history_json", newHistory)
                s.copy(history = newHistory)
            }
            val okCount = results.count { it.ok }
            val failCount = results.size - okCount
            if (failCount == 0) {
                toast("Sent $okCount file(s) to ${peer.name}")
            } else {
                toast("Sent $okCount / ${results.size} — tap Resend on stopped file(s)", isError = true)
            }
        } catch (e: Exception) {
            toast(e.message ?: "Send failed", isError = true)
            throw e
        }
    }

    fun sendClipboard(peer: PeerDevice, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        scope.launch {
            runCatching {
                client.sendClipboard(peer, buildSelfInfo(), clean, trustedMap[peer.id]?.token)
            }.onSuccess {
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

    private fun publishTransfers() {
        val list = transfersMap.values.sortedWith(
            compareBy<TransferProgress> {
                when (it.status) {
                    "active" -> 0
                    "failed", "cancelled" -> 1
                    else -> 2
                }
            }.thenByDescending { it.updatedAt }
        )
        _state.update { it.copy(transfers = list) }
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
