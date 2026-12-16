package com.arcdrop.mobile

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.arcdrop.core.data.ArcDropController
import com.arcdrop.core.data.ArcDropRuntime
import com.arcdrop.core.model.AppThemeMode
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.model.RemoteFileItem
import com.arcdrop.core.model.TransferProgress
import com.arcdrop.core.net.NetUtils
import com.arcdrop.core.ui.ArcColors
import com.arcdrop.core.ui.ArcDropLogoMark
import com.arcdrop.core.ui.ArcDropTheme
import com.arcdrop.core.ui.ArcIcons
import com.arcdrop.core.ui.FileThumbnail
import com.arcdrop.core.ui.QrCodeCard
import com.arcdrop.core.ui.ThumbCache
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var controller: ArcDropController
    private val sharedUris = mutableStateListOf<Uri>()
    private val autoScanTrigger = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ArcDropRuntime.get(
            context = this,
            deviceType = DeviceType.MOBILE,
            platformName = "android",
            defaultName = Build.MODEL ?: "Android Phone"
        )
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

    override fun onStart() {
        super.onStart()
        controller.setAppInForeground(true)
    }

    override fun onStop() {
        super.onStop()
        controller.setAppInForeground(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        // ArcDropRuntime keeps the server and active transfers alive in background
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

        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) {
                cd.getItemAt(i).uri?.let { collected.add(it) }
            }
        }

        if (collected.isNotEmpty()) {
            sharedUris.clear()
            sharedUris.addAll(collected)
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
    var tab by remember { mutableIntStateOf(0) } // 0 Share, 1 History, 2 Settings
    var scannerOpen by remember { mutableStateOf(autoScanTrigger > 0) }
    var showQrModal by remember { mutableStateOf(false) }
    var textTargetPeer by remember { mutableStateOf<PeerDevice?>(null) }
    var textDraft by remember { mutableStateOf("") }
    var pendingSendPeer by remember { mutableStateOf<PeerDevice?>(null) }

    val snackbar = remember { SnackbarHostState() }
    var receivePeer by remember { mutableStateOf<PeerDevice?>(null) }
    var receiveFiles by remember { mutableStateOf<List<RemoteFileItem>>(emptyList()) }
    var receiveLoading by remember { mutableStateOf(false) }
    var receiveError by remember { mutableStateOf<String?>(null) }
    var receiveFilter by remember { mutableStateOf("All") }
    val remoteThumbs = remember { mutableStateMapOf<String, ByteArray>() }
    val requestedThumbIds = remember { mutableStateMapOf<String, Boolean>() }

    BackHandler(enabled = receivePeer != null || textTargetPeer != null || showQrModal || scannerOpen || tab != 0) {
        when {
            receivePeer != null -> receivePeer = null
            textTargetPeer != null -> textTargetPeer = null
            showQrModal -> showQrModal = false
            scannerOpen -> scannerOpen = false
            tab != 0 -> tab = 0
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val target = pendingSendPeer
            pendingSendPeer = null
            if (target != null) {
                controller.sendUris(target, uris)
            } else {
                stagedUris.addAll(uris)
            }
        } else {
            pendingSendPeer = null
        }
    }

    fun loadFromTv(peer: PeerDevice) {
        receivePeer = peer
        receiveLoading = true
        receiveError = null
        receiveFilter = "All"
        remoteThumbs.clear()
        requestedThumbIds.clear()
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

    val context = LocalContext.current
    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    LaunchedEffect(autoScanTrigger) {
        if (autoScanTrigger > 0) {
            tab = 0
            scannerOpen = true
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
                    showRefresh = tab == 0 && !scannerOpen,
                    onRefresh = { controller.triggerDiscovery() }
                )
            },
            bottomBar = {
                if (!scannerOpen) {
                    MobileBottomNav(selectedTab = tab, peerCount = state.peers.size, onSelect = { tab = it })
                }
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
            ) {
                val navKey = if (scannerOpen) -1 else tab
                AnimatedContent(
                    targetState = navKey,
                    transitionSpec = {
                        val forward = targetState >= initialState
                        (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { if (forward) it / 14 else -it / 14 }) togetherWith
                            (fadeOut(tween(150)) + slideOutHorizontally(tween(150)) { if (forward) -it / 14 else it / 14 })
                    },
                    label = "mobileNav"
                ) { currentKey ->
                    when (currentKey) {
                        -1 -> ScanQrOverlay(
                            state = state,
                            controller = controller,
                            stagedUris = stagedUris,
                            onClose = { scannerOpen = false }
                        )
                        0 -> SendTab(
                            state = state,
                            stagedCount = stagedUris.size,
                            onScanQr = { scannerOpen = true },
                            onShowQr = { showQrModal = true },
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
                                    pendingSendPeer = peer
                                    filePicker.launch(arrayOf("*/*"))
                                }
                            },
                            onTextToPeer = { peer ->
                                textTargetPeer = peer
                                textDraft = ""
                            },
                            onReceiveFromPeer = { peer -> loadFromTv(peer) }
                        )
                        1 -> HistoryTab(state = state, controller = controller)
                        2 -> SettingsTab(state = state, controller = controller)
                    }
                }
            }
        }
    }

    // Show QR Modal
    if (showQrModal) {
        AlertDialog(
            onDismissRequest = { showQrModal = false },
            containerColor = ArcColors.SurfaceElevated,
            title = { Text("Show QR Code", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QrCodeCard(content = state.pairUri, size = 210.dp)
                    Text("PIN ${state.pin}", color = ArcColors.Cyan, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 4.sp)
                    Text("${state.host}:${state.port}", color = ArcColors.TextMuted, fontSize = 12.5.sp)
                    Text(
                        "Tip: Connect to the same Wi-Fi or the other device's hotspot before scanning.",
                        color = ArcColors.Cyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ArcColors.Cyan.copy(alpha = 0.12f))
                            .border(1.dp, ArcColors.Cyan.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showQrModal = false }) { Text("Close") }
            }
        )
    }

    // Send Text Modal (restored beside Send File)
    textTargetPeer?.let { target ->
        AlertDialog(
            onDismissRequest = { textTargetPeer = null },
            containerColor = ArcColors.SurfaceElevated,
            title = { Text("Send Text to ${target.name}", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = textDraft,
                    onValueChange = { textDraft = it },
                    placeholder = { Text("Type text or paste a link…") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    colors = arcTextFieldColors()
                )
            },
            dismissButton = {
                TextButton(onClick = { textTargetPeer = null }) {
                    Text("Cancel", color = ArcColors.TextMuted)
                }
            },
            confirmButton = {
                Button(
                    enabled = textDraft.isNotBlank(),
                    onClick = {
                        controller.sendClipboard(target, textDraft)
                        textTargetPeer = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = if (ArcColors.IsLight) Color.White else ArcColors.Bg)
                ) {
                    Text("Send Text", fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // Incoming file approval dialog — modern card layout with file badges & clear actions
    state.pendingRequest?.let { req ->
        var trust by remember(req.sessionId) { mutableStateOf(true) }
        Dialog(
            onDismissRequest = { controller.respondToPending(false, false) },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .widthIn(max = 460.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.SurfaceElevated)
                    .border(1.dp, ArcColors.Indigo.copy(alpha = 0.45f), RoundedCornerShape(24.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header with icon + sender badge + summary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(ArcColors.Cyan.copy(alpha = 0.25f), ArcColors.Indigo.copy(alpha = 0.28f))
                                )
                            )
                            .border(1.dp, ArcColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(ArcIcons.Download, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(22.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("Incoming Files", color = ArcColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                req.fromName,
                                color = ArcColors.Cyan,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(ArcColors.Indigo.copy(alpha = 0.2f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    "${req.files.size} ${if (req.files.size == 1) "file" else "files"} • ${NetUtils.formatBytes(req.totalBytes)}",
                                    color = ArcColors.TextPrimary,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Clean file card list
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(req.files, key = { it.id }) { f ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ArcColors.Surface)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FileThumbnail(
                                fileName = f.name,
                                mime = f.mime,
                                size = 38.dp
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    f.name,
                                    color = ArcColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    NetUtils.formatBytes(f.size),
                                    color = ArcColors.TextMuted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Remember device toggle row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(12.dp))
                        .clickable { trust = !trust }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = trust, onCheckedChange = { trust = it })
                    Column {
                        Text("Remember this device", color = ArcColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("Auto-accept future files from ${req.fromName}", color = ArcColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                // Clear dual action buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { controller.respondToPending(false, false) },
                        modifier = Modifier.weight(0.9f).height(46.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Decline", color = ArcColors.Danger, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                    Button(
                        onClick = { controller.respondToPending(true, trust) },
                        modifier = Modifier.weight(1.3f).height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ArcColors.Cyan,
                            contentColor = if (ArcColors.IsLight) Color.White else ArcColors.Bg
                        )
                    ) {
                        Text(
                            if (req.files.size > 1) "Accept (${req.files.size})" else "Accept",
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }
    }

    // Receive from TV modal — enlarged full-width dialog with type filters & lazy real thumbnails
    receivePeer?.let { tv ->
        val categories = listOf("All", "Images", "Videos", "PDF", "Other")
        val countByCat = remember(receiveFiles) {
            val imgs = receiveFiles.count { ThumbCache.isImage(it.name, it.mime) }
            val vids = receiveFiles.count { ThumbCache.isVideo(it.name, it.mime) }
            val pdfs = receiveFiles.count { ThumbCache.isPdf(it.name, it.mime) }
            val other = (receiveFiles.size - imgs - vids - pdfs).coerceAtLeast(0)
            mapOf("All" to receiveFiles.size, "Images" to imgs, "Videos" to vids, "PDF" to pdfs, "Other" to other)
        }
        val filteredFiles = remember(receiveFiles, receiveFilter) {
            when (receiveFilter) {
                "Images" -> receiveFiles.filter { ThumbCache.isImage(it.name, it.mime) }
                "Videos" -> receiveFiles.filter { ThumbCache.isVideo(it.name, it.mime) }
                "PDF" -> receiveFiles.filter { ThumbCache.isPdf(it.name, it.mime) }
                "Other" -> receiveFiles.filter {
                    !ThumbCache.isImage(it.name, it.mime) &&
                        !ThumbCache.isVideo(it.name, it.mime) &&
                        !ThumbCache.isPdf(it.name, it.mime)
                }
                else -> receiveFiles
            }
        }

        Dialog(
            onDismissRequest = { receivePeer = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .fillMaxHeight(0.86f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.SurfaceElevated)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(24.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Receive from ${tv.name}",
                            color = ArcColors.TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!receiveLoading && receiveFiles.isNotEmpty()) {
                            Text(
                                "${filteredFiles.size} of ${receiveFiles.size} files",
                                color = ArcColors.TextMuted,
                                fontSize = 12.sp
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { loadFromTv(tv) }) {
                            Icon(ArcIcons.Refresh, contentDescription = "Refresh", tint = ArcColors.Cyan)
                        }
                        IconButton(onClick = { receivePeer = null }) {
                            Icon(ArcIcons.Close, contentDescription = "Close", tint = ArcColors.TextMuted)
                        }
                    }
                }

                if (!receiveLoading && receiveFiles.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(categories) { cat ->
                            val selected = receiveFilter == cat
                            val count = countByCat[cat] ?: 0
                            Surface(
                                color = if (selected) ArcColors.Cyan.copy(alpha = 0.22f) else ArcColors.Surface,
                                shape = RoundedCornerShape(99.dp),
                                modifier = Modifier
                                    .clickable { receiveFilter = cat }
                                    .border(
                                        1.dp,
                                        if (selected) ArcColors.Cyan else ArcColors.Border,
                                        RoundedCornerShape(99.dp)
                                    )
                            ) {
                                Text(
                                    "$cat ($count)",
                                    color = if (selected) ArcColors.Cyan else ArcColors.TextMuted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        receiveLoading -> Text("Loading files from TV…", color = ArcColors.TextMuted, fontSize = 14.sp, modifier = Modifier.align(Alignment.Center))
                        receiveError != null -> Text(receiveError ?: "Error", color = ArcColors.Danger, fontSize = 14.sp, modifier = Modifier.align(Alignment.Center))
                        receiveFiles.isEmpty() -> Text(
                            "No files found on ${tv.name}. Allow storage access in ArcDrop TV Settings or tap Add Files.",
                            color = ArcColors.TextMuted,
                            fontSize = 13.5.sp,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        filteredFiles.isEmpty() -> Text(
                            "No $receiveFilter files found on ${tv.name}.",
                            color = ArcColors.TextMuted,
                            fontSize = 13.5.sp,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(filteredFiles, key = { it.id }) { rf ->
                                    LaunchedEffect(rf.id) {
                                        if ((rf.hasThumb || ThumbCache.supportsThumb(rf.name, rf.mime)) &&
                                            requestedThumbIds[rf.id] != true
                                        ) {
                                            requestedThumbIds[rf.id] = true
                                            controller.fetchPeerThumb(tv, rf.id) { bytes ->
                                                if (bytes != null && bytes.isNotEmpty()) {
                                                    remoteThumbs[rf.id] = bytes
                                                }
                                            }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(ArcColors.Surface)
                                            .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        FileThumbnail(
                                            fileName = rf.name,
                                            mime = rf.mime,
                                            remoteBytes = remoteThumbs[rf.id],
                                            size = 48.dp
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(rf.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(NetUtils.formatBytes(rf.size), color = ArcColors.TextMuted, fontSize = 11.5.sp)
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
                                            Text("Get", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { receivePeer = null },
                        modifier = Modifier.weight(if (!receiveLoading && filteredFiles.isNotEmpty()) 0.8f else 1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Close", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                    }
                    if (!receiveLoading && filteredFiles.isNotEmpty()) {
                        Button(
                            onClick = {
                                val list = filteredFiles
                                receivePeer = null
                                tab = 0
                                controller.receiveFilesFromPeer(tv, list)
                            },
                            modifier = Modifier.weight(1.4f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                        ) {
                            Text(
                                if (receiveFilter == "All") "Receive All (${filteredFiles.size})" else "Receive $receiveFilter (${filteredFiles.size})",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileTopBar(state: ArcDropState, showRefresh: Boolean, onRefresh: () -> Unit) {
    val pulseTx = rememberInfiniteTransition(label = "topDot")
    val dotAlpha by pulseTx.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(950, easing = LinearEasing), RepeatMode.Reverse),
        label = "topDotAlpha"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            ArcDropLogoMark(size = 36.dp)
            Column {
                Text("ArcDrop", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background((if (state.serverReady) ArcColors.Success else ArcColors.Cyan).copy(alpha = dotAlpha))
                    )
                    Text(
                        if (state.serverReady) "${state.host}:${state.port} • PIN ${state.pin}" else "Starting LAN…",
                        color = ArcColors.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (showRefresh) {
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
        Triple(0, "Share", ArcIcons.Send),
        Triple(1, "History", ArcIcons.History),
        Triple(2, "Settings", ArcIcons.Settings)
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
                    .padding(horizontal = 22.dp, vertical = 7.dp),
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
                    text = if (idx == 0 && peerCount > 0) "Share ($peerCount)" else label,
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
    onScanQr: () -> Unit,
    onShowQr: () -> Unit,
    onClearStaged: () -> Unit,
    onClearTransfers: () -> Unit,
    onCancelTransfer: (String) -> Unit,
    onCancelAll: () -> Unit,
    onRetryTransfer: (String) -> Unit,
    onRetryAll: () -> Unit,
    onSendToPeer: (PeerDevice) -> Unit,
    onTextToPeer: (PeerDevice) -> Unit,
    onReceiveFromPeer: (PeerDevice) -> Unit
) {
    var showAllTransfers by remember { mutableStateOf(false) }
    val activeCount = state.transfers.count { it.status == "active" }
    val queuedCount = state.transfers.count { it.status == "queued" }
    val failedCount = state.transfers.count { (it.status == "failed" || it.status == "cancelled") && it.retryAvailable }
    val visibleTransfers = if (showAllTransfers) state.transfers else state.transfers.take(4)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Top Card: Scan QR (left) & Show QR (right)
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
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ArcDropLogoMark(size = 44.dp)
                    Column(Modifier.weight(1f)) {
                        Text("Ready to send", color = ArcColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (stagedCount > 0) "$stagedCount file${if (stagedCount == 1) "" else "s"} ready — tap a device or Scan QR"
                            else "Scan a QR code or tap a nearby device below",
                            color = ArcColors.TextMuted,
                            fontSize = 12.sp
                        )
                    }
                    if (stagedCount > 0) {
                        TextButton(onClick = onClearStaged) {
                            Text("Clear", color = ArcColors.Danger, fontSize = 12.sp)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onScanQr,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = if (ArcColors.IsLight) Color.White else ArcColors.Bg)
                    ) {
                        Icon(ArcIcons.QrScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Scan QR", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = onShowQr,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(ArcIcons.QrCode, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Show QR", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // 2. Section: NEARBY DEVICES (always above TRANSFERS)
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
                    val pulseTx = rememberInfiniteTransition(label = "radarPulse")
                    val pulseScale by pulseTx.animateFloat(
                        initialValue = 0.90f,
                        targetValue = 1.12f,
                        animationSpec = infiniteRepeatable(tween(950, easing = LinearEasing), RepeatMode.Reverse),
                        label = "radarScale"
                    )
                    Icon(ArcIcons.Spark, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size((28f * pulseScale).dp))
                    Text("Searching local Wi-Fi…", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Open ArcDrop on your TV or computer, or tap Scan QR above.",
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
                    onText = { onTextToPeer(peer) },
                    onReceive = { onReceiveFromPeer(peer) }
                )
            }
        }

        // 3. Section (BELOW Nearby Devices): TRANSFERS progress, queue, speed, View All, Cancel & Resend
        if (state.transfers.isNotEmpty()) {
            item {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (queuedCount > 0) "TRANSFERS (${state.transfers.size}) • $queuedCount queued"
                            else "TRANSFERS (${state.transfers.size})",
                            color = ArcColors.Cyan,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (state.transfers.size > 4) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(ArcColors.Cyan.copy(alpha = 0.16f))
                                    .border(1.dp, ArcColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
                                    .clickable { showAllTransfers = !showAllTransfers }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (showAllTransfers) "Show Less" else "View All (${state.transfers.size})",
                                    color = ArcColors.Cyan,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    val hasDone = state.transfers.any { it.status == "completed" }
                    if (activeCount > 0 || queuedCount > 0 || failedCount > 0 || hasDone) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (activeCount > 0 || queuedCount > 0) {
                                Text("Cancel All", color = ArcColors.Danger, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clickable { onCancelAll() })
                            }
                            if (failedCount > 0) {
                                Text("Resend All ($failedCount)", color = ArcColors.Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clickable { onRetryAll() })
                            }
                            if (hasDone) {
                                Text("Clear Done", color = ArcColors.TextMuted, fontSize = 12.sp, modifier = Modifier.clickable { onClearTransfers() })
                            }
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
                            if (showAllTransfers) "Show fewer" else "View all ${state.transfers.size} files",
                            color = ArcColors.Cyan,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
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
        "queued" -> ArcColors.Indigo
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
            Text(t.fileName, color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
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
                        "queued" -> "Queued"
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
        val animatedProgress by animateFloatAsState(
            targetValue = t.progress.coerceIn(0f, 1f),
            animationSpec = tween(180),
            label = "txProgress"
        )
        LinearProgressIndicator(
            progress = { animatedProgress },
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
                t.status == "active" || t.status == "queued" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (t.status == "queued") "Waiting" else if (etaText.isNotEmpty()) "$pct% • $etaText" else "$pct%",
                            color = ArcColors.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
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
    onText: () -> Unit,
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
                Text(peer.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${peer.type.wire.uppercase()} • ${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onSend,
                modifier = Modifier.weight(1.3f).height(44.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
            ) {
                Icon(ArcIcons.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(if (stagedCount > 1) "Send ($stagedCount)" else "Send File", fontWeight = FontWeight.Bold, maxLines = 1, fontSize = 13.sp)
            }
            if (peer.type == DeviceType.TV) {
                OutlinedButton(
                    onClick = onReceive,
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Receive", color = ArcColors.Cyan, fontWeight = FontWeight.Bold, maxLines = 1, fontSize = 12.5.sp)
                }
            } else if (peer.type == DeviceType.DESKTOP) {
                OutlinedButton(
                    onClick = onText,
                    modifier = Modifier.weight(0.9f).height(44.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Text", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold, maxLines = 1, fontSize = 12.5.sp)
                }
            }
        }
    }
}

@Composable
private fun ScanQrOverlay(
    state: ArcDropState,
    controller: ArcDropController,
    stagedUris: MutableList<Uri>,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var isPairing by remember { mutableStateOf(false) }
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCamera = granted
    }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("45820") }
    var pin by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        if (!hasCamera) permLauncher.launch(Manifest.permission.CAMERA)
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (stagedUris.isNotEmpty()) "Scan QR to send ${stagedUris.size} file(s)" else "Scan Device QR",
                    color = ArcColors.TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = onClose) { Text("Back", color = ArcColors.Cyan, fontWeight = FontWeight.Bold) }
            }
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(ArcColors.Cyan.copy(alpha = 0.12f))
                    .border(1.dp, ArcColors.Cyan.copy(alpha = 0.38f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(ArcIcons.Spark, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(18.dp))
                Text(
                    "Tip: First connect to the same Wi-Fi or the other device's hotspot before scanning to share at max speed.",
                    color = ArcColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 16.sp
                )
            }
        }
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
                                onClose()
                                if (stagedUris.isNotEmpty()) {
                                    val toSend = stagedUris.toList()
                                    controller.sendUris(peer, toSend) { sr -> if (sr.isSuccess) stagedUris.clear() }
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
                    Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) { Text("Enable Camera") }
                }
            }
        }

        if (stagedUris.isNotEmpty() && state.peers.isNotEmpty()) {
            item {
                Text("OR TAP A NEARBY DEVICE", color = ArcColors.TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            }
            items(state.peers, key = { "quick-${it.id}" }) { peer ->
                Button(
                    onClick = {
                        val toSend = stagedUris.toList()
                        onClose()
                        controller.sendUris(peer, toSend) { sr -> if (sr.isSuccess) stagedUris.clear() }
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
                OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("IP Address") }, modifier = Modifier.fillMaxWidth(), singleLine = true, colors = arcTextFieldColors())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Port") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                    OutlinedTextField(value = pin, onValueChange = { pin = it.take(4) }, label = { Text("PIN") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                }
                Button(
                    onClick = {
                        isPairing = true
                        controller.pairByUriOrManual(host, port.toIntOrNull() ?: 45820, pin) { res ->
                            isPairing = false
                            res.onSuccess { peer ->
                                onClose()
                                if (stagedUris.isNotEmpty()) {
                                    val toSend = stagedUris.toList()
                                    controller.sendUris(peer, toSend) { sr -> if (sr.isSuccess) stagedUris.clear() }
                                }
                            }
                        }
                    },
                    enabled = !isPairing && host.isNotBlank() && pin.length == 4,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                ) {
                    Text(if (isPairing) "Connecting…" else "Connect", fontWeight = FontWeight.Bold)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}

@Composable
private fun HistoryTab(state: ArcDropState, controller: ArcDropController) {
    val context = LocalContext.current
    var histFilter by remember { mutableIntStateOf(0) } // 0 All, 1 Sent, 2 Received, 3 Clipboard
    val filtered = state.history.filter {
        when (histFilter) {
            1 -> it.direction == "send"
            2 -> it.direction == "receive"
            else -> true
        }
    }
    val sentColor = ArcColors.Cyan
    val recvColor = ArcColors.Success

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val tabs = listOf(
                        "All",
                        "Sent",
                        "Received",
                        if (state.clipboard.isNotEmpty()) "Clipboard (${state.clipboard.size})" else "Clipboard"
                    )
                    items(tabs.size) { idx ->
                        val active = histFilter == idx
                        Surface(
                            color = if (active) ArcColors.Cyan.copy(alpha = 0.2f) else ArcColors.Surface,
                            shape = RoundedCornerShape(99.dp),
                            modifier = Modifier
                                .clickable { histFilter = idx }
                                .border(1.dp, if (active) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(99.dp))
                        ) {
                            Text(
                                tabs[idx],
                                color = if (active) ArcColors.Cyan else ArcColors.TextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                if (histFilter == 3 && state.clipboard.isNotEmpty()) {
                    TextButton(onClick = { controller.clearClipboard() }) {
                        Text("Clear", color = ArcColors.Danger, fontSize = 12.sp)
                    }
                } else if (histFilter != 3 && state.history.isNotEmpty()) {
                    TextButton(onClick = { controller.clearHistory() }) {
                        Text("Clear", color = ArcColors.Danger, fontSize = 12.sp)
                    }
                }
            }
        }

        if (histFilter == 3) {
            if (state.clipboard.isEmpty()) {
                item { EmptyCard("No clipboard text yet", "Sent and received text from Desktop appears here with Copy & Delete.") }
            } else {
                items(state.clipboard, key = { it.id }) { c ->
                    val isSent = c.direction == "send"
                    val accent = if (isSent) sentColor else recvColor
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(ArcColors.Surface)
                            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(accent.copy(alpha = 0.16f))
                                    .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    if (isSent) "SENT" else "RECEIVED",
                                    color = accent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Text(
                                "${if (isSent) "To" else "From"} ${c.fromName}",
                                color = ArcColors.TextMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            c.text,
                            color = ArcColors.TextPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (c.isUrl) {
                                TextButton(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(c.text)))
                                    }.onFailure {
                                        Toast.makeText(context, "Could not open link", Toast.LENGTH_SHORT).show()
                                    }
                                }) {
                                    Icon(ArcIcons.OpenInNew, contentDescription = "Open", tint = accent, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Open", color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            TextButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("ArcDrop", c.text))
                                Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                            }) {
                                Icon(ArcIcons.Copy, contentDescription = "Copy", tint = ArcColors.Cyan, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy", color = ArcColors.Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            IconButton(onClick = { controller.deleteClipboardItem(c.id) }) {
                                Icon(ArcIcons.Delete, contentDescription = "Delete", tint = ArcColors.Danger, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        } else if (filtered.isEmpty()) {
            item { EmptyCard("No history yet", "Sent and received files appear here.") }
        } else {
            items(filtered, key = { it.id }) { h ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(16.dp))
                        .clickable { if (h.path.isNotBlank()) openPathOrUri(context, h.path, h.mime) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FileThumbnail(
                        fileName = h.fileName,
                        mime = h.mime,
                        localPath = h.path,
                        thumbKey = h.id,
                        thumbPath = h.thumbPath,
                        size = 46.dp
                    )
                    Column(Modifier.weight(1f)) {
                        Text(h.fileName, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${if (h.direction == "send") "SENT" else "RECEIVED"} • ${h.peerName} • ${NetUtils.formatBytes(h.size)}",
                            color = if (h.status == "completed") ArcColors.TextMuted else ArcColors.Danger,
                            fontSize = 11.sp
                        )
                    }
                    if (h.path.isNotBlank()) {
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
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun SettingsTab(state: ArcDropState, controller: ArcDropController) {
    var nameDraft by remember(state.deviceName) { mutableStateOf(state.deviceName) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) controller.setCustomDownloadTree(treeUri)
    }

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
                        Text("Auto-accept trusted devices", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Skip confirmation from paired & remembered devices.", color = ArcColors.TextMuted, fontSize = 12.sp)
                    }
                    Switch(checked = state.autoAcceptTrusted, onCheckedChange = { controller.setAutoAcceptTrusted(it) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-accept everyone", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Skip confirmation prompt on trusted Wi-Fi.", color = ArcColors.TextMuted, fontSize = 12.sp)
                    }
                    Switch(checked = state.autoAccept, onCheckedChange = { controller.setAutoAccept(it) })
                }
                Column {
                    Text("Pairing PIN: ${state.pin}", color = ArcColors.Cyan, fontWeight = FontWeight.Bold)
                    Text("Fingerprint: ${state.fingerprint}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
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
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Trusted Devices", color = ArcColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    if (state.trustedDevices.isNotEmpty()) {
                        Text(
                            "${state.trustedDevices.size} paired",
                            color = ArcColors.Cyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                if (state.trustedDevices.isEmpty()) {
                    Text(
                        "No trusted devices yet. Scan a QR code or check \"Remember this device\" when accepting files.",
                        color = ArcColors.TextMuted,
                        fontSize = 12.sp
                    )
                } else {
                    state.trustedDevices.forEach { dev ->
                        val icon = when (DeviceType.fromWire(dev.type)) {
                            DeviceType.TV -> ArcIcons.Tv
                            DeviceType.DESKTOP -> ArcIcons.Desktop
                            DeviceType.MOBILE -> ArcIcons.Phone
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ArcColors.SurfaceElevated)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ArcColors.Indigo.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(icon, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(18.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${dev.type.uppercase()} • ${dev.fingerprint}", color = ArcColors.TextMuted, fontSize = 11.sp)
                            }
                            TextButton(onClick = { controller.removeTrusted(dev.id) }) {
                                Text("Remove", color = ArcColors.Danger, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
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
                Text("Download Folder", color = ArcColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(state.downloadDir, color = ArcColors.TextPrimary, fontSize = 12.sp)
                Text("Files are saved inside an ArcDrop subfolder automatically.", color = ArcColors.TextMuted, fontSize = 11.sp)
                Button(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                ) {
                    Text("Choose Folder", fontWeight = FontWeight.Bold)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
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
