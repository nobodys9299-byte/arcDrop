package com.arcdrop.mobile

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.arcdrop.core.data.ArcDropController
import com.arcdrop.core.model.AppThemeMode
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.model.RemoteFileItem
import com.arcdrop.core.model.TransferProgress
import com.arcdrop.core.net.NetUtils
import com.arcdrop.core.ui.ArcColors
import com.arcdrop.core.ui.ArcDropLogoMark
import com.arcdrop.core.ui.ArcDropTheme
import com.arcdrop.core.ui.ArcIcons
import com.arcdrop.core.ui.QrCodeCard
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var controller: ArcDropController
    private val sharedUris = mutableStateListOf<Uri>()
    private val autoScanTrigger = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ArcDropController(
            context = this,
            deviceType = DeviceType.MOBILE,
            platformName = "android",
            defaultName = Build.MODEL ?: "Android Phone"
        )
        controller.start()
        handleIncomingIntent(intent)

        setContent {
            val st by controller.state.collectAsState()
            ArcDropTheme(mode = st.themeMode) {
                ArcDropMobileApp(
                    controller = controller,
                    stagedUris = sharedUris,
                    autoScanTrigger = autoScanTrigger.intValue
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.stop()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val collected = linkedSetOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (streamUri != null) collected.add(streamUri)
        } else {
            val streamUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (!streamUris.isNullOrEmpty()) collected.addAll(streamUris)
        }

        // Some Android file managers place shared URIs in clipData instead of EXTRA_STREAM
        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) {
                cd.getItemAt(i).uri?.let { collected.add(it) }
            }
        }

        if (collected.isNotEmpty()) {
            sharedUris.clear()
            sharedUris.addAll(collected)
            // Automatically jump straight to QR scanner when opened via Share sheet
            autoScanTrigger.intValue += 1
        }
    }
}

