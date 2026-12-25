package com.securedrop.lan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.securedrop.lan.network.WsConnectionState
import com.securedrop.lan.service.AutoSyncJobService
import com.securedrop.lan.ui.screens.*
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.QrTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Base64

class MainActivity : ComponentActivity() {

    private lateinit var appState: SecureDropState

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            appState.addUrisToQueue(uris)
            appState.selectTab(AppTab.SEND)
        }
    }

    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            appState.setFolderTreeToQueue(treeUri)
            appState.selectTab(AppTab.SEND)
        }
    }

    private val pickAutoSyncFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            try {
                contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
            appState.vault.putPlain(AutoSyncJobService.KEY_LOCAL_TREE_URI, treeUri.toString())
            appState.showToast("Auto-Sync folder saved!")
        }
    }

    private val pickClipboardImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) uploadClipboardImage(uri)
    }

    private val pickRamFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) uploadRamDropFile(uri)
    }

    private val qrScanCameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bmp: Bitmap? ->
        if (bmp == null) return@registerForActivityResult
        val decoded = QrTools.decodeQrFromBitmap(bmp)
        if (decoded.isNullOrBlank()) {
            appState.showToast("No QR code detected — hold steady and retry")
            return@registerForActivityResult
        }
        handleDecodedQr(decoded)
    }

    private val continuityCameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bmp: Bitmap? ->
        val target = appState.ws.cameraRequestFrom.value?.first
        appState.ws.clearCameraRequest()
        if (bmp != null && !target.isNullOrBlank()) {
            appState.scope.launch(Dispatchers.IO) {
                try {
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    val b64 = Base64.getEncoder().encodeToString(baos.toByteArray())
                    appState.ws.sendCameraPhoto(target, "data:image/jpeg;base64,$b64")
                    withContext(Dispatchers.Main) { appState.showToast("Sent Continuity Photo to PC!") }
                } catch (_: Throwable) {
                }
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as SecureDropApplication
        appState = app.appState

        requestMinimalRuntimePermissions()
        handleIncomingIntent(intent)

        setContent {
            val isTv by appState.tvMode.collectAsState()
            var unlocked by remember { mutableStateOf(!appState.appLock.isLockEnabled()) }

            SecureDropTheme(isTv = isTv) {
                if (!unlocked) {
                    AppLockScreen(
                        lockManager = appState.appLock,
                        isTv = isTv,
                        onRequestBiometric = {
                            appState.appLock.tryBiometricUnlock(
                                activityContext = this@MainActivity,
                                onSuccess = { unlocked = true },
                                onFallbackToPin = {},
                            )
                        },
                        onUnlocked = { unlocked = true },
                    )
                } else {
                    SecureDropShell(
                        state = appState,
                        isTv = isTv,
                        onPickFiles = { pickFilesLauncher.launch(arrayOf("*/*")) },
                        onPickFolder = { pickFolderLauncher.launch(null) },
                        onPickAutoSyncFolder = { pickAutoSyncFolderLauncher.launch(null) },
                        onPickClipboardImage = { pickClipboardImageLauncher.launch(arrayOf("image/*")) },
                        onPickRamFile = { pickRamFileLauncher.launch(arrayOf("*/*")) },
                        onCaptureContinuityPhoto = { continuityCameraLauncher.launch(null) },
                        onScanQr = { qrScanCameraLauncher.launch(null) },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleDecodedQr(raw: String) {
        val wifi = QrTools.parseWifiQr(raw)
        if (wifi != null) {
            appState.copyToSystemClipboard("Wi-Fi Password", wifi.password)
            appState.showToast("Wi-Fi QR: SSID '${wifi.ssid}' (password copied!)")
            return
        }
        if (raw.contains("/share/")) {
            appState.copyToSystemClipboard("Share Link", raw)
            appState.selectTab(AppTab.RECEIVE)
            appState.showToast("Scanned Share QR — copied & opened Receive!")
            return
        }
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val cleanBase = raw.substringBefore("?").substringBefore("#")
            appState.connectToHost(cleanBase)
            return
        }
        appState.copyToSystemClipboard("QR Text", raw)
        appState.showToast("Scanned QR: ${raw.take(40)}")
    }

    private fun requestMinimalRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra("open_tab")?.let { tabName ->
            AppTab.entries.firstOrNull { it.name == tabName }?.let { appState.selectTab(it) }
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    appState.addUrisToQueue(listOf(uri))
                    appState.selectTab(AppTab.SEND)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrBlank()) {
                        appState.scope.launch {
                            try {
                                appState.api.createClipboard(sharedText)
                                appState.showToast("Shared text to LAN Clipboard!")
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    appState.addUrisToQueue(uris)
                    appState.selectTab(AppTab.SEND)
                }
            }
        }
    }

    private fun uploadClipboardImage(uri: Uri) {
        appState.scope.launch(Dispatchers.IO) {
            try {
                val info = appState.transferEngine.inspectUri(uri)
                if (info.size > 15L * 1024L * 1024L) {
                    withContext(Dispatchers.Main) { appState.showToast("Clipboard image limit is 15 MB") }
                    return@launch
                }
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
                val b64 = Base64.getEncoder().encodeToString(bytes)
                appState.api.pushClipboardImage(info.name, info.mime, "data:${info.mime};base64,$b64")
                withContext(Dispatchers.Main) {
                    appState.showToast("Synced screenshot to all LAN devices!")
                    appState.refreshClipboard()
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { appState.showToast("Image sync failed: ${e.message}") }
            }
        }
    }

    private fun uploadRamDropFile(uri: Uri) {
        appState.scope.launch(Dispatchers.IO) {
            try {
                val info = appState.transferEngine.inspectUri(uri)
                val maxBytes = if (appState.caps.isLowRam) 24L * 1024L * 1024L else 64L * 1024L * 1024L
                if (info.size > maxBytes) {
                    withContext(Dispatchers.Main) {
                        appState.showToast("RAM file capped at ${DeviceProfile.formatBytes(maxBytes)} on this device")
                    }
                    return@launch
                }
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
                val res = appState.api.ramDropUploadBytes(info.name, bytes)
                val token = res.optString("token")
                withContext(Dispatchers.Main) {
                    appState.copyToSystemClipboard("RAM Token", token)
                    appState.showToast("RAM Drop created & copied: $token")
                    appState.refreshApexLab()
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { appState.showToast("RAM upload failed: ${e.message}") }
            }
        }
    }
}

private fun tabIcon(tab: AppTab): ImageVector = when (tab) {
    AppTab.RADAR -> SdIcons.Radar
    AppTab.SEND -> SdIcons.Send
    AppTab.RECEIVE -> SdIcons.Receive
    AppTab.TV_HUB -> SdIcons.Tv
    AppTab.FILES -> SdIcons.Folder
    AppTab.SOCIAL -> SdIcons.Chat
    AppTab.APEX -> SdIcons.Lab
    AppTab.SETTINGS -> SdIcons.Settings
}

@Composable
private fun TvRailItem(
    tab: AppTab,
    selected: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.03f else 1f, tween(110), label = "railScale")
    val shape = RoundedCornerShape(12.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(shape)
            .background(
                when {
                    selected -> SdColors.Emerald.copy(alpha = 0.16f)
                    focused -> SdColors.SurfaceGlass
                    else -> Color.Transparent
                }
            )
            .border(
                width = if (focused) 2.dp else if (selected) 1.dp else 0.dp,
                color = when {
                    focused -> Color.White
                    selected -> SdColors.Emerald.copy(alpha = 0.45f)
                    else -> Color.Transparent
                },
                shape = shape,
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(16.dp)
                .clip(CircleShape)
                .background(if (selected) SdColors.EmeraldGlow else Color.Transparent)
        )
        Icon(
            imageVector = tabIcon(tab),
            contentDescription = tab.label,
            tint = if (selected) SdColors.EmeraldGlow else if (focused) Color.White else SdColors.TextMuted,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = tab.label,
            color = if (selected || focused) SdColors.TextPrimary else SdColors.TextSecondary,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun PhoneNavIconBtn(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) SdColors.Emerald.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) SdColors.EmeraldGlow else SdColors.TextMuted,
            modifier = Modifier.size(19.dp),
        )
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) SdColors.EmeraldGlow else SdColors.TextMuted,
            maxLines = 1,
        )
    }
}

@Composable
private fun SecureDropShell(
    state: SecureDropState,
    isTv: Boolean,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onPickAutoSyncFolder: () -> Unit,
    onPickClipboardImage: () -> Unit,
    onPickRamFile: () -> Unit,
    onCaptureContinuityPhoto: () -> Unit,
    onScanQr: () -> Unit,
) {
    val selectedTab by state.selectedTab.collectAsState()
    val connected by state.connected.collectAsState()
    val wsState by state.ws.state.collectAsState()
    val hostState by state.embeddedHost.state.collectAsState()
    val incomingPipe by state.ws.incomingPipeOffer.collectAsState()
    val alerts by state.ws.alerts.collectAsState()
    val toast by state.statusToast.collectAsState()
    val camReq by state.ws.cameraRequestFrom.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(3500)
            state.clearToast()
        }
    }

    val screenBody: @Composable () -> Unit = {
        Box(modifier = Modifier.fillMaxSize().background(SdColors.Bg)) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Branded Top App Bar
                Surface(color = SdColors.BgElevated) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (!isTv) {
                                    Box(
                                        modifier = Modifier
                                            .size(30.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(SdColors.Emerald.copy(alpha = 0.16f))
                                            .border(1.dp, SdColors.Emerald.copy(alpha = 0.45f), RoundedCornerShape(9.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(SdIcons.ShieldBolt, contentDescription = null, tint = SdColors.EmeraldGlow, modifier = Modifier.size(18.dp))
                                    }
                                }
                                Column {
                                    Text(
                                        text = if (isTv) selectedTab.label else "SecureDrop",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = if (isTv) 18.sp else 16.sp,
                                        color = SdColors.TextPrimary,
                                    )
                                    if (isTv) {
                                        Text(
                                            "Zero-Knowledge LAN Mesh • v3.2 Apex",
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = SdColors.TextMuted,
                                        )
                                    }
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (hostState.running) {
                                    SdPill("HOST :${hostState.port}", SdColors.Emerald)
                                }
                                if (state.caps.isLowRam && isTv) {
                                    SdPill("1.5GB SAFE", SdColors.Amber)
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (connected || hostState.running) SdColors.Emerald.copy(alpha = 0.14f) else SdColors.SurfaceAlt)
                                        .border(1.dp, if (connected || hostState.running) SdColors.Emerald.copy(alpha = 0.4f) else SdColors.Border, RoundedCornerShape(999.dp))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    LiveStatusDot(
                                        active = (connected && wsState == WsConnectionState.CONNECTED) || hostState.running,
                                        color = if (connected || hostState.running) SdColors.EmeraldGlow else SdColors.Rose,
                                    )
                                    Text(
                                        text = when {
                                            connected && wsState == WsConnectionState.CONNECTED -> "LAN LIVE"
                                            connected -> "HTTP OK"
                                            hostState.running -> "SERVERLESS"
                                            else -> "OFFLINE"
                                        },
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = if (connected || hostState.running) SdColors.EmeraldGlow else SdColors.TextMuted,
                                    )
                                }

                                // On Phone, quick 1-tap Chat & Settings icons right in top bar!
                                if (!isTv) {
                                    IconButton(
                                        onClick = { state.selectTab(AppTab.SOCIAL) },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            SdIcons.Chat,
                                            contentDescription = "Chat",
                                            tint = if (selectedTab == AppTab.SOCIAL) SdColors.EmeraldGlow else SdColors.TextSecondary,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = { state.selectTab(AppTab.SETTINGS) },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            SdIcons.Settings,
                                            contentDescription = "Settings",
                                            tint = if (selectedTab == AppTab.SETTINGS) SdColors.EmeraldGlow else SdColors.TextSecondary,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = SdColors.Border, thickness = 1.dp)
                    }
                }

                // Floating Real-Time Alerts
                if (alerts.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        alerts.take(2).forEach { alert ->
                            SdCard(
                                accentBorder = when (alert.kind) {
                                    "error" -> SdColors.Rose
                                    "friend_request" -> SdColors.Amber
                                    "ring" -> SdColors.Cyan
                                    else -> SdColors.Emerald
                                },
                                padding = 10.dp,
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(alert.title, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                                        Text(alert.body, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (alert.kind == "friend_request" && alert.requestId != null) {
                                            SdButton("Accept", {
                                                scope.launch {
                                                    state.api.respondFriendRequest(alert.requestId, "accept")
                                                    state.refreshFriends()
                                                    state.ws.dismissAlert(alert.id)
                                                }
                                            })
                                        }
                                        if (alert.kind == "chat" && alert.senderId != null) {
                                            SdButton("Reply", {
                                                state.openDmWith(alert.senderId, alert.senderName ?: "Peer")
                                                state.ws.dismissAlert(alert.id)
                                            }, outlined = true)
                                        }
                                        SdButton("×", { state.ws.dismissAlert(alert.id) }, outlined = true, containerColor = SdColors.TextMuted)
                                    }
                                }
                            }
                        }
                    }
                }

                // Active Screen Content
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (selectedTab) {
                        AppTab.RADAR -> RadarScreen(state, onScanQr)
                        AppTab.SEND -> SendScreen(state, onPickFiles, onPickFolder)
                        AppTab.RECEIVE -> ReceiveScreen(state)
                        AppTab.TV_HUB -> TvHubScreen(state, onScanQr)
                        AppTab.FILES -> DownloadsScreen(state)
                        AppTab.SOCIAL -> SocialScreen(state, onPickClipboardImage)
                        AppTab.APEX -> ApexLabScreen(state, onPickRamFile)
                        AppTab.SETTINGS -> SettingsScreen(state, onPickAutoSyncFolder)
                    }
                }
            }

            // Elevated Floating Toast Banner
            toast?.let { msg ->
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = SdColors.SurfaceGlass,
                    border = BorderStroke(1.dp, SdColors.Emerald.copy(alpha = 0.65f)),
                    shadowElevation = 10.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(SdIcons.ShieldBolt, contentDescription = null, tint = SdColors.EmeraldGlow, modifier = Modifier.size(16.dp))
                        Text(msg, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = SdColors.TextPrimary)
                    }
                }
            }
        }
    }

    if (isTv) {
        // Android TV 10-Foot Leanback Layout: Flagship Branded Navigation Rail + Widescreen Workspace
        Row(modifier = Modifier.fillMaxSize().background(SdColors.Bg)) {
            Column(
                modifier = Modifier
                    .width(204.dp)
                    .fillMaxHeight()
                    .background(SdColors.BgElevated)
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    // Brand Emblem Header
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(SdColors.Emerald.copy(alpha = 0.16f))
                                .border(1.dp, SdColors.Emerald.copy(alpha = 0.45f), RoundedCornerShape(9.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(SdIcons.ShieldBolt, contentDescription = null, tint = SdColors.EmeraldGlow, modifier = Modifier.size(18.dp))
                        }
                        Column {
                            Text("SecureDrop", fontWeight = FontWeight.ExtraBold, fontSize = 14.5.sp, color = SdColors.TextPrimary)
                            Text("TV EDITION", fontSize = 9.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp, color = SdColors.EmeraldGlow)
                        }
                    }

                    HorizontalDivider(color = SdColors.Border, modifier = Modifier.padding(vertical = 5.dp))

                    AppTab.entries.forEach { tab ->
                        TvRailItem(
                            tab = tab,
                            selected = selectedTab == tab,
                            onClick = { state.selectTab(tab) },
                        )
                    }
                }

                // Compact Device Health Footer on TV Rail
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(11.dp))
                        .background(SdColors.Surface)
                        .border(1.dp, SdColors.Border, RoundedCornerShape(11.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        "HEAP ${DeviceProfile.currentHeapUsedMb()} / ${state.caps.heapLimitMb} MB",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = SdColors.TextMuted,
                    )
                    Text(
                        if (hostState.running) "Micro-Host :${hostState.port}" else "API ${state.caps.apiLevel} • Low-RAM OK",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (hostState.running) SdColors.EmeraldGlow else SdColors.Cyan,
                    )
                }
            }

            VerticalDivider(color = SdColors.Border, thickness = 1.dp)

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                screenBody()
            }
        }
    } else {
        // Mobile Phone & Tablet Layout: Clean 6-Icon Bottom Bar (+ Chat & Settings in Top App Bar)
        val phoneTabs = listOf(
            AppTab.RADAR to "Radar",
            AppTab.SEND to "Send",
            AppTab.RECEIVE to "Receive",
            AppTab.TV_HUB to "TV",
            AppTab.FILES to "Files",
            AppTab.APEX to "Lab",
        )
        Scaffold(
            containerColor = SdColors.Bg,
            bottomBar = {
                Surface(color = SdColors.BgElevated) {
                    Column {
                        HorizontalDivider(color = SdColors.Border, thickness = 1.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            phoneTabs.forEach { (tab, shortLabel) ->
                                PhoneNavIconBtn(
                                    icon = tabIcon(tab),
                                    label = shortLabel,
                                    active = selectedTab == tab,
                                    onClick = { state.selectTab(tab) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            },
        ) { innerPad ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPad)) {
                screenBody()
            }
        }
    }

    // Incoming Live Zero-Disk TCP Pipe Offer Dialog
    incomingPipe?.let { offer ->
        AlertDialog(
            onDismissRequest = {},
            containerColor = SdColors.Surface,
            title = { Text("Incoming Live TCP Stream", fontWeight = FontWeight.Bold, color = SdColors.EmeraldGlow) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${offer.fromName} wants to stream directly to this device:")
                    Text(offer.filename, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text("${DeviceProfile.formatBytes(offer.size)} • Zero-RAM Direct-to-Disk", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                SdButton("Accept & Save", {
                    state.ws.clearIncomingPipeOffer()
                    state.selectTab(AppTab.RECEIVE)
                    scope.launch {
                        try {
                            val saved = state.transferEngine.acceptLivePipe(offer)
                            state.showToast("Received ${saved.name}!")
                        } catch (e: Throwable) {
                            state.showToast("Stream failed: ${e.message}")
                        }
                    }
                }, icon = SdIcons.Receive)
            },
            dismissButton = {
                SdButton("Decline", {
                    state.ws.clearIncomingPipeOffer()
                    scope.launch {
                        try {
                            state.api.pipeReject(offer.pipeId)
                        } catch (_: Throwable) {
                        }
                    }
                }, outlined = true, containerColor = SdColors.Rose)
            },
        )
    }

    // Continuity Camera Request Dialog
    camReq?.let { (_, fromName) ->
        AlertDialog(
            onDismissRequest = { state.ws.clearCameraRequest() },
            containerColor = SdColors.Surface,
            title = { Text("Continuity Camera", fontWeight = FontWeight.Bold, color = SdColors.EmeraldGlow) },
            text = {
                Text(
                    if (state.caps.hasCamera) "$fromName requested a photo from this phone's camera."
                    else "$fromName requested a camera photo, but this device has no camera."
                )
            },
            confirmButton = {
                if (state.caps.hasCamera) {
                    SdButton("Snap & Send", onClick = onCaptureContinuityPhoto)
                }
            },
            dismissButton = {
                SdButton("Dismiss", { state.ws.clearCameraRequest() }, outlined = true, containerColor = SdColors.TextMuted)
            },
        )
    }
}
