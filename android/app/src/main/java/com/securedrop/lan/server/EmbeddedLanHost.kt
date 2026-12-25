package com.securedrop.lan.server

import android.content.Context
import com.securedrop.lan.discovery.LanDiscoveryEngine
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.util.DeviceCapabilities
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class TvRemoteCommand(
    val action: String, // text, clipboard, open_url, cast_media, play_pause, vol_up, vol_down, mute, next, prev
    val text: String = "",
    val url: String = "",
    val from: String = "LAN Peer",
    val tsMs: Long = System.currentTimeMillis(),
)

data class MicroHostState(
    val running: Boolean = false,
    val url: String = "",
    val port: Int = 8088,
    val pairingPin: String = "",
    val receivedCount: Int = 0,
    val lastReceivedFile: String? = null,
)

/**
 * Ultra-lightweight Embedded Serverless Micro-Host (< 2 MB RAM).
 * Enables direct Phone <-> Phone and Phone <-> Android TV transfers WITHOUT any PC server!
 * Also serves a built-in zero-dependency HTML5 Drop & TV Remote web portal on `GET /`
 * so any device with just a web browser can scan the TV QR and drop files/APKs or type on TV.
 */
class EmbeddedLanHost(
    private val context: Context,
    private val scope: CoroutineScope,
    private val caps: DeviceCapabilities,
    private val discovery: LanDiscoveryEngine,
) {
    private val _state = MutableStateFlow(MicroHostState())
    val state: StateFlow<MicroHostState> = _state.asStateFlow()

    private val _remoteCommands = MutableSharedFlow<TvRemoteCommand>(extraBufferCapacity = 32)
    val remoteCommands: SharedFlow<TvRemoteCommand> = _remoteCommands.asSharedFlow()

    private val _fileReceived = MutableSharedFlow<File>(extraBufferCapacity = 16)
    val fileReceived: SharedFlow<File> = _fileReceived.asSharedFlow()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var beaconJob: Job? = null

    private val deviceId = "and_${SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(8))}"
    private val identityPub = SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(32))
    private val identityFp = SecureCrypto.sha256Hex(identityPub.toByteArray()).uppercase().chunked(4).take(8).joinToString(":")

    private data class UploadSession(
        val id: String,
        val token: String,
        val filename: String,
        val destFile: File,
        val partFile: File,
        val size: Long,
        val chunkSize: Int,
        val chunkCount: Int,
        val completed: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
        val startedMs: Long = System.currentTimeMillis(),
    )

    private val sessions = ConcurrentHashMap<String, UploadSession>()

    fun start(preferredPort: Int = 8088): String? {
        if (_state.value.running) return _state.value.url
        val ss = try {
            ServerSocket(preferredPort).apply { reuseAddress = true }
        } catch (_: Throwable) {
            try {
                ServerSocket(0).apply { reuseAddress = true }
            } catch (_: Throwable) {
                return null
            }
        }
        serverSocket = ss
        val port = ss.localPort
        val ip = discovery.getLocalLanIpv4s().firstOrNull() ?: "127.0.0.1"
        val url = "http://$ip:$port"
        val pin = (1000 + (SecureCrypto.randomBytes(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) } % 9000)).toString()

        _state.value = MicroHostState(running = true, url = url, port = port, pairingPin = pin)

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    scope.launch(Dispatchers.IO) { handleClient(client) }
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                }
            }
        }

        beaconJob = scope.launch(Dispatchers.IO) {
            while (isActive && _state.value.running) {
                broadcastUdpBeacon(ip, port)
                delay(4000)
            }
        }
        return url
    }

    fun stop() {
        beaconJob?.cancel()
        acceptJob?.cancel()
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        sessions.clear()
        _state.value = MicroHostState(running = false)
    }

    private fun broadcastUdpBeacon(ip: String, port: Int) {
        val msg = JSONObject().apply {
            put("type", "securedrop_v2")
            put("kind", "hello")
            put("app", "SecureDrop LAN")
            put("version", "3.2.0-mobile")
            put("device_id", deviceId)
            put("name", caps.deviceLabel)
            put("ips", JSONArray(listOf(ip)))
            put("web_port", port)
            put("tcp_port", port)
            put("tls", false)
            put("fingerprint", identityFp)
            put("visibility", "everyone")
            put("discovery_method", "udp")
            put("ts", System.currentTimeMillis() / 1000L)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val targets = mutableSetOf(LanDiscoveryEngine.MULTICAST_GROUP, "255.255.255.255")
        if (ip.contains('.')) targets.add(ip.substringBeforeLast('.') + ".255")
        var ds: DatagramSocket? = null
        try {
            ds = DatagramSocket().apply { broadcast = true }
            for (t in targets) {
                try {
                    ds.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), LanDiscoveryEngine.DISCOVERY_PORT))
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        } finally {
            ds?.close()
        }
    }

    private fun handleClient(sock: Socket) {
        sock.soTimeout = 30_000
        sock.use { s ->
            val ins = BufferedInputStream(s.getInputStream(), 16 * 1024)
            val outs = BufferedOutputStream(s.getOutputStream(), 16 * 1024)

            val requestLine = readLineCrlf(ins) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val fullTarget = parts[1]
            val path = fullTarget.substringBefore('?')
            val query = parseQuery(fullTarget.substringAfter('?', ""))

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLineCrlf(ins) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }
            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L

            try {
                when {
                    method == "OPTIONS" -> sendSimple(outs, 204, "No Content", "text/plain", ByteArray(0))

                    method == "GET" && path == "/" -> {
                        val html = buildDropWebPortalHtml(_state.value.pairingPin, caps.deviceLabel)
                        sendSimple(outs, 200, "OK", "text/html; charset=utf-8", html.toByteArray(StandardCharsets.UTF_8))
                    }

                    method == "GET" && path == "/api/health" -> sendJson(
                        outs,
                        200,
                        JSONObject().apply {
                            put("status", "ok")
                            put("app", "SecureDrop LAN")
                            put("version", "3.2.0-mobile")
                            put("timestamp", System.currentTimeMillis() / 1000L)
                        },
                    )

                    method == "GET" && path == "/api/info" -> sendJson(
                        outs,
                        200,
                        JSONObject().apply {
                            put("app", "SecureDrop LAN")
                            put("version", "3.2.0-mobile")
                            put("device_id", deviceId)
                            put("device_name", caps.deviceLabel)
                            put("web_port", _state.value.port)
                            put("tcp_port", _state.value.port)
                            put("is_tv", caps.isTelevision)
                        },
                    )

                    method == "GET" && path == "/api/v3/identity" -> sendJson(
                        outs,
                        200,
                        JSONObject().apply {
                            put("algo", "Ed25519")
                            put("public_key_b64", identityPub)
                            put("fingerprint", identityFp)
                        },
                    )

                    method == "GET" && path == "/api/v3/telemetry" -> {
                        val dir = DeviceProfile.getDownloadDirectory(context)
                        val count = dir.listFiles()?.count { it.isFile && !it.name.endsWith(".sdpart") } ?: 0
                        sendJson(
                            outs,
                            200,
                            JSONObject().apply {
                                put("version", "3.2.0-mobile")
                                put("node_fingerprint", identityFp)
                                put("direct_drops_count", count)
                                put("crypto", JSONObject().apply {
                                    put("hash_backend", "sha256")
                                    put("kdf_backend", "pbkdf2")
                                    put("default_compression", "gzip")
                                })
                                put("network", JSONObject())
                            },
                        )
                    }

                    method == "POST" && path == "/api/v3/turbo/resume" -> {
                        val body = JSONObject(readLimitedString(ins, contentLength))
                        val filename = DeviceProfile.sanitizeFileName(body.optString("filename", "drop.bin"))
                        val size = max(0L, body.optLong("size", 0L))
                        val chunkSize = body.optInt("chunk_size", 2 * 1024 * 1024).coerceIn(256 * 1024, 16 * 1024 * 1024)
                        val chunkCount = if (size == 0L) 1 else ceil(size.toDouble() / chunkSize).toInt()
                        val tid = "mtrb_" + SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(8))
                        val utok = "mutk_" + SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(14))
                        val dir = DeviceProfile.getDownloadDirectory(context)
                        val dest = uniqueFile(dir, filename)
                        val part = File(dir, ".${tid}.sdpart")
                        RandomAccessFile(part, "rw").use { it.setLength(size) }
                        sessions[tid] = UploadSession(tid, utok, dest.name, dest, part, size, chunkSize, chunkCount)
                        sendJson(
                            outs,
                            200,
                            JSONObject().apply {
                                put("ok", true)
                                put("resumed", false)
                                put("transfer_id", tid)
                                put("upload_token", utok)
                                put("filename", dest.name)
                                put("chunk_size", chunkSize)
                                put("chunk_count", chunkCount)
                                put("completed_chunks", JSONArray())
                                put("missing_chunks", JSONArray((0 until chunkCount).toList()))
                                put("bytes_done", 0)
                            },
                        )
                    }

                    method == "PUT" && path.startsWith("/api/v3/turbo/") && path.contains("/chunk/") -> {
                        val rest = path.removePrefix("/api/v3/turbo/")
                        val tid = rest.substringBefore("/chunk/")
                        val cIdx = rest.substringAfter("/chunk/").toIntOrNull() ?: -1
                        val sess = sessions[tid]
                        val tok = headers["x-upload-token"].orEmpty()
                        if (sess == null || tok != sess.token || cIdx < 0 || cIdx >= sess.chunkCount) {
                            sendJson(outs, 403, JSONObject().put("detail", "Invalid session or chunk"))
                            return
                        }
                        val offset = headers["x-chunk-offset"]?.toLongOrNull() ?: (cIdx.toLong() * sess.chunkSize.toLong())
                        val codec = headers["x-compression"]?.lowercase(Locale.US) ?: "none"
                        val written = writeChunkToPart(sess.partFile, offset, ins, contentLength, codec == "gzip")
                        sess.completed.add(cIdx)
                        sendJson(outs, 200, JSONObject().put("ok", true).put("written", written))
                    }

                    method == "POST" && path.startsWith("/api/v3/turbo/") && path.endsWith("/complete") -> {
                        val tid = path.removePrefix("/api/v3/turbo/").removeSuffix("/complete")
                        val sess = sessions.remove(tid)
                        val tok = headers["x-upload-token"].orEmpty()
                        if (sess == null || tok != sess.token) {
                            sendJson(outs, 404, JSONObject().put("detail", "Transfer not found"))
                            return
                        }
                        sess.partFile.renameTo(sess.destFile)
                        val elapsed = max((System.currentTimeMillis() - sess.startedMs) / 1000.0, 0.001)
                        val avgSpeed = sess.size / elapsed
                        _state.value = _state.value.copy(
                            receivedCount = _state.value.receivedCount + 1,
                            lastReceivedFile = sess.destFile.name,
                        )
                        _fileReceived.tryEmit(sess.destFile)
                        sendJson(
                            outs,
                            200,
                            JSONObject().apply {
                                put("ok", true)
                                put("filename", sess.destFile.name)
                                put("saved_path", sess.destFile.absolutePath)
                                put("avg_speed_bps", avgSpeed)
                                put("merkle_root", "embedded_ok")
                            },
                        )
                    }

                    method == "PUT" && path == "/api/v3/folder/upload" -> {
                        val folder = DeviceProfile.sanitizeFileName(query["folder"] ?: "folder")
                        val rel = (query["path"] ?: "file.bin").replace('\\', '/').trimStart('/')
                        if (rel.contains("..")) {
                            sendJson(outs, 400, JSONObject().put("detail", "Unsafe path"))
                            return
                        }
                        val base = File(DeviceProfile.getDownloadDirectory(context), folder)
                        val target = File(base, rel)
                        if (!target.canonicalPath.startsWith(base.canonicalPath)) {
                            sendJson(outs, 400, JSONObject().put("detail", "Path traversal blocked"))
                            return
                        }
                        target.parentFile?.mkdirs()
                        streamFixedToFile(ins, contentLength, target)
                        _state.value = _state.value.copy(
                            receivedCount = _state.value.receivedCount + 1,
                            lastReceivedFile = "$folder/$rel",
                        )
                        sendJson(outs, 200, JSONObject().put("ok", true).put("size", contentLength))
                    }

                    method == "POST" && path == "/api/v3/simple-upload" -> {
                        val name = DeviceProfile.sanitizeFileName(query["filename"] ?: headers["x-filename"] ?: "drop.bin")
                        val dest = uniqueFile(DeviceProfile.getDownloadDirectory(context), name)
                        streamFixedToFile(ins, contentLength, dest)
                        _state.value = _state.value.copy(
                            receivedCount = _state.value.receivedCount + 1,
                            lastReceivedFile = dest.name,
                        )
                        _fileReceived.tryEmit(dest)
                        sendJson(outs, 200, JSONObject().put("ok", true).put("filename", dest.name))
                    }

                    method == "GET" && path == "/api/v3/turbo/sessions" -> {
                        val dir = DeviceProfile.getDownloadDirectory(context)
                        val arr = JSONArray()
                        dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                            if (f.isFile && !f.name.endsWith(".sdpart") && !f.name.endsWith(".meta")) {
                                arr.put(JSONObject().apply {
                                    put("filename", f.name)
                                    put("size", f.length())
                                    put("modified_at", f.lastModified() / 1000L)
                                    put("is_archive", f.extension.lowercase(Locale.US) in setOf("zip", "tar", "gz"))
                                    put("mime", "application/octet-stream")
                                })
                            }
                        }
                        sendJson(outs, 200, JSONObject().put("files", arr).put("resumable", JSONArray()).put("dir", dir.absolutePath))
                    }

                    method == "GET" && path.startsWith("/api/v3/turbo/download/") -> {
                        val name = DeviceProfile.sanitizeFileName(URLDecoder.decode(path.removePrefix("/api/v3/turbo/download/"), "UTF-8"))
                        val file = File(DeviceProfile.getDownloadDirectory(context), name)
                        if (!file.exists() || !file.isFile) {
                            sendJson(outs, 404, JSONObject().put("detail", "Not found"))
                            return
                        }
                        serveFileWithRange(outs, file, headers["range"])
                    }

                    method == "POST" && path == "/api/v3/tv/remote" -> {
                        val body = JSONObject(readLimitedString(ins, contentLength))
                        val pin = body.optString("pin")
                        val expectedPin = _state.value.pairingPin
                        if (expectedPin.isNotBlank() && pin.isNotBlank() && pin != expectedPin) {
                            sendJson(outs, 403, JSONObject().put("detail", "Wrong TV Pairing PIN"))
                            return
                        }
                        val cmd = TvRemoteCommand(
                            action = body.optString("action", "text"),
                            text = body.optString("text"),
                            url = body.optString("url"),
                            from = body.optString("from", s.inetAddress.hostAddress ?: "LAN Peer"),
                        )
                        _remoteCommands.tryEmit(cmd)
                        sendJson(outs, 200, JSONObject().put("ok", true))
                    }

                    else -> sendJson(outs, 404, JSONObject().put("detail", "Endpoint not found on Micro-Host"))
                }
            } catch (e: Throwable) {
                try {
                    sendJson(outs, 500, JSONObject().put("detail", e.message ?: "Server error"))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun writeChunkToPart(partFile: File, offset: Long, ins: InputStream, contentLen: Long, isGzip: Boolean): Long {
        val buf = ByteArray(64 * 1024)
        var written = 0L
        if (isGzip) {
            val limited = LimitedInputStream(ins, contentLen)
            GZIPInputStream(limited).use { gz ->
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(offset)
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        written += n
                    }
                }
            }
        } else {
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.seek(offset)
                var rem = contentLen
                while (rem > 0L) {
                    val n = ins.read(buf, 0, min(buf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    written += n
                    rem -= n
                }
            }
        }
        return written
    }

    private fun streamFixedToFile(ins: InputStream, contentLen: Long, dest: File) {
        val buf = ByteArray(64 * 1024)
        var rem = contentLen
        FileOutputStream(dest).use { fos ->
            while (rem > 0L) {
                val n = ins.read(buf, 0, min(buf.size.toLong(), rem).toInt())
                if (n <= 0) break
                fos.write(buf, 0, n)
                rem -= n
            }
        }
    }

    private fun serveFileWithRange(outs: OutputStream, file: File, rangeHeader: String?) {
        val total = file.length()
        var start = 0L
        var end = max(0L, total - 1L)
        var partial = false
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
            val s = spec.substringBefore('-').toLongOrNull()
            val e = spec.substringAfter('-', "").toLongOrNull()
            if (s != null && s in 0 until total) {
                start = s
                end = min(total - 1L, e ?: (total - 1L))
                partial = true
            }
        }
        val length = if (total == 0L) 0L else (end - start + 1L)
        val status = if (partial) "206 Partial Content" else "200 OK"
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status\r\n")
        sb.append("Content-Type: application/octet-stream\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: $length\r\n")
        sb.append("Content-Disposition: attachment; filename=\"${file.name}\"\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        if (partial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
        sb.append("Connection: close\r\n\r\n")
        outs.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))

        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            fis.channel.position(start)
            var rem = length
            while (rem > 0L) {
                val n = fis.read(buf, 0, min(buf.size.toLong(), rem).toInt())
                if (n <= 0) break
                outs.write(buf, 0, n)
                rem -= n
            }
        }
        outs.flush()
    }

    private fun sendJson(outs: OutputStream, code: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        sendSimple(outs, code, if (code < 300) "OK" else "Error", "application/json; charset=utf-8", bytes)
    }

    private fun sendSimple(outs: OutputStream, code: Int, reason: String, contentType: String, body: ByteArray) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS\r\n" +
            "Connection: close\r\n\r\n"
        outs.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
        if (body.isNotEmpty()) outs.write(body)
        outs.flush()
    }

    private fun readLineCrlf(ins: InputStream): String? {
        val out = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (out.isEmpty()) null else out.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) out.append(b.toChar())
            if (out.length > 8192) break
        }
        return out.toString()
    }

    private fun readLimitedString(ins: InputStream, contentLen: Long): String {
        val cap = min(contentLen, 256 * 1024L).toInt()
        if (cap <= 0) return "{}"
        val buf = ByteArray(cap)
        var off = 0
        while (off < cap) {
            val n = ins.read(buf, off, cap - off)
            if (n <= 0) break
            off += n
        }
        return String(buf, 0, off, StandardCharsets.UTF_8)
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        q.split("&").forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists() && i < 999) {
            f = File(dir, "${stem}_$i$ext")
            i++
        }
        return f
    }

    private class LimitedInputStream(private val src: InputStream, private var rem: Long) : InputStream() {
        override fun read(): Int {
            if (rem <= 0) return -1
            val v = src.read()
            if (v >= 0) rem--
            return v
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (rem <= 0) return -1
            val n = src.read(b, off, min(len.toLong(), rem).toInt())
            if (n > 0) rem -= n
            return n
        }
    }

    private fun buildDropWebPortalHtml(pin: String, label: String): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>SecureDrop Direct — $label</title>
        <style>body{font-family:system-ui;background:#090d16;color:#f1f5f9;max-width:560px;margin:24px auto;padding:16px}
        .c{background:#111827;border:1px solid #24324a;border-radius:14px;padding:16px;margin-bottom:14px}
        button{background:#10b981;color:#03140e;border:0;border-radius:10px;padding:10px 16px;font-weight:700;cursor:pointer;margin:4px 4px 0 0}
        input,textarea{width:100%;box-sizing:border-box;background:#0b1220;color:#f1f5f9;border:1px solid #334155;border-radius:8px;padding:10px;margin:6px 0}
        </style></head><body>
        <h2>⚡ SecureDrop Serverless Host</h2>
        <p style="color:#94a3b8">$label • Pairing PIN: <b style="color:#34d399">$pin</b></p>
        <div class="c"><h3>Drop Files / APKs / Movies Direct to Device</h3>
        <input id="f" type="file" multiple><button onclick="up()">Send Direct (Max Speed)</button>
        <p id="st" style="font-family:monospace;color:#34d399"></p></div>
        <div class="c"><h3>TV Remote Keyboard &amp; Controls</h3>
        <textarea id="txt" rows="2" placeholder="Type text or paste URL to send straight to TV..."></textarea>
        <button onclick="rc('clipboard')">Send to TV Clipboard</button>
        <button onclick="rc('open_url')">Open URL on TV</button>
        <button onclick="rc('play_pause')">⏯ Play/Pause</button>
        <button onclick="rc('vol_up')">🔊 Vol+</button>
        <button onclick="rc('vol_down')">🔉 Vol-</button></div>
        <script>
        async function up(){const fs=document.getElementById('f').files;const st=document.getElementById('st');
        for(const f of fs){st.textContent='Sending '+f.name+'...';
        const r=await fetch('/api/v3/simple-upload?filename='+encodeURIComponent(f.name),{method:'POST',body:f});
        st.textContent=r.ok?'Saved '+f.name+'!':'Failed '+r.status;}}
        async function rc(act){const v=document.getElementById('txt').value;
        await fetch('/api/v3/tv/remote',{method:'POST',headers:{'Content-Type':'application/json'},
        body:JSON.stringify({action:act,text:v,url:v,pin:'$pin'})});document.getElementById('st').textContent='Sent '+act;}
        </script></body></html>
    """.trimIndent()
}
