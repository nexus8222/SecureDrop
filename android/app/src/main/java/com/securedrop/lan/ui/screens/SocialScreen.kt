package com.securedrop.lan.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun SocialScreen(
    state: SecureDropState,
    onPickClipboardImage: () -> Unit,
) {
    val activeChannel by state.activeChatChannel.collectAsState()
    val activeTitle by state.activeChatTitle.collectAsState()
    val messages by state.chatMessages.collectAsState()
    val clipItems by state.clipboardItems.collectAsState()
    val clipImages by state.clipboardImages.collectAsState()
    val myUserId by state.ws.userId.collectAsState()
    val auth by state.auth.collectAsState()
    val scope = rememberCoroutineScope()

    var subTab by remember { mutableStateOf("chat") }
    var chatInput by remember { mutableStateOf("") }
    var e2eePassphrase by remember { mutableStateOf("") }
    var showE2eeBox by remember { mutableStateOf(false) }
    var clipInput by remember { mutableStateOf("") }

    val effectiveMyId = myUserId ?: auth.user.id

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SdSegmentedBar(
                options = listOf(
                    "chat" to "LAN Chat & E2EE DM",
                    "clipboard" to "Shared Clipboard (${clipItems.size + clipImages.size})",
                ),
                selectedId = subTab,
                onSelect = {
                    subTab = it
                    if (it == "chat") state.refreshChat() else state.refreshClipboard()
                },
            )
        }

        if (subTab == "chat") {
            item {
                SdCard(accentBorder = if (e2eePassphrase.isNotBlank()) SdColors.Emerald.copy(alpha = 0.6f) else SdColors.BorderHairline) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(activeTitle, style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (activeChannel.startsWith("dm_")) "Participant-locked DM • Wire-compatible with Web E2EE"
                                else "Real-time ephemeral LAN broadcast channel",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (activeChannel != "global") {
                                SdButton("#global", { state.openGlobalChat() }, outlined = true, containerColor = SdColors.Cyan)
                            }
                            SdButton(
                                if (e2eePassphrase.isNotBlank()) "E2EE ON" else "E2EE Key",
                                { showE2eeBox = !showE2eeBox },
                                icon = SdIcons.Lock,
                                outlined = e2eePassphrase.isBlank(),
                                containerColor = SdColors.Emerald,
                            )
                        }
                    }

                    if (showE2eeBox) {
                        SdTextField(
                            value = e2eePassphrase,
                            onValueChange = { e2eePassphrase = it },
                            label = "Shared AES-256-GCM E2EE Passphrase",
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        SdTextField(
                            value = chatInput,
                            onValueChange = { chatInput = it },
                            label = if (e2eePassphrase.isNotBlank()) "Encrypt & send message…" else "Write a message…",
                            modifier = Modifier.weight(1f),
                        )
                        SdButton("Send", icon = SdIcons.Send, enabled = chatInput.isNotBlank(), onClick = {
                            val text = chatInput
                            chatInput = ""
                            state.sendChatMessage(text, e2eePassphrase)
                        })
                    }
                }
            }

            if (messages.isEmpty()) {
                item { EmptyStateCard(SdIcons.Chat, "No Messages Yet", "Start chatting across laptops, phones, and Android TVs on this LAN.") }
            } else {
                items(messages.asReversed(), key = { it.id }) { m ->
                    val isMine = m.senderId == effectiveMyId
                    val isEnc = m.text.startsWith("e2ee:")
                    val display = remember(m.text, e2eePassphrase) {
                        if (isEnc) SecureCrypto.decryptDmE2EE(m.text, e2eePassphrase) else m.text
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isMine) Arrangement.End else Arrangement.Start,
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 140.dp, max = 420.dp)
                                .clip(
                                    RoundedCornerShape(
                                        topStart = 14.dp,
                                        topEnd = 14.dp,
                                        bottomStart = if (isMine) 14.dp else 4.dp,
                                        bottomEnd = if (isMine) 4.dp else 14.dp,
                                    )
                                )
                                .background(if (isMine) Color(0xFF0E3026) else SdColors.SurfaceAlt)
                                .border(
                                    1.dp,
                                    if (isMine) SdColors.Emerald.copy(alpha = 0.45f) else SdColors.Border,
                                    RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 13.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(m.senderName, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = if (isMine) SdColors.EmeraldGlow else SdColors.Cyan)
                                if (isEnc) SdPill("E2EE", SdColors.Emerald)
                            }
                            Text(display, fontSize = 13.5.sp, color = SdColors.TextPrimary)
                        }
                    }
                }
            }
        } else {
            item {
                SdCard(hero = true) {
                    Text("Universal LAN Clipboard", style = MaterialTheme.typography.titleMedium)
                    SdTextField(clipInput, { clipInput = it }, "Paste URLs, OTPs, code snippets, or text…", Modifier.fillMaxWidth(), singleLine = false, minLines = 2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SdButton("Share", {
                            scope.launch {
                                try {
                                    state.api.createClipboard(clipInput)
                                    clipInput = ""
                                    state.refreshClipboard()
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Clipboard share failed")
                                }
                            }
                        }, icon = SdIcons.Copy, enabled = clipInput.isNotBlank())
                        SdButton("Push Live", {
                            scope.launch {
                                try {
                                    state.api.pushClipboard(clipInput)
                                    clipInput = ""
                                    state.refreshClipboard()
                                    state.showToast("Pushed live clipboard banner!")
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Push failed")
                                }
                            }
                        }, icon = SdIcons.Bolt, enabled = clipInput.isNotBlank(), outlined = true, containerColor = SdColors.Cyan)
                        SdButton("Sync Image", onClick = onPickClipboardImage, outlined = true, containerColor = SdColors.Violet)
                    }
                }
            }

            if (clipImages.isNotEmpty()) {
                item { SdSectionHeader("Synced Screenshots (${clipImages.size})") }
                items(clipImages, key = { it.id }) { img ->
                    SdCard(padding = 12.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                FileTypeBadge(img.filename)
                                Column {
                                    Text(img.filename, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                    Text("From ${img.senderName} • ${DeviceProfile.formatBytes(img.size)}", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            SdButton("Save & View", {
                                scope.launch {
                                    try {
                                        val out = File(DeviceProfile.getDownloadDirectory(state.context), DeviceProfile.sanitizeFileName(img.filename))
                                        val f = state.transferEngine.streamUrlToDisk(img.url, out, img.size, "Screenshot")
                                        state.openSavedFile(f.absolutePath)
                                    } catch (e: Throwable) {
                                        state.showToast(e.message ?: "Save failed")
                                    }
                                }
                            }, icon = SdIcons.Receive, containerColor = SdColors.Violet)
                        }
                    }
                }
            }

            item { SdSectionHeader("Shared Text Snippets (${clipItems.size})") }
            if (clipItems.isEmpty()) {
                item { EmptyStateCard(SdIcons.Copy, "Clipboard Empty", "Share a link or snippet above to sync instantly to all LAN screens.") }
            } else {
                items(clipItems, key = { it.id }) { item ->
                    SdCard(padding = 12.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${item.senderName}${item.pin?.let { " • PIN $it" } ?: ""}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SdButton("Copy", { state.copyToSystemClipboard("Clipboard", item.text) }, icon = SdIcons.Copy)
                                if (item.canDelete) {
                                    SdButton("Del", {
                                        scope.launch {
                                            state.api.deleteClipboard(item.id)
                                            state.refreshClipboard()
                                        }
                                    }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                                }
                            }
                        }
                        Text(item.text, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, color = SdColors.TextPrimary)
                    }
                }
            }
        }
    }
}
