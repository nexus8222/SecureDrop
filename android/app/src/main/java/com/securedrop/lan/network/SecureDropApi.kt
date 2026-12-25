package com.securedrop.lan.network

import com.securedrop.lan.model.*
import com.securedrop.lan.security.LanTlsHelper
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.security.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : IOException(message)

class SecureDropApi(
    private val vault: VaultStore,
    val cookieJar: PersistentCookieJar,
    private val deviceUserAgent: String,
) {
    @Volatile
    var baseUrl: String = ""
        private set

    @Volatile
    var httpClient: OkHttpClient = buildClient(vault.getPinnedCaPem())
        private set

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val binMedia = "application/octet-stream".toMediaType()

    fun setBaseUrl(rawUrl: String) {
        val clean = rawUrl.trim().trimEnd('/')
        baseUrl = if (clean.startsWith("http://") || clean.startsWith("https://")) clean else "http://$clean"
        vault.putPlain("last_server_url", baseUrl)
    }

    fun getLastSavedUrl(): String = vault.getPlain("last_server_url", "") ?: ""

    fun rebuildHttpClientWithPinnedCa() {
        httpClient = buildClient(vault.getPinnedCaPem())
    }

    private fun buildClient(pinnedCaPem: String?): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        }
        val b = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 2, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", deviceUserAgent)
                    .build()
                chain.proceed(req)
            }
        return LanTlsHelper.configureTls(b, pinnedCaPem).build()
    }

    fun resolveUrl(path: String, overrideBase: String = ""): String {
        val b = (overrideBase.ifBlank { baseUrl }).trimEnd('/')
        require(b.isNotBlank()) { "Not connected to any SecureDrop LAN host" }
        return if (path.startsWith("http://") || path.startsWith("https://")) path else "$b$path"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private suspend fun requestJson(
        method: String,
        path: String,
        body: JSONObject? = null,
        headers: Map<String, String> = emptyMap(),
        overrideBase: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = resolveUrl(path, overrideBase)
        val reqBody: RequestBody? = when {
            body != null -> body.toString().toRequestBody(jsonMedia)
            method == "POST" || method == "PUT" -> "".toRequestBody(jsonMedia)
            else -> null
        }
        val rb = Request.Builder().url(url).method(method, reqBody)
        headers.forEach { (k, v) -> rb.header(k, v) }
        httpClient.newCall(rb.build()).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) {
                val detail = try {
                    JSONObject(raw).optString("detail").ifBlank { raw.take(180) }
                } catch (_: Throwable) {
                    raw.take(180).ifBlank { "HTTP ${resp.code}" }
                }
                throw ApiException(resp.code, detail)
            }
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        }
    }

    // -------------------------------------------------------------------------
    // Health, Ed25519 TOFU Identity Pinning & TLS CA
    // -------------------------------------------------------------------------

    suspend fun healthCheck(overrideBase: String = ""): JSONObject =
        requestJson("GET", "/api/health", overrideBase = overrideBase)

    suspend fun verifyAndPinHostIdentity(overrideBase: String = ""): HostIdentityPin {
        val targetBase = overrideBase.ifBlank { baseUrl }
        val hostKey = targetBase.toHttpUrlOrNull()?.let { "${it.host}:${it.port}" } ?: targetBase
        val nonce = SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(16))
        val obj = requestJson("GET", "/api/v3/identity?nonce=${enc(nonce)}", overrideBase = targetBase)
        val pubB64 = obj.optString("public_key_b64")
        val fp = obj.optString("fingerprint")
        val existing = vault.getPinnedHostFingerprint(hostKey)
        return if (existing == null) {
            if (fp.isNotBlank() && pubB64.isNotBlank()) {
                vault.savePinnedHostFingerprint(hostKey, fp, pubB64)
            }
            HostIdentityPin(hostKey, pubB64, fp, System.currentTimeMillis(), mismatchWarning = false)
        } else {
            val mismatch = existing.second != pubB64 && pubB64.isNotBlank()
            HostIdentityPin(hostKey, pubB64, fp, existing.third, mismatchWarning = mismatch)
        }
    }

    suspend fun fetchAndPinLanCa(overrideBase: String = ""): String = withContext(Dispatchers.IO) {
        val url = resolveUrl("/api/tls/ca.crt", overrideBase)
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiException(resp.code, "Host does not have LAN TLS CA enabled")
            val pem = resp.body.string()
            if (!pem.contains("BEGIN CERTIFICATE")) throw ApiException(400, "Invalid CA PEM certificate")
            vault.savePinnedCaPem(pem)
            rebuildHttpClientWithPinnedCa()
            LanTlsHelper.caFingerprintSha256(pem) ?: "Pinned"
        }
    }

    // -------------------------------------------------------------------------
    // Auth
    // -------------------------------------------------------------------------

    suspend fun ensureGuestCookie() {
        try {
            requestJson("GET", "/api/auth/guest-id")
        } catch (_: Throwable) {
        }
    }

    suspend fun getAuthStatus(): AuthStatus {
        val o = requestJson("GET", "/api/auth/status")
        val u = o.optJSONObject("user") ?: JSONObject()
        return AuthStatus(
            configured = o.optBoolean("configured", false),
            role = o.optString("role", "guest"),
            isAdmin = o.optBoolean("is_admin", false),
            authenticated = o.optBoolean("authenticated", false),
            canSetup = o.optBoolean("can_setup", false),
            user = UserProfile(
                id = u.optString("id"),
                username = u.optString("username", "guest"),
                displayName = u.optString("display_name", "Guest"),
                role = u.optString("role", o.optString("role", "guest")),
            ),
        )
    }

    suspend fun login(username: String, password: String): JSONObject =
        requestJson("POST", "/api/auth/login", JSONObject().apply {
            if (username.isNotBlank()) put("username", username.trim())
            put("password", password)
        })

    suspend fun register(username: String, password: String, displayName: String): JSONObject =
        requestJson("POST", "/api/auth/register", JSONObject().apply {
            put("username", username.trim())
            put("password", password)
            if (displayName.isNotBlank()) put("display_name", displayName.trim())
        })

    suspend fun adminSetup(password: String): JSONObject =
        requestJson("POST", "/api/auth/setup", JSONObject().put("password", password))

    suspend fun logout(): JSONObject = requestJson("POST", "/api/auth/logout")

    // -------------------------------------------------------------------------
    // Presence, LAN Peers & Permanent Friends
    // -------------------------------------------------------------------------

    suspend fun listOnlineDevices(clientId: String? = null): List<OnlineDevice> {
        val q = if (!clientId.isNullOrBlank()) "?client_id=${enc(clientId)}" else ""
        val arr = requestJson("GET", "/api/discovery/online$q").optJSONArray("devices") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val d = arr.optJSONObject(i) ?: return@mapNotNull null
            OnlineDevice(
                clientId = d.optString("client_id"),
                userId = d.optString("user_id"),
                username = d.optString("username"),
                displayName = d.optString("display_name", d.optString("username", "Peer")),
                role = d.optString("role", "guest"),
                deviceType = d.optString("device_type", "Device"),
                browser = d.optString("browser", "App"),
                ip = d.optString("ip"),
                isSelf = d.optBoolean("is_self", false),
            )
        }
    }

    suspend fun listServerLanPeers(): List<DiscoveredHost> {
        val arr = requestJson("GET", "/api/discovery/peers").optJSONArray("peers") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            val ips = p.optJSONArray("ips")
            val ip = ips?.optString(0).orEmpty()
            if (ip.isBlank()) return@mapNotNull null
            DiscoveredHost(
                deviceId = p.optString("device_id", ip),
                name = p.optString("name", ip),
                ip = ip,
                webPort = p.optInt("web_port", 8000),
                tcpPort = p.optInt("tcp_port", 9001),
                tls = p.optBoolean("tls", false),
                version = p.optString("version", "3.0.0"),
                fingerprint = p.optString("fingerprint", ""),
                discoveryMethod = p.optString("discovery_method", "lan"),
            )
        }
    }

    suspend fun triggerServerScan(): JSONObject = requestJson("POST", "/api/discovery/scan")

    suspend fun listFriends(): Triple<List<FriendContact>, List<FriendContact>, List<FriendContact>> {
        val o = requestJson("GET", "/api/friends")
        fun parse(arr: JSONArray?): List<FriendContact> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val f = arr.optJSONObject(i) ?: return@mapNotNull null
                FriendContact(
                    id = f.optString("id"),
                    userId = f.optString("user_id"),
                    username = f.optString("username"),
                    displayName = f.optString("display_name", f.optString("username")),
                    role = f.optString("role", "guest"),
                    status = f.optString("status", "accepted"),
                    online = f.optBoolean("online", false),
                    clientId = f.optString("client_id").takeIf { it.isNotBlank() },
                    deviceType = f.optString("device_type").takeIf { it.isNotBlank() },
                )
            }
        }
        return Triple(parse(o.optJSONArray("friends")), parse(o.optJSONArray("incoming")), parse(o.optJSONArray("outgoing")))
    }

    suspend fun sendFriendRequest(targetUserId: String?, targetUsername: String?, targetDisplayName: String?): JSONObject =
        requestJson("POST", "/api/friends/request", JSONObject().apply {
            if (!targetUserId.isNullOrBlank()) put("target_user_id", targetUserId)
            if (!targetUsername.isNullOrBlank()) put("target_username", targetUsername)
            if (!targetDisplayName.isNullOrBlank()) put("target_display_name", targetDisplayName)
        })

    suspend fun respondFriendRequest(requestId: String, decision: String): JSONObject =
        requestJson("POST", "/api/friends/${enc(requestId)}/respond", JSONObject().put("decision", decision))

    suspend fun removeFriend(friendUserId: String): JSONObject =
        requestJson("DELETE", "/api/friends/${enc(friendUserId)}")

    // -------------------------------------------------------------------------
    // Chat & Shared Clipboard + Clipboard Image Sync
    // -------------------------------------------------------------------------

    suspend fun getChat(channel: String): List<ChatMessage> {
        val arr = requestJson("GET", "/api/chat/${enc(channel)}").optJSONArray("messages") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val m = arr.optJSONObject(i) ?: return@mapNotNull null
            ChatMessage(
                id = m.optString("id"),
                channel = m.optString("channel", channel),
                senderId = m.optString("sender_id"),
                senderName = m.optString("sender_name", "User"),
                text = m.optString("text"),
                createdAt = m.optLong("created_at"),
            )
        }
    }

    suspend fun sendChat(channel: String, text: String, senderName: String? = null): JSONObject =
        requestJson("POST", "/api/chat/${enc(channel)}", JSONObject().apply {
            put("text", text)
            if (!senderName.isNullOrBlank()) put("sender_name", senderName)
        })

    suspend fun listClipboard(): List<ClipboardItem> {
        val arr = requestJson("GET", "/api/clipboard").optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            ClipboardItem(
                id = c.optString("id"),
                text = c.optString("text"),
                senderName = c.optString("sender_name", "LAN Peer"),
                shareMode = c.optString("share_mode", "public"),
                pin = c.optString("pin").takeIf { it.isNotBlank() },
                createdAt = c.optLong("created_at"),
                canDelete = c.optBoolean("can_delete", false),
            )
        }
    }

    suspend fun createClipboard(text: String, shareMode: String = "public"): JSONObject =
        requestJson("POST", "/api/clipboard", JSONObject().apply {
            put("text", text)
            put("share_mode", shareMode)
            put("expires_seconds", 3600)
        })

    suspend fun pushClipboard(text: String): JSONObject =
        requestJson("POST", "/api/clipboard/push", JSONObject().put("text", text))

    suspend fun deleteClipboard(cid: String): JSONObject =
        requestJson("DELETE", "/api/clipboard/${enc(cid)}")

    suspend fun listClipboardImages(): List<ClipboardImageItem> {
        val arr = requestJson("GET", "/api/v3/clipboard/images").optJSONArray("images") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            ClipboardImageItem(
                id = c.optString("id"),
                filename = c.optString("filename"),
                mime = c.optString("mime", "image/png"),
                size = c.optLong("size"),
                senderName = c.optString("sender_name", "Peer"),
                url = resolveUrl(c.optString("url")),
                createdAt = c.optLong("created_at"),
            )
        }
    }

    suspend fun pushClipboardImage(filename: String, mime: String, dataB64: String): JSONObject =
        requestJson("POST", "/api/v3/clipboard/image", JSONObject().apply {
            put("filename", filename)
            put("mime", mime)
            put("data_b64", dataB64)
        })

    // -------------------------------------------------------------------------
    // Shares, Direct Inbox, Collaborative Rooms & Media Gallery
    // -------------------------------------------------------------------------

    suspend fun createShare(
        title: String,
        expiresSeconds: Int?,
        password: String?,
        maxDownloads: Int,
        deleteAfter: Boolean,
        encryptionMode: String,
        fileCount: Int,
        totalBytes: Long,
    ): JSONObject = requestJson("POST", "/api/shares", JSONObject().apply {
        put("title", title)
        put("mode", "files")
        if (expiresSeconds != null && expiresSeconds > 0) put("expires_seconds", expiresSeconds)
        if (!password.isNullOrBlank()) put("password", password)
        put("max_downloads", maxDownloads)
        put("delete_after_download", deleteAfter)
        put("require_approval", false)
        put("meta", JSONObject().apply {
            put("encryption_mode", encryptionMode)
            put("file_count", fileCount)
            put("total_bytes", totalBytes)
        })
    })

    suspend fun registerFile(
        token: String,
        uploadToken: String,
        name: String,
        relativePath: String,
        size: Long,
        mime: String,
        chunkSize: Int,
        chunkCount: Int,
    ): String {
        val o = requestJson(
            "POST",
            "/api/shares/${enc(token)}/files",
            JSONObject().apply {
                put("name", name)
                put("relative_path", relativePath)
                put("size", size)
                put("mime", mime)
                put("chunk_size", chunkSize)
                put("chunk_count", chunkCount)
            },
            headers = mapOf("x-upload-token" to uploadToken),
        )
        return o.getString("file_id")
    }

    suspend fun saveManifest(token: String, uploadToken: String, manifest: JSONObject): JSONObject =
        requestJson(
            "POST",
            "/api/shares/${enc(token)}/manifest",
            JSONObject().put("manifest", manifest),
            headers = mapOf("x-upload-token" to uploadToken),
        )

    private fun parseShare(o: JSONObject): ShareItem {
        val filesArr = o.optJSONArray("files")
        val files = if (filesArr != null) {
            (0 until filesArr.length()).mapNotNull { i ->
                val f = filesArr.optJSONObject(i) ?: return@mapNotNull null
                ShareFileItem(
                    id = f.optString("id"),
                    name = f.optString("name"),
                    relativePath = f.optString("relative_path", f.optString("name")),
                    size = f.optLong("size"),
                    mime = f.optString("mime", "application/octet-stream"),
                    chunkSize = f.optInt("chunk_size", 4 * 1024 * 1024),
                    chunkCount = f.optInt("chunk_count", 1),
                )
            }
        } else emptyList()

        return ShareItem(
            token = o.optString("token"),
            pin = o.optString("pin"),
            title = o.optString("title", "Share"),
            mode = o.optString("mode", "files"),
            encryptionMode = o.optString("encryption_mode", "server-aes-gcm-compat"),
            createdAt = o.optLong("created_at"),
            expiresAt = if (o.isNull("expires_at")) null else o.optLong("expires_at"),
            status = o.optString("status", "active"),
            locked = o.optBoolean("locked", false),
            requiresPassword = o.optBoolean("requires_password", false),
            requiresApproval = o.optBoolean("requires_approval", false),
            downloads = o.optInt("downloads", 0),
            maxDownloads = o.optInt("max_downloads", 0),
            fileCount = o.optInt("file_count", files.size),
            totalSize = o.optLong("total_size", files.sumOf { it.size }),
            canDelete = o.optBoolean("can_delete", false),
            files = files,
        )
    }

    suspend fun listShares(): List<ShareItem> {
        val arr = requestJson("GET", "/api/shares").optJSONArray("shares") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::parseShare) }
    }

    suspend fun getShareByPin(pin: String): ShareItem =
        parseShare(requestJson("GET", "/api/shares/by-pin/${enc(pin.trim())}"))

    suspend fun getShareMeta(token: String, ticket: String? = null): ShareItem {
        val q = if (!ticket.isNullOrBlank()) "?ticket=${enc(ticket)}" else ""
        return parseShare(requestJson("GET", "/api/shares/${enc(token)}$q"))
    }

    suspend fun unlockShare(token: String, password: String?, deviceName: String): JSONObject =
        requestJson("POST", "/api/shares/${enc(token)}/unlock", JSONObject().apply {
            if (!password.isNullOrBlank()) put("password", password)
            put("device_name", deviceName)
        })

    suspend fun deleteShare(token: String): JSONObject =
        requestJson("DELETE", "/api/shares/${enc(token)}")

    suspend fun downloadComplete(token: String, ticket: String? = null) {
        val q = if (!ticket.isNullOrBlank()) "?ticket=${enc(ticket)}" else ""
        try {
            requestJson("POST", "/api/shares/${enc(token)}/download-complete$q")
        } catch (_: Throwable) {
        }
    }

    suspend fun listDirectInbox(): List<DirectShareInboxItem> {
        val arr = requestJson("GET", "/api/shares/direct/inbox").optJSONArray("shares") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DirectShareInboxItem(
                directShareId = o.optString("direct_share_id"),
                token = o.optString("token"),
                pin = o.optString("pin"),
                title = o.optString("title", "Direct Share"),
                senderName = o.optString("sender_name", "User"),
                groupName = o.optString("group_name").takeIf { it.isNotBlank() },
                sharedAt = o.optLong("shared_at"),
            )
        }
    }

    suspend fun getGallery(): List<GalleryMediaItem> {
        val arr = requestJson("GET", "/api/gallery").optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            GalleryMediaItem(
                shareToken = o.optString("share_token"),
                shareTitle = o.optString("share_title"),
                fileId = o.optString("file_id"),
                name = o.optString("name"),
                size = o.optLong("size"),
                mime = o.optString("mime", "application/octet-stream"),
                encryptionMode = o.optString("encryption_mode", "server-aes-gcm-compat"),
            )
        }
    }

    suspend fun listRooms(): List<CollabRoom> {
        val arr = requestJson("GET", "/api/rooms").optJSONArray("rooms") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            CollabRoom(
                id = o.optString("id"),
                name = o.optString("name"),
                hasPin = o.optBoolean("has_pin", false),
                itemCount = o.optInt("item_count", 0),
            )
        }
    }

    suspend fun createRoom(name: String, pin: String? = null): JSONObject =
        requestJson("POST", "/api/rooms", JSONObject().apply {
            put("name", name.trim())
            if (!pin.isNullOrBlank()) put("pin", pin.trim())
            put("expires_seconds", 86400)
        })

    suspend fun getRoom(roomId: String, pin: String? = null): CollabRoom {
        val q = if (!pin.isNullOrBlank()) "?pin=${enc(pin)}" else ""
        val o = requestJson("GET", "/api/rooms/${enc(roomId)}$q")
        val itemsArr = o.optJSONArray("items")
        val items = if (itemsArr != null) {
            (0 until itemsArr.length()).mapNotNull { i ->
                val it = itemsArr.optJSONObject(i) ?: return@mapNotNull null
                RoomItem(
                    id = it.optString("id"),
                    shareToken = it.optString("share_token"),
                    senderName = it.optString("sender_name"),
                    title = it.optString("title", "Shared Item"),
                    sharePin = it.optString("share_pin"),
                )
            }
        } else emptyList()
        return CollabRoom(
            id = o.optString("id", roomId),
            name = o.optString("name"),
            hasPin = o.optBoolean("has_pin", false),
            itemCount = items.size,
            items = items,
        )
    }

    // -------------------------------------------------------------------------
    // Live TCP Pipe Relay (0 Server Disk, 0 Receiver RAM!)
    // -------------------------------------------------------------------------

    suspend fun pipeCreate(
        targetClientId: String,
        filename: String,
        size: Long,
        mime: String,
        chunkSize: Int,
    ): JSONObject = requestJson("POST", "/api/pipe/create", JSONObject().apply {
        put("target_client_id", targetClientId)
        put("filename", filename)
        put("size", size)
        put("mime", mime)
        put("chunk_size", chunkSize)
    })

    suspend fun pipeReject(pipeId: String): JSONObject =
        requestJson("POST", "/api/pipe/${enc(pipeId)}/reject")

    suspend fun pipeCancel(pipeId: String, pushToken: String) {
        try {
            requestJson("DELETE", "/api/pipe/${enc(pipeId)}", headers = mapOf("x-upload-token" to pushToken))
        } catch (_: Throwable) {
        }
    }

    // -------------------------------------------------------------------------
    // v3.0 / v3.1 Apex Lab APIs
    // -------------------------------------------------------------------------

    suspend fun v3Telemetry(): V3Telemetry {
        val o = requestJson("GET", "/api/v3/telemetry")
        val c = o.optJSONObject("crypto") ?: JSONObject()
        val n = o.optJSONObject("network") ?: JSONObject()
        return V3Telemetry(
            version = o.optString("version", "3.0.0"),
            hashBackend = c.optString("hash_backend", "blake3"),
            kdfBackend = c.optString("kdf_backend", "argon2id"),
            defaultCompression = c.optString("default_compression", "zstd"),
            nodeFingerprint = o.optString("node_fingerprint"),
            resumableSessions = o.optInt("resumable_sessions"),
            directDropsCount = o.optInt("direct_drops_count"),
            ramDropsActive = o.optInt("ram_drops_active"),
            ramBytesUsed = o.optLong("ram_bytes_used"),
            activeSwarms = o.optInt("active_swarms"),
            activeWormholes = o.optInt("active_wormholes"),
            wifiIface = n.optString("wifi_iface").takeIf { it.isNotBlank() && it != "null" },
            linkMbps = if (n.isNull("link_mbps")) null else n.optInt("link_mbps"),
            powerSave = if (n.isNull("power_save")) null else n.optBoolean("power_save"),
            networkHint = n.optString("hint").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    suspend fun turboV3Resume(
        filename: String,
        size: Long,
        chunkSize: Int,
        fingerprint: String,
        mime: String,
        overrideBase: String = "",
    ): JSONObject = requestJson(
        "POST",
        "/api/v3/turbo/resume",
        JSONObject().apply {
            put("filename", filename)
            put("size", size)
            put("chunk_size", chunkSize)
            put("fingerprint", fingerprint)
            put("mime", mime)
        },
        overrideBase = overrideBase,
    )

    suspend fun turboV3Complete(transferId: String, uploadToken: String, overrideBase: String = ""): JSONObject =
        requestJson(
            "POST",
            "/api/v3/turbo/${enc(transferId)}/complete",
            headers = mapOf("x-upload-token" to uploadToken),
            overrideBase = overrideBase,
        )

    suspend fun turboV3Sessions(): Pair<List<DirectDropFile>, List<ResumableSession>> {
        val o = requestJson("GET", "/api/v3/turbo/sessions")
        val fArr = o.optJSONArray("files")
        val files = if (fArr != null) {
            (0 until fArr.length()).mapNotNull { i ->
                val f = fArr.optJSONObject(i) ?: return@mapNotNull null
                DirectDropFile(
                    filename = f.optString("filename"),
                    size = f.optLong("size"),
                    modifiedAt = f.optLong("modified_at"),
                    isArchive = f.optBoolean("is_archive", false),
                    mime = f.optString("mime", "application/octet-stream"),
                )
            }
        } else emptyList()
        val rArr = o.optJSONArray("resumable")
        val resumable = if (rArr != null) {
            (0 until rArr.length()).mapNotNull { i ->
                val r = rArr.optJSONObject(i) ?: return@mapNotNull null
                ResumableSession(
                    transferId = r.optString("transfer_id"),
                    filename = r.optString("filename"),
                    size = r.optLong("size"),
                    completedCount = r.optInt("completed_count"),
                    chunkCount = r.optInt("chunk_count"),
                )
            }
        } else emptyList()
        return files to resumable
    }

    suspend fun turboV3DeleteFile(filename: String): JSONObject =
        requestJson("DELETE", "/api/v3/turbo/file/${enc(filename)}")

    suspend fun turboV3Merkle(filename: String): JSONObject =
        requestJson("POST", "/api/v3/turbo/file/${enc(filename)}/merkle")

    suspend fun turboPreview(filename: String): FilePreviewData {
        val o = requestJson("GET", "/api/v3/turbo/preview/${enc(filename)}")
        return FilePreviewData(
            kind = o.optString("kind", "binary"),
            filename = o.optString("filename", filename),
            size = o.optLong("size"),
            mime = o.optString("mime").takeIf { it.isNotBlank() },
            truncated = o.optBoolean("truncated", false),
            content = o.optString("content").takeIf { !o.isNull("content") },
        )
    }

    suspend fun casCheck(casId: String, filename: String, size: Long): JSONObject =
        requestJson("POST", "/api/v3/cas/check", JSONObject().apply {
            put("cas_id", casId)
            put("filename", filename)
            put("size", size)
        })

    suspend fun casRegister(casId: String, filename: String, size: Long) {
        try {
            requestJson("POST", "/api/v3/cas/register", JSONObject().apply {
                put("cas_id", casId)
                put("filename", filename)
                put("size", size)
            })
        } catch (_: Throwable) {
        }
    }

    suspend fun ramDropCreate(text: String, burnAfterRead: Boolean = true): JSONObject =
        requestJson("POST", "/api/v3/ram-drop", JSONObject().apply {
            put("title", "Mobile RAM Drop")
            put("text", text)
            put("burn_after_read", burnAfterRead)
            put("ttl_seconds", 600)
        })

    suspend fun ramDropUploadBytes(filename: String, bytes: ByteArray): JSONObject = withContext(Dispatchers.IO) {
        val url = resolveUrl("/api/v3/ram-drop/upload?filename=${enc(filename)}")
        val req = Request.Builder().url(url).post(bytes.toRequestBody(binMedia)).build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) throw ApiException(resp.code, raw.take(180))
            JSONObject(raw)
        }
    }

    suspend fun ramDropReadText(token: String): JSONObject =
        requestJson("GET", "/api/v3/ram-drop/${enc(token.trim())}")

    suspend fun swarmCreate(filename: String, chunkSize: Int = 2 * 1024 * 1024): JSONObject =
        requestJson("POST", "/api/v3/swarm/create", JSONObject().apply {
            put("source_kind", "direct_drop")
            put("filename", filename)
            put("chunk_size", chunkSize)
        })

    suspend fun swarmList(): List<SwarmItem> {
        val arr = requestJson("GET", "/api/v3/swarm").optJSONArray("swarms") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val s = arr.optJSONObject(i) ?: return@mapNotNull null
            SwarmItem(
                swarmId = s.optString("swarm_id"),
                filename = s.optString("filename"),
                size = s.optLong("size"),
                chunkSize = s.optInt("chunk_size"),
                chunkCount = s.optInt("chunk_count"),
                peerCount = s.optInt("peer_count"),
            )
        }
    }

    suspend fun swarmJoin(swarmId: String, peerId: String, peerName: String): JSONObject =
        requestJson("POST", "/api/v3/swarm/${enc(swarmId)}/join", JSONObject().apply {
            put("peer_id", peerId)
            put("peer_name", peerName)
        })

    suspend fun swarmHave(swarmId: String, peerId: String, indices: List<Int>) {
        try {
            requestJson("POST", "/api/v3/swarm/${enc(swarmId)}/have", JSONObject().apply {
                put("peer_id", peerId)
                put("chunk_indices", JSONArray(indices))
            })
        } catch (_: Throwable) {
        }
    }

    suspend fun archiveList(filename: String): List<ArchiveEntry> {
        val arr = requestJson("GET", "/api/v3/archive/list?filename=${enc(filename)}")
            .optJSONArray("entries") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            ArchiveEntry(
                name = e.optString("name"),
                size = e.optLong("size"),
                compressedSize = e.optLong("compressed_size"),
                isDir = e.optBoolean("is_dir", false),
            )
        }
    }

    suspend fun syncListFolders(): List<SyncFolder> {
        val arr = requestJson("GET", "/api/v3/sync/folders").optJSONArray("folders") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val f = arr.optJSONObject(i) ?: return@mapNotNull null
            SyncFolder(
                id = f.optString("id"),
                name = f.optString("name"),
                description = f.optString("description"),
                fileCount = f.optInt("file_count"),
                totalSize = f.optLong("total_size"),
            )
        }
    }

    suspend fun syncCreateFolder(name: String): JSONObject =
        requestJson("POST", "/api/v3/sync/folders", JSONObject().put("name", name.trim()))

    suspend fun wormholeCreate(senderPubkey: String, note: String = ""): JSONObject =
        requestJson("POST", "/api/v3/wormhole/create", JSONObject().apply {
            put("sender_pubkey", senderPubkey)
            put("metadata", JSONObject().put("note", note))
        })

    suspend fun wormholeClaim(code: String, receiverPubkey: String): JSONObject =
        requestJson("POST", "/api/v3/wormhole/claim", JSONObject().apply {
            put("code", code.trim().lowercase())
            put("receiver_pubkey", receiverPubkey)
        })

    suspend fun hotspotStatus(): JSONObject = requestJson("GET", "/api/v3/hotspot/status")

    suspend fun hotspotEnable(band: String = "a"): JSONObject =
        requestJson("POST", "/api/v3/hotspot/enable", JSONObject().put("band", band))

    suspend fun hotspotDisable(): JSONObject = requestJson("POST", "/api/v3/hotspot/disable")

    suspend fun adminStorageOverview(): JSONObject = requestJson("GET", "/api/storage/overview")

    suspend fun sendTvRemoteCommand(
        targetBaseUrl: String,
        action: String,
        text: String = "",
        url: String = "",
        pin: String = "",
        from: String = "Phone",
    ): JSONObject = requestJson(
        "POST",
        "/api/v3/tv/remote",
        JSONObject().apply {
            put("action", action)
            if (text.isNotBlank()) put("text", text)
            if (url.isNotBlank()) put("url", url)
            if (pin.isNotBlank()) put("pin", pin)
            put("from", from)
        },
        overrideBase = targetBaseUrl,
    )
}
