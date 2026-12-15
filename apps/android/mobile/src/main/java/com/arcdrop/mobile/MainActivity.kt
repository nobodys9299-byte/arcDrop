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
import com.arcdrop.core.ui.ArcColors
import com.arcdrop.core.ui.ArcDropLogoMark
import com.arcdrop.core.ui.ArcDropTheme
import com.arcdrop.core.ui.ArcIcons
import com.arcdrop.core.ui.QrCodeCard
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
import com.arcdrop.core.model.ArcDropState
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.InboxItem
import com.arcdrop.core.model.PeerDevice
import com.arcdrop.core.net.NetUtils
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var controller: ArcDropController
    private val sharedUris = mutableStateListOf<Uri>()
    private var sharedText = mutableStateOf<String?>(null)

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
            ArcDropTheme {
                ArcDropMobileApp(
                    controller = controller,
                    stagedUris = sharedUris,
                    stagedText = sharedText.value,
                    onClearStagedText = { sharedText.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.stop()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    sharedUris.add(uri)
                } else {
                    intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let {
                        sharedText.value = it
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) sharedUris.addAll(uris)
            }
        }
    }
}

@Composable
private fun ArcDropMobileApp(
    controller: ArcDropController,
    stagedUris: MutableList<Uri>,
    stagedText: String?,
    onClearStagedText: () -> Unit
) {
    val state by controller.state.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    var textDialogOpen by remember { mutableStateOf(false) }
    var textDraft by remember { mutableStateOf("") }
    var textTargetPeer by remember { mutableStateOf<PeerDevice?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) stagedUris.addAll(uris)
    }

    LaunchedEffect(stagedText) {
        if (!stagedText.isNullOrBlank()) {
            textDraft = stagedText
            textDialogOpen = true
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
                    colors = listOf(Color(0xFF0E1424), ArcColors.Bg, Color(0xFF0B0A16))
                )
            )
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                MobileTopBar(
                    state = state,
                    onRefresh = { controller.triggerDiscovery() }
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
                    0 -> BeamTab(
                        state = state,
                        stagedCount = stagedUris.size,
                        onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                        onClearStaged = { stagedUris.clear() },
                        onSendToPeer = { peer ->
                            if (stagedUris.isNotEmpty()) {
                                controller.sendUris(peer, stagedUris.toList()) { res ->
                                    if (res.isSuccess) stagedUris.clear()
                                }
                            } else {
                                filePicker.launch(arrayOf("*/*"))
                            }
                        },
                        onSendTextToPeer = { peer ->
                            textTargetPeer = peer
                            textDraft = ""
                            textDialogOpen = true
                        },
                        onOpenPair = { tab = 1 }
                    )
                    1 -> PairTab(state = state, controller = controller)
                    2 -> ActivityTab(state = state, controller = controller)
                    3 -> SettingsTab(state = state, controller = controller)
                }
            }
        }
    }

    // Incoming approval modal
    state.pendingRequest?.let { req ->
        var trust by remember(req.sessionId) { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { controller.respondToPending(false, false) },
            containerColor = ArcColors.SurfaceElevated,
            title = { Text("Incoming Beam", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold) },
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

    // Quick text / link beam dialog
    if (textDialogOpen) {
        val target = textTargetPeer ?: state.peers.firstOrNull()
        AlertDialog(
            onDismissRequest = { textDialogOpen = false; onClearStagedText() },
            containerColor = ArcColors.SurfaceElevated,
            title = {
                Text(
                    if (target != null) "Send text to ${target.name}" else "Send text or link",
                    color = ArcColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = textDraft,
                        onValueChange = { textDraft = it },
                        placeholder = { Text("Paste URL or note…") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        colors = arcTextFieldColors()
                    )
                    if (target == null) {
                        Text("No nearby device found yet.", color = ArcColors.Danger, fontSize = 12.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { textDialogOpen = false; onClearStagedText() }) {
                    Text("Cancel", color = ArcColors.TextMuted)
                }
            },
            confirmButton = {
                Button(
                    enabled = target != null && textDraft.isNotBlank(),
                    onClick = {
                        target?.let { controller.sendClipboard(it, textDraft) }
                        textDialogOpen = false
                        onClearStagedText()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Cyan, contentColor = ArcColors.Bg)
                ) {
                    Text("Beam", fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun MobileTopBar(state: ArcDropState, onRefresh: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ArcDropLogoMark(size = 34.dp)
            Column {
                Text("ArcDrop", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (state.serverReady) "${state.host}:${state.port} • PIN ${state.pin}" else "Starting LAN…",
                    color = ArcColors.TextMuted,
                    fontSize = 11.sp
                )
            }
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

@Composable
private fun MobileBottomNav(selectedTab: Int, peerCount: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        Triple(0, "Beam", ArcIcons.Send),
        Triple(1, "Pair", ArcIcons.QrScanner),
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
                    .padding(horizontal = 16.dp, vertical = 7.dp),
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
                    text = if (idx == 0 && peerCount > 0) "Beam ($peerCount)" else label,
                    fontSize = 11.sp,
                    color = if (active) ArcColors.TextPrimary else ArcColors.TextMuted,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

@Composable
private fun BeamTab(
    state: ArcDropState,
    stagedCount: Int,
    onPickFiles: () -> Unit,
    onClearStaged: () -> Unit,
    onSendToPeer: (PeerDevice) -> Unit,
    onSendTextToPeer: (PeerDevice) -> Unit,
    onOpenPair: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF141D35), Color(0xFF191533))
                        )
                    )
                    .border(1.dp, ArcColors.Indigo.copy(alpha = 0.38f), RoundedCornerShape(24.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ArcDropLogoMark(size = 46.dp)
                    Column(Modifier.weight(1f)) {
                        Text("Ready to beam", color = ArcColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (stagedCount > 0) "$stagedCount file(s) staged — tap a device below" else "Pick photos, videos, or files to send over Wi-Fi",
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
                        Text(if (stagedCount > 0) "Add More" else "Pick Files", fontWeight = FontWeight.Bold)
                    }
                    if (stagedCount > 0) {
                        OutlinedButton(onClick = onClearStaged, shape = RoundedCornerShape(14.dp)) {
                            Text("Clear", color = ArcColors.TextPrimary)
                        }
                    } else {
                        OutlinedButton(onClick = onOpenPair, shape = RoundedCornerShape(14.dp)) {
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
                modifier = Modifier.padding(top = 6.dp)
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
                        "Open ArcDrop on your TV or computer, or scan its QR code from the Pair tab.",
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
                    onSendText = { onSendTextToPeer(peer) }
                )
            }
        }

        if (state.transfers.isNotEmpty()) {
            item {
                Text(
                    "TRANSFERS",
                    color = ArcColors.TextMuted,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            items(state.transfers.take(6), key = { it.id }) { t ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ArcColors.Surface)
                        .border(1.dp, ArcColors.Border, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(t.fileName, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${(t.progress * 100).toInt()}%", color = ArcColors.Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    LinearProgressIndicator(
                        progress = { t.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(99.dp)),
                        color = if (t.status == "completed") ArcColors.Success else if (t.status == "failed") ArcColors.Danger else ArcColors.Cyan,
                        trackColor = ArcColors.Border
                    )
                    Text(
                        "${if (t.direction == "send") "To" else "From"} ${t.peerName} • ${NetUtils.formatBytes(t.transferredBytes)} / ${NetUtils.formatBytes(t.totalBytes)}",
                        color = ArcColors.TextMuted,
                        fontSize = 11.5.sp
                    )
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun PeerRowCard(
    peer: PeerDevice,
    stagedCount: Int,
    onSend: () -> Unit,
    onSendText: () -> Unit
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
                        Icon(ArcIcons.CheckCircle, contentDescription = "Trusted", tint = ArcColors.Success, modifier = Modifier.size(15.dp))
                    }
                }
                Text("${peer.type.wire.uppercase()} • ${peer.host}:${peer.port}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onSend,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
            ) {
                Text(if (stagedCount > 0) "Beam $stagedCount File(s)" else "Send Files", fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(onClick = onSendText, shape = RoundedCornerShape(12.dp)) {
                Text("Text", color = ArcColors.Cyan)
            }
        }
    }
}

@Composable
private fun PairTab(state: ArcDropState, controller: ArcDropController) {
    val context = LocalContext.current
    var showMyQr by remember { mutableStateOf(false) }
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

    LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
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
                        modifier = Modifier.fillMaxWidth().height(270.dp),
                        onQrDetected = { raw ->
                            val parsed = NetUtils.parsePairUri(raw)
                            if (parsed != null) {
                                host = parsed.host
                                port = parsed.port.toString()
                                pin = parsed.pin
                                controller.pairByUriOrManual(parsed.host, parsed.port, parsed.pin)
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
                        Text("Point camera at a TV or PC QR code", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("Enable Camera Scanner")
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
                Text("Connect by IP & PIN", color = ArcColors.TextPrimary, fontWeight = FontWeight.Bold)
                OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("IP Address (e.g. 192.168.1.42)") }, modifier = Modifier.fillMaxWidth(), singleLine = true, colors = arcTextFieldColors())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Port") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                    OutlinedTextField(value = pin, onValueChange = { pin = it.take(4) }, label = { Text("4-digit PIN") }, modifier = Modifier.weight(1f), singleLine = true, colors = arcTextFieldColors())
                }
                Button(
                    onClick = { controller.pairByUriOrManual(host, port.toIntOrNull() ?: 45820, pin) },
                    enabled = host.isNotBlank() && pin.length == 4,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Indigo, contentColor = Color.White)
                ) {
                    Text("Pair & Trust Device", fontWeight = FontWeight.Bold)
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun ActivityTab(state: ArcDropState, controller: ArcDropController) {
    val context = LocalContext.current
    var mode by remember { mutableIntStateOf(0) } // 0 inbox, 1 clips, 2 history

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Inbox (${state.inbox.size})", "Text (${state.clipboard.size})", "History").forEachIndexed { i, title ->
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
                                .clickable { openInboxItem(context, item) }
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
                if (state.clipboard.isEmpty()) {
                    item { EmptyCard("No text snippets", "Links and notes sent between devices land here.") }
                } else {
                    items(state.clipboard, key = { it.id }) { clip ->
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
                                Text(clip.text, color = ArcColors.TextPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Text("From ${clip.fromName}", color = ArcColors.TextMuted, fontSize = 11.sp)
                            }
                            IconButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("ArcDrop", clip.text))
                                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                            }) {
                                Icon(ArcIcons.Copy, contentDescription = "Copy", tint = ArcColors.Cyan)
                            }
                        }
                    }
                }
            }
            2 -> {
                if (state.history.isEmpty()) {
                    item { EmptyCard("No history yet", "Completed transfers are logged here.") }
                } else {
                    item {
                        TextButton(onClick = { controller.clearHistory() }) {
                            Text("Clear History", color = ArcColors.Cyan)
                        }
                    }
                    items(state.history, key = { it.id }) { h ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ArcColors.Surface)
                                .border(1.dp, ArcColors.Border, RoundedCornerShape(14.dp))
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(h.fileName, color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${h.direction.uppercase()} • ${h.peerName} • ${NetUtils.formatBytes(h.size)}", color = ArcColors.TextMuted, fontSize = 11.5.sp)
                            }
                            Text(if (h.sha256.isNotEmpty()) h.sha256.take(6).uppercase() else "", color = ArcColors.Success, fontSize = 11.sp)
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
            Text("TRUSTED DEVICES", color = ArcColors.TextMuted, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
        if (state.trustedDevices.isEmpty()) {
            item { EmptyCard("No trusted devices", "Scan a QR code to pair once for instant beams.") }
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

private fun openInboxItem(context: Context, item: InboxItem) {
    val file = File(item.path)
    if (!file.exists()) {
        Toast.makeText(context, "File missing on disk", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open with"))
    }.onFailure {
        Toast.makeText(context, "No app available to open this file", Toast.LENGTH_SHORT).show()
    }
}
