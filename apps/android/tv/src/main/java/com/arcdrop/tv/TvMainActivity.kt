package com.arcdrop.tv

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.arcdrop.core.ui.ArcColors
import com.arcdrop.core.ui.ArcDropLogoMark
import com.arcdrop.core.ui.ArcDropTheme
import com.arcdrop.core.ui.ArcIcons
import com.arcdrop.core.ui.QrCodeCard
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
import androidx.core.content.FileProvider
import com.arcdrop.core.data.ArcDropController
import com.arcdrop.core.model.AppThemeMode
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.net.NetUtils
import java.io.File

class TvMainActivity : ComponentActivity() {
    private lateinit var controller: ArcDropController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ArcDropController(
            context = this,
            deviceType = DeviceType.TV,
            platformName = "android-tv",
            defaultName = if (!Build.MODEL.isNullOrBlank()) "${Build.MODEL} TV" else "Living Room TV"
        )
        controller.start()

        setContent {
            val st by controller.state.collectAsState()
            ArcDropTheme(mode = st.themeMode) {
                ArcDropTvApp(controller = controller)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.stop()
    }
}

@Composable
private fun ArcDropTvApp(controller: ArcDropController) {
    val state by controller.state.collectAsState()
    var section by remember { mutableIntStateOf(0) } // 0 Receive (+Nearby), 1 Inbox (Received/Sent), 2 History, 3 Settings
    val context = LocalContext.current
    val sharePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) controller.addSharedFilesFromDevice(uris)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) controller.setCustomDownloadTree(treeUri)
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
            // Left D-pad Navigation Rail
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
                    TvNavButton("Inbox (${state.inbox.size})", ArcIcons.Folder, section == 1) { section = 1 }
                    TvNavButton("History (${state.history.size})", ArcIcons.History, section == 2) { section = 2 }
                    TvNavButton("Settings", ArcIcons.Settings, section == 3) { section = 3 }
                }

                // Live Wi-Fi pill
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(ArcColors.Surface.copy(alpha = 0.8f))
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (state.accepting) ArcColors.Success else ArcColors.Danger)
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

            // Right Main 10-foot Stage
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                when (section) {
                    0 -> TvReceiveStage(state = state, controller = controller)
                    1 -> TvInboxStage(
                        state = state,
                        onOpen = { path, mime -> openPathOnTv(context, path, mime) },
                        onAddFiles = {
                            runCatching { sharePicker.launch(arrayOf("*/*")) }.onFailure {
                                Toast.makeText(context, "No file picker found on this TV", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    2 -> TvHistoryStage(
                        state = state,
                        onOpen = { path, mime -> openPathOnTv(context, path, mime) },
                        onClear = { controller.clearHistory() }
                    )
                    3 -> TvSettingsStage(
                        state = state,
                        controller = controller,
                        onPickFolder = {
                            runCatching { folderPicker.launch(null) }.onFailure {
                                Toast.makeText(context, "No folder picker on this TV — use App Folder or Public Downloads", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
            }
        }

        // Big-screen multi-file transfer queue with live speed, Cancel & Resend
        val nowMs = System.currentTimeMillis()
        val activeTransfers = state.transfers.filter { it.status == "active" }
        val failedTransfers = state.transfers.filter { (it.status == "failed" || it.status == "cancelled") && it.retryAvailable }
        val recentDone = if (activeTransfers.isEmpty() && failedTransfers.isEmpty()) {
            state.transfers.filter { it.status == "completed" && (nowMs - it.updatedAt) < 8_000L }
        } else emptyList()
        val overlayItems = (activeTransfers + failedTransfers + recentDone)
        if (overlayItems.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 22.dp)
                    .width(720.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.SurfaceElevated.copy(alpha = 0.97f))
                    .border(2.dp, if (failedTransfers.isNotEmpty() && activeTransfers.isEmpty()) ArcColors.Danger else ArcColors.Cyan, RoundedCornerShape(24.dp))
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        when {
                            activeTransfers.isNotEmpty() -> "Transferring ${activeTransfers.size} file(s)"
                            failedTransfers.isNotEmpty() -> "${failedTransfers.size} transfer(s) stopped"
                            else -> "Transfer complete"
                        },
                        color = ArcColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (activeTransfers.isNotEmpty()) {
                            TvActionButton("Cancel All", ArcIcons.Close) { controller.cancelAllTransfers() }
                        }
                        if (failedTransfers.isNotEmpty()) {
                            TvActionButton("Resend All", ArcIcons.Refresh) { controller.retryAllFailed() }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.height(minOf(overlayItems.size * 76, 220).dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(overlayItems, key = { it.id }) { tx ->
                        val pct = (tx.progress * 100).toInt().coerceIn(0, 100)
                        val speedText = if (tx.speedBps > 0L) NetUtils.formatSpeed(tx.speedBps) else "Starting…"
                        val accent = when (tx.status) {
                            "completed" -> ArcColors.Success
                            "failed", "cancelled" -> ArcColors.Danger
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
                                            "cancelled" -> "Cancelled"
                                            "failed" -> "Failed"
                                            else -> "$pct% • $speedText"
                                        },
                                        color = accent,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { tx.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
                                    color = accent,
                                    trackColor = ArcColors.Border
                                )
                            }
                            if (tx.status == "active") {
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

    // D-pad friendly incoming approval dialog
    state.pendingRequest?.let { req ->
        AlertDialog(
            onDismissRequest = { controller.respondToPending(false, false) },
            containerColor = ArcColors.SurfaceElevated,
            title = { Text("Incoming Beam from ${req.fromName}", color = ArcColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "${req.files.size} file(s) • ${NetUtils.formatBytes(req.totalBytes)}",
                    color = ArcColors.TextMuted,
                    fontSize = 16.sp
                )
            },
            dismissButton = {
                Button(
                    onClick = { controller.respondToPending(false, false) },
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Surface, contentColor = ArcColors.TextPrimary)
                ) { Text("Decline", fontSize = 16.sp) }
            },
            confirmButton = {
                Button(
                    onClick = { controller.respondToPending(true, true) },
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = ArcColors.Bg)
                ) { Text("Accept & Trust", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            }
        )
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

            Spacer(Modifier.height(4.dp))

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

            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 6.dp)) {
                TvActionButton("Scan Wi-Fi", ArcIcons.Refresh) { controller.triggerDiscovery() }
                TvActionButton("New PIN", ArcIcons.QrCode) { controller.rotatePin() }
            }

            // Embedded Nearby Devices inside Receive view (replaces separate Nearby tab)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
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
                            if (peer.trusted) Icon(ArcIcons.CheckCircle, null, tint = ArcColors.Success, modifier = Modifier.size(16.dp))
                            Text("${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(30.dp))
                .background(ArcColors.Surface)
                .border(1.5.dp, ArcColors.Indigo.copy(alpha = 0.45f), RoundedCornerShape(30.dp))
                .padding(28.dp)
        ) {
            QrCodeCard(content = state.pairUri, size = 250.dp)
            Text("Scan with ArcDrop Mobile", color = ArcColors.TextMuted, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun TvNearbyStage(state: ArcDropState, controller: ArcDropController) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Nearby Devices", color = ArcColors.TextPrimary, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
            TvActionButton("Scan Wi-Fi", ArcIcons.Refresh) { controller.triggerDiscovery() }
        }
        if (state.peers.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text("Searching your Wi-Fi for phones and computers…", color = ArcColors.TextMuted, fontSize = 19.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                items(state.peers, key = { it.id }) { peer ->
                    var focused by remember { mutableStateOf(false) }
                    val scale by animateFloatAsState(if (focused) 1.04f else 1f, label = "peerScale")
                    val icon = when (peer.type) {
                        DeviceType.TV -> ArcIcons.Tv
                        DeviceType.DESKTOP -> ArcIcons.Desktop
                        DeviceType.MOBILE -> ArcIcons.Phone
                    }
                    Row(
                        modifier = Modifier
                            .scale(scale)
                            .clip(RoundedCornerShape(24.dp))
                            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
                            .border(if (focused) 2.5.dp else 1.dp, if (focused) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(24.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable { controller.triggerDiscovery() }
                            .padding(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(icon, null, tint = ArcColors.Cyan, modifier = Modifier.size(40.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(peer.name, color = ArcColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                if (peer.trusted) Icon(ArcIcons.CheckCircle, null, tint = ArcColors.Success, modifier = Modifier.size(18.dp))
                            }
                            Text("${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvInboxStage(state: ArcDropState, onOpen: (String, String) -> Unit, onAddFiles: () -> Unit) {
    var mode by remember { mutableIntStateOf(0) } // 0 Received, 1 Sent / Shared
    val receivedItems = state.inbox.filterNot { it.fromName.startsWith("Shared from ") }
    val sentSharedItems = state.inbox.filter { it.fromName.startsWith("Shared from ") }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("TV Inbox", color = ArcColors.TextPrimary, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
            TvActionButton("Add Files to Share", ArcIcons.Upload) { onAddFiles() }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvActionButton("Received (${receivedItems.size})", if (mode == 0) ArcIcons.CheckCircle else ArcIcons.Download) { mode = 0 }
            TvActionButton("Sent / Shared (${sentSharedItems.size})", if (mode == 1) ArcIcons.CheckCircle else ArcIcons.Upload) { mode = 1 }
        }

        val activeList = if (mode == 0) receivedItems else sentSharedItems
        if (activeList.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(ArcColors.Surface)
                    .border(1.dp, ArcColors.Border, RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (mode == 0) "No received files yet. Send something from your phone or PC!"
                    else "No shared/sent files yet. Select 'Add Files to Share' above.",
                    color = ArcColors.TextMuted,
                    fontSize = 19.sp
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(activeList, key = { it.id }) { item ->
                    var focused by remember { mutableStateOf(false) }
                    val scale by animateFloatAsState(if (focused) 1.02f else 1f, label = "inboxScale")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .scale(scale)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
                            .border(if (focused) 2.5.dp else 1.dp, if (focused) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(20.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable { onOpen(item.path, item.mime) }
                            .padding(horizontal = 24.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(item.name, color = ArcColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${NetUtils.formatBytes(item.size)} • ${item.fromName}", color = ArcColors.TextMuted, fontSize = 14.sp)
                        }
                        Icon(ArcIcons.Play, contentDescription = "Open", tint = ArcColors.Cyan, modifier = Modifier.size(30.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TvHistoryStage(state: ArcDropState, onOpen: (String, String) -> Unit, onClear: () -> Unit) {
    var filter by remember { mutableIntStateOf(0) } // 0 All, 1 Sent, 2 Received
    val items = state.history.filter {
        when (filter) {
            1 -> it.direction == "send"
            2 -> it.direction == "receive"
            else -> true
        }
    }
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Transfer History", color = ArcColors.TextPrimary, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
            if (state.history.isNotEmpty()) {
                TvActionButton("Clear History", ArcIcons.Delete) { onClear() }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvActionButton("All", if (filter == 0) ArcIcons.CheckCircle else ArcIcons.History) { filter = 0 }
            TvActionButton("Sent", if (filter == 1) ArcIcons.CheckCircle else ArcIcons.Upload) { filter = 1 }
            TvActionButton("Received", if (filter == 2) ArcIcons.CheckCircle else ArcIcons.Download) { filter = 2 }
        }
        if (items.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(24.dp)).background(ArcColors.Surface).border(1.dp, ArcColors.Border, RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text("No transfers recorded yet.", color = ArcColors.TextMuted, fontSize = 19.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(items, key = { it.id }) { h ->
                    var focused by remember { mutableStateOf(false) }
                    val scale by animateFloatAsState(if (focused) 1.02f else 1f, label = "histScale")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .scale(scale)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
                            .border(if (focused) 2.5.dp else 1.dp, if (focused) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(20.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable { if (h.path.isNotBlank()) onOpen(h.path, h.mime) }
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(h.fileName, color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${h.direction.uppercase()} • ${h.status.uppercase()} • ${h.peerName} • ${NetUtils.formatBytes(h.size)}", color = ArcColors.TextMuted, fontSize = 14.sp)
                        }
                        if (h.path.isNotBlank()) {
                            Icon(ArcIcons.Play, contentDescription = "Open", tint = ArcColors.Cyan, modifier = Modifier.size(28.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSettingsStage(state: ArcDropState, controller: ArcDropController, onPickFolder: () -> Unit) {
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
        val isPublic = state.downloadDir.contains("/Download/ArcDrop") && !state.downloadDir.contains("/Android/data/")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(ArcColors.Surface)
                .border(1.dp, ArcColors.Border, RoundedCornerShape(20.dp))
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Download Folder", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(state.downloadDir, color = ArcColors.TextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvActionButton("Choose Folder", ArcIcons.Folder) { onPickFolder() }
                TvActionButton(if (!isPublic) "App Folder ✓" else "App Folder", ArcIcons.Folder) { controller.setDownloadDir(false) }
                TvActionButton(if (isPublic) "Public Downloads ✓" else "Public Downloads", ArcIcons.Folder) { controller.setDownloadDir(true) }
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
            .padding(horizontal = 22.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(icon, null, tint = if (focused) ArcColors.Bg else ArcColors.Cyan, modifier = Modifier.size(20.dp))
        Text(label, color = if (focused) ArcColors.Bg else ArcColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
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

@Composable
private fun TvActionTile(title: String, subtitle: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.02f else 1f, label = "tileScale")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(20.dp))
            .background(if (focused) ArcColors.SurfaceElevated else ArcColors.Surface)
            .border(if (focused) 2.5.dp else 1.dp, if (focused) ArcColors.Cyan else ArcColors.Border, RoundedCornerShape(20.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 24.dp, vertical = 20.dp)
    ) {
        Text(title, color = ArcColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, color = ArcColors.TextMuted, fontSize = 14.sp)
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
