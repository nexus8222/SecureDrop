package com.securedrop.lan.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.service.HostForegroundService
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import com.securedrop.lan.util.QrCodeCanvas
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun TvHubScreen(
    state: SecureDropState,
    onScanQr: () -> Unit,
) {
    val hostState by state.embeddedHost.state.collectAsState()
    val discovered by state.discovery.hosts.collectAsState()
    val connectedUrl by state.connectedUrl.collectAsState()
    val lastTvCmd by state.lastTvCommand.collectAsState()
    val isTv by state.tvMode.collectAsState()
    val scope = rememberCoroutineScope()

    var remoteTargetUrl by remember(connectedUrl, discovered) {
        mutableStateOf(
            discovered.firstOrNull { it.version.contains("mobile", true) }?.baseUrl
                ?: connectedUrl.ifBlank { "http://192.168.1.50:8088" }
        )
    }
    var remotePin by remember { mutableStateOf("") }
    var remoteText by remember { mutableStateOf("") }

    fun sendRemote(action: String, text: String = remoteText, url: String = remoteText) {
        scope.launch {
            try {
                state.api.sendTvRemoteCommand(
                    targetBaseUrl = remoteTargetUrl,
                    action = action,
                    text = text,
                    url = url,
                    pin = remotePin,
                    from = state.caps.deviceLabel,
                )
                state.showToast("Sent '$action' to TV!")
            } catch (e: Throwable) {
                state.showToast("Remote failed: ${e.message}")
            }
        }
    }

    val kioskCard: @Composable () -> Unit = {
        SdCard(
            hero = hostState.running,
            accentBorder = if (hostState.running) SdColors.Emerald.copy(alpha = 0.6f) else SdColors.BorderHairline,
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(if (hostState.running) SdColors.Emerald.copy(alpha = 0.16f) else SdColors.SurfaceGlass),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(SdIcons.Tv, contentDescription = null, tint = if (hostState.running) SdColors.EmeraldGlow else SdColors.TextMuted, modifier = Modifier.size(20.dp))
                    }
                    Column {
                        Text("Serverless Micro-Host & TV Kiosk", style = MaterialTheme.typography.titleMedium)
                        Text("Phone ↔ TV direct drop & browser portal with zero PC needed", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LiveStatusDot(active = hostState.running, color = if (hostState.running) SdColors.EmeraldGlow else SdColors.TextMuted)
                    SdPill(if (hostState.running) "HOST LIVE" else "IDLE", if (hostState.running) SdColors.Emerald else SdColors.TextMuted)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hostState.running) {
                    SdButton("Launch Serverless Host & QR", { HostForegroundService.start(state.context) }, icon = SdIcons.Bolt)
                } else {
                    SdButton("Stop Host", { HostForegroundService.stop(state.context) }, outlined = true, containerColor = SdColors.Rose)
                    SdButton("Copy URL", { state.copyToSystemClipboard("Host URL", hostState.url) }, icon = SdIcons.Copy, outlined = true, containerColor = SdColors.Cyan)
                }
                if (state.caps.hasCamera) {
                    SdButton("Scan TV QR", onClick = onScanQr, icon = SdIcons.QrCode, outlined = true, containerColor = SdColors.TextSecondary)
                }
            }

            if (hostState.running) {
                // Apple TV / Spotify Connect inspired glowing pairing display
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF070C17))
                        .border(1.dp, SdColors.Emerald.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QrCodeCanvas(
                        content = "${hostState.url}?pin=${hostState.pairingPin}",
                        size = if (isTv) 136.dp else 124.dp,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("SCAN WITH PHONE", fontSize = 10.sp, fontFamily = FontFamily.Monospace, letterSpacing = 0.8.sp, color = SdColors.EmeraldGlow)
                        Text(hostState.url, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.padding(vertical = 2.dp)) {
                            hostState.pairingPin.forEach { digit ->
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(SdColors.Amber.copy(alpha = 0.14f))
                                        .border(1.dp, SdColors.Amber.copy(alpha = 0.45f), RoundedCornerShape(8.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(digit.toString(), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = SdColors.Amber)
                                }
                            }
                        }
                        Text("Received: ${hostState.receivedCount} file(s)", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        hostState.lastReceivedFile?.let { name ->
                            val f = File(DeviceProfile.getDownloadDirectory(state.context), name)
                            Text("Latest: $name", color = SdColors.EmeraldGlow, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1)
                            if (f.exists()) {
                                if (name.endsWith(".apk", ignoreCase = true)) {
                                    SdButton("Install APK", { state.showToast(MediaAndApkHelper.installApk(state.context, f)) }, containerColor = SdColors.Amber)
                                } else {
                                    SdButton("Open / Play", { state.openSavedFile(f.absolutePath) }, icon = SdIcons.Play)
                                }
                            }
                        }
                    }
                }
            }

            lastTvCmd?.let { cmd ->
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = SdColors.Cyan.copy(alpha = 0.10f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, SdColors.Cyan.copy(alpha = 0.3f)),
                ) {
                    Text(
                        "Remote (${cmd.from}): ${cmd.action.uppercase()} • ${cmd.text.take(64)}",
                        color = SdColors.Cyan,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }

    val remoteDeckCard: @Composable () -> Unit = {
        SdCard(accentBorder = SdColors.BorderHairline) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Phone → TV Remote & Cast Deck", style = MaterialTheme.typography.titleMedium)
                    Text("Type text, push URLs, cast streams & control TV media over LAN", style = MaterialTheme.typography.bodySmall)
                }
                SdPill("LAN REMOTE", SdColors.Cyan)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SdTextField(remoteTargetUrl, { remoteTargetUrl = it }, "TV Micro-Host URL", Modifier.weight(1f))
                SdTextField(remotePin, { remotePin = it }, "PIN", Modifier.width(92.dp))
            }
            SdTextField(remoteText, { remoteText = it }, "Type text for TV clipboard or paste http:// media URL…", Modifier.fillMaxWidth())

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SdButton("Text", { sendRemote("clipboard") }, icon = SdIcons.Copy, enabled = remoteText.isNotBlank(), modifier = Modifier.weight(1f))
                SdButton("URL", { sendRemote("open_url") }, enabled = remoteText.isNotBlank(), outlined = true, containerColor = SdColors.Cyan, modifier = Modifier.weight(0.9f))
                SdButton("Cast", { sendRemote("cast_media") }, icon = SdIcons.Play, enabled = remoteText.isNotBlank(), containerColor = SdColors.Amber, modifier = Modifier.weight(1f))
            }

            // Tactile Media Control Deck
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF090F1C))
                    .border(1.dp, SdColors.Border, RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("PLAYBACK & VOLUME", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = SdColors.TextMuted, letterSpacing = 1.sp)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SdButton("Prev", { sendRemote("prev") }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                    SdButton("Play", { sendRemote("play_pause") }, icon = SdIcons.Play, containerColor = SdColors.Emerald, modifier = Modifier.weight(1.25f))
                    SdButton("Next", { sendRemote("next") }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SdButton("Vol −", { sendRemote("vol_down") }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                    SdButton("Mute", { sendRemote("mute") }, outlined = true, containerColor = SdColors.Rose, modifier = Modifier.weight(1f))
                    SdButton("Vol +", { sendRemote("vol_up") }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (isTv) {
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1.06f)) { kioskCard() }
                    Column(Modifier.weight(0.94f)) { remoteDeckCard() }
                }
            }
        } else {
            item { kioskCard() }
            item { remoteDeckCard() }
        }
    }
}
