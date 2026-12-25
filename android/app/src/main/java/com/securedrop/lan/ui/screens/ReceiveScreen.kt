package com.securedrop.lan.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.model.CollabRoom
import com.securedrop.lan.model.ShareItem
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun ReceiveScreen(state: SecureDropState) {
    val shares by state.shares.collectAsState()
    val inbox by state.directInbox.collectAsState()
    val rooms by state.rooms.collectAsState()
    val gallery by state.gallery.collectAsState()
    val progress by state.transferEngine.progress.collectAsState()
    val scope = rememberCoroutineScope()

    var subTab by remember { mutableStateOf("pin") }
    var pinOrLink by remember { mutableStateOf("") }
    var e2eeKeyInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var loadedShare by remember { mutableStateOf<ShareItem?>(null) }
    var activeTicket by remember { mutableStateOf<String?>(null) }

    var newRoomName by remember { mutableStateOf("") }
    var newRoomPin by remember { mutableStateOf("") }
    var openedRoom by remember { mutableStateOf<CollabRoom?>(null) }

    fun lookupShare(input: String) {
        scope.launch {
            try {
                val (tokenOrPin, embeddedKey) = SecureCrypto.extractShareKeyFromInput(input.trim())
                if (!embeddedKey.isNullOrBlank()) e2eeKeyInput = embeddedKey
                val item = if (tokenOrPin.length in 4..6 && tokenOrPin.all { it.isDigit() }) {
                    state.api.getShareByPin(tokenOrPin)
                } else {
                    state.api.getShareMeta(tokenOrPin)
                }
                loadedShare = item
                activeTicket = null
                if (e2eeKeyInput.isBlank()) {
                    state.vault.getShareKey(item.token)?.let { e2eeKeyInput = it }
                }
                state.showToast("Loaded share: ${item.title}")
            } catch (e: Throwable) {
                state.showToast(e.message ?: "Share not found")
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            SdSegmentedBar(
                options = listOf(
                    "pin" to "PIN / Link",
                    "shares" to "Vault (${shares.size})",
                    "rooms" to "Rooms (${rooms.size})",
                    "gallery" to "Media (${gallery.size})",
                ),
                selectedId = subTab,
                onSelect = {
                    subTab = it
                    if (it != "pin") state.refreshReceiveHub()
                },
            )
        }

        if (progress.active || progress.lastSavedPath != null) {
            item {
                SdCard(accentBorder = SdColors.Emerald) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(progress.label.ifBlank { "Download" }, fontWeight = FontWeight.Bold)
                        Text("${progress.percent}% • ${DeviceProfile.formatBytes(progress.speedBps.toLong())}/s", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = SdColors.EmeraldGlow)
                    }
                    LinearProgressIndicator(
                        progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = SdColors.Emerald,
                        trackColor = SdColors.SurfaceGlass,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (progress.active) {
                            SdButton("Cancel", { state.transferEngine.cancelActiveTransfer() }, outlined = true, containerColor = SdColors.Rose)
                        } else {
                            progress.lastSavedPath?.let { p ->
                                if (p.endsWith(".apk", true)) {
                                    SdButton("Install APK", { state.showToast(MediaAndApkHelper.installApk(state.context, File(p))) }, containerColor = SdColors.Amber)
                                } else {
                                    SdButton("Open in Player", { state.openSavedFile(p) }, icon = SdIcons.Play)
                                }
                            }
                            SdButton("Dismiss", { state.transferEngine.clearStatus() }, outlined = true, containerColor = SdColors.TextMuted)
                        }
                    }
                }
            }
        }

        when (subTab) {
            "pin" -> {
                item {
                    SdCard(hero = true) {
                        Text("Unlock Share by PIN or #key Link", style = MaterialTheme.typography.titleMedium)
                        Text("Paste a 4-digit LAN PIN or full Zero-Knowledge #key= share URL.", style = MaterialTheme.typography.bodySmall)
                        SdTextField(pinOrLink, { pinOrLink = it }, "4-Digit PIN or Share URL", Modifier.fillMaxWidth())
                        SdTextField(e2eeKeyInput, { e2eeKeyInput = it }, "E2EE Decryption Key (auto-detected from #key=)", Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SdButton("Fetch Share", { lookupShare(pinOrLink) }, icon = SdIcons.Receive, enabled = pinOrLink.isNotBlank())
                            if (loadedShare != null) {
                                SdButton("Clear", { loadedShare = null; activeTicket = null }, outlined = true, containerColor = SdColors.TextMuted)
                            }
                        }
                    }
                }

                loadedShare?.let { sh ->
                    item {
                        SdCard(accentBorder = SdColors.Emerald) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(sh.title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    Text("PIN ${sh.pin} • ${sh.encryptionMode}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                }
                                SdPill(if (sh.locked) "LOCKED" else "UNLOCKED", if (sh.locked) SdColors.Amber else SdColors.Emerald)
                            }

                            if (sh.locked && sh.requiresPassword) {
                                SdTextField(passwordInput, { passwordInput = it }, "Share Password", Modifier.fillMaxWidth())
                                SdButton("Unlock Vault", {
                                    scope.launch {
                                        try {
                                            val r = state.api.unlockShare(sh.token, passwordInput, state.caps.deviceLabel)
                                            val ticket = r.optString("ticket").takeIf { it.isNotBlank() }
                                            activeTicket = ticket
                                            loadedShare = state.api.getShareMeta(sh.token, ticket)
                                            state.showToast("Share unlocked!")
                                        } catch (e: Throwable) {
                                            state.showToast(e.message ?: "Unlock failed")
                                        }
                                    }
                                }, icon = SdIcons.Lock)
                            }

                            sh.files.forEach { f ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                        FileTypeBadge(f.name)
                                        Column {
                                            Text(f.name, fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 1)
                                            Text(DeviceProfile.formatBytes(f.size), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                        }
                                    }
                                    SdButton("Save", {
                                        scope.launch {
                                            try {
                                                val saved = state.transferEngine.downloadShareFile(
                                                    token = sh.token,
                                                    file = f,
                                                    encryptionMode = sh.encryptionMode,
                                                    e2eeKeyB64 = e2eeKeyInput.ifBlank { null },
                                                    ticket = activeTicket,
                                                )
                                                state.showToast("Saved ${saved.name}")
                                            } catch (e: Throwable) {
                                                state.showToast("Download failed: ${e.message}")
                                            }
                                        }
                                    }, icon = SdIcons.Receive)
                                }
                            }
                        }
                    }
                }

                if (inbox.isNotEmpty()) {
                    item { SdSectionHeader("Direct Inbox (${inbox.size})") }
                    items(inbox, key = { it.directShareId }) { item ->
                        SdCard(onClick = { lookupShare(item.token) }, padding = 12.dp) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(item.title, fontWeight = FontWeight.SemiBold)
                                    Text("From ${item.senderName}${item.groupName?.let { " via $it" } ?: ""} • PIN ${item.pin}", style = MaterialTheme.typography.bodySmall)
                                }
                                SdPill("OPEN", SdColors.Cyan)
                            }
                        }
                    }
                }
            }

            "shares" -> {
                if (shares.isEmpty()) {
                    item { EmptyStateCard(SdIcons.Folder, "Vault Empty", "No hosted shares are currently active on this LAN node.") }
                } else {
                    items(shares, key = { it.token }) { sh ->
                        SdCard(padding = 14.dp) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(sh.title, fontWeight = FontWeight.SemiBold)
                                    Text("PIN ${sh.pin} • ${sh.fileCount} files (${DeviceProfile.formatBytes(sh.totalSize)}) • ${sh.downloads} dl", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SdButton("Open", { subTab = "pin"; lookupShare(sh.token) })
                                    if (sh.canDelete) {
                                        SdButton("Del", {
                                            scope.launch {
                                                state.api.deleteShare(sh.token)
                                                state.refreshReceiveHub()
                                            }
                                        }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            "rooms" -> {
                item {
                    SdCard {
                        Text("Create Collaborative Live Room", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            SdTextField(newRoomName, { newRoomName = it }, "Room Name", Modifier.weight(1f))
                            SdTextField(newRoomPin, { newRoomPin = it }, "PIN (opt)", Modifier.width(105.dp))
                            SdButton("Create", {
                                scope.launch {
                                    try {
                                        state.api.createRoom(newRoomName, newRoomPin.ifBlank { null })
                                        newRoomName = ""
                                        newRoomPin = ""
                                        state.refreshReceiveHub()
                                    } catch (e: Throwable) {
                                        state.showToast(e.message ?: "Room create failed")
                                    }
                                }
                            }, enabled = newRoomName.isNotBlank())
                        }
                    }
                }
                openedRoom?.let { r ->
                    item {
                        SdCard(accentBorder = SdColors.Violet) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Room: ${r.name} (${r.items.size} items)", fontWeight = FontWeight.Bold)
                                SdButton("Close", { openedRoom = null }, outlined = true, containerColor = SdColors.TextMuted)
                            }
                            if (r.items.isEmpty()) {
                                Text("No files dropped into this room yet.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                r.items.forEach { it ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(it.title, fontWeight = FontWeight.Medium)
                                            Text("By ${it.senderName} • PIN ${it.sharePin}", style = MaterialTheme.typography.bodySmall)
                                        }
                                        SdButton("Open", { subTab = "pin"; lookupShare(it.shareToken) })
                                    }
                                }
                            }
                        }
                    }
                }
                items(rooms, key = { it.id }) { room ->
                    SdCard(onClick = {
                        scope.launch {
                            try {
                                openedRoom = state.api.getRoom(room.id)
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "Room locked")
                            }
                        }
                    }, padding = 14.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(room.name, fontWeight = FontWeight.SemiBold)
                                Text("${room.itemCount} items${if (room.hasPin) " • PIN protected" else ""}", style = MaterialTheme.typography.bodySmall)
                            }
                            SdPill("ENTER", SdColors.Violet)
                        }
                    }
                }
            }

            "gallery" -> {
                if (gallery.isEmpty()) {
                    item {
                        EmptyStateCard(
                            icon = SdIcons.Play,
                            title = "Media Gallery Empty",
                            subtitle = "Share photos, movies, or music to stream directly to your Android TV with 0 MB local storage.",
                        )
                    }
                } else {
                    items(gallery, key = { "${it.shareToken}_${it.fileId}" }) { item ->
                        SdCard(padding = 14.dp) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                    FileTypeBadge(item.name)
                                    Column {
                                        Text(item.name, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${DeviceProfile.formatBytes(item.size)} • ${item.shareTitle}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SdButton("Stream (0MB)", {
                                        val url = state.api.resolveUrl("/api/shares/${item.shareToken}/files/${item.fileId}/stream")
                                        if (!MediaAndApkHelper.streamUrlInExternalPlayer(state.context, url, item.mime)) {
                                            state.showToast("No streaming media player found")
                                        }
                                    }, icon = SdIcons.Play, containerColor = SdColors.Cyan)
                                    SdButton("Save", {
                                        scope.launch {
                                            try {
                                                val url = state.api.resolveUrl("/api/shares/${item.shareToken}/files/${item.fileId}/stream")
                                                val dest = File(DeviceProfile.getDownloadDirectory(state.context), DeviceProfile.sanitizeFileName(item.name))
                                                val saved = state.transferEngine.streamUrlToDisk(url, dest, item.size, "Media Save")
                                                state.openSavedFile(saved.absolutePath)
                                            } catch (e: Throwable) {
                                                state.showToast(e.message ?: "Media save failed")
                                            }
                                        }
                                    }, icon = SdIcons.Receive, outlined = true, containerColor = SdColors.TextSecondary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
