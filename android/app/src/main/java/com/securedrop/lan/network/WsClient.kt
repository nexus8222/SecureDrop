package com.securedrop.lan.network

import android.content.Context
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import com.securedrop.lan.model.ChatMessage
import com.securedrop.lan.model.ClipboardImageItem
import com.securedrop.lan.model.FloatingAlert
import com.securedrop.lan.model.PipeOffer
import com.securedrop.lan.service.AlertNotificationHelper
import com.securedrop.lan.util.DeviceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

enum class WsConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

/**
 * Shared real-time WebSocket mesh (`/ws`) with cookie injection, 25s keepalive ping,
 * exponential-backoff reconnect, live Live-Pipe offers, chat alerts, friend requests,
 * Continuity Camera prompts, and Find-My-Device ring chime.
 */
class WsClient(
    private val context: Context,
    private val api: SecureDropApi,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(WsConnectionState.DISCONNECTED)
    val state: StateFlow<WsConnectionState> = _state.asStateFlow()

    private val _clientId = MutableStateFlow<String?>(null)
    val clientId: StateFlow<String?> = _clientId.asStateFlow()

    private val _userId = MutableStateFlow<String?>(null)
    val userId: StateFlow<String?> = _userId.asStateFlow()

    private val _incomingPipeOffer = MutableStateFlow<PipeOffer?>(null)
    val incomingPipeOffer: StateFlow<PipeOffer?> = _incomingPipeOffer.asStateFlow()

    private val _alerts = MutableStateFlow<List<FloatingAlert>>(emptyList())
    val alerts: StateFlow<List<FloatingAlert>> = _alerts.asStateFlow()

    private val _rawEvents = MutableSharedFlow<JSONObject>(extraBufferCapacity = 64)
    val rawEvents: SharedFlow<JSONObject> = _rawEvents.asSharedFlow()

    private val _incomingChat = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 32)
    val incomingChat: SharedFlow<ChatMessage> = _incomingChat.asSharedFlow()

    private val _presenceChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val presenceChanged: SharedFlow<Unit> = _presenceChanged.asSharedFlow()

    private val _friendsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val friendsChanged: SharedFlow<Unit> = _friendsChanged.asSharedFlow()

    private val _clipImageAdded = MutableSharedFlow<ClipboardImageItem>(extraBufferCapacity = 8)
    val clipImageAdded: SharedFlow<ClipboardImageItem> = _clipImageAdded.asSharedFlow()

    private val _cameraRequestFrom = MutableStateFlow<Pair<String, String>?>(null) // clientId -> name
    val cameraRequestFrom: StateFlow<Pair<String, String>?> = _cameraRequestFrom.asStateFlow()

    @Volatile
    private var socket: WebSocket? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private val intentionallyClosed = AtomicBoolean(true)

    fun connect() {
        val base = api.baseUrl
        if (base.isBlank()) return
        intentionallyClosed.set(false)
        reconnectJob?.cancel()
        openSocket()
    }

    fun disconnect() {
        intentionallyClosed.set(true)
        reconnectJob?.cancel()
        pingJob?.cancel()
        try {
            socket?.close(1000, "User disconnected")
        } catch (_: Throwable) {
        }
        socket = null
        _state.value = WsConnectionState.DISCONNECTED
    }

    fun clearIncomingPipeOffer() {
        _incomingPipeOffer.value = null
    }

    fun clearCameraRequest() {
        _cameraRequestFrom.value = null
    }

    fun pushAlert(alert: FloatingAlert) {
        _alerts.value = (listOf(alert) + _alerts.value.filterNot { it.id == alert.id }).take(4)
        if (alert.kind != "friend_request" && alert.kind != "pipe") {
            scope.launch {
                delay(9000)
                dismissAlert(alert.id)
            }
        }
    }

    fun dismissAlert(id: String) {
        _alerts.value = _alerts.value.filterNot { it.id == id }
    }

    fun send(payload: JSONObject): Boolean {
        return try {
            socket?.send(payload.toString()) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun sendRing(targetClientId: String): Boolean = send(
        JSONObject().put("type", "device_ring").put("target_client_id", targetClientId)
    )

    fun sendCameraRequest(targetClientId: String): Boolean = send(
        JSONObject().put("type", "camera_request").put("target_client_id", targetClientId)
    )

    fun sendCameraPhoto(targetClientId: String, dataUrl: String): Boolean = send(
        JSONObject()
            .put("type", "camera_photo")
            .put("target_client_id", targetClientId)
            .put("payload", JSONObject().put("dataUrl", dataUrl))
    )

    private fun openSocket() {
        val base = api.baseUrl
        if (base.isBlank() || intentionallyClosed.get()) return
        val wsUrl = base.replaceFirst("^https://".toRegex(), "wss://")
            .replaceFirst("^http://".toRegex(), "ws://") + "/ws"

        _state.value = WsConnectionState.CONNECTING
        val rb = Request.Builder().url(wsUrl)
        val host = base.toHttpUrlOrNull()?.host
        if (!host.isNullOrBlank()) {
            api.cookieJar.cookieHeaderForHost(host)?.let { rb.header("Cookie", it) }
        }

        try {
            socket?.cancel()
        } catch (_: Throwable) {
        }

        socket = api.httpClient.newWebSocket(rb.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                _state.value = WsConnectionState.CONNECTED
                startPingLoop(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                pingJob?.cancel()
                _state.value = WsConnectionState.DISCONNECTED
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                pingJob?.cancel()
                _state.value = WsConnectionState.DISCONNECTED
                scheduleReconnect()
            }
        })
    }

    private fun startPingLoop(ws: WebSocket) {
        pingJob?.cancel()
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(25_000)
                try {
                    ws.send("""{"type":"ping"}""")
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (intentionallyClosed.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            val backoff = min(15_000L, 1200L * (1L shl min(reconnectAttempt, 4)))
            reconnectAttempt++
            delay(backoff)
            if (!intentionallyClosed.get()) openSocket()
        }
    }

    private fun handleMessage(raw: String) {
        try {
            val data = JSONObject(raw)
            _rawEvents.tryEmit(data)
            when (data.optString("type")) {
                "hello" -> {
                    _clientId.value = data.optString("client_id").takeIf { it.isNotBlank() }
                    _userId.value = data.optString("user_id").takeIf { it.isNotBlank() }
                    _presenceChanged.tryEmit(Unit)
                    _friendsChanged.tryEmit(Unit)
                }
                "presence_changed" -> _presenceChanged.tryEmit(Unit)
                "friends_updated" -> _friendsChanged.tryEmit(Unit)
                "friend_request_received" -> {
                    _friendsChanged.tryEmit(Unit)
                    pushAlert(
                        FloatingAlert(
                            id = "fr_${data.optString("request_id")}",
                            kind = "friend_request",
                            title = "Friend Request",
                            body = "${data.optString("from_name", "LAN Peer")} wants to connect permanently.",
                            requestId = data.optString("request_id"),
                            senderName = data.optString("from_name"),
                        )
                    )
                }
                "friend_request_accepted" -> {
                    _friendsChanged.tryEmit(Unit)
                    if (data.optString("user_id") != _userId.value) {
                        pushAlert(
                            FloatingAlert(
                                id = "fra_${System.currentTimeMillis()}",
                                kind = "info",
                                title = "Friend Added",
                                body = "${data.optString("display_name", "Peer")} accepted your friend request.",
                            )
                        )
                    }
                }
                "chat_message" -> {
                    val m = data.optJSONObject("message") ?: return
                    val msg = ChatMessage(
                        id = m.optString("id"),
                        channel = m.optString("channel"),
                        senderId = m.optString("sender_id"),
                        senderName = m.optString("sender_name", "Peer"),
                        text = m.optString("text"),
                        createdAt = m.optLong("created_at"),
                    )
                    _incomingChat.tryEmit(msg)
                    if (msg.senderId.isNotBlank() && msg.senderId != _userId.value) {
                        val isDm = msg.channel.startsWith("dm_")
                        val title = if (isDm) msg.senderName else "${msg.senderName} (#${msg.channel})"
                        val body = if (msg.text.startsWith("e2ee:")) "🔒 Encrypted message" else msg.text
                        pushAlert(
                            FloatingAlert(
                                id = "chat_${msg.id}",
                                kind = "chat",
                                title = title,
                                body = body,
                                channel = msg.channel,
                                senderId = msg.senderId,
                                senderName = msg.senderName,
                            )
                        )
                        AlertNotificationHelper.notifyChat(context, title, body)
                    }
                }
                "pipe_offer" -> {
                    val offer = PipeOffer(
                        pipeId = data.optString("pipe_id"),
                        pullToken = data.optString("pull_token"),
                        fromName = data.optString("from_name", "Nearby Peer"),
                        filename = data.optString("filename", "stream.bin"),
                        size = data.optLong("size"),
                        mime = data.optString("mime", "application/octet-stream"),
                    )
                    if (offer.pipeId.isNotBlank()) {
                        _incomingPipeOffer.value = offer
                        playNotificationTone()
                        AlertNotificationHelper.notifyPipeOffer(
                            context,
                            offer.pipeId,
                            offer.fromName,
                            offer.filename,
                            DeviceProfile.formatBytes(offer.size),
                        )
                    }
                }
                "clipboard_pushed" -> {
                    val text = data.optString("text")
                    if (text.isNotBlank()) {
                        val from = data.optString("from", "LAN Peer")
                        pushAlert(
                            FloatingAlert(
                                id = "clip_${System.currentTimeMillis()}",
                                kind = "info",
                                title = "Clipboard from $from",
                                body = text.take(120),
                            )
                        )
                        AlertNotificationHelper.notifyClipboardPush(context, from, text)
                    }
                }
                "clipboard_image_shared" -> {
                    val img = data.optJSONObject("image") ?: return
                    val item = ClipboardImageItem(
                        id = img.optString("id"),
                        filename = img.optString("filename"),
                        mime = img.optString("mime", "image/png"),
                        size = img.optLong("size"),
                        senderName = img.optString("sender_name", "Peer"),
                        url = api.resolveUrl(img.optString("url")),
                        createdAt = img.optLong("created_at"),
                    )
                    _clipImageAdded.tryEmit(item)
                    pushAlert(
                        FloatingAlert(
                            id = "cimg_${item.id}",
                            kind = "info",
                            title = "Screenshot from ${item.senderName}",
                            body = item.filename,
                        )
                    )
                }
                "device_ring" -> {
                    playFindDeviceChime()
                    pushAlert(
                        FloatingAlert(
                            id = "ring_${System.currentTimeMillis()}",
                            kind = "ring",
                            title = "Find My Device Ping!",
                            body = "${data.optString("from_name", "A LAN peer")} is ringing this device.",
                        )
                    )
                }
                "camera_request" -> {
                    val fromCid = data.optString("from_client_id")
                    val fromName = data.optString("from_name", "PC")
                    if (fromCid.isNotBlank()) {
                        _cameraRequestFrom.value = fromCid to fromName
                        pushAlert(
                            FloatingAlert(
                                id = "cam_${System.currentTimeMillis()}",
                                kind = "camera",
                                title = "Continuity Camera Request",
                                body = "$fromName requested a photo from this device.",
                                fromClientId = fromCid,
                                senderName = fromName,
                            )
                        )
                    }
                }
                "turbo_completed" -> {
                    pushAlert(
                        FloatingAlert(
                            id = "trb_${data.optString("transfer_id")}",
                            kind = "info",
                            title = "Turbo Drop Received on Host",
                            body = data.optString("filename"),
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun playNotificationTone() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(context.applicationContext, uri)?.play()
        } catch (_: Throwable) {
        }
    }

    private fun playFindDeviceChime() {
        scope.launch(Dispatchers.Default) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
                repeat(4) {
                    tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 320)
                    delay(450)
                }
                tg.release()
            } catch (_: Throwable) {
                playNotificationTone()
            }
        }
    }
}