@Composable
private fun ArcDropMobileApp(
    controller: ArcDropController,
    stagedUris: MutableList<Uri>,
    autoScanTrigger: Int
) {
    val state by controller.state.collectAsState()
    var tab by remember { mutableIntStateOf(if (autoScanTrigger > 0) 1 else 0) }
    var forceOpenScanner by remember { mutableIntStateOf(autoScanTrigger) }
    val snackbar = remember { SnackbarHostState() }
    var receivePeer by remember { mutableStateOf<PeerDevice?>(null) }
    var receiveFiles by remember { mutableStateOf<List<RemoteFileItem>>(emptyList()) }
    var receiveLoading by remember { mutableStateOf(false) }
    var receiveError by remember { mutableStateOf<String?>(null) }

    fun loadFromTv(peer: PeerDevice) {
        receivePeer = peer
        receiveLoading = true
        receiveError = null
        controller.fetchPeerFiles(peer) { res ->
            receiveLoading = false
            res.onSuccess { list ->
                receiveFiles = list
            }.onFailure { err ->
                receiveFiles = emptyList()
                receiveError = err.message ?: "Could not load TV files"
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) stagedUris.addAll(uris)
    }

    LaunchedEffect(autoScanTrigger) {
        if (autoScanTrigger > 0) {
            tab = 1
            forceOpenScanner = autoScanTrigger
        }
    }

    LaunchedEffect(state.latestToast?.id) {
        state.latestToast?.let {
            snackbar.showSnackbar(it.message)
            controller.consumeToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(ArcColors.BgTop, ArcColors.Bg, ArcColors.BgBottom)
                )
            )
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                MobileTopBar(
                    state = state,
                    onRefresh = { controller.triggerDiscovery() },
                    onCycleTheme = {
                        val next = when (state.themeMode) {
                            AppThemeMode.DARK -> AppThemeMode.LIGHT
                            AppThemeMode.LIGHT -> AppThemeMode.AMOLED
                            AppThemeMode.AMOLED -> AppThemeMode.DARK
                        }
                        controller.setThemeMode(next)
                    }
                )
            },
            bottomBar = {
                MobileBottomNav(selectedTab = tab, peerCount = state.peers.size, onSelect = { tab = it })
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
            ) {
                when (tab) {
                    0 -> SendTab(
                        state = state,
                        stagedCount = stagedUris.size,
                        onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                        onClearStaged = { stagedUris.clear() },
                        onClearTransfers = { controller.clearTransfers() },
                        onCancelTransfer = { controller.cancelTransfer(it) },
                        onCancelAll = { controller.cancelAllTransfers() },
                        onRetryTransfer = { controller.retryTransfer(it) },
                        onRetryAll = { controller.retryAllFailed() },
                        onSendToPeer = { peer ->
                            if (stagedUris.isNotEmpty()) {
                                val toSend = stagedUris.toList()
                                controller.sendUris(peer, toSend) { res ->
                                    if (res.isSuccess) stagedUris.clear()
                                }
                            } else {
                                filePicker.launch(arrayOf("*/*"))
                            }
                        },
                        onOpenScan = {
                            forceOpenScanner += 1
                            tab = 1
                        },
                        onReceiveFromPeer = { peer -> loadFromTv(peer) }
                    )
                    1 -> PairTab(
                        state = state,
                        controller = controller,
                        stagedUris = stagedUris,
                        forceScanSignal = forceOpenScanner,
                        onAutoSentNavigate = { tab = 0 }
                    )
                    2 -> ActivityTab(state = state, controller = controller)
                    3 -> SettingsTab(state = state, controller = controller)
                }
            }
        }
    }

    // Incoming file approval dialog
    state.pendingRequest?.let { req ->
        var trust by remember(req.sessionId) { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { controller.respondToPending(false, false) },
            containerColor = ArcColors.SurfaceElevated,
            title = { Text("Incoming Files", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${req.fromName} wants to send ${req.files.size} file(s) • ${NetUtils.formatBytes(req.totalBytes)}",
                        color = ArcColors.TextMuted,
                        fontSize = 13.sp
                    )
                    req.files.take(4).forEach { f ->
                        Text("• ${f.name} (${NetUtils.formatBytes(f.size)})", color = ArcColors.TextPrimary, fontSize = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { trust = !trust }) {
                        Checkbox(checked = trust, onCheckedChange = { trust = it })
                        Text("Trust this device", color = ArcColors.TextMuted, fontSize = 13.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.respondToPending(false, false) }) {
                    Text("Decline", color = ArcColors.TextMuted)
                }
            },
            confirmButton = {
                Button(
                    onClick = { controller.respondToPending(true, trust) },
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = ArcColors.Bg)
                ) {
                    Text("Accept", fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // Receive from TV modal
    receivePeer?.let { tv ->
        AlertDialog(
            onDismissRequest = { receivePeer = null },
            containerColor = ArcColors.SurfaceElevated,
            title = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Receive from ${tv.name}", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = { loadFromTv(tv) }) {
                        Icon(ArcIcons.Refresh, contentDescription = "Refresh", tint = ArcColors.Cyan)
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        receiveLoading -> Text("Loading files from TV…", color = ArcColors.TextMuted, fontSize = 13.sp)
                        receiveError != null -> Text(receiveError ?: "Error", color = ArcColors.Danger, fontSize = 13.sp)
                        receiveFiles.isEmpty() -> Text(
                            "No files ready on ${tv.name} yet. Open ArcDrop TV → Inbox → Add Files to Share.",
                            color = ArcColors.TextMuted,
                            fontSize = 13.sp
                        )
                        else -> {
                            LazyColumn(modifier = Modifier.height(220.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(receiveFiles, key = { it.id }) { rf ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(ArcColors.Surface)
                                            .border(1.dp, ArcColors.Border, RoundedCornerShape(12.dp))
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(rf.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(NetUtils.formatBytes(rf.size), color = ArcColors.TextMuted, fontSize = 11.sp)
                                        }
                                        Button(
                                            onClick = {
                                                receivePeer = null
                                                tab = 0
                                                controller.receiveFilesFromPeer(tv, listOf(rf))
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = if (ArcColors.IsLight) Color.White else ArcColors.Bg)
                                        ) {
                                            Text("Get", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { receivePeer = null }) {
                    Text("Close", color = ArcColors.TextMuted)
                }
            },
            confirmButton = {
                if (!receiveLoading && receiveFiles.isNotEmpty()) {
                    Button(
                        onClick = {
                            val list = receiveFiles
                            receivePeer = null
                            tab = 0
                            controller.receiveFilesFromPeer(tv, list)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                    ) {
                        Text("Receive All (${receiveFiles.size})", fontWeight = FontWeight.Bold)
                    }
                }
            }
        )
    }
}

@Composable
private fun MobileTopBar(state: ArcDropState, onRefresh: () -> Unit, onCycleTheme: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            ArcDropLogoMark(size = 34.dp)
            Column {
                Text("ArcDrop", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (state.serverReady) "${state.host}:${state.port} • PIN ${state.pin}" else "Starting LAN…",
                    color = ArcColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(
                onClick = onCycleTheme,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, CircleShape)
            ) {
                Icon(ArcIcons.Sun, contentDescription = "Switch Theme", tint = ArcColors.Cyan)
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, CircleShape)
            ) {
                Icon(ArcIcons.Refresh, contentDescription = "Scan Wi-Fi", tint = ArcColors.Cyan)
            }
        }
    }
}

@Composable
private fun MobileBottomNav(selectedTab: Int, peerCount: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        Triple(0, "Send", ArcIcons.Send),
        Triple(1, "Scan QR", ArcIcons.QrScanner),
        Triple(2, "Inbox", ArcIcons.History),
        Triple(3, "Settings", ArcIcons.Settings)
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(ArcColors.Surface.copy(alpha = 0.94f))
            .border(1.dp, ArcColors.Border, RoundedCornerShape(22.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        items.forEach { (idx, label, icon) ->
            val active = selectedTab == idx
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (active) ArcColors.Indigo.copy(alpha = 0.22f) else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) ArcColors.Cyan else ArcColors.TextMuted,
                    modifier = Modifier.size(21.dp)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (idx == 0 && peerCount > 0) "Send ($peerCount)" else label,
                    fontSize = 11.sp,
                    color = if (active) ArcColors.TextPrimary else ArcColors.TextMuted,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

@Composable
private fun SendTab(
    state: ArcDropState,
    stagedCount: Int,
    onPickFiles: () -> Unit,
    onClearStaged: () -> Unit,
    onClearTransfers: () -> Unit,
    onCancelTransfer: (String) -> Unit,
    onCancelAll: () -> Unit,
    onRetryTransfer: (String) -> Unit,
    onRetryAll: () -> Unit,
    onSendToPeer: (PeerDevice) -> Unit,
    onOpenScan: () -> Unit,
    onReceiveFromPeer: (PeerDevice) -> Unit
) {
    var showAllTransfers by remember { mutableStateOf(false) }
    val activeCount = state.transfers.count { it.status == "active" }
    val failedCount = state.transfers.count { (it.status == "failed" || it.status == "cancelled") && it.retryAvailable }
    val visibleTransfers = if (showAllTransfers) state.transfers else state.transfers.take(4)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Show ALL active / failed / recent transfers with Cancel & Resend actions
        if (state.transfers.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "TRANSFERS (${state.transfers.size})",
                        color = ArcColors.Cyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (activeCount > 0) {
                            Text(
                                "Cancel All",
                                color = ArcColors.Danger,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable { onCancelAll() }
                            )
                        }
                        if (failedCount > 0) {
                            Text(
                                "Resend All ($failedCount)",
                                color = ArcColors.Cyan,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable { onRetryAll() }
                            )
                        }
                        if (state.transfers.any { it.status == "completed" }) {
                            Text(
                                "Clear",
                                color = ArcColors.TextMuted,
                                fontSize = 12.sp,
                                modifier = Modifier.clickable { onClearTransfers() }
                            )
                        }
                    }
                }
            }
            items(visibleTransfers, key = { it.id }) { t ->
                TransferSpeedCard(
                    t = t,
                    onCancel = { onCancelTransfer(t.id) },
                    onRetry = { onRetryTransfer(t.id) }
                )
            }
            if (state.transfers.size > 4) {
                item {
                    OutlinedButton(
                        onClick = { showAllTransfers = !showAllTransfers },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            if (showAllTransfers) "Show fewer" else "Show all ${state.transfers.size} files",
                            color = ArcColors.Cyan,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(ArcColors.SurfaceElevated, ArcColors.Surface)
                        )
                    )
                    .border(1.dp, ArcColors.Indigo.copy(alpha = 0.38f), RoundedCornerShape(24.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ArcDropLogoMark(size = 46.dp)
                    Column(Modifier.weight(1f)) {
                        Text("Ready to send", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (stagedCount > 0) "$stagedCount file${if (stagedCount == 1) "" else "s"} selected — tap a device or scan QR"
                            else "Pick photos, videos, or files to send fast over Wi-Fi",
                            color = ArcColors.TextMuted,
                            fontSize = 12.5.sp
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onPickFiles,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = ArcColors.Bg)
                    ) {
                        Icon(ArcIcons.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (stagedCount > 0) "Add Files" else "Select Files", fontWeight = FontWeight.Bold)
                    }
                    if (stagedCount > 0) {
                        OutlinedButton(onClick = onOpenScan, shape = RoundedCornerShape(14.dp)) {
                            Icon(ArcIcons.QrScanner, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Scan QR", color = ArcColors.TextPrimary)
                        }
                        OutlinedButton(onClick = onClearStaged, shape = RoundedCornerShape(14.dp)) {
                            Text("Clear", color = ArcColors.TextMuted)
                        }
                    } else {
                        OutlinedButton(onClick = onOpenScan, shape = RoundedCornerShape(14.dp)) {
                            Icon(ArcIcons.QrScanner, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Scan QR", color = ArcColors.TextPrimary)
                        }
                    }
                }
            }
        }

        item {
            Text(
                "NEARBY DEVICES",
                color = ArcColors.TextMuted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        if (state.peers.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(ArcIcons.Spark, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(28.dp))
                    Text("Searching local Wi-Fi…", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Open ArcDrop on your TV or computer, or tap Scan QR to connect instantly.",
                        color = ArcColors.TextMuted,
                        fontSize = 12.5.sp
                    )
                }
            }
        } else {
            items(state.peers, key = { it.id }) { peer ->
                PeerRowCard(
                    peer = peer,
                    stagedCount = stagedCount,
                    onSend = { onSendToPeer(peer) },
                    onReceive = { onReceiveFromPeer(peer) }
                )
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun TransferSpeedCard(
    t: TransferProgress,
    onCancel: () -> Unit,
    onRetry: () -> Unit
) {
    val pct = (t.progress * 100).toInt().coerceIn(0, 100)
    val speedText = if (t.speedBps > 0L) NetUtils.formatSpeed(t.speedBps) else "Starting…"
    val remaining = (t.totalBytes - t.transferredBytes).coerceAtLeast(0L)
    val etaText = if (t.status == "active") NetUtils.formatEta(remaining, t.speedBps) else ""
    val barColor = when (t.status) {
        "completed" -> ArcColors.Success
        "failed", "cancelled" -> ArcColors.Danger
        else -> ArcColors.Cyan
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(ArcColors.SurfaceElevated)
            .border(1.dp, barColor.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                t.fileName,
                color = ArcColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(barColor.copy(alpha = 0.16f))
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(
                    when (t.status) {
                        "completed" -> "Done • $speedText"
                        "cancelled" -> "Cancelled"
                        "failed" -> "Failed"
                        else -> speedText
                    },
                    color = barColor,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        LinearProgressIndicator(
            progress = { t.progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
            color = barColor,
            trackColor = ArcColors.Border
        )

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            val dir = if (t.direction == "send") "To" else "From"
            val bytesLabel = if (t.totalBytes > 0L) {
                "${NetUtils.formatBytes(t.transferredBytes)} / ${NetUtils.formatBytes(t.totalBytes)}"
            } else {
                NetUtils.formatBytes(t.transferredBytes)
            }
            Text("$dir ${t.peerName} • $bytesLabel", color = ArcColors.TextMuted, fontSize = 11.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                t.status == "active" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (etaText.isNotEmpty()) "$pct% • $etaText" else "$pct%", color = ArcColors.TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ArcColors.Danger.copy(alpha = 0.18f))
                                .clickable { onCancel() }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("Cancel", color = ArcColors.Danger, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                (t.status == "failed" || t.status == "cancelled") && t.retryAvailable -> {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(ArcColors.Cyan.copy(alpha = 0.18f))
                            .clickable { onRetry() }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(if (t.direction == "send") "Resend" else "Retry", color = ArcColors.Cyan, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    }
                }
                else -> {
                    Text(if (t.status == "completed") "100%" else (t.error ?: ""), color = if (t.status == "completed") ArcColors.TextPrimary else ArcColors.Danger, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun PeerRowCard(
    peer: PeerDevice,
    stagedCount: Int,
    onSend: () -> Unit,
    onReceive: () -> Unit
) {
    val icon: ImageVector = when (peer.type) {
        DeviceType.TV -> ArcIcons.Tv
        DeviceType.DESKTOP -> ArcIcons.Desktop
        DeviceType.MOBILE -> ArcIcons.Phone
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(ArcColors.Surface)
            .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ArcColors.Indigo.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = if (peer.type == DeviceType.TV) ArcColors.Violet else ArcColors.Cyan)
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(peer.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (peer.trusted) {
                        Icon(ArcIcons.CheckCircle, contentDescription = "Connected", tint = ArcColors.Success, modifier = Modifier.size(15.dp))
                    }
                }
                Text("${peer.type.wire.uppercase()} • ${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onSend,
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
            ) {
                Icon(ArcIcons.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (stagedCount > 1) "Send ($stagedCount)" else "Send File",
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
            if (peer.type == DeviceType.TV) {
                OutlinedButton(
                    onClick = onReceive,
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(ArcIcons.Download, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Receive", color = ArcColors.Cyan, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun PairTab(
    state: ArcDropState,
    controller: ArcDropController,
    stagedUris: MutableList<Uri>,
    forceScanSignal: Int,
    onAutoSentNavigate: () -> Unit
) {
    val context = LocalContext.current
    var showMyQr by remember { mutableStateOf(false) }
    var isPairing by remember { mutableStateOf(false) }
    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCamera = granted
    }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("45820") }
    var pin by remember { mutableStateOf("") }

    // Immediately request camera permission when Share Sheet opens Scan QR
    LaunchedEffect(forceScanSignal) {
        if (forceScanSignal > 0) {
            showMyQr = false
            if (!hasCamera) {
                permLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
        if (stagedUris.isNotEmpty() && !showMyQr) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(ArcColors.Cyan.copy(alpha = 0.14f))
                        .border(1.dp, ArcColors.Cyan.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(ArcIcons.Upload, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(18.dp))
                    Text(
                        "${stagedUris.size} file${if (stagedUris.size == 1) "" else "s"} ready — scan QR to connect & send instantly",
                        color = ArcColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { showMyQr = false },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (!showMyQr) ArcColors.Cyan else ArcColors.Surface,
                        contentColor = if (!showMyQr) ArcColors.Bg else ArcColors.TextPrimary
                    )
                ) {
                    Icon(ArcIcons.QrScanner, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Scan QR", fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = { showMyQr = true },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (showMyQr) ArcColors.Cyan else ArcColors.Surface,
                        contentColor = if (showMyQr) ArcColors.Bg else ArcColors.TextPrimary
                    )
                ) {
                    Icon(ArcIcons.QrCode, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("My QR", fontWeight = FontWeight.Bold)
                }
            }
        }

        if (showMyQr) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(24.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    QrCodeCard(content = state.pairUri, size = 220.dp)
                    Text("PIN ${state.pin}", color = ArcColors.Cyan, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 4.sp)
                    Text("${state.host}:${state.port}", color = ArcColors.TextMuted, fontSize = 13.sp)
                }
            }
        } else {
            item {
                if (hasCamera) {
                    QrScannerView(
                        modifier = Modifier.fillMaxWidth().height(300.dp),
                        scanningEnabled = !isPairing,
                        onQrDetected = { raw ->
                            if (isPairing) return@QrScannerView
                            val parsed = NetUtils.parsePairUri(raw) ?: return@QrScannerView
                            host = parsed.host
                            port = parsed.port.toString()
                            pin = parsed.pin
                            isPairing = true
                            controller.pairByUriOrManual(parsed.host, parsed.port, parsed.pin) { res ->
                                isPairing = false
                                res.onSuccess { peer ->
                                    if (stagedUris.isNotEmpty()) {
                                        val toSend = stagedUris.toList()
                                        onAutoSentNavigate()
                                        controller.sendUris(peer, toSend) { sendRes ->
                                            if (sendRes.isSuccess) stagedUris.clear()
                                        }
                                    } else {
                                        onAutoSentNavigate()
                                    }
                                }
                            }
                        }
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(ArcColors.Surface)
                            .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Allow camera to scan the TV or PC QR code", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("Enable Camera Scanner")
                        }
                    }
                }
            }

            // Show nearby devices right under the scanner for 1-tap instant send
            if (stagedUris.isNotEmpty() && state.peers.isNotEmpty()) {
                item {
                    Text("OR TAP A NEARBY DEVICE", color = ArcColors.TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                }
                items(state.peers, key = { "quick-${it.id}" }) { peer ->
                    Button(
                        onClick = {
                            val toSend = stagedUris.toList()
                            onAutoSentNavigate()
                            controller.sendUris(peer, toSend) { res ->
                                if (res.isSuccess) stagedUris.clear()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                    ) {
                        Icon(ArcIcons.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Send File to ${peer.name}", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Connect by IP & PIN", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold)
                OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("IP Address (e.g. 192.168.1.42)") }, modifier = Modifier.fillMaxWidth(), singleLine = true, colors = arcTextFieldColors())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Port") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                    OutlinedTextField(value = pin, onValueChange = { pin = it.take(4) }, label = { Text("4-digit PIN") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                }
                Button(
                    onClick = {
                        isPairing = true
                        controller.pairByUriOrManual(host, port.toIntOrNull() ?: 45820, pin) { res ->
                            isPairing = false
                            res.onSuccess { peer ->
                                if (stagedUris.isNotEmpty()) {
                                    val toSend = stagedUris.toList()
                                    onAutoSentNavigate()
                                    controller.sendUris(peer, toSend) { sr -> if (sr.isSuccess) stagedUris.clear() }
                                } else {
                                    onAutoSentNavigate()
                                }
                            }
                        }
                    },
                    enabled = !isPairing && host.isNotBlank() && pin.length == 4,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                ) {
                    Text(
                        if (isPairing) "Connecting…" else if (stagedUris.isNotEmpty()) "Connect & Send File" else "Connect Device",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun ActivityTab(state: ArcDropState, controller: ArcDropController) {
    val context = LocalContext.current
    var mode by remember { mutableIntStateOf(0) } // 0 inbox, 1 history
    var histFilter by remember { mutableIntStateOf(0) } // 0 all, 1 sent, 2 received

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Inbox (${state.inbox.size})", "History (${state.history.size})").forEachIndexed { i, title ->
                    Surface(
                        color = if (mode == i) ArcColors.Indigo.copy(alpha = 0.28f) else ArcColors.Surface,
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.clickable { mode = i }.border(1.dp, if (mode == i) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(99.dp))
                    ) {
                        Text(title, color = if (mode == i) ArcColors.Cyan else ArcColors.TextMuted, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
            }
        }

        when (mode) {
            0 -> {
                if (state.inbox.isEmpty()) {
                    item { EmptyCard("No received files yet", "Files sent from your PC or TV appear here.") }
                } else {
                    items(state.inbox, key = { it.id }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(ArcColors.Surface)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(16.dp))
                                .clickable { openPathOrUri(context, item.path, item.mime) }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(item.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${NetUtils.formatBytes(item.size)} • From ${item.fromName}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
                            }
                            Icon(ArcIcons.OpenInNew, contentDescription = "Open", tint = ArcColors.Cyan)
                        }
                    }
                }
            }
            1 -> {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("All", "Sent", "Received").forEachIndexed { idx, lbl ->
                                Surface(
                                    color = if (histFilter == idx) ArcColors.Cyan.copy(alpha = 0.2f) else ArcColors.Surface,
                                    shape = RoundedCornerShape(99.dp),
                                    modifier = Modifier.clickable { histFilter = idx }.border(1.dp, if (histFilter == idx) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(99.dp))
                                ) {
                                    Text(lbl, color = if (histFilter == idx) ArcColors.Cyan else ArcColors.TextMuted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp))
                                }
                            }
                        }
                        if (state.history.isNotEmpty()) {
                            TextButton(onClick = { controller.clearHistory() }) {
                                Text("Clear", color = ArcColors.Danger, fontSize = 12.sp)
                            }
                        }
                    }
                }
                val filtered = state.history.filter {
                    when (histFilter) {
                        1 -> it.direction == "send"
                        2 -> it.direction == "receive"
                        else -> true
                    }
                }
                if (filtered.isEmpty()) {
                    item { EmptyCard("No history yet", "Sent, received, and cancelled transfers appear here.") }
                } else {
                    items(filtered, key = { it.id }) { h ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ArcColors.Surface)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                .clickable { if (h.path.isNotBlank()) openPathOrUri(context, h.path, h.mime) }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(h.fileName, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${h.direction.uppercase()} • ${h.status.uppercase()} • ${h.peerName} • ${NetUtils.formatBytes(h.size)}", color = if (h.status == "completed") ArcColors.TextMuted else ArcColors.Danger, fontSize = 11.sp)
                            }
                            if (h.path.isNotBlank() && h.direction == "receive" && h.status == "completed") {
                                IconButton(onClick = { openPathOrUri(context, h.path, h.mime) }) {
                                    Icon(ArcIcons.OpenInNew, contentDescription = "Open", tint = ArcColors.Cyan, modifier = Modifier.size(18.dp))
                                }
                            }
                            IconButton(onClick = { controller.deleteHistoryEntry(h.id) }) {
                                Icon(ArcIcons.Delete, contentDescription = "Delete", tint = ArcColors.TextMuted, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun SettingsTab(state: ArcDropState, controller: ArcDropController) {
    var nameDraft by remember(state.deviceName) { mutableStateOf(state.deviceName) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Theme", color = ArcColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    AppThemeMode.entries.forEach { mode ->
                        val active = state.themeMode == mode
                        Button(
                            onClick = { controller.setThemeMode(mode) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (active) ArcColors.Cyan else ArcColors.SurfaceElevated,
                                contentColor = if (active) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else ArcColors.TextPrimary
                            )
                        ) {
                            Text(mode.label, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Device Name", color = ArcColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, colors = arcTextFieldColors())
                Button(onClick = { controller.updateDeviceName(nameDraft) }) { Text("Save Name") }
            }
        }
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Accepting files", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Allow nearby devices to send files.", color = ArcColors.TextMuted, fontSize = 12.sp)
                    }
                    Switch(checked = state.accepting, onCheckedChange = { controller.setAccepting(it) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-accept everyone", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Skip confirmation prompt on trusted Wi-Fi.", color = ArcColors.TextMuted, fontSize = 12.sp)
                    }
                    Switch(checked = state.autoAccept, onCheckedChange = { controller.setAutoAccept(it) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Pairing PIN: ${state.pin}", color = ArcColors.Cyan, fontWeight = FontWeight.Bold)
                        Text("Fingerprint: ${state.fingerprint}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
                    }
                    OutlinedButton(onClick = { controller.rotatePin() }) { Text("Rotate") }
                }
            }
        }
        item {
            val isPublic = state.downloadDir.contains("/Download/ArcDrop") && !state.downloadDir.contains("/Android/data/")
            val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
                if (treeUri != null) controller.setCustomDownloadTree(treeUri)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Download Folder", color = ArcColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(state.downloadDir, color = ArcColors.TextPrimary, fontSize = 12.sp)
                Button(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                ) {
                    Text("Choose Custom Folder", fontWeight = FontWeight.Bold)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { controller.setDownloadDir(false) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (!isPublic) ArcColors.Cyan else ArcColors.SurfaceElevated,
                            contentColor = if (!isPublic) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else ArcColors.TextPrimary
                        )
                    ) { Text("App Folder", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { controller.setDownloadDir(true) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isPublic) ArcColors.Cyan else ArcColors.SurfaceElevated,
                            contentColor = if (isPublic) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else ArcColors.TextPrimary
                        )
                    ) { Text("Public Downloads", fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
        item {
            Text("TRUSTED DEVICES", color = ArcColors.TextMuted, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
        if (state.trustedDevices.isEmpty()) {
            item { EmptyCard("No trusted devices", "Scan a QR code to connect once for instant sends.") }
        } else {
            items(state.trustedDevices, key = { it.id }) { dev ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(dev.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("${dev.type.uppercase()} • ${dev.fingerprint}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
                    }
                    IconButton(onClick = { controller.removeTrusted(dev.id) }) {
                        Icon(ArcIcons.Delete, contentDescription = "Revoke", tint = ArcColors.Danger)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun EmptyCard(title: String, subtitle: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(ArcColors.Surface)
            .border(1.dp, ArcColors.Border, RoundedCornerShape(18.dp))
            .padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = ArcColors.TextMuted, fontSize = 12.sp)
    }
}

@Composable
private fun arcTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = ArcColors.Cyan,
    unfocusedBorderColor = ArcColors.Border,
    focusedTextColor = ArcColors.TextPrimary,
    unfocusedTextColor = ArcColors.TextPrimary,
    focusedLabelColor = ArcColors.Cyan,
    unfocusedLabelColor = ArcColors.TextMuted
)

private fun openPathOrUri(context: Context, path: String, mime: String) {
    if (path.isBlank()) {
        Toast.makeText(context, "File location unavailable", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = if (path.startsWith("content://")) {
            Uri.parse(path)
        } else {
            val file = File(path)
            if (!file.exists()) {
                Toast.makeText(context, "File missing on disk", Toast.LENGTH_SHORT).show()
                return
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open with"))
    }.onFailure {
        Toast.makeText(context, "No app available to open this file", Toast.LENGTH_SHORT).show()
    }
}
