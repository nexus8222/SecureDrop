package com.securedrop.lan.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.QrCodeCanvas
import kotlinx.coroutines.launch

@Composable
fun SendScreen(
    state: SecureDropState,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
) {
    val files by state.queuedFiles.collectAsState()
    val folderName by state.queuedFolderName.collectAsState()
    val progress by state.transferEngine.progress.collectAsState()
    val online by state.onlineDevices.collectAsState()
    val serverPeers by state.serverPeers.collectAsState()
    val preselectedPipe by state.selectedPipeTargetId.collectAsState()
    val createdShare by state.lastCreatedShare.collectAsState()
    val isTv by state.tvMode.collectAsState()
    val scope = rememberCoroutineScope()

    val nearby = online.filterNot { it.isSelf }
    var engineMode by remember(preselectedPipe) {
        mutableStateOf(if (!preselectedPipe.isNullOrBlank()) "pipe" else "turbo")
    }
    var selectedPipeId by remember(preselectedPipe, nearby) {
        mutableStateOf(preselectedPipe ?: nearby.firstOrNull()?.clientId.orEmpty())
    }
    var targetHostUrl by remember { mutableStateOf("") }
    var streams by remember { mutableIntStateOf(state.caps.recommendedStreams) }
    var chunkMb by remember { mutableIntStateOf(state.caps.recommendedChunkBytes / (1024 * 1024)) }
    var qosCapMBps by remember { mutableIntStateOf(0) }
    var autoCompress by remember { mutableStateOf(true) }
    var autoPilotNote by remember { mutableStateOf<String?>(null) }

    var shareTitle by remember { mutableStateOf("") }
    var e2eeEnabled by remember { mutableStateOf(true) }
    var sharePassword by remember { mutableStateOf("") }
    var deleteAfter by remember { mutableStateOf(false) }

    val totalBytes = files.sumOf { it.size }

    fun runAutoPilot() {
        val isComp = files.any { Regex("\\.(txt|log|json|csv|md|py|kt|ts|js|xml|html|sql)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
        if (nearby.isNotEmpty() && totalBytes >= 50L * 1024L * 1024L && folderName == null) {
            engineMode = "pipe"
            if (selectedPipeId.isBlank()) selectedPipeId = nearby.first().clientId
            autoPilotNote = "Auto-Pilot → Live TCP Pipe to ${nearby.first().displayName} (0 server disk, <10 MB RAM)."
            return
        }
        engineMode = "turbo"
        streams = if (state.caps.isLowRam) 3 else if (totalBytes >= 100L * 1024L * 1024L) 6 else 4
        chunkMb = if (state.caps.isLowRam) 2 else 8
        autoCompress = isComp
        autoPilotNote = "Auto-Pilot → Turbo v3: ${streams}x streams • ${chunkMb} MB chunks${if (isComp) " • gzip ON" else ""}${if (state.caps.isLowRam) " • 1.5GB Safe" else ""}"
    }

    val engineConfigCard: @Composable () -> Unit = {
        SdCard(accentBorder = SdColors.BorderHairline) {
            when (engineMode) {
                "turbo" -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Turbo v3 TCP Engine", fontWeight = FontWeight.SemiBold, color = SdColors.TextPrimary, modifier = Modifier.weight(1f))
                        SdPill("CAS + RESUMABLE", SdColors.Amber)
                    }
                    Text(
                        "64 KB zero-copy streaming buffers • instant 0.1s duplicate skip • automatic .trb.state resume.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (serverPeers.isNotEmpty()) {
                        Text("Target LAN Host", style = MaterialTheme.typography.labelMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SdButton("Active Host", { targetHostUrl = "" }, outlined = targetHostUrl.isNotBlank(), containerColor = SdColors.Emerald)
                            serverPeers.take(2).forEach { p ->
                                SdButton(p.name.take(14), { targetHostUrl = p.baseUrl }, outlined = targetHostUrl != p.baseUrl, containerColor = SdColors.Cyan)
                            }
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SdButton("Streams ${streams}x", {
                            streams = when (streams) { 2 -> 3; 3 -> 4; 4 -> 6; else -> 2 }
                        }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                        SdButton("Chunk ${chunkMb}MB", {
                            chunkMb = when (chunkMb) { 2 -> 4; 4 -> 8; else -> 2 }
                        }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                        SdButton(if (qosCapMBps == 0) "QoS Max" else "QoS ${qosCapMBps}MB/s", {
                            qosCapMBps = when (qosCapMBps) { 0 -> 5; 5 -> 10; 10 -> 20; 20 -> 50; else -> 0 }
                        }, outlined = true, containerColor = SdColors.TextSecondary, modifier = Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Adaptive Gzip Compression", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text("Auto-skips MP4/MKV/ZIP/JPG media files", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = autoCompress, onCheckedChange = { autoCompress = it })
                    }
                }

                "pipe" -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Live Zero-Disk TCP Pipe", fontWeight = FontWeight.SemiBold)
                        SdPill("0 SERVER DISK", SdColors.Cyan)
                    }
                    Text(
                        "Direct peer-to-peer stream via bounded 16 MB RAM ring. Recipient writes straight to disk.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (nearby.isEmpty()) {
                        EmptyStateCard(SdIcons.Radar, "No Online Peers", "Open SecureDrop on another phone, laptop, or TV on this LAN.")
                    } else {
                        nearby.forEach { dev ->
                            val picked = selectedPipeId == dev.clientId
                            SdButton(
                                text = "${if (picked) "✓ " else ""}${dev.displayName} • ${dev.deviceType}",
                                onClick = { selectedPipeId = dev.clientId },
                                outlined = !picked,
                                containerColor = SdColors.Cyan,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                else -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Hosted Share Vault", fontWeight = FontWeight.SemiBold)
                        SdPill(if (e2eeEnabled) "ZERO-KNOWLEDGE" else "PIN SHARE", SdColors.Emerald)
                    }
                    SdTextField(shareTitle, { shareTitle = it }, "Share Title (optional)", Modifier.fillMaxWidth())
                    SdTextField(sharePassword, { sharePassword = it }, "Access Password (optional)", Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Client-Side AES-256-GCM E2EE", fontSize = 13.sp)
                        Switch(checked = e2eeEnabled, onCheckedChange = { e2eeEnabled = it })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Self-Destruct After Download", fontSize = 13.sp)
                        Switch(checked = deleteAfter, onCheckedChange = { deleteAfter = it })
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            SdButton(
                text = when (engineMode) {
                    "turbo" -> if (folderName != null) "Upload Folder Tree ($folderName)" else "Blast Turbo TCP to Host"
                    "pipe" -> "Stream Direct via Live TCP Pipe"
                    else -> if (e2eeEnabled) "Encrypt & Host Zero-Knowledge Share" else "Host 4-Digit PIN Share"
                },
                icon = if (engineMode == "share") SdIcons.Lock else SdIcons.Bolt,
                enabled = files.isNotEmpty() && !progress.active && (engineMode != "pipe" || selectedPipeId.isNotBlank()),
                containerColor = SdColors.Emerald,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    scope.launch {
                        try {
                            when (engineMode) {
                                "turbo" -> {
                                    val fn = folderName
                                    if (fn != null) {
                                        state.transferEngine.uploadFolderTree(fn, files, qosCapMBps, targetHostUrl)
                                    } else {
                                        state.transferEngine.uploadTurboV3(
                                            files = files,
                                            streams = streams,
                                            chunkSizeBytes = chunkMb * 1024 * 1024,
                                            autoCompress = autoCompress,
                                            qosCapMBps = qosCapMBps,
                                            targetBaseUrl = targetHostUrl,
                                        )
                                    }
                                    state.refreshApexLab()
                                }
                                "pipe" -> state.transferEngine.sendViaLivePipe(selectedPipeId, files)
                                else -> {
                                    val res = state.transferEngine.uploadShareVault(
                                        files = files,
                                        title = shareTitle,
                                        e2eeEnabled = e2eeEnabled,
                                        expiresSeconds = 3600,
                                        password = sharePassword.ifBlank { null },
                                        maxDownloads = 0,
                                        deleteAfter = deleteAfter,
                                        streams = streams,
                                        chunkSizeBytes = chunkMb * 1024 * 1024,
                                    )
                                    state.setLastCreatedShare(res)
                                    state.refreshReceiveHub()
                                }
                            }
                        } catch (e: Throwable) {
                            state.showToast("Transfer failed: ${e.message}")
                        }
                    }
                },
            )
        }
    }

    val payloadPickerCard: @Composable () -> Unit = {
        SdCard(hero = files.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Payload Queue", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (folderName != null) "Folder '$folderName' • ${files.size} files (${DeviceProfile.formatBytes(totalBytes)})"
                        else "${files.size} file(s) staged • ${DeviceProfile.formatBytes(totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                SdButton("Auto-Pilot", { runAutoPilot() }, icon = SdIcons.Sparkles, outlined = true, containerColor = SdColors.Violet)
            }

            autoPilotNote?.let {
                Text(it, color = SdColors.Violet, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }

            SdSegmentedBar(
                options = listOf(
                    "turbo" to "Turbo Host",
                    "pipe" to "Live Pipe (${nearby.size})",
                    "share" to "E2EE Vault",
                ),
                selectedId = engineMode,
                onSelect = { engineMode = it },
            )

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SdButton("Pick Files", onClick = onPickFiles, icon = SdIcons.Send, modifier = Modifier.weight(1f))
                SdButton("Pick Folder", onClick = onPickFolder, icon = SdIcons.Folder, outlined = true, containerColor = SdColors.Cyan, modifier = Modifier.weight(1f))
                if (files.isNotEmpty()) {
                    SdButton("Clear", { state.clearQueue() }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Widescreen 2-column layout on Android TV; clean single-column stack on phones!
        if (isTv) {
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        payloadPickerCard()
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        engineConfigCard()
                    }
                }
            }
        } else {
            item { payloadPickerCard() }
            item { engineConfigCard() }
        }

        // Live Transfer Telemetry & Area Sparkline
        if (progress.active || progress.banner != null || progress.error != null) {
            item {
                SdCard(accentBorder = if (progress.error != null) SdColors.Rose else SdColors.Emerald) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LiveStatusDot(active = progress.active, color = if (progress.error != null) SdColors.Rose else SdColors.EmeraldGlow)
                            Text(progress.label.ifBlank { "Transfer" }, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            "${progress.percent}% • ${DeviceProfile.formatBytes(progress.speedBps.toLong())}/s • ETA ${DeviceProfile.formatEta(progress.etaSeconds)}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            color = SdColors.EmeraldGlow,
                        )
                    }
                    if (progress.currentFile.isNotBlank()) {
                        Text(progress.currentFile, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                    LinearProgressIndicator(
                        progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = SdColors.Emerald,
                        trackColor = SdColors.SurfaceGlass,
                    )
                    ThroughputSparkline(progress.speedHistoryMbps)
                    progress.banner?.let { Text(it, color = SdColors.Amber, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                    progress.error?.let { Text(it, color = SdColors.Rose, fontSize = 12.sp) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (progress.active) {
                            SdButton(if (progress.paused) "Resume" else "Pause", { state.transferEngine.togglePause() }, outlined = true, containerColor = SdColors.Amber)
                            SdButton("Cancel", { state.transferEngine.cancelActiveTransfer() }, outlined = true, containerColor = SdColors.Rose)
                        } else {
                            progress.lastSavedPath?.let { p -> SdButton("Open File", { state.openSavedFile(p) }, icon = SdIcons.Play) }
                            SdButton("Dismiss", { state.transferEngine.clearStatus() }, outlined = true, containerColor = SdColors.TextMuted)
                        }
                    }
                }
            }
        }

        // Created Share QR Card
        createdShare?.let { res ->
            item {
                SdCard(hero = true, accentBorder = SdColors.Emerald) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        QrCodeCanvas(content = res.shareUrl, size = 132.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SdPill("SHARE HOSTED", SdColors.Emerald)
                            Text(
                                "PIN: ${res.pin.toCharArray().joinToString(" ")}",
                                fontSize = 26.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                                color = SdColors.EmeraldGlow,
                            )
                            Text(
                                if (res.rawKeyB64 != null) "Zero-Knowledge E2EE active — key stays strictly in QR & #key link."
                                else "Server AES-GCM — unlock with 4-digit PIN on any LAN device.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SdButton("Copy PIN", { state.copyToSystemClipboard("PIN", res.pin) }, icon = SdIcons.Copy)
                                SdButton("Copy Link", { state.copyToSystemClipboard("Share Link", res.shareUrl) }, icon = SdIcons.Copy, outlined = true)
                                res.rawKeyB64?.let { k ->
                                    SdButton("Key", { state.copyToSystemClipboard("E2EE Key", k) }, icon = SdIcons.Lock, outlined = true, containerColor = SdColors.Amber)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Queued Files
        if (files.isNotEmpty()) {
            item { SdSectionHeader("Staged Payloads (${files.size})") }
            itemsIndexed(files) { idx, f ->
                SdCard(padding = 12.dp) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                            FileTypeBadge(f.name)
                            Column {
                                Text(f.relativePath, fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 1)
                                Text(DeviceProfile.formatBytes(f.size), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        SdButton("Remove", { state.removeQueuedFile(idx) }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                    }
                }
            }
        }
    }
}
