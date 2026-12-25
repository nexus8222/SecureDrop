package com.securedrop.lan.model

data class DiscoveredHost(
    val deviceId: String,
    val name: String,
    val ip: String,
    val webPort: Int = 8000,
    val tcpPort: Int = 9001,
    val tls: Boolean = false,
    val version: String = "3.0.0",
    val fingerprint: String = "",
    val discoveryMethod: String = "udp",
    val lastSeenMs: Long = System.currentTimeMillis(),
) {
    val baseUrl: String
        get() = "${if (tls) "https" else "http"}://$ip:$webPort"
}

data class HostIdentityPin(
    val hostKey: String,
    val publicKeyB64: String,
    val fingerprint: String,
    val verifiedAt: Long,
    val mismatchWarning: Boolean = false,
)

data class UserProfile(
    val id: String = "",
    val username: String = "guest",
    val displayName: String = "Guest",
    val role: String = "guest",
)

data class AuthStatus(
    val configured: Boolean = false,
    val role: String = "guest",
    val isAdmin: Boolean = false,
    val authenticated: Boolean = false,
    val canSetup: Boolean = false,
    val user: UserProfile = UserProfile(),
)

data class OnlineDevice(
    val clientId: String,
    val userId: String,
    val username: String,
    val displayName: String,
    val role: String,
    val deviceType: String,
    val browser: String,
    val ip: String,
    val isSelf: Boolean,
)

data class FriendContact(
    val id: String,
    val userId: String,
    val username: String,
    val displayName: String,
    val role: String,
    val status: String,
    val online: Boolean,
    val clientId: String? = null,
    val deviceType: String? = null,
)

data class ShareFileItem(
    val id: String,
    val name: String,
    val relativePath: String,
    val size: Long,
    val mime: String,
    val chunkSize: Int,
    val chunkCount: Int,
)

data class ShareItem(
    val token: String,
    val pin: String,
    val title: String,
    val mode: String,
    val encryptionMode: String,
    val createdAt: Long,
    val expiresAt: Long?,
    val status: String,
    val locked: Boolean,
    val requiresPassword: Boolean,
    val requiresApproval: Boolean,
    val downloads: Int,
    val maxDownloads: Int,
    val fileCount: Int,
    val totalSize: Long,
    val canDelete: Boolean,
    val files: List<ShareFileItem> = emptyList(),
)

data class DirectShareInboxItem(
    val directShareId: String,
    val token: String,
    val pin: String,
    val title: String,
    val senderName: String,
    val groupName: String?,
    val sharedAt: Long,
)

data class CollabRoom(
    val id: String,
    val name: String,
    val hasPin: Boolean,
    val itemCount: Int,
    val items: List<RoomItem> = emptyList(),
)

data class RoomItem(
    val id: String,
    val shareToken: String,
    val senderName: String,
    val title: String,
    val sharePin: String,
)

data class GalleryMediaItem(
    val shareToken: String,
    val shareTitle: String,
    val fileId: String,
    val name: String,
    val size: Long,
    val mime: String,
    val encryptionMode: String,
)

data class ChatMessage(
    val id: String,
    val channel: String,
    val senderId: String,
    val senderName: String,
    val text: String,
    val createdAt: Long,
)

data class ClipboardItem(
    val id: String,
    val text: String,
    val senderName: String,
    val shareMode: String,
    val pin: String?,
    val createdAt: Long,
    val canDelete: Boolean,
)

data class ClipboardImageItem(
    val id: String,
    val filename: String,
    val mime: String,
    val size: Long,
    val senderName: String,
    val url: String,
    val createdAt: Long,
)

data class DirectDropFile(
    val filename: String,
    val size: Long,
    val modifiedAt: Long,
    val isArchive: Boolean,
    val mime: String,
)

data class ResumableSession(
    val transferId: String,
    val filename: String,
    val size: Long,
    val completedCount: Int,
    val chunkCount: Int,
)

data class ArchiveEntry(
    val name: String,
    val size: Long,
    val compressedSize: Long,
    val isDir: Boolean,
)

data class SwarmItem(
    val swarmId: String,
    val filename: String,
    val size: Long,
    val chunkSize: Int,
    val chunkCount: Int,
    val peerCount: Int,
)

data class SyncFolder(
    val id: String,
    val name: String,
    val description: String,
    val fileCount: Int,
    val totalSize: Long,
)

data class FilePreviewData(
    val kind: String,
    val filename: String,
    val size: Long,
    val mime: String?,
    val truncated: Boolean,
    val content: String?,
)

data class V3Telemetry(
    val version: String = "3.0.0",
    val hashBackend: String = "blake3",
    val kdfBackend: String = "argon2id",
    val defaultCompression: String = "zstd",
    val nodeFingerprint: String = "",
    val resumableSessions: Int = 0,
    val directDropsCount: Int = 0,
    val ramDropsActive: Int = 0,
    val ramBytesUsed: Long = 0,
    val activeSwarms: Int = 0,
    val activeWormholes: Int = 0,
    val wifiIface: String? = null,
    val linkMbps: Int? = null,
    val powerSave: Boolean? = null,
    val networkHint: String? = null,
)

data class PipeOffer(
    val pipeId: String,
    val pullToken: String,
    val fromName: String,
    val filename: String,
    val size: Long,
    val mime: String,
)

data class FloatingAlert(
    val id: String,
    val kind: String, // chat, friend_request, pipe, ring, camera, info, error
    val title: String,
    val body: String,
    val requestId: String? = null,
    val channel: String? = null,
    val senderId: String? = null,
    val senderName: String? = null,
    val fromClientId: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class CreatedShareResult(
    val token: String,
    val pin: String,
    val shareUrl: String,
    val rawKeyB64: String?,
    val encryptionMode: String,
)

data class TransferProgress(
    val active: Boolean = false,
    val paused: Boolean = false,
    val label: String = "",
    val currentFile: String = "",
    val percent: Int = 0,
    val bytesDone: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val etaSeconds: Double = 0.0,
    val chunksDone: Int = 0,
    val totalChunks: Int = 0,
    val banner: String? = null,
    val speedHistoryMbps: List<Float> = emptyList(),
    val lastSavedPath: String? = null,
    val error: String? = null,
)
