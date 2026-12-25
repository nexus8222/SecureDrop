package com.securedrop.lan.ui.screens

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.SecureDropApplication
import com.securedrop.lan.SecureDropState
import com.securedrop.lan.security.LanTlsHelper
import com.securedrop.lan.service.AutoSyncJobService
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    state: SecureDropState,
    onPickAutoSyncFolder: () -> Unit,
) {
    val tvMode by state.tvMode.collectAsState()
    val auth by state.auth.collectAsState()
    val connected by state.connected.collectAsState()
    val syncFolders by state.syncFolders.collectAsState()
    val scope = rememberCoroutineScope()

    var heapUsedMb by remember { mutableLongStateOf(DeviceProfile.currentHeapUsedMb()) }
    var pinnedKeys by remember { mutableStateOf(state.vault.listPinnedHostKeys()) }
    var caFp by remember { mutableStateOf(state.vault.getPinnedCaPem()?.let { LanTlsHelper.caFingerprintSha256(it) }) }
    var adminOverview by remember { mutableStateOf<String?>(null) }

    var lockEnabled by remember { mutableStateOf(state.appLock.isLockEnabled()) }
    var newPin by remember { mutableStateOf("") }
    var burnHours by remember { mutableIntStateOf(state.vault.getPlain("auto_burn_hours", "0")?.toIntOrNull() ?: 0) }

    var autoSyncEnabled by remember { mutableStateOf(state.vault.getBool(AutoSyncJobService.KEY_ENABLED, false)) }
    var autoSyncChargingOnly by remember { mutableStateOf(state.vault.getBool(AutoSyncJobService.KEY_CHARGING_ONLY, true)) }
    var selectedRemoteFolderId by remember { mutableStateOf(state.vault.getPlain(AutoSyncJobService.KEY_REMOTE_FOLDER_ID, "") ?: "") }
    val localSyncTree = state.vault.getPlain(AutoSyncJobService.KEY_LOCAL_TREE_URI, "") ?: ""
    var lastSyncSummary by remember { mutableStateOf(state.vault.getPlain(AutoSyncJobService.KEY_LAST_SYNC_SUMMARY, "") ?: "") }
    var showPanicConfirm by remember { mutableStateOf(false) }

    val caps = state.caps
    val dlDir = remember { DeviceProfile.getDownloadDirectory(state.context).absolutePath }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Live System & Memory Telemetry
        item {
            SdCard(hero = true, accentBorder = if (caps.isLowRam) SdColors.Amber.copy(alpha = 0.6f) else SdColors.Emerald.copy(alpha = 0.5f)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hardware & 1.5 GB Memory Profile", style = MaterialTheme.typography.titleMedium)
                        Text("${caps.deviceLabel} • API ${caps.apiLevel}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    SdPill(if (caps.isLowRam) "1.5GB SAFE PROFILE" else "HIGH-PERF PROFILE", if (caps.isLowRam) SdColors.Amber else SdColors.Emerald)
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdStatTile("System RAM", "${caps.totalRamMb} MB", SdIcons.Server, SdColors.Cyan, Modifier.weight(1f))
                    SdStatTile("Java Heap", "$heapUsedMb / ${caps.heapLimitMb} MB", SdIcons.Bolt, SdColors.EmeraldGlow, Modifier.weight(1f))
                    SdStatTile("Engine", "${caps.recommendedStreams}x • ${caps.recommendedChunkBytes / (1024 * 1024)}MB", SdIcons.Sparkles, SdColors.Amber, Modifier.weight(1f))
                }

                LinearProgressIndicator(
                    progress = { (heapUsedMb.toFloat() / caps.heapLimitMb.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = SdColors.Emerald,
                    trackColor = SdColors.SurfaceGlass,
                )
                Text("Downloads: $dlDir", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = SdColors.TextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdButton("Refresh Heap", { heapUsedMb = DeviceProfile.currentHeapUsedMb() }, icon = SdIcons.Refresh, outlined = true, containerColor = SdColors.TextSecondary)
                    SdButton("Trim Memory", {
                        System.gc()
                        heapUsedMb = DeviceProfile.currentHeapUsedMb()
                        state.showToast("Memory trimmed: $heapUsedMb MB used")
                    }, outlined = true, containerColor = SdColors.Amber)
                }
            }
        }

        // 2. Display Mode & App Lock
        item {
            SdCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Android TV 10-Foot Leanback Layout", fontWeight = FontWeight.SemiBold)
                        Text("Widescreen 2-column layout, Left Rail & luminous D-Pad focus", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = tvMode, onCheckedChange = { state.setTvMode(it) })
                }

                HorizontalDivider(color = SdColors.Border)

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Biometric & TV PIN App Lock", fontWeight = FontWeight.SemiBold)
                    SdPill(if (lockEnabled) "PROTECTED" else "OFF", if (lockEnabled) SdColors.Emerald else SdColors.TextMuted)
                }
                if (lockEnabled) {
                    SdButton("Disable App Lock", {
                        state.appLock.disableLock()
                        lockEnabled = false
                        state.showToast("App Lock disabled")
                    }, outlined = true, containerColor = SdColors.Rose)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        SdTextField(
                            value = newPin,
                            onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) newPin = it },
                            label = "Set 4–6 digit PIN",
                            modifier = Modifier.weight(1f),
                        )
                        SdButton("Enable", {
                            try {
                                state.appLock.setPin(newPin)
                                lockEnabled = true
                                newPin = ""
                                state.showToast("App Lock enabled!")
                            } catch (e: Throwable) {
                                state.showToast(e.message ?: "Invalid PIN")
                            }
                        }, icon = SdIcons.Lock, enabled = newPin.length in 4..6)
                    }
                }
            }
        }

        // 3. Wi-Fi Auto-Sync & TV Storage Auto-Burn
        item {
            SdCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Wi-Fi Background Auto-Sync", style = MaterialTheme.typography.titleMedium)
                    SdPill(if (autoSyncEnabled) "SCHEDULED" else "OFF", if (autoSyncEnabled) SdColors.Cyan else SdColors.TextMuted)
                }
                Text("Local: ${if (localSyncTree.isBlank()) "Not selected" else localSyncTree.takeLast(40)}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = SdColors.TextMuted)
                if (lastSyncSummary.isNotBlank()) {
                    Text("Last sync: $lastSyncSummary", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = SdColors.EmeraldGlow)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdButton("Pick Folder", onClick = onPickAutoSyncFolder, icon = SdIcons.Folder, outlined = true, containerColor = SdColors.TextSecondary)
                    if (syncFolders.isNotEmpty()) {
                        SdButton("Target: ${syncFolders.firstOrNull { it.id == selectedRemoteFolderId }?.name ?: "Select"}", {
                            val idx = syncFolders.indexOfFirst { it.id == selectedRemoteFolderId }
                            val next = syncFolders[(idx + 1) % syncFolders.size]
                            selectedRemoteFolderId = next.id
                            state.vault.putPlain(AutoSyncJobService.KEY_REMOTE_FOLDER_ID, next.id)
                        }, outlined = true, containerColor = SdColors.Cyan)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Only sync while charging", fontSize = 13.sp)
                    Switch(checked = autoSyncChargingOnly, onCheckedChange = {
                        autoSyncChargingOnly = it
                        state.vault.putBool(AutoSyncJobService.KEY_CHARGING_ONLY, it)
                    })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdButton(if (autoSyncEnabled) "Disable Schedule" else "Enable Schedule", {
                        if (autoSyncEnabled) {
                            AutoSyncJobService.cancel(state.context)
                            autoSyncEnabled = false
                            state.vault.putBool(AutoSyncJobService.KEY_ENABLED, false)
                            state.showToast("Auto-Sync disabled")
                        } else if (localSyncTree.isBlank() || selectedRemoteFolderId.isBlank()) {
                            state.showToast("Pick a local folder & create a Delta-Sync folder in Apex Lab first")
                        } else {
                            AutoSyncJobService.schedule(state.context, autoSyncChargingOnly)
                            autoSyncEnabled = true
                            state.vault.putBool(AutoSyncJobService.KEY_ENABLED, true)
                            state.showToast("Scheduled Wi-Fi Auto-Sync!")
                        }
                    }, outlined = autoSyncEnabled, containerColor = if (autoSyncEnabled) SdColors.Rose else SdColors.Cyan)
                    SdButton("Sync Now", {
                        if (localSyncTree.isBlank() || selectedRemoteFolderId.isBlank()) {
                            state.showToast("Select local + remote folder first")
                            return@SdButton
                        }
                        scope.launch(Dispatchers.IO) {
                            val app = state.context.applicationContext as SecureDropApplication
                            val msg = AutoSyncJobService.runSyncOnce(app, Uri.parse(localSyncTree), selectedRemoteFolderId)
                            withContext(Dispatchers.Main) {
                                lastSyncSummary = msg
                                state.showToast(msg)
                                state.refreshApexLab()
                            }
                        }
                    }, outlined = true, containerColor = SdColors.TextSecondary)
                }

                HorizontalDivider(color = SdColors.Border)

                Text("Auto-Burn Received Files (TV Storage Guard)", fontWeight = FontWeight.SemiBold)
                SdSegmentedBar(
                    options = listOf("0" to "Off", "24" to "24h", "72" to "3 Days", "168" to "7 Days"),
                    selectedId = burnHours.toString(),
                    onSelect = {
                        burnHours = it.toInt()
                        state.vault.putPlain("auto_burn_hours", it)
                        state.showToast(if (burnHours == 0) "Auto-Burn OFF" else "Auto-Burn set to ${burnHours}h")
                    },
                )
                SdButton("Sweep Expired Now", {
                    val n = MediaAndApkHelper.sweepExpiredDownloads(state.context, if (burnHours > 0) burnHours else 24)
                    state.showToast("Cleaned $n expired file(s)")
                }, icon = SdIcons.Trash, outlined = true, containerColor = SdColors.TextSecondary)
            }
        }

        // 4. Zero-Trust Keystore Vault & Panic Wipe
        item {
            SdCard(accentBorder = SdColors.Rose.copy(alpha = 0.45f)) {
                Text("Zero-Trust Security Vault (AndroidKeyStore)", style = MaterialTheme.typography.titleMedium)
                Text("Pinned LAN TLS CA: ${caFp ?: "Not pinned (HTTP or System CA)"}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = SdColors.TextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (caFp != null) {
                        SdButton("Remove CA", {
                            state.vault.clearPinnedCaPem()
                            state.api.rebuildHttpClientWithPinnedCa()
                            caFp = null
                        }, outlined = true, containerColor = SdColors.TextSecondary)
                    }
                    SdButton("Clear Cookies", {
                        state.api.cookieJar.clearAll()
                        state.showToast("Cleared saved session cookies")
                    }, outlined = true, containerColor = SdColors.TextSecondary)
                    SdButton("PANIC WIPE", { showPanicConfirm = true }, icon = SdIcons.Trash, containerColor = SdColors.Rose, contentColor = Color.White)
                }

                Text("Pinned Ed25519 Hosts (${pinnedKeys.size})", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                pinnedKeys.forEach { hk ->
                    val info = state.vault.getPinnedHostFingerprint(hk)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(hk, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Text(info?.first?.take(28).orEmpty(), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = SdColors.EmeraldGlow)
                        }
                        SdButton("Unpin", {
                            state.vault.clearPinnedHostFingerprint(hk)
                            pinnedKeys = state.vault.listPinnedHostKeys()
                        }, outlined = true, containerColor = SdColors.Rose)
                    }
                }
            }
        }

        if (connected && auth.isAdmin) {
            item {
                SdCard(accentBorder = SdColors.Violet.copy(alpha = 0.5f)) {
                    Text("Admin Host Controls", style = MaterialTheme.typography.titleMedium, color = SdColors.Violet)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SdButton("Storage Stats", {
                            scope.launch {
                                try {
                                    val o = state.api.adminStorageOverview()
                                    adminOverview = "Shares: ${o.optInt("total_shares")} • Files: ${o.optInt("total_files")} • Stored: ${DeviceProfile.formatBytes(o.optLong("stored_bytes"))}"
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Admin stats failed")
                                }
                            }
                        }, outlined = true, containerColor = SdColors.Violet)
                        SdButton("5GHz Hotspot", {
                            scope.launch {
                                try {
                                    val r = state.api.hotspotEnable("a")
                                    state.showToast("Hotspot ON: ${r.optString("ssid")} / ${r.optString("password")}")
                                } catch (e: Throwable) {
                                    state.showToast(e.message ?: "Hotspot failed")
                                }
                            }
                        }, outlined = true, containerColor = SdColors.Amber)
                        SdButton("Stop Hotspot", {
                            scope.launch {
                                state.api.hotspotDisable()
                                state.showToast("Hotspot stopped")
                            }
                        }, outlined = true, containerColor = SdColors.Rose)
                    }
                    adminOverview?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = SdColors.EmeraldGlow) }
                }
            }
        }
    }

    if (showPanicConfirm) {
        AlertDialog(
            onDismissRequest = { showPanicConfirm = false },
            containerColor = SdColors.Surface,
            title = { Text("Confirm Panic Wipe", color = SdColors.Rose, fontWeight = FontWeight.ExtraBold) },
            text = { Text("Permanently destroys the hardware AndroidKeyStore AES-256 master key, all E2EE share keys, cookies, Ed25519 pins, TLS CA certs, App Lock PIN, and transfer history.") },
            confirmButton = {
                SdButton("WIPE EVERYTHING", {
                    state.disconnectHost()
                    state.appLock.panicWipe()
                    state.api.cookieJar.clearAll()
                    lockEnabled = false
                    pinnedKeys = emptyList()
                    caFp = null
                    showPanicConfirm = false
                    state.showToast("Panic Wipe completed — vault zeroized!")
                }, containerColor = SdColors.Rose, contentColor = Color.White)
            },
            dismissButton = { SdButton("Cancel", { showPanicConfirm = false }, outlined = true, containerColor = SdColors.TextMuted) },
        )
    }
}
