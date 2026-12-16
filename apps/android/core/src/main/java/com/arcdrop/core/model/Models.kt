package com.arcdrop.core.model

enum class DeviceType(val wire: String) {
    MOBILE("mobile"),
    TV("tv"),
    DESKTOP("desktop");

    companion object {
        fun fromWire(value: String?): DeviceType =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: MOBILE
    }
}

enum class AppThemeMode(val wire: String, val label: String) {
    DARK("dark", "Dark"),
    LIGHT("light", "Light"),
    AMOLED("amoled", "AMOLED");

    companion object {
        fun fromWire(value: String?): AppThemeMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: DARK
    }
}

data class DeviceInfo(
    val proto: String = "arcdrop/1",
    val id: String,
    val name: String,
    val type: String,
    val platform: String,
    val version: String = "1.0.0",
    val port: Int,
    val host: String = "",
    val fingerprint: String,
    val accepting: Boolean = true,
    val autoAccept: Boolean = false
)

data class PeerDevice(
    val id: String,
    val name: String,
    val type: DeviceType,
    val platform: String,
    val host: String,
    val port: Int,
    val fingerprint: String,
    val accepting: Boolean = true,
    val trusted: Boolean = false,
    val manual: Boolean = false,
    val lastSeen: Long = System.currentTimeMillis()
)

data class TrustedDevice(
    val id: String,
    val name: String,
    val type: String,
    val platform: String,
    val fingerprint: String,
    val token: String,
    val pairedAt: Long = System.currentTimeMillis()
)

data class TransferFileSpec(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val sha256: String = ""
)

data class IncomingSession(
    val sessionId: String,
    val fromId: String,
    val fromName: String,
    val fromType: DeviceType,
    val fromPlatform: String,
    val fromFingerprint: String,
    val files: List<TransferFileSpec>,
    val totalBytes: Long,
    @Volatile var status: String = "pending", // pending, accepted, rejected, completed
    @Volatile var reason: String? = null,
    val uploadToken: String,
    @Volatile var pairedToken: String? = null,
    @Volatile var receivedCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

data class TransferProgress(
    val id: String,
    val direction: String, // send, receive
    val peerName: String,
    val peerType: DeviceType,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBps: Long,
    val progress: Float,
    val status: String, // queued, active, completed, failed, cancelled
    val error: String? = null,
    val retryAvailable: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

data class InboxItem(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val sha256: String,
    val path: String,
    val fromName: String,
    val fromType: String,
    val receivedAt: Long
)

data class HistoryEntry(
    val id: String,
    val direction: String,
    val fileName: String,
    val size: Long,
    val peerName: String,
    val peerType: String,
    val path: String = "",
    val mime: String = "*/*",
    val thumbPath: String? = null,
    val sha256: String,
    val status: String,
    val timestamp: Long
)

data class ClipboardItem(
    val id: String,
    val text: String,
    val fromName: String,
    val fromType: String,
    val isUrl: Boolean,
    val receivedAt: Long,
    val direction: String? = "receive"
)

data class PairPayload(
    val host: String,
    val port: Int,
    val id: String,
    val pin: String,
    val name: String,
    val type: DeviceType,
    val fingerprint: String
)

data class RemoteFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val sha256: String = "",
    val fromName: String = "",
    val receivedAt: Long = 0L,
    val hasThumb: Boolean = false
)

data class ToastEvent(
    val id: Long = System.nanoTime(),
    val message: String,
    val isError: Boolean = false
)

data class ArcDropState(
    val deviceId: String = "",
    val deviceName: String = "ArcDrop Device",
    val deviceType: DeviceType = DeviceType.MOBILE,
    val host: String = "0.0.0.0",
    val port: Int = 45820,
    val pin: String = "0000",
    val fingerprint: String = "",
    val pairUri: String = "",
    val accepting: Boolean = true,
    val autoAccept: Boolean = false,
    val autoAcceptTrusted: Boolean = true,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val downloadDir: String = "",
    val serverReady: Boolean = false,
    val peers: List<PeerDevice> = emptyList(),
    val trustedDevices: List<TrustedDevice> = emptyList(),
    val pendingRequest: IncomingSession? = null,
    val transfers: List<TransferProgress> = emptyList(),
    val inbox: List<InboxItem> = emptyList(),
    val history: List<HistoryEntry> = emptyList(),
    val clipboard: List<ClipboardItem> = emptyList(),
    val latestToast: ToastEvent? = null
)
