package com.arcdrop.tv

import android.Manifest
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.core.content.FileProvider
import com.arcdrop.core.data.ArcDropController
import com.arcdrop.core.data.ArcDropRuntime
import com.arcdrop.core.model.AppThemeMode
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.net.NetUtils
import com.arcdrop.core.ui.ArcColors
import com.arcdrop.core.ui.ArcDropLogoMark
import com.arcdrop.core.ui.ArcDropTheme
import com.arcdrop.core.ui.ArcIcons
import com.arcdrop.core.ui.FileThumbnail
import com.arcdrop.core.ui.QrCodeCard
import java.io.File

class TvMainActivity : ComponentActivity() {
    private lateinit var controller: ArcDropController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ArcDropRuntime.get(
            context = this,
            deviceType = DeviceType.TV,
            platformName = "android-tv",
            defaultName = if (!Build.MODEL.isNullOrBlank()) "${Build.MODEL} TV" else "Living Room TV"
        )

        setContent {
            val st by controller.state.collectAsState()
            ArcDropTheme(mode = st.themeMode) {
                ArcDropTvApp(controller = controller)
            }
        }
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
}

@Composable
private fun ArcDropTvApp(controller: ArcDropController) {
    val state by controller.state.collectAsState()
    var section by remember { mutableIntStateOf(0) } // 0 Receive (+Nearby), 1 History (Sent/Received), 2 Settings
    var showAllOverlay by remember { mutableStateOf(false) }
    val context = LocalContext.current

    BackHandler(enabled = section != 0) {
        section = 0
    }

    val sharePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) controller.addSharedFilesFromDevice(uris)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) controller.setCustomDownloadTree(treeUri)
    }
    val mediaPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Toast.makeText(context, "TV media access updated", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(Unit) {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        runCatching { mediaPermLauncher.launch(perms) }
    }

    LaunchedEffect(state.latestToast?.id) {
        state.latestToast?.let {
            Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show()
            controller.consumeToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(ArcColors.BgTop, ArcColors.Bg, ArcColors.BgBottom),
                    radius = 1400f
                )
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 36.dp, vertical = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(32.dp)
        ) {
            // Left D-pad Navigation Rail (Receive, History, Settings)
            Column(
                modifier = Modifier
                    .width(230.dp)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(bottom = 14.dp, start = 6.dp)
                    ) {
                        ArcDropLogoMark(size = 44.dp)
                        Column {
                            Text("ArcDrop", color = ArcColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                            Text("TV EDITION", color = ArcColors.Cyan, fontSize = 10.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    TvNavButton("Receive", ArcIcons.QrCode, section == 0) { section = 0 }
                    TvNavButton("History (${state.history.size + state.inbox.size})", ArcIcons.History, section == 1) { section = 1 }
                    TvNavButton("Settings", ArcIcons.Settings, section == 2) { section = 2 }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(ArcColors.Surface.copy(alpha = 0.85f))
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val pulseTransition = rememberInfiniteTransition(label = "tvPulse")
                        val pulseAlpha by pulseTransition.animateFloat(
                            initialValue = 0.45f,
                            targetValue = 1f,
                            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
                            label = "tvPulseAlpha"
                        )
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background((if (state.accepting) ArcColors.Success else ArcColors.Danger).copy(alpha = if (state.accepting) pulseAlpha else 1f))
                        )
                        Text(
                            if (state.accepting) "Ready to receive" else "Paused",
                            color = ArcColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text("${state.host}:${state.port}", color = ArcColors.TextMuted, fontSize = 12.sp)
                }
            }

            // Right Main 10-foot Stage with smooth transition
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                AnimatedContent(
                    targetState = section,
                    transitionSpec = {
                        (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { it / 16 }) togetherWith
                            (fadeOut(tween(160)) + slideOutHorizontally(tween(160)) { -it / 16 })
                    },
                    label = "tvStage"
                ) { targetSection ->
                    when (targetSection) {
                        0 -> TvReceiveStage(state = state, controller = controller)
                        1 -> TvHistoryStage(
                            state = state,
                            onOpen = { path, mime -> openPathOnTv(context, path, mime) },
                            onAddFiles = {
                                runCatching { sharePicker.launch(arrayOf("*/*")) }.onFailure {
                                    Toast.makeText(context, "No file picker found on this TV", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onClear = { controller.clearHistory() }
                        )
                        2 -> TvSettingsStage(
                            state = state,
                            controller = controller,
                            onPickFolder = {
                                runCatching { folderPicker.launch(null) }.onFailure {
                                    Toast.makeText(context, "No folder picker on this TV", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onAllowMedia = {
                                val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    arrayOf(
                                        Manifest.permission.READ_MEDIA_IMAGES,
                                        Manifest.permission.READ_MEDIA_VIDEO,
                                        Manifest.permission.READ_MEDIA_AUDIO
                                    )
                                } else {
                                    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                                }
                                runCatching { mediaPermLauncher.launch(perms) }
                            }
                        )
                    }
                }
            }
        }

        // Big-screen multi-file transfer queue with live speed, View All, Cancel & Resend
        val nowMs = System.currentTimeMillis()
        val activeTransfers = state.transfers.filter { it.status == "active" }
        val queuedTransfers = state.transfers.filter { it.status == "queued" }
        val failedTransfers = state.transfers.filter { (it.status == "failed" || it.status == "cancelled") && it.retryAvailable }
        val recentDone = if (activeTransfers.isEmpty() && queuedTransfers.isEmpty() && failedTransfers.isEmpty()) {
            state.transfers.filter { it.status == "completed" && (nowMs - it.updatedAt) < 8_000L }
        } else emptyList()
        val overlayItems = activeTransfers + queuedTransfers + failedTransfers + recentDone
        val displayedOverlay = if (showAllOverlay) overlayItems else overlayItems.take(4)
        if (overlayItems.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 22.dp)
                    .width(740.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.SurfaceElevated.copy(alpha = 0.97f))
                    .border(2.dp, if (failedTransfers.isNotEmpty() && activeTransfers.isEmpty() && queuedTransfers.isEmpty()) ArcColors.Danger else ArcColors.Cyan, RoundedCornerShape(24.dp))
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        when {
                            activeTransfers.isNotEmpty() && queuedTransfers.isNotEmpty() ->
                                "Transferring 1 file • ${queuedTransfers.size} queued"
                            activeTransfers.isNotEmpty() -> "Transferring ${activeTransfers.size} file(s)"
                            queuedTransfers.isNotEmpty() -> "${queuedTransfers.size} file(s) queued"
                            failedTransfers.isNotEmpty() -> "${failedTransfers.size} transfer(s) stopped"
                            else -> "Transfer complete"
                        },
                        color = ArcColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (overlayItems.size > 4) {
                            TvActionButton(if (showAllOverlay) "Show Less" else "View All (${overlayItems.size})", ArcIcons.History) {
                                showAllOverlay = !showAllOverlay
                            }
                        }
                        if (activeTransfers.isNotEmpty() || queuedTransfers.isNotEmpty()) {
                            TvActionButton("Cancel All", ArcIcons.Close) { controller.cancelAllTransfers() }
                        }
                        if (failedTransfers.isNotEmpty()) {
                            TvActionButton("Resend All", ArcIcons.Refresh) { controller.retryAllFailed() }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.height(minOf(displayedOverlay.size * 76, if (showAllOverlay) 380 else 220).dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(displayedOverlay, key = { it.id }) { tx ->
                        val pct = (tx.progress * 100).toInt().coerceIn(0, 100)
                        val speedText = if (tx.speedBps > 0L) NetUtils.formatSpeed(tx.speedBps) else "Starting…"
                        val accent = when (tx.status) {
                            "completed" -> ArcColors.Success
                            "failed", "cancelled" -> ArcColors.Danger
                            "queued" -> ArcColors.Indigo
                            else -> ArcColors.Cyan
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(tx.fileName, color = ArcColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(
                                        when (tx.status) {
                                            "completed" -> "Done • $speedText"
                                            "queued" -> "Queued"
                                            "cancelled" -> "Cancelled"
                                            "failed" -> "Failed"
                                            else -> "$pct% • $speedText"
                                        },
                                        color = accent,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                val animProg by animateFloatAsState(tx.progress.coerceIn(0f, 1f), tween(180), label = "tvTxProg")
                                LinearProgressIndicator(
                                    progress = { animProg },
                                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
                                    color = accent,
                                    trackColor = ArcColors.Border
                                )
                            }
                            if (tx.status == "active" || tx.status == "queued") {
                                TvActionButton("Cancel", ArcIcons.Close) { controller.cancelTransfer(tx.id) }
                            } else if ((tx.status == "failed" || tx.status == "cancelled") && tx.retryAvailable) {
                                TvActionButton("Resend", ArcIcons.Refresh) { controller.retryTransfer(tx.id) }
                            }
                        }
                    }
                }
            }
        }
    }

    state.pendingRequest?.let { req ->
        Dialog(
            onDismissRequest = { controller.respondToPending(false, false) },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.56f)
                    .widthIn(max = 620.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(ArcColors.SurfaceElevated)
                    .border(2.dp, ArcColors.Cyan.copy(alpha = 0.55f), RoundedCornerShape(26.dp))
                    .padding(26.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(ArcColors.Cyan.copy(alpha = 0.18f))
                            .border(1.5.dp, ArcColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(ArcIcons.Download, contentDescription = null, tint = ArcColors.Cyan, modifier = Modifier.size(28.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Incoming Files", color = ArcColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                        Text(
                            "${req.fromName} • ${req.files.size} ${if (req.files.size == 1) "file" else "files"} • ${NetUtils.formatBytes(req.totalBytes)}",
                            color = ArcColors.Cyan,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(req.files, key = { it.id }) { f ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ArcColors.Surface)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            FileThumbnail(fileName = f.name, mime = f.mime, size = 42.dp)
                            Text(
                                f.name,
                                color = ArcColors.TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(NetUtils.formatBytes(f.size), color = ArcColors.TextMuted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.End)
                ) {
                    Button(
                        onClick = { controller.respondToPending(false, false) },
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Surface, contentColor = ArcColors.Danger)
                    ) { Text("Decline", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    Button(
                        onClick = { controller.respondToPending(true, true) },
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = if (ArcColors.IsLight) Color.White else ArcColors.Bg)
                    ) {
                        Text(
                            if (req.files.size > 1) "Accept (${req.files.size})" else "Accept",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvReceiveStage(state: ArcDropState, controller: ArcDropController) {
    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(42.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                state.deviceName,
                color = ArcColors.TextPrimary,
                fontSize = 40.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = 46.sp
            )
            Text(
                "Open ArcDrop on your phone or computer and scan the QR code to send photos, videos, or APKs straight to this TV.",
                color = ArcColors.TextMuted,
                fontSize = 18.sp,
                lineHeight = 26.sp
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface.copy(alpha = 0.85f))
                    .border(1.dp, ArcColors.Indigo.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 24.dp, vertical = 16.dp)
            ) {
                Column {
                    Text("PAIRING PIN", color = ArcColors.TextMuted, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                    Text(state.pin, color = ArcColors.Cyan, fontSize = 36.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 6.sp)
                }
                Box(Modifier.width(1.dp).height(46.dp).background(ArcColors.Border))
                Column {
                    Text("LOCAL ADDRESS", color = ArcColors.TextMuted, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                    Text("${state.host}:${state.port}", color = ArcColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 4.dp)) {
                TvActionButton("Scan Wi-Fi", ArcIcons.Refresh) { controller.triggerDiscovery() }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(ArcColors.Surface.copy(alpha = 0.85f))
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "NEARBY DEVICES (${state.peers.size})",
                    color = ArcColors.Cyan,
                    fontSize = 11.sp,
                    letterSpacing = 1.8.sp,
                    fontWeight = FontWeight.Bold
                )
                if (state.peers.isEmpty()) {
                    Text(
                        "Listening on Wi-Fi — open ArcDrop on your phone or PC to connect.",
                        color = ArcColors.TextMuted,
                        fontSize = 14.sp
                    )
                } else {
                    state.peers.take(4).forEach { peer ->
                        val icon = when (peer.type) {
                            DeviceType.TV -> ArcIcons.Tv
                            DeviceType.DESKTOP -> ArcIcons.Desktop
                            DeviceType.MOBILE -> ArcIcons.Phone
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(icon, null, tint = ArcColors.Cyan, modifier = Modifier.size(22.dp))
                            Text(peer.name, color = ArcColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        val qrGlowTx = rememberInfiniteTransition(label = "tvQrGlow")
        val qrGlowAlpha by qrGlowTx.animateFloat(
            initialValue = 0.28f,
            targetValue = 0.72f,
            animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Reverse),
            label = "tvQrGlowAlpha"
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(30.dp))
                .background(ArcColors.Surface)
                .border(2.dp, ArcColors.Cyan.copy(alpha = qrGlowAlpha), RoundedCornerShape(30.dp))
                .padding(28.dp)
        ) {
            QrCodeCard(content = state.pairUri, size = 240.dp)
            Text("Scan with ArcDrop Mobile", color = ArcColors.TextMuted, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(
                "Tip: Connect to the same Wi-Fi or the other device's hotspot before scanning.",
                color = ArcColors.Cyan,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .widthIn(max = 260.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(ArcColors.Cyan.copy(alpha = 0.12f))
                    .border(1.dp, ArcColors.Cyan.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

private data class TvHistRow(
    val id: String,
    val thumbKey: String,
    val thumbPath: String?,
    val name: String,
    val mime: String,
    val size: Long,
    val direction: String, // send | receive
    val peerName: String,
    val status: String,
    val path: String
)

@Composable
private fun TvHistoryStage(
    state: ArcDropState,
    onOpen: (String, String) -> Unit,
    onAddFiles: () -> Unit,
    onClear: () -> Unit
) {
    var filter by remember { mutableIntStateOf(0) } // 0 All, 1 Sent, 2 Received

    val merged = remember(state.history, state.inbox) {
        val out = mutableListOf<TvHistRow>()
        val seen = HashSet<String>()
        state.history.forEach { h ->
            val key = "${h.fileName}:${h.size}:${h.direction}:${h.peerName}"
            if (seen.add(key)) {
                out.add(
                    TvHistRow(
                        id = "h-${h.id}",
                        thumbKey = h.id,
                        thumbPath = h.thumbPath,
                        name = h.fileName,
                        mime = h.mime,
                        size = h.size,
                        direction = h.direction,
                        peerName = h.peerName,
                        status = h.status,
                        path = h.path
                    )
                )
            }
        }
        state.inbox.forEach { i ->
            val isSent = i.fromName.startsWith("Shared from ")
            val dir = if (isSent) "send" else "receive"
            val key = "${i.name}:${i.size}:$dir:${i.fromName}"
            if (seen.add(key)) {
                out.add(
                    TvHistRow(
                        id = "i-${i.id}",
                        thumbKey = i.id,
                        thumbPath = null,
                        name = i.name,
                        mime = i.mime,
                        size = i.size,
                        direction = dir,
                        peerName = i.fromName,
                        status = "completed",
                        path = i.path
                    )
                )
            }
        }
        out
    }

    val sentCount = merged.count { it.direction == "send" }
    val recvCount = merged.count { it.direction == "receive" }
    val visible = merged.filter {
        when (filter) {
            1 -> it.direction == "send"
            2 -> it.direction == "receive"
            else -> true
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        // Cinema-style Header
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Transfer History", color = ArcColors.TextPrimary, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    "${merged.size} files  •  $sentCount sent  •  $recvCount received",
                    color = ArcColors.TextMuted,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvActionButton("Add Files", ArcIcons.Upload) { onAddFiles() }
                if (state.history.isNotEmpty()) {
                    TvActionButton("Clear", ArcIcons.Delete) { onClear() }
                }
            }
        }

        // Clean Segmented Pill Filters
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(ArcColors.Surface.copy(alpha = 0.72f))
                .border(1.dp, ArcColors.Border, RoundedCornerShape(18.dp))
                .padding(8.dp)
        ) {
            val pills = listOf(
                Triple(0, "All (${merged.size})", ArcIcons.History),
                Triple(1, "Sent ($sentCount)", ArcIcons.Upload),
                Triple(2, "Received ($recvCount)", ArcIcons.Download)
            )
            pills.forEach { (idx, lbl, icon) ->
                val selected = filter == idx
                var focused by remember { mutableStateOf(false) }
                val scale by animateFloatAsState(if (focused) 1.05f else 1f, label = "pillScale")
                Row(
                    modifier = Modifier
                        .scale(scale)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            when {
                                focused -> ArcColors.Cyan
                                selected -> ArcColors.Indigo.copy(alpha = 0.34f)
                                else -> Color.Transparent
                            }
                        )
                        .border(
                            width = if (focused) 2.dp else 1.dp,
                            color = when {
                                focused -> Color.White
                                selected -> ArcColors.Cyan.copy(alpha = 0.6f)
                                else -> Color.Transparent
                            },
                            shape = RoundedCornerShape(12.dp)
                        )
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .clickable { filter = idx }
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = if (focused) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else if (selected) ArcColors.Cyan else ArcColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        lbl,
                        color = if (focused) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else if (selected) ArcColors.TextPrimary else ArcColors.TextMuted,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (visible.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(26.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(26.dp)),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)
            ) {
                Icon(ArcIcons.History, contentDescription = null, tint = ArcColors.Cyan.copy(alpha = 0.6f), modifier = Modifier.size(46.dp))
                Text("No transfers here yet", color = ArcColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("Files sent to, received on, or pulled from this TV will appear here.", color = ArcColors.TextMuted, fontSize = 15.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(visible, key = { it.id }) { row ->
                    var focused by remember { mutableStateOf(false) }
                    val scale by animateFloatAsState(if (focused) 1.015f else 1f, label = "histScale")
                    val isSent = row.direction == "send"
                    val dirColor = if (isSent) ArcColors.Cyan else ArcColors.Success
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .scale(scale)
                            .clip(RoundedCornerShape(22.dp))
                            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
                            .border(
                                width = if (focused) 2.5.dp else 1.dp,
                                color = if (focused) ArcColors.Cyan else ArcColors.Border,
                                shape = RoundedCornerShape(22.dp)
                            )
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable { if (row.path.isNotBlank()) onOpen(row.path, row.mime) }
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Subtle colored left accent bar
                        Box(
                            modifier = Modifier
                                .width(4.dp)
                                .height(48.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(dirColor)
                        )
                        FileThumbnail(
                            fileName = row.name,
                            mime = row.mime,
                            localPath = row.path,
                            thumbKey = row.thumbKey,
                            thumbPath = row.thumbPath,
                            size = 58.dp
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                row.name,
                                color = ArcColors.TextPrimary,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(dirColor.copy(alpha = 0.16f))
                                        .border(1.dp, dirColor.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
                                        .padding(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        if (isSent) "SENT" else "RECEIVED",
                                        color = dirColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                                Text(
                                    NetUtils.formatBytes(row.size),
                                    color = ArcColors.TextPrimary.copy(alpha = 0.85f),
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text("•", color = ArcColors.TextMuted, fontSize = 13.5.sp)
                                Text(
                                    "${if (isSent) "To" else "From"} ${row.peerName}",
                                    color = ArcColors.TextMuted,
                                    fontSize = 13.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (row.path.isNotBlank()) {
                            TvActionButton("Open", ArcIcons.Play) { onOpen(row.path, row.mime) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSettingsStage(
    state: ArcDropState,
    controller: ArcDropController,
    onPickFolder: () -> Unit,
    onAllowMedia: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("TV Settings", color = ArcColors.TextPrimary, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Theme:", color = ArcColors.TextMuted, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            AppThemeMode.entries.forEach { mode ->
                val active = state.themeMode == mode
                TvActionButton(
                    label = if (active) "${mode.label} (Active)" else mode.label,
                    icon = if (active) ArcIcons.CheckCircle else ArcIcons.Sun,
                    onClick = { controller.setThemeMode(mode) }
                )
            }
        }
        TvToggleTile(
            title = "Accepting incoming files",
            subtitle = "Allow phones and computers to discover and send files to this TV.",
            enabled = state.accepting,
            onToggle = { controller.setAccepting(!state.accepting) }
        )
        TvToggleTile(
            title = "Auto-accept on Wi-Fi",
            subtitle = "Skip the remote confirmation prompt for quick sofa transfers.",
            enabled = state.autoAccept,
            onToggle = { controller.setAutoAccept(!state.autoAccept) }
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(ArcColors.Surface)
                .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Download Folder", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(state.downloadDir, color = ArcColors.TextMuted, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Files are saved inside an ArcDrop subfolder automatically.", color = ArcColors.TextMuted, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TvActionButton("Choose Folder", ArcIcons.Folder) { onPickFolder() }
                TvActionButton("Allow TV File Browse", ArcIcons.CheckCircle) { onAllowMedia() }
            }
        }
    }
}

@Composable
private fun TvNavButton(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.04f else 1f, label = "navScale")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(16.dp))
            .background(
                when {
                    focused -> ArcColors.Cyan.copy(alpha = 0.22f)
                    selected -> ArcColors.Indigo.copy(alpha = 0.24f)
                    else -> Color.Transparent
                }
            )
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) ArcColors.Cyan else if (selected) ArcColors.Indigo.copy(alpha = 0.45f) else Color.Transparent,
                shape = RoundedCornerShape(16.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, contentDescription = null, tint = if (focused || selected) ArcColors.Cyan else ArcColors.TextMuted, modifier = Modifier.size(22.dp))
        Text(label, color = if (focused || selected) ArcColors.TextPrimary else ArcColors.TextMuted, fontSize = 17.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
private fun TvActionButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "actScale")
    Row(
        modifier = Modifier
            .scale(scale)
            .clip(RoundedCornerShape(16.dp))
            .background(if (focused) ArcColors.Cyan else ArcColors.SurfaceElevated)
            .border(2.dp, if (focused) Color.White else ArcColors.Border, RoundedCornerShape(16.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(icon, null, tint = if (focused) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else ArcColors.Cyan, modifier = Modifier.size(19.dp))
        Text(label, color = if (focused) (if (ArcColors.IsLight) Color.White else ArcColors.Bg) else ArcColors.TextPrimary, fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TvToggleTile(title: String, subtitle: String, enabled: Boolean, onToggle: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.02f else 1f, label = "togScale")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(20.dp))
            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
            .border(if (focused) 2.5.dp else 1.dp, if (focused) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(20.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onToggle() }
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = ArcColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = ArcColors.TextMuted, fontSize = 14.sp)
        }
        Text(if (enabled) "ON" else "OFF", color = if (enabled) ArcColors.Success else ArcColors.TextMuted, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
    }
}

private fun openPathOnTv(context: Context, path: String, mime: String) {
    if (path.isBlank()) {
        Toast.makeText(context, "File location unavailable", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = if (path.startsWith("content://")) {
            android.net.Uri.parse(path)
        } else {
            val file = File(path)
            if (!file.exists()) {
                Toast.makeText(context, "File not found on TV storage", Toast.LENGTH_SHORT).show()
                return
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "No TV app available to open this file", Toast.LENGTH_SHORT).show()
    }
}
