package com.securedrop.lan.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import com.securedrop.lan.network.WsConnectionState
import com.securedrop.lan.ui.theme.*
import com.securedrop.lan.util.DeviceProfile
import kotlinx.coroutines.launch

@Composable
fun RadarScreen(
    state: SecureDropState,
    onScanQr: () -> Unit = {},
) {
    val hosts by state.discovery.hosts.collectAsState()
    val scanning by state.discovery.scanning.collectAsState()
    val connected by state.connected.collectAsState()
    val connectedUrl by state.connectedUrl.collectAsState()
    val hostPin by state.hostPin.collectAsState()
    val wsState by state.ws.state.collectAsState()
    val auth by state.auth.collectAsState()
    val online by state.onlineDevices.collectAsState()
    val friends by state.friends.collectAsState()
    val incomingFr by state.incomingFriends.collectAsState()
    val tel by state.telemetry.collectAsState()
    val scope = rememberCoroutineScope()

    var manualUrl by remember(connectedUrl) { mutableStateOf(connectedUrl.ifBlank { "http://192.168.1.100:8000" }) }
    var showAuthDialog by remember { mutableStateOf(false) }

    val others = online.filterNot { it.isSelf }
    val heapMb = remember(connected, online.size) { DeviceProfile.currentHeapUsedMb() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Hero Connection Command Center + Live KPI Strip
        item {
            SdCard(
                hero = connected,
                accentBorder = when {
                    hostPin?.mismatchWarning == true -> SdColors.Rose
                    connected -> SdColors.Emerald.copy(alpha = 0.55f)
                    else -> SdColors.BorderHairline
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(if (connected) SdColors.Emerald.copy(alpha = 0.16f) else SdColors.SurfaceGlass)
                                .border(1.dp, if (connected) SdColors.Emerald.copy(alpha = 0.4f) else SdColors.BorderHairline, RoundedCornerShape(11.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(SdIcons.Radar, contentDescription = null, tint = if (connected) SdColors.EmeraldGlow else SdColors.TextMuted, modifier = Modifier.size(20.dp))
                        }
                        Column {
                            Text("LAN Mesh Command Center", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (connected) "$connectedUrl • WebSocket ${wsState.name}" else "Auto-discovering hosts via UDP Multicast, mDNS & /24 Scan",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LiveStatusDot(active = connected && wsState == WsConnectionState.CONNECTED, color = if (connected) SdColors.EmeraldGlow else SdColors.Amber)
                        SdPill(
                            text = if (connected && wsState == WsConnectionState.CONNECTED) "LIVE MESH" else if (connected) "SYNCING" else "STANDBY",
                            color = if (connected) SdColors.Emerald else SdColors.Amber,
                        )
                    }
                }

                // 4-Tile Telemetry Strip (wraps gracefully on phone, 4-across on TV!)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdStatTile(
                        label = "Crypto",
                        value = tel?.let { "${it.hashBackend.uppercase()} / ${it.defaultCompression.uppercase()}" } ?: "AES-256-GCM",
                        icon = SdIcons.Lock,
                        accent = SdColors.EmeraldGlow,
                        modifier = Modifier.weight(1f),
                    )
                    SdStatTile(
                        label = "Identity",
                        value = hostPin?.let { if (it.mismatchWarning) "MITM ALERT" else "Ed25519 ✓" } ?: "Unpinned",
                        icon = SdIcons.ShieldBolt,
                        accent = if (hostPin?.mismatchWarning == true) SdColors.Rose else SdColors.Cyan,
                        modifier = Modifier.weight(1f),
                    )
                    SdStatTile(
                        label = "Peers",
                        value = "${others.size} live • ${hosts.size} host",
                        icon = SdIcons.Server,
                        accent = SdColors.Violet,
                        modifier = Modifier.weight(1f),
                    )
                    SdStatTile(
                        label = "RAM Heap",
                        value = "${heapMb}MB / ${state.caps.heapLimitMb}MB",
                        icon = SdIcons.Bolt,
                        accent = SdColors.Amber,
                        modifier = Modifier.weight(1f),
                    )
                }

                hostPin?.let { pin ->
                    val warn = pin.mismatchWarning
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = if (warn) SdColors.Rose.copy(alpha = 0.14f) else SdColors.Emerald.copy(alpha = 0.08f),
                        border = androidx.compose.foundation.BorderStroke(1.dp, if (warn) SdColors.Rose else SdColors.Emerald.copy(alpha = 0.3f)),
                    ) {
                        Text(
                            text = if (warn) {
                                "⚠ MITM WARNING: Host Ed25519 key changed for ${pin.hostKey}! FP: ${pin.fingerprint.take(26)}…"
                            } else {
                                "Ed25519 TOFU Verified • ${pin.fingerprint.take(32)}…"
                            },
                            color = if (warn) SdColors.Rose else SdColors.EmeraldGlow,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                // Direct URL Input & Primary Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SdTextField(
                        value = manualUrl,
                        onValueChange = { manualUrl = it },
                        label = "SecureDrop Host URL (http://10.x.x.x:8000)",
                        modifier = Modifier.weight(1f),
                    )
                    SdButton(
                        text = "Connect",
                        icon = SdIcons.Bolt,
                        onClick = { state.connectToHost(manualUrl) },
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SdButton(
                        text = if (scanning) "Scanning LAN…" else "4-Layer Scan",
                        icon = SdIcons.Radar,
                        onClick = { scope.launch { state.discovery.runFullScan() } },
                        enabled = !scanning,
                        containerColor = SdColors.Cyan,
                        outlined = true,
                    )
                    SdButton(
                        text = if (auth.authenticated) "${auth.user.displayName} (${auth.role})" else "Account",
                        icon = SdIcons.User,
                        onClick = { showAuthDialog = true },
                        containerColor = SdColors.TextSecondary,
                        outlined = true,
                    )
                    if (state.caps.hasCamera) {
                        SdButton(
                            text = "Scan QR",
                            icon = SdIcons.QrCode,
                            onClick = onScanQr,
                            containerColor = SdColors.Emerald,
                            outlined = true,
                        )
                    }
                    if (connected) {
                        SdButton(
                            text = "Pin TLS CA",
                            icon = SdIcons.Lock,
                            onClick = {
                                scope.launch {
                                    try {
                                        val fp = state.api.fetchAndPinLanCa()
                                        state.showToast("Pinned LAN Root CA: $fp")
                                    } catch (e: Throwable) {
                                        state.showToast(e.message ?: "TLS CA unavailable")
                                    }
                                }
                            },
                            containerColor = SdColors.Amber,
                            outlined = true,
                        )
                    }
                }
            }
        }

        // 2. Discovered SecureDrop LAN Hosts
        item {
            SdSectionHeader(
                title = "Discovered LAN Nodes (${hosts.size})",
                subtitle = "Select any desktop, laptop, or serverless Android/TV host to connect",
            )
        }
        if (hosts.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = SdIcons.Server,
                    title = "Searching Local Network",
                    subtitle = "Tap '4-Layer Scan' (Multicast + Broadcast + mDNS + /24 Subnet) or enter your PC URL above.",
                )
            }
        } else {
            items(hosts, key = { "${it.ip}:${it.webPort}" }) { host ->
                val isCurrent = connected && connectedUrl.equals(host.baseUrl, ignoreCase = true)
                SdCard(
                    accentBorder = if (isCurrent) SdColors.Emerald else SdColors.Border,
                    onClick = { state.connectToHost(host.baseUrl) },
                    padding = 14.dp,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isCurrent) SdColors.Emerald.copy(alpha = 0.16f) else SdColors.SurfaceGlass),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    if (host.version.contains("mobile", true)) SdIcons.Tv else SdIcons.Server,
                                    contentDescription = null,
                                    tint = if (isCurrent) SdColors.EmeraldGlow else SdColors.Cyan,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Column {
                                Text(host.name, fontWeight = FontWeight.SemiBold, fontSize = 14.5.sp)
                                Text(
                                    "${host.baseUrl} • ${host.discoveryMethod.uppercase()} • v${host.version}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                        SdPill(
                            text = if (isCurrent) "ACTIVE" else "CONNECT",
                            color = if (isCurrent) SdColors.Emerald else SdColors.Cyan,
                        )
                    }
                }
            }
        }

        // 3. Live Nearby Devices & Permanent Friends
        if (connected) {
            item {
                SdSectionHeader(
                    title = "Nearby Active Devices (${others.size})",
                    subtitle = "Zero-disk Live TCP Pipe, E2EE DM chat, or audible device ping",
                    trailing = {
                        SdButton("Refresh", { state.refreshOnlineDevices() }, icon = SdIcons.Refresh, outlined = true, containerColor = SdColors.TextSecondary)
                    },
                )
            }
            if (others.isEmpty()) {
                item {
                    EmptyStateCard(
                        icon = SdIcons.Radar,
                        title = "No Other Peers Connected Yet",
                        subtitle = "Open SecureDrop on another phone, laptop, or TV on the same Wi-Fi to stream directly.",
                    )
                }
            } else {
                items(others, key = { it.clientId }) { dev ->
                    SdCard(padding = 14.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(SdColors.Emerald.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        dev.displayName.take(1).uppercase(),
                                        color = SdColors.EmeraldGlow,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Column {
                                    Text(dev.displayName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${dev.deviceType} • ${dev.browser} • ${dev.ip}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                            SdPill(dev.role.uppercase(), SdColors.Emerald)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SdButton("Live Pipe", { state.openLivePipeTo(dev.clientId) }, icon = SdIcons.Bolt, containerColor = SdColors.Emerald)
                            SdButton("DM Chat", { state.openDmWith(dev.userId, dev.displayName) }, icon = SdIcons.Chat, outlined = true, containerColor = SdColors.TextSecondary)
                            SdButton("Ring", {
                                state.ws.sendRing(dev.clientId)
                                state.showToast("Rang ${dev.displayName}")
                            }, icon = SdIcons.Bell, outlined = true, containerColor = SdColors.TextSecondary)
                            SdButton("+ Friend", {
                                scope.launch {
                                    try {
                                        val r = state.api.sendFriendRequest(dev.userId, dev.username, dev.displayName)
                                        state.showToast(r.optString("message", "Friend request sent!"))
                                        state.refreshFriends()
                                    } catch (e: Throwable) {
                                        state.showToast(e.message ?: "Friend request failed")
                                    }
                                }
                            }, icon = SdIcons.User, outlined = true, containerColor = SdColors.Cyan)
                        }
                    }
                }
            }

            if (incomingFr.isNotEmpty()) {
                item { SdSectionHeader("Pending Friend Requests (${incomingFr.size})") }
                items(incomingFr, key = { it.id }) { req ->
                    SdCard(accentBorder = SdColors.Amber, padding = 12.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${req.displayName} (@${req.username})", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SdButton("Accept", {
                                    scope.launch {
                                        state.api.respondFriendRequest(req.id, "accept")
                                        state.refreshFriends()
                                    }
                                })
                                SdButton("Decline", {
                                    scope.launch {
                                        state.api.respondFriendRequest(req.id, "decline")
                                        state.refreshFriends()
                                    }
                                }, outlined = true, containerColor = SdColors.Rose)
                            }
                        }
                    }
                }
            }

            item { SdSectionHeader("Permanent Contacts (${friends.size})") }
            if (friends.isEmpty()) {
                item {
                    EmptyStateCard(
                        icon = SdIcons.User,
                        title = "No Saved Contacts",
                        subtitle = "Send a friend request to any nearby device for 1-tap messaging & instant transfers.",
                    )
                }
            } else {
                items(friends, key = { it.userId }) { f ->
                    SdCard(padding = 12.dp) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                                LiveStatusDot(active = f.online, color = if (f.online) SdColors.EmeraldGlow else SdColors.TextMuted)
                                Column {
                                    Text(f.displayName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "@${f.username} • ${if (f.online) "Online (${f.deviceType ?: "LAN"})" else "Offline"}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (f.online && !f.clientId.isNullOrBlank()) {
                                    SdButton("Stream", { state.openLivePipeTo(f.clientId) }, icon = SdIcons.Bolt)
                                }
                                SdButton("DM", { state.openDmWith(f.userId, f.displayName) }, icon = SdIcons.Chat, outlined = true, containerColor = SdColors.TextSecondary)
                                SdButton("Remove", {
                                    scope.launch {
                                        state.api.removeFriend(f.userId)
                                        state.refreshFriends()
                                    }
                                }, outlined = true, containerColor = SdColors.Rose)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAuthDialog) {
        AuthDialog(state = state, onDismiss = { showAuthDialog = false })
    }
}

@Composable
private fun AuthDialog(state: SecureDropState, onDismiss: () -> Unit) {
    val auth by state.auth.collectAsState()
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf("login") }
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SdColors.Surface,
        title = { Text("Account & Admin Identity", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Active: ${auth.user.displayName} (${auth.role.uppercase()})",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = SdColors.EmeraldGlow,
                )
                if (auth.authenticated) {
                    SdButton(
                        text = "Sign Out",
                        onClick = {
                            scope.launch {
                                try {
                                    state.api.logout()
                                    state.ws.connect()
                                    state.refreshAll()
                                    onDismiss()
                                } catch (e: Throwable) {
                                    error = e.message
                                }
                            }
                        },
                        containerColor = SdColors.Rose,
                        contentColor = Color.White,
                    )
                } else {
                    val modes = buildList {
                        add("login" to "Sign In")
                        add("register" to "Register")
                        if (auth.canSetup) add("setup" to "Admin Setup")
                    }
                    SdSegmentedBar(modes, mode, { mode = it })
                    if (mode != "setup") {
                        SdTextField(username, { username = it }, "Username (blank for Admin)", Modifier.fillMaxWidth())
                    }
                    if (mode == "register") {
                        SdTextField(displayName, { displayName = it }, "Display Name", Modifier.fillMaxWidth())
                    }
                    SdTextField(password, { password = it }, "Password", Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation())
                    error?.let { Text(it, color = SdColors.Rose, fontSize = 12.sp) }
                }
            }
        },
        confirmButton = {
            if (!auth.authenticated) {
                SdButton(
                    text = if (mode == "register") "Create Account" else if (mode == "setup") "Initialize Admin" else "Sign In",
                    onClick = {
                        scope.launch {
                            error = null
                            try {
                                when (mode) {
                                    "register" -> state.api.register(username, password, displayName)
                                    "setup" -> state.api.adminSetup(password)
                                    else -> state.api.login(username, password)
                                }
                                state.ws.connect()
                                state.refreshAll()
                                onDismiss()
                            } catch (e: Throwable) {
                                error = e.message
                            }
                        }
                    },
                )
            }
        },
        dismissButton = {
            SdButton("Close", onClick = onDismiss, outlined = true, containerColor = SdColors.TextMuted)
        },
    )
}
