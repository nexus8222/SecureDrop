package com.securedrop.lan.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.model.ArchiveEntry
import com.securedrop.lan.model.FilePreviewData
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import kotlinx.coroutines.launch
import java.net.URLEncoder

@Composable
fun ApexLabScreen(
    state: SecureDropState,
    onPickRamFile: () -> Unit,
) {
    val tel by state.telemetry.collectAsState()
    val drops by state.directDrops.collectAsState()
    val resumable by state.resumableSessions.collectAsState()
    val swarms by state.swarms.collectAsState()
    val syncFolders by state.syncFolders.collectAsState()
    val auth by state.auth.collectAsState()
    val progress by state.transferEngine.progress.collectAsState()
    val scope = rememberCoroutineScope()

    var ramNote by remember { mutableStateOf("") }
    var ramTokenOut by remember { mutableStateOf<String?>(null) }
    var ramTokenIn by remember { mutableStateOf("") }
    var ramReadOut by remember { mutableStateOf<String?>(null) }

    var wormholeOut by remember { mutableStateOf<String?>(null) }
    var wormholeIn by remember { mutableStateOf("") }

    var newSyncName by remember { mutableStateOf("") }
    var merkleBanner by remember { mutableStateOf<String?>(null) }
    var previewModal by remember { mutableStateOf<FilePreviewData?>(null) }
    var archiveModal by remember { mutableStateOf<Pair<String, List<ArchiveEntry>>?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Live v3.1 Telemetry KPI Header
        item {
            SdCard(hero = true, accentBorder = SdColors.Emerald.copy(alpha = 0.5f)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Apex Lab — v3.2 Telemetry & Vault", style = MaterialTheme.typography.titleMedium)
                        Text(
                            tel?.let { "Ed25519 ${it.nodeFingerprint.take(26)}…" } ?: "Connect to a SecureDrop host to inspect native crypto & drops",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    SdButton("Refresh", { state.refreshApexLab() }, icon = SdIcons.Refresh, outlined = true, containerColor = SdColors.Cyan)
                }
                tel?.let { t ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SdStatTile("Hash", t.hashBackend.uppercase(), SdIcons.ShieldBolt, SdColors.EmeraldGlow, Modifier.weight(1f))
                        SdStatTile("KDF", t.kdfBackend.uppercase(), SdIcons.Lock, SdColors.Cyan, Modifier.weight(1f))
                        SdStatTile("Codec", t.defaultCompression.uppercase(), SdIcons.Bolt, SdColors.Violet, Modifier.weight(1f))
                        SdStatTile("RAM Vault", "${t.ramDropsActive} • ${DeviceProfile.formatBytes(t.ramBytesUsed)}", SdIcons.Lab, SdColors.Rose, Modifier.weight(1f))
                    }
                    t.networkHint?.let { hint ->
                        Text("Wi-Fi Advisor: $hint", color = SdColors.Amber, fontSize = 11.5.sp)
                    }
                }
            }
        }

        if (progress.active || progress.lastSavedPath != null) {
            item {
                SdCard(accentBorder = SdColors.Amber) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(progress.label, fontWeight = FontWeight.Bold)
                        Text("${progress.percent}% • ${DeviceProfile.formatBytes(progress.speedBps.toLong())}/s", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = SdColors.EmeraldGlow)
                    }
                    LinearProgressIndicator(
                        progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = SdColors.Amber,
                        trackColor = SdColors.SurfaceGlass,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (progress.active) {
                            SdButton("Cancel", { state.transferEngine.cancelActiveTransfer() }, outlined = true, containerColor = SdColors.Rose)
                        } else {
                            progress.lastSavedPath?.let { p -> SdButton("Open File", { state.openSavedFile(p) }, icon = SdIcons.Play) }
                            SdButton("Dismiss", { state.transferEngine.clearStatus() }, outlined = true, containerColor = SdColors.TextMuted)
                        }
                    }
                }
            }
        }

        merkleBanner?.let { mb ->
            item {
                SdCard(accentBorder = SdColors.Cyan, padding = 12.dp) {
                    Text(mb, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, color = SdColors.Cyan)
                }
            }
        }

        if (resumable.isNotEmpty()) {
            item {
                SdCard(accentBorder = SdColors.Amber, padding = 12.dp) {
                    Text("Interrupted Resumable Uploads (${resumable.size})", fontWeight = FontWeight.Bold, color = SdColors.Amber)
                    resumable.forEach { r ->
                        Text("${r.filename} — ${r.completedCount}/${r.chunkCount} chunks saved", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    }
                }
            }
        }

        if (swarms.isNotEmpty()) {
            item {
                SdCard(accentBorder = SdColors.Emerald) {
                    Text("Active 1-to-Many LAN Swarms (${swarms.size})", fontWeight = FontWeight.Bold, color = SdColors.EmeraldGlow)
                    swarms.forEach { sw ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(sw.filename, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text("${DeviceProfile.formatBytes(sw.size)} • ${sw.peerCount} peer(s)", style = MaterialTheme.typography.bodySmall)
                            }
                            SdButton("Swarm Get", {
                                scope.launch {
                                    try {
                                        val saved = state.transferEngine.downloadSwarm(sw, state.caps.deviceLabel)
                                        state.showToast("Swarm saved: ${saved.name}")
                                        state.refreshApexLab()
                                    } catch (e: Throwable) {
                                        state.showToast("Swarm failed: ${e.message}")
                                    }
                                }
                            }, icon = SdIcons.Receive)
                        }
                    }
                }
            }
        }

        // 2. Host Direct Drops Manager
        item {
            SdSectionHeader(
                title = "Host Direct Drops (${drops.size})",
                subtitle = "Stream video/audio with 0 MB TV storage, or download with ${if (state.caps.isLowRam) "3x" else "6x"} resumable parallel range workers",
            )
        }
        if (drops.isEmpty()) {
            item { EmptyStateCard(SdIcons.Server, "No Direct Drops Yet", "Send files with Turbo Host or `./sd send` on your PC to browse, stream, or swarm them here.") }
        } else {
            items(drops, key = { it.filename }) { d ->
                SdCard(padding = 14.dp) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                            FileTypeBadge(d.filename)
                            Column {
                                Text(d.filename, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text("${DeviceProfile.formatBytes(d.size)} • ${d.mime}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        SdButton(
                            text = if (state.caps.isLowRam) "3x Get" else "6x Get",
                            icon = SdIcons.Receive,
                            onClick = {
                                scope.launch {
                                    try {
                                        val f = state.transferEngine.downloadDirectDropParallel(d)
                                        state.showToast("Saved ${f.name}")
                                    } catch (e: Throwable) {
                                        state.showToast("Download failed: ${e.message}")
                                    }
                                }
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (d.mime.startsWith("video/") || d.mime.startsWith("audio/") || d.filename.endsWith(".mkv", true) || d.filename.endsWith(".mp4", true)) {
                            SdButton("Stream (0MB)", {
                                val enc = URLEncoder.encode(d.filename, "UTF-8").replace("+", "%20")
                                val streamUrl = state.api.resolveUrl("/api/v3/turbo/download/$enc")
                                if (!MediaAndApkHelper.streamUrlInExternalPlayer(state.context, streamUrl, d.mime)) {
                                    state.showToast("Install VLC / Kodi / MX Player on TV for direct streaming")
                                }
                            }, icon = SdIcons.Play, containerColor = SdColors.Cyan)
                        }
                        SdButton("Preview", {
                            scope.launch {
                                try {
                                    previewModal = state.api.turboPreview(d.filename)
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Preview failed")
                                }
                            }
                        }, outlined = true, containerColor = SdColors.TextSecondary)
                        SdButton("Merkle", {
                            scope.launch {
                                try {
                                    val r = state.api.turboV3Merkle(d.filename)
                                    merkleBanner = "✓ ${r.optString("filename")} (${r.optString("algo")}): ${r.optString("merkle_root")}"
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Merkle failed")
                                }
                            }
                        }, icon = SdIcons.ShieldBolt, outlined = true, containerColor = SdColors.TextSecondary)
                        SdButton("Swarm", {
                            scope.launch {
                                try {
                                    val sw = state.api.swarmCreate(d.filename)
                                    state.showToast("Swarm launched: ${sw.optString("swarm_id")}")
                                    state.refreshApexLab()
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Swarm failed")
                                }
                            }
                        }, outlined = true, containerColor = SdColors.Emerald)
                        if (d.isArchive) {
                            SdButton("Browse Zip", {
                                scope.launch {
                                    try {
                                        archiveModal = d.filename to state.api.archiveList(d.filename)
                                    } catch (e: Throwable) {
                                        state.showToast(e.message ?: "Archive inspect failed")
                                    }
                                }
                            }, outlined = true, containerColor = SdColors.Amber)
                        }
                        if (auth.isAdmin) {
                            SdButton("Del", {
                                scope.launch {
                                    state.api.turboV3DeleteFile(d.filename)
                                    state.refreshApexLab()
                                }
                            }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                        }
                    }
                }
            }
        }

        // 3. RAM-Only Burn-After-Read Vault
        item {
            SdCard(accentBorder = SdColors.Rose.copy(alpha = 0.5f)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("RAM-Only Burn-After-Read Vault", style = MaterialTheme.typography.titleMedium)
                    SdPill("ZERO SSD TOUCH", SdColors.Rose)
                }
                SdTextField(ramNote, { ramNote = it }, "Secret note, API key, or password…", Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdButton("Burn Note", {
                        scope.launch {
                            try {
                                val r = state.api.ramDropCreate(ramNote)
                                ramTokenOut = r.optString("token")
                                ramNote = ""
                                state.refreshApexLab()
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "RAM drop failed")
                            }
                        }
                    }, enabled = ramNote.isNotBlank(), containerColor = SdColors.Rose, contentColor = Color.White)
                    SdButton("RAM File (≤64MB)", onClick = onPickRamFile, icon = SdIcons.Send, outlined = true, containerColor = SdColors.Rose)
                }
                ramTokenOut?.let { tok ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(tok, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = SdColors.EmeraldGlow)
                        SdButton("Copy Token", { state.copyToSystemClipboard("RAM Token", tok) }, icon = SdIcons.Copy, outlined = true)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SdTextField(ramTokenIn, { ramTokenIn = it }, "Read & burn ram_… token", Modifier.weight(1f))
                    SdButton("Read", {
                        scope.launch {
                            try {
                                val r = state.api.ramDropReadText(ramTokenIn)
                                ramReadOut = r.optString("text")
                                ramTokenIn = ""
                                state.refreshApexLab()
                            } catch (_: Throwable) {
                                try {
                                    val f = state.transferEngine.downloadRamFile(ramTokenIn)
                                    state.showToast("Burned & saved binary file: ${f.name}")
                                    ramTokenIn = ""
                                } catch (e2: Throwable) {
                                    state.showToast(e2.message ?: "Token expired or burned")
                                }
                            }
                        }
                    }, enabled = ramTokenIn.isNotBlank(), outlined = true, containerColor = SdColors.Amber)
                }
                ramReadOut?.let { secret ->
                    Text("Burned Secret: $secret", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = SdColors.Amber)
                }
            }
        }

        // 4. PAKE Wormhole & Delta-Sync Folders
        item {
            SdCard {
                Text("PAKE Wormhole Rendezvous", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SdButton("Generate Phrase", {
                        scope.launch {
                            try {
                                val pub = SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(32))
                                val r = state.api.wormholeCreate(pub, state.caps.deviceLabel)
                                wormholeOut = r.optString("code")
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "Wormhole failed")
                            }
                        }
                    }, containerColor = SdColors.Cyan)
                    wormholeOut?.let { code ->
                        SdPill(code, SdColors.EmeraldGlow)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SdTextField(wormholeIn, { wormholeIn = it }, "Claim code (e.g. 42-orbit-panda)", Modifier.weight(1f))
                    SdButton("Claim", {
                        scope.launch {
                            try {
                                val pub = SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(32))
                                val r = state.api.wormholeClaim(wormholeIn, pub)
                                state.showToast("Claimed wormhole ${r.optString("code")}!")
                                wormholeIn = ""
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "Claim failed")
                            }
                        }
                    }, enabled = wormholeIn.isNotBlank(), outlined = true, containerColor = SdColors.Cyan)
                }
            }
        }

        item {
            SdCard {
                Text("Delta-Sync Folders (${syncFolders.size})", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SdTextField(newSyncName, { newSyncName = it }, "New sync folder name", Modifier.weight(1f))
                    SdButton("Create", {
                        scope.launch {
                            try {
                                state.api.syncCreateFolder(newSyncName)
                                newSyncName = ""
                                state.refreshApexLab()
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "Failed")
                            }
                        }
                    }, enabled = newSyncName.isNotBlank())
                }
                syncFolders.forEach { sf ->
                    Text("• ${sf.name} (${sf.id}) — ${sf.fileCount} files (${DeviceProfile.formatBytes(sf.totalSize)})", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp)
                }
            }
        }
    }

    previewModal?.let { pv ->
        AlertDialog(
            onDismissRequest = { previewModal = null },
            containerColor = SdColors.Surface,
            title = { Text("Preview: ${pv.filename}", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (pv.kind == "text" && pv.content != null) {
                        Text(pv.content, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    } else {
                        Text("Type: ${pv.mime ?: pv.kind} (${DeviceProfile.formatBytes(pv.size)}).\nUse Stream (0MB) or 3x/6x Get to play directly on TV/Phone.")
                    }
                }
            },
            confirmButton = { SdButton("Close", { previewModal = null }) },
        )
    }

    archiveModal?.let { (archName, entries) ->
        AlertDialog(
            onDismissRequest = { archiveModal = null },
            containerColor = SdColors.Surface,
            title = { Text("Archive Explorer: $archName (${entries.size})", fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(entries.take(150)) { e ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(if (e.isDir) "📁 ${e.name}" else e.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1)
                                if (!e.isDir) Text(DeviceProfile.formatBytes(e.size), style = MaterialTheme.typography.bodySmall)
                            }
                            if (!e.isDir) {
                                SdButton("Extract", {
                                    scope.launch {
                                        try {
                                            val f = state.transferEngine.extractArchiveMember(archName, e.name)
                                            state.showToast("Extracted ${f.name}")
                                        } catch (err: Throwable) {
                                            state.showToast(err.message ?: "Extract failed")
                                        }
                                    }
                                }, outlined = true)
                            }
                        }
                    }
                }
            },
            confirmButton = { SdButton("Close", { archiveModal = null }) },
        )
    }
}
