package com.securedrop.lan.ui.screens

import android.net.Uri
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
import androidx.core.content.FileProvider
import com.securedrop.lan.AppTab
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DownloadsScreen(state: SecureDropState) {
    var subTab by remember { mutableStateOf("downloads") }
    var sortBySize by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }

    val dlDir = remember { DeviceProfile.getDownloadDirectory(state.context) }
    val localFiles = remember(refreshTick, sortBySize) {
        val list = dlDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".sdpart") && !it.name.endsWith(".meta") }
            ?: emptyList()
        if (sortBySize) list.sortedByDescending { it.length() } else list.sortedByDescending { it.lastModified() }
    }
    val history = remember(refreshTick, subTab) { state.historyStore.load() }
    val dateFmt = remember { SimpleDateFormat("MMM dd HH:mm", Locale.US) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SdSegmentedBar(
                options = listOf(
                    "downloads" to "Local Files (${localFiles.size})",
                    "history" to "Benchmarks (${history.size})",
                ),
                selectedId = subTab,
                onSelect = { subTab = it; refreshTick++ },
            )
        }

        if (subTab == "downloads") {
            item {
                SdCard(padding = 14.dp) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Downloads / SecureDrop", fontWeight = FontWeight.SemiBold)
                            Text(
                                "${localFiles.size} file(s) • ${DeviceProfile.formatBytes(localFiles.sumOf { it.length() })}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SdButton(if (sortBySize) "Size" else "Newest", { sortBySize = !sortBySize }, outlined = true, containerColor = SdColors.TextSecondary)
                            SdButton("Refresh", { refreshTick++ }, icon = SdIcons.Refresh, outlined = true, containerColor = SdColors.Cyan)
                        }
                    }
                }
            }

            if (localFiles.isEmpty()) {
                item {
                    EmptyStateCard(
                        icon = SdIcons.Folder,
                        title = "No Local Downloads Yet",
                        subtitle = "Files received via Micro-Host, Live Pipe, E2EE Vault, or Parallel Range Get appear here for 1-tap playback or APK sideloading.",
                    )
                }
            } else {
                items(localFiles, key = { it.absolutePath }) { f ->
                    val isApk = f.extension.equals("apk", ignoreCase = true)
                    SdCard(accentBorder = if (isApk) SdColors.Amber.copy(alpha = 0.6f) else SdColors.Border, padding = 14.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                FileTypeBadge(f.name)
                                Column {
                                    Text(f.name, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                    Text(
                                        "${DeviceProfile.formatBytes(f.length())} • ${dateFmt.format(Date(f.lastModified()))}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                            if (isApk) SdPill("SIDELOAD", SdColors.Amber)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (isApk) {
                                SdButton("Install APK", { state.showToast(MediaAndApkHelper.installApk(state.context, f)) }, icon = SdIcons.Bolt, containerColor = SdColors.Amber)
                            } else {
                                SdButton("Open / Play", { state.openSavedFile(f.absolutePath) }, icon = SdIcons.Play)
                            }
                            SdButton("Re-Share", {
                                try {
                                    val uri: Uri = FileProvider.getUriForFile(state.context, "${state.context.packageName}.fileprovider", f)
                                    state.addUrisToQueue(listOf(uri))
                                    state.selectTab(AppTab.SEND)
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Could not queue file")
                                }
                            }, icon = SdIcons.Send, outlined = true, containerColor = SdColors.TextSecondary)
                            SdButton("Delete", {
                                if (f.delete()) {
                                    refreshTick++
                                    state.showToast("Deleted ${f.name}")
                                }
                            }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                        }
                    }
                }
            }
        } else {
            item {
                val peak = history.maxOfOrNull { it.avgSpeedBps } ?: 0L
                val totalTransferred = history.sumOf { it.sizeBytes }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SdStatTile("Peak Speed", "${DeviceProfile.formatBytes(peak)}/s", SdIcons.Bolt, SdColors.EmeraldGlow, Modifier.weight(1f))
                    SdStatTile("Total Volume", DeviceProfile.formatBytes(totalTransferred), SdIcons.Server, SdColors.Cyan, Modifier.weight(1f))
                    SdStatTile("Completed", "${history.size} transfers", SdIcons.ShieldBolt, SdColors.Amber, Modifier.weight(1f))
                }
            }
            if (history.isEmpty()) {
                item { EmptyStateCard(SdIcons.Bolt, "No Benchmarks Yet", "Complete an upload or download to record throughput metrics here.") }
            } else {
                item {
                    SdSectionHeader("Recent Transfers", trailing = {
                        SdButton("Clear Log", { state.historyStore.clear(); refreshTick++ }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.Rose)
                    })
                }
                items(history, key = { it.id }) { h ->
                    SdCard(padding = 12.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                FileTypeBadge(h.filename)
                                Column {
                                    Text(h.filename, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                    Text(
                                        "${h.engine} • ${DeviceProfile.formatBytes(h.sizeBytes)} • ${DeviceProfile.formatBytes(h.avgSpeedBps)}/s • ${dateFmt.format(Date(h.timestampMs))}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                            SdPill(if (h.direction == "UPLOAD") "UP ✓" else "DN ✓", if (h.direction == "UPLOAD") SdColors.Amber else SdColors.Emerald)
                        }
                    }
                }
            }
        }
    }
}
