package com.securedrop.lan

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import com.securedrop.lan.discovery.LanDiscoveryEngine
import com.securedrop.lan.model.*
import com.securedrop.lan.network.SecureDropApi
import com.securedrop.lan.network.WsClient
import com.securedrop.lan.security.AppLockManager
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.security.VaultStore
import com.securedrop.lan.server.EmbeddedLanHost
import com.securedrop.lan.server.TvRemoteCommand
import com.securedrop.lan.transfer.SelectedLocalFile
import com.securedrop.lan.transfer.TransferEngine
import com.securedrop.lan.util.DeviceCapabilities
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import com.securedrop.lan.util.TransferHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

enum class AppTab(val label: String) {
    RADAR("Radar"),
    SEND("Send"),
    RECEIVE("Receive"),
    TV_HUB("TV / Host"),
    FILES("Files"),
    SOCIAL("Chat"),
    APEX("Apex Lab"),
    SETTINGS("Settings"),
}

class SecureDropState(
    val context: Context,
    val scope: CoroutineScope,
    val caps: DeviceCapabilities,
    val vault: VaultStore,
    val historyStore: TransferHistoryStore,
    val appLock: AppLockManager,
    val api: SecureDropApi,
    val ws: WsClient,
    val discovery: LanDiscoveryEngine,
    val embeddedHost: EmbeddedLanHost,
    val transferEngine: TransferEngine,
) {
    private val _selectedTab = MutableStateFlow(AppTab.RADAR)
    val selectedTab: StateFlow<AppTab> = _selectedTab.asStateFlow()

    private val _tvMode = MutableStateFlow(vault.getBool("tv_mode", caps.isTelevision))
    val tvMode: StateFlow<Boolean> = _tvMode.asStateFlow()

    private val _connectedUrl = MutableStateFlow(api.getLastSavedUrl())
    val connectedUrl: StateFlow<String> = _connectedUrl.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _hostPin = MutableStateFlow<HostIdentityPin?>(null)
    val hostPin: StateFlow<HostIdentityPin?> = _hostPin.asStateFlow()

    private val _auth = MutableStateFlow(AuthStatus())
    val auth: StateFlow<AuthStatus> = _auth.asStateFlow()

    private val _onlineDevices = MutableStateFlow<List<OnlineDevice>>(emptyList())
    val onlineDevices: StateFlow<List<OnlineDevice>> = _onlineDevices.asStateFlow()

    private val _serverPeers = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val serverPeers: StateFlow<List<DiscoveredHost>> = _serverPeers.asStateFlow()

    private val _friends = MutableStateFlow<List<FriendContact>>(emptyList())
    val friends: StateFlow<List<FriendContact>> = _friends.asStateFlow()

    private val _incomingFriends = MutableStateFlow<List<FriendContact>>(emptyList())
    val incomingFriends: StateFlow<List<FriendContact>> = _incomingFriends.asStateFlow()

    private val _outgoingFriends = MutableStateFlow<List<FriendContact>>(emptyList())
    val outgoingFriends: StateFlow<List<FriendContact>> = _outgoingFriends.asStateFlow()

    // Send queue (also populated by Android Share Sheet!)
    private val _queuedFiles = MutableStateFlow<List<SelectedLocalFile>>(emptyList())
    val queuedFiles: StateFlow<List<SelectedLocalFile>> = _queuedFiles.asStateFlow()

    private val _queuedFolderName = MutableStateFlow<String?>(null)
    val queuedFolderName: StateFlow<String?> = _queuedFolderName.asStateFlow()

    private val _selectedPipeTargetId = MutableStateFlow<String?>(null)
    val selectedPipeTargetId: StateFlow<String?> = _selectedPipeTargetId.asStateFlow()

    private val _lastCreatedShare = MutableStateFlow<CreatedShareResult?>(null)
    val lastCreatedShare: StateFlow<CreatedShareResult?> = _lastCreatedShare.asStateFlow()

    // Receive / Vault / Rooms / Gallery
    private val _shares = MutableStateFlow<List<ShareItem>>(emptyList())
    val shares: StateFlow<List<ShareItem>> = _shares.asStateFlow()

    private val _directInbox = MutableStateFlow<List<DirectShareInboxItem>>(emptyList())
    val directInbox: StateFlow<List<DirectShareInboxItem>> = _directInbox.asStateFlow()

    private val _rooms = MutableStateFlow<List<CollabRoom>>(emptyList())
    val rooms: StateFlow<List<CollabRoom>> = _rooms.asStateFlow()

    private val _gallery = MutableStateFlow<List<GalleryMediaItem>>(emptyList())
    val gallery: StateFlow<List<GalleryMediaItem>> = _gallery.asStateFlow()

    // Chat & Clipboard
    private val _activeChatChannel = MutableStateFlow("global")
    val activeChatChannel: StateFlow<String> = _activeChatChannel.asStateFlow()

    private val _activeChatTitle = MutableStateFlow("#global LAN Chat")
    val activeChatTitle: StateFlow<String> = _activeChatTitle.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val _clipboardItems = MutableStateFlow<List<ClipboardItem>>(emptyList())
    val clipboardItems: StateFlow<List<ClipboardItem>> = _clipboardItems.asStateFlow()

    private val _clipboardImages = MutableStateFlow<List<ClipboardImageItem>>(emptyList())
    val clipboardImages: StateFlow<List<ClipboardImageItem>> = _clipboardImages.asStateFlow()

    // Apex Lab v3.0 / v3.1
    private val _telemetry = MutableStateFlow<V3Telemetry?>(null)
    val telemetry: StateFlow<V3Telemetry?> = _telemetry.asStateFlow()

    private val _directDrops = MutableStateFlow<List<DirectDropFile>>(emptyList())
    val directDrops: StateFlow<List<DirectDropFile>> = _directDrops.asStateFlow()

    private val _resumableSessions = MutableStateFlow<List<ResumableSession>>(emptyList())
    val resumableSessions: StateFlow<List<ResumableSession>> = _resumableSessions.asStateFlow()

    private val _swarms = MutableStateFlow<List<SwarmItem>>(emptyList())
    val swarms: StateFlow<List<SwarmItem>> = _swarms.asStateFlow()

    private val _syncFolders = MutableStateFlow<List<SyncFolder>>(emptyList())
    val syncFolders: StateFlow<List<SyncFolder>> = _syncFolders.asStateFlow()

    private val _hotspotInfo = MutableStateFlow<JSONObject?>(null)
    val hotspotInfo: StateFlow<JSONObject?> = _hotspotInfo.asStateFlow()

    private val _statusToast = MutableStateFlow<String?>(null)
    val statusToast: StateFlow<String?> = _statusToast.asStateFlow()

    private val _lastTvCommand = MutableStateFlow<TvRemoteCommand?>(null)
    val lastTvCommand: StateFlow<TvRemoteCommand?> = _lastTvCommand.asStateFlow()

    init {
        discovery.startPassiveDiscovery()
        observeWsEvents()
        observeEmbeddedHost()
        val saved = api.getLastSavedUrl()
        if (saved.isNotBlank()) {
            connectToHost(saved)
        } else {
            scope.launch {
                val found = discovery.runFullScan()
                if (found.isNotEmpty() && !_connected.value) {
                    connectToHost(found.first().baseUrl)
                }
            }
        }
    }

    private fun observeEmbeddedHost() {
        scope.launch {
            embeddedHost.remoteCommands.collect { cmd ->
                _lastTvCommand.value = cmd
                val feedback = MediaAndApkHelper.executeTvRemoteAction(context, cmd)
                showToast(feedback)
            }
        }
        scope.launch {
            embeddedHost.fileReceived.collect { f ->
                historyStore.record("DOWNLOAD", "Micro-Host", f.name, f.length(), f.length(), verified = true)
                showToast("Received via Micro-Host: ${f.name}")
            }
        }
    }

    private fun observeWsEvents() {
        scope.launch {
            ws.presenceChanged.collect { refreshOnlineDevices() }
        }
        scope.launch {
            ws.friendsChanged.collect { refreshFriends() }
        }
        scope.launch {
            ws.incomingChat.collect { msg ->
                if (msg.channel == _activeChatChannel.value) {
                    val cur = _chatMessages.value
                    if (cur.none { it.id == msg.id }) {
                        _chatMessages.value = cur + msg
                    }
                }
            }
        }
        scope.launch {
            ws.clipImageAdded.collect { img ->
                _clipboardImages.value = listOf(img) + _clipboardImages.value.filterNot { it.id == img.id }
            }
        }
    }

    fun selectTab(tab: AppTab) {
        _selectedTab.value = tab
        if (_connected.value) {
            when (tab) {
                AppTab.RADAR -> {
                    refreshOnlineDevices()
                    refreshFriends()
                }
                AppTab.RECEIVE -> refreshReceiveHub()
                AppTab.SOCIAL -> {
                    refreshChat()
                    refreshClipboard()
                }
                AppTab.APEX -> refreshApexLab()
                else -> {}
            }
        }
    }

    fun setTvMode(enabled: Boolean) {
        _tvMode.value = enabled
        vault.putBool("tv_mode", enabled)
    }

    fun showToast(msg: String) {
        _statusToast.value = msg
    }

    fun clearToast() {
        _statusToast.value = null
    }

    fun connectToHost(rawUrl: String) {
        scope.launch {
            try {
                api.setBaseUrl(rawUrl)
                _connectedUrl.value = api.baseUrl
                api.healthCheck()
                api.ensureGuestCookie()
                val pin = try {
                    api.verifyAndPinHostIdentity()
                } catch (_: Throwable) {
                    null
                }
                _hostPin.value = pin
                if (pin?.mismatchWarning == true) {
                    ws.pushAlert(
                        FloatingAlert(
                            id = "mitm_${pin.hostKey}",
                            kind = "error",
                            title = "MITM SECURITY WARNING!",
                            body = "Ed25519 host key changed for ${pin.hostKey}! Verify host before transferring.",
                        )
                    )
                }
                _connected.value = true
                ws.connect()
                refreshAll()
                showToast("Connected to ${api.baseUrl}")
            } catch (e: Throwable) {
                _connected.value = false
                showToast("Connect failed: ${e.message}")
            }
        }
    }

    fun disconnectHost() {
        ws.disconnect()
        _connected.value = false
        showToast("Disconnected")
    }

    fun refreshAll() {
        scope.launch {
            refreshAuth()
            refreshOnlineDevices()
            refreshFriends()
            refreshApexLab()
            refreshReceiveHub()
            refreshClipboard()
            refreshChat()
        }
    }

    fun refreshAuth() {
        scope.launch {
            try {
                _auth.value = api.getAuthStatus()
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshOnlineDevices() {
        scope.launch {
            try {
                _onlineDevices.value = api.listOnlineDevices(ws.clientId.value)
                _serverPeers.value = api.listServerLanPeers()
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshFriends() {
        scope.launch {
            try {
                val (f, inc, out) = api.listFriends()
                _friends.value = f
                _incomingFriends.value = inc
                _outgoingFriends.value = out
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshReceiveHub() {
        scope.launch {
            try {
                _shares.value = api.listShares()
            } catch (_: Throwable) {
            }
            try {
                _directInbox.value = api.listDirectInbox()
            } catch (_: Throwable) {
            }
            try {
                _rooms.value = api.listRooms()
            } catch (_: Throwable) {
            }
            try {
                _gallery.value = api.getGallery()
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshChat() {
        val ch = _activeChatChannel.value
        scope.launch {
            try {
                _chatMessages.value = api.getChat(ch)
            } catch (_: Throwable) {
            }
        }
    }

    fun openDmWith(targetUserId: String, targetName: String) {
        val myId = ws.userId.value ?: _auth.value.user.id
        if (myId.isBlank()) {
            showToast("Wait for session sync before opening DM")
            return
        }
        val sorted = listOf(myId, targetUserId).sorted()
        _activeChatChannel.value = "dm_${sorted[0]}__${sorted[1]}"
        _activeChatTitle.value = "DM: $targetName"
        _selectedTab.value = AppTab.SOCIAL
        refreshChat()
    }

    fun openGlobalChat() {
        _activeChatChannel.value = "global"
        _activeChatTitle.value = "#global LAN Chat"
        refreshChat()
    }

    fun openLivePipeTo(clientId: String) {
        _selectedPipeTargetId.value = clientId
        _selectedTab.value = AppTab.SEND
    }

    fun refreshClipboard() {
        scope.launch {
            try {
                _clipboardItems.value = api.listClipboard()
            } catch (_: Throwable) {
            }
            try {
                _clipboardImages.value = api.listClipboardImages()
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshApexLab() {
        scope.launch {
            try {
                _telemetry.value = api.v3Telemetry()
            } catch (_: Throwable) {
            }
            try {
                val (drops, res) = api.turboV3Sessions()
                _directDrops.value = drops
                _resumableSessions.value = res
            } catch (_: Throwable) {
            }
            try {
                _swarms.value = api.swarmList()
            } catch (_: Throwable) {
            }
            try {
                _syncFolders.value = api.syncListFolders()
            } catch (_: Throwable) {
            }
            try {
                _hotspotInfo.value = api.hotspotStatus()
            } catch (_: Throwable) {
            }
        }
    }

    // Queue management (File picker, Folder picker, Android Share Sheet)
    fun addUrisToQueue(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val inspected = uris.mapNotNull { u ->
                try {
                    transferEngine.inspectUri(u)
                } catch (_: Throwable) {
                    null
                }
            }
            _queuedFolderName.value = null
            _queuedFiles.value = _queuedFiles.value + inspected
            if (inspected.isNotEmpty()) {
                showToast("Added ${inspected.size} file(s) to Send queue")
            }
        }
    }

    fun setFolderTreeToQueue(treeUri: Uri) {
        scope.launch {
            val (folderName, items) = transferEngine.collectFolderTree(treeUri)
            if (items.isEmpty()) {
                showToast("Selected folder is empty")
                return@launch
            }
            _queuedFolderName.value = folderName
            _queuedFiles.value = items
            showToast("Loaded folder '$folderName' (${items.size} files)")
        }
    }

    fun removeQueuedFile(index: Int) {
        _queuedFiles.value = _queuedFiles.value.filterIndexed { i, _ -> i != index }
        if (_queuedFiles.value.isEmpty()) _queuedFolderName.value = null
    }

    fun clearQueue() {
        _queuedFiles.value = emptyList()
        _queuedFolderName.value = null
    }

    fun setLastCreatedShare(res: CreatedShareResult?) {
        _lastCreatedShare.value = res
    }

    fun copyToSystemClipboard(label: String, text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            showToast("Copied $label")
        } catch (_: Throwable) {
        }
    }

    fun openSavedFile(path: String) {
        val f = File(path)
        if (!f.exists()) {
            showToast("File not found: $path")
            return
        }
        if (!DeviceProfile.openFileInExternalApp(context, f)) {
            showToast("Saved at ${f.absolutePath}")
        }
    }

    fun sendChatMessage(text: String, e2eePassphrase: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        scope.launch {
            try {
                val payload = if (e2eePassphrase.isNotBlank()) {
                    SecureCrypto.encryptDmE2EE(clean, e2eePassphrase)
                } else clean
                api.sendChat(_activeChatChannel.value, payload, _auth.value.user.displayName)
                refreshChat()
            } catch (e: Throwable) {
                showToast("Chat send failed: ${e.message}")
            }
        }
    }
}
