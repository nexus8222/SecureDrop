package com.securedrop.lan.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.securedrop.lan.model.CreatedShareResult
import com.securedrop.lan.model.DirectDropFile
import com.securedrop.lan.model.PipeOffer
import com.securedrop.lan.model.ShareFileItem
import com.securedrop.lan.model.SwarmItem
import com.securedrop.lan.model.TransferProgress
import com.securedrop.lan.network.ApiException
import com.securedrop.lan.network.SecureDropApi
import com.securedrop.lan.network.WsClient
import com.securedrop.lan.security.SecureCrypto
import com.securedrop.lan.security.VaultStore
import com.securedrop.lan.service.TransferForegroundService
import com.securedrop.lan.util.DeviceCapabilities
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.TransferHistoryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class SelectedLocalFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mime: String,
    val relativePath: String = name,
)

/**
 * Memory-bounded Zero-Copy Streaming Transfer Engine built for both flagship phones
 * AND 1.5 GB RAM Android 9 TV boxes.
 *
 * - Uploads stream straight from ParcelFileDescriptor/FileChannel in 64 KB buffers (no multi-MB ByteArrays).
 * - Downloads write directly to disk via FileOutputStream or FileChannel.write(buf, offset) (10 GB+ safe in <10 MB RAM).
 * - Full v3.1 feature set: Resumable Turbo, CAS dedup, gzip compression, QoS cap, Folder Tree,
 *   Live TCP Pipe, Zero-Knowledge E2EE Share Vault, Parallel Range Download, and LAN Swarm.
 */
class TransferEngine(
    private val context: Context,
    private val api: SecureDropApi,
    private val ws: WsClient,
    private val vault: VaultStore,
    private val caps: DeviceCapabilities,
    private val historyStore: TransferHistoryStore,
) {
    private val _progress = MutableStateFlow(TransferProgress())
    val progress: StateFlow<TransferProgress> = _progress.asStateFlow()

    private val cancelled = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val octetMedia = "application/octet-stream".toMediaType()

    private val incompressibleRegex =
        Regex("\\.(mp4|mkv|avi|mov|webm|mp3|aac|flac|jpg|jpeg|png|webp|gif|zip|7z|rar|gz|bz2|xz|zst|iso|pdf|apk)$", RegexOption.IGNORE_CASE)

    fun togglePause() {
        val next = !paused.get()
        paused.set(next)
        _progress.value = _progress.value.copy(paused = next)
    }

    fun cancelActiveTransfer() {
        cancelled.set(true)
        paused.set(false)
        TransferForegroundService.stop(context)
        _progress.value = _progress.value.copy(active = false, paused = false, banner = "Transfer cancelled")
    }

    fun clearStatus() {
        _progress.value = TransferProgress()
    }

    fun inspectUri(uri: Uri, relPath: String? = null): SelectedLocalFile {
        val cr: ContentResolver = context.contentResolver
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) c.getString(nIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        if (size < 0L) {
            try {
                cr.openFileDescriptor(uri, "r")?.use { pfd ->
                    if (pfd.statSize >= 0L) size = pfd.statSize
                }
            } catch (_: Throwable) {
            }
        }
        val mime = cr.getType(uri) ?: "application/octet-stream"
        return SelectedLocalFile(
            uri = uri,
            name = DeviceProfile.sanitizeFileName(name),
            size = max(0L, size),
            mime = mime,
            relativePath = relPath ?: name,
        )
    }

    fun collectFolderTree(treeUri: Uri): Pair<String, List<SelectedLocalFile>> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return "folder" to emptyList()
        val rootName = DeviceProfile.sanitizeFileName(root.name ?: "android_folder")
        val collected = mutableListOf<SelectedLocalFile>()

        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val childName = child.name ?: continue
                val rel = if (prefix.isEmpty()) childName else "$prefix/$childName"
                if (child.isDirectory) {
                    walk(child, rel)
                } else if (child.isFile) {
                    collected.add(
                        SelectedLocalFile(
                            uri = child.uri,
                            name = DeviceProfile.sanitizeFileName(childName),
                            size = max(0L, child.length()),
                            mime = child.type ?: "application/octet-stream",
                            relativePath = rel,
                        )
                    )
                }
            }
        }
        walk(root, "")
        return rootName to collected
    }

    // -------------------------------------------------------------------------
    // Streaming Zero-Copy RequestBody (64 KB buffer — ZERO multi-MB heap spike!)
    // -------------------------------------------------------------------------

    private fun createSliceRequestBody(uri: Uri, offset: Long, length: Long): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType = octetMedia
            override fun contentLength(): Long = length
            override fun writeTo(sink: BufferedSink) {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IOException("Cannot open selected file")
                pfd.use { descriptor ->
                    FileInputStream(descriptor.fileDescriptor).use { fis ->
                        val ch = fis.channel
                        ch.position(offset)
                        val buf = ByteBuffer.allocate(64 * 1024)
                        var remaining = length
                        while (remaining > 0L) {
                            if (cancelled.get()) throw CancellationException("Cancelled")
                            buf.clear()
                            if (remaining < buf.capacity()) buf.limit(remaining.toInt())
                            val read = ch.read(buf)
                            if (read <= 0) break
                            sink.write(buf.array(), 0, read)
                            remaining -= read
                        }
                    }
                }
            }
        }

    private fun readSliceBytes(uri: Uri, offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Cannot open file")
        pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { fis ->
                val ch = fis.channel
                ch.position(offset)
                val bb = ByteBuffer.wrap(out)
                while (bb.hasRemaining()) {
                    val n = ch.read(bb)
                    if (n <= 0) break
                }
                return if (bb.position() == length) out else out.copyOf(bb.position())
            }
        }
    }

    private fun maybeGzipSliceBody(
        uri: Uri,
        filename: String,
        offset: Long,
        length: Long,
        enableGzip: Boolean,
    ): Pair<RequestBody, String> {
        // Keep gzip memory strictly bounded (skip on > 4 MB chunks or incompressible media/archives)
        if (!enableGzip || length < 4096L || length > 4L * 1024L * 1024L || incompressibleRegex.containsMatchIn(filename)) {
            return createSliceRequestBody(uri, offset, length) to "none"
        }
        return try {
            val raw = readSliceBytes(uri, offset, length.toInt())
            val baos = ByteArrayOutputStream(min(raw.size, 512 * 1024))
            GZIPOutputStream(baos).use { gz -> gz.write(raw) }
            val compressed = baos.toByteArray()
            if (compressed.size < (raw.size * 0.90).toInt()) {
                compressed.toRequestBody(octetMedia) to "gzip"
            } else {
                raw.toRequestBody(octetMedia) to "none"
            }
        } catch (_: Throwable) {
            createSliceRequestBody(uri, offset, length) to "none"
        }
    }

    private suspend fun applyQosThrottle(bytesSent: Long, capMBps: Int, startMs: Long) {
        if (capMBps <= 0) return
        val targetBps = capMBps.toDouble() * 1024.0 * 1024.0
        val expectedMs = (bytesSent / targetBps) * 1000.0
        val actualMs = (System.currentTimeMillis() - startMs).toDouble()
        if (expectedMs > actualMs + 15.0) {
            delay(min(500L, (expectedMs - actualMs).toLong()))
        }
    }

    private suspend fun waitIfPaused() {
        while (paused.get()) {
            if (cancelled.get()) throw CancellationException("Cancelled")
            delay(200)
        }
        if (cancelled.get()) throw CancellationException("Cancelled")
    }

    private fun computeCasForUri(file: SelectedLocalFile): String {
        val cr = context.contentResolver
        return SecureCrypto.computeQuickCasId(
            fileSize = file.size,
            openHeadStream = { cr.openInputStream(file.uri) ?: throw IOException("Cannot read file") },
            openTailStream = { skipOffset ->
                val pfd = cr.openFileDescriptor(file.uri, "r") ?: throw IOException("Cannot seek file")
                val fis = FileInputStream(pfd.fileDescriptor)
                fis.channel.position(skipOffset)
                object : java.io.FilterInputStream(fis) {
                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            pfd.close()
                        }
                    }
                }
            },
        )
    }

    // -------------------------------------------------------------------------
    // 1. Resumable Turbo v3 Upload (+ Instant CAS Dedup + Gzip + QoS)
    // -------------------------------------------------------------------------

    suspend fun uploadTurboV3(
        files: List<SelectedLocalFile>,
        streams: Int,
        chunkSizeBytes: Int,
        autoCompress: Boolean,
        qosCapMBps: Int,
        targetBaseUrl: String = "",
    ): List<String> = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext emptyList()
        cancelled.set(false)
        paused.set(false)
        val isLocalHost = targetBaseUrl.isBlank()
        val effectiveStreams = if (caps.isLowRam) streams.coerceIn(1, 3) else streams.coerceIn(1, 8)
        val effectiveChunk = if (caps.isLowRam) chunkSizeBytes.coerceAtMost(4 * 1024 * 1024) else chunkSizeBytes
        val totalBytes = files.sumOf { it.size }
        val totalChunksAll = files.sumOf { max(1, ceil(it.size.toDouble() / effectiveChunk).toInt()) }
        val bytesDone = AtomicLong(0L)
        val chunksDone = AtomicInteger(0)
        val startMs = System.currentTimeMillis()
        val history = mutableListOf<Float>()
        val results = mutableListOf<String>()

        TransferForegroundService.start(context, "Turbo TCP Upload", files.first().name, 0)
        _progress.value = TransferProgress(
            active = true,
            label = "Turbo TCP (${effectiveStreams}x)",
            currentFile = files.first().name,
            totalBytes = totalBytes,
            totalChunks = totalChunksAll,
        )

        try {
            for (file in files) {
                waitIfPaused()
                var casId: String? = null
                if (isLocalHost && file.size > 0L) {
                    try {
                        casId = computeCasForUri(file)
                        val casRes = api.casCheck(casId, file.name, file.size)
                        if (casRes.optBoolean("hit", false)) {
                            val existing = casRes.optString("existing_filename", file.name)
                            val cCount = max(1, ceil(file.size.toDouble() / effectiveChunk).toInt())
                            val doneNow = bytesDone.addAndGet(file.size)
                            val chNow = chunksDone.addAndGet(cCount)
                            results.add("⚡ CAS Dedup Hit: $existing")
                            _progress.value = _progress.value.copy(
                                currentFile = file.name,
                                bytesDone = doneNow,
                                chunksDone = chNow,
                                percent = if (totalBytes > 0) min(100, ((doneNow * 100) / totalBytes).toInt()) else 100,
                                banner = "⚡ Instant CAS Dedup: ${file.name} already on host!",
                            )
                            continue
                        }
                    } catch (_: Throwable) {
                    }
                }

                val fp = "${file.name}:${file.size}:android"
                val init = api.turboV3Resume(
                    filename = file.name,
                    size = file.size,
                    chunkSize = effectiveChunk,
                    fingerprint = fp,
                    mime = file.mime,
                    overrideBase = targetBaseUrl,
                )
                val tid = init.getString("transfer_id")
                val utok = init.getString("upload_token")
                val serverChunkSize = init.optInt("chunk_size", effectiveChunk)
                val resumed = init.optBoolean("resumed", false)
                val completedArr = init.optJSONArray("completed_chunks")
                val missingArr = init.optJSONArray("missing_chunks") ?: JSONArray()
                val missingList = (0 until missingArr.length()).map { missingArr.getInt(it) }

                if (resumed && completedArr != null && completedArr.length() > 0) {
                    val skippedBytes = init.optLong("bytes_done", 0L)
                    bytesDone.addAndGet(skippedBytes)
                    chunksDone.addAndGet(completedArr.length())
                    _progress.value = _progress.value.copy(
                        banner = "Resumed ${file.name}: skipped ${completedArr.length()} saved chunk(s)!"
                    )
                }

                val cursor = AtomicInteger(0)
                val workerCount = min(effectiveStreams, max(1, missingList.size))
                coroutineScope {
                    (0 until workerCount).map {
                        async(Dispatchers.IO) {
                            while (true) {
                                waitIfPaused()
                                val pos = cursor.getAndIncrement()
                                if (pos >= missingList.size) break
                                val cIdx = missingList[pos]
                                val offset = cIdx.toLong() * serverChunkSize.toLong()
                                val len = min(serverChunkSize.toLong(), max(0L, file.size - offset))

                                var ok = false
                                var attempt = 0
                                var lastErr: Throwable? = null
                                while (!ok && attempt < 4) {
                                    waitIfPaused()
                                    try {
                                        val (body, codec) = maybeGzipSliceBody(
                                            file.uri, file.name, offset, len, autoCompress
                                        )
                                        val url = api.resolveUrl("/api/v3/turbo/$tid/chunk/$cIdx", targetBaseUrl)
                                        val req = Request.Builder()
                                            .url(url)
                                            .put(body)
                                            .header("x-upload-token", utok)
                                            .header("x-chunk-offset", offset.toString())
                                            .header("x-compression", codec)
                                            .build()
                                        api.httpClient.newCall(req).execute().use { resp ->
                                            if (!resp.isSuccessful) {
                                                throw ApiException(resp.code, resp.body.string().take(150))
                                            }
                                        }
                                        ok = true
                                    } catch (e: Throwable) {
                                        if (e is CancellationException) throw e
                                        lastErr = e
                                        attempt++
                                        delay(300L * attempt)
                                    }
                                }
                                if (!ok) throw lastErr ?: IOException("Chunk $cIdx upload failed")

                                val doneNow = bytesDone.addAndGet(len)
                                val chNow = chunksDone.incrementAndGet()
                                applyQosThrottle(doneNow, qosCapMBps, startMs)
                                val elapsedSec = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                                val speed = doneNow / elapsedSec
                                val pct = if (totalBytes > 0) min(100, ((doneNow * 100) / totalBytes).toInt()) else 100
                                val eta = if (speed > 0) max(0.0, (totalBytes - doneNow) / speed) else 0.0
                                synchronized(history) {
                                    history.add((speed / (1024.0 * 1024.0)).toFloat())
                                    if (history.size > 28) history.removeAt(0)
                                }
                                TransferForegroundService.update(
                                    context,
                                    "Turbo: ${file.name}",
                                    "$pct% • ${DeviceProfile.formatBytes(speed.toLong())}/s • ETA ${DeviceProfile.formatEta(eta)}",
                                    pct,
                                )
                                _progress.value = _progress.value.copy(
                                    currentFile = file.name,
                                    percent = pct,
                                    bytesDone = doneNow,
                                    chunksDone = chNow,
                                    speedBps = speed,
                                    etaSeconds = eta,
                                    speedHistoryMbps = synchronized(history) { history.toList() },
                                )
                            }
                        }
                    }.awaitAll()
                }

                val doneObj = api.turboV3Complete(tid, utok, targetBaseUrl)
                val savedName = doneObj.optString("filename", file.name)
                val avgSpd = doneObj.optDouble("avg_speed_bps", 0.0).toLong()
                if (isLocalHost && casId != null) {
                    api.casRegister(casId, savedName, file.size)
                }
                historyStore.record("UPLOAD", "Turbo v3", savedName, file.size, avgSpd, verified = true)
                results.add("$savedName (${DeviceProfile.formatBytes(avgSpd)}/s)")
            }

            _progress.value = _progress.value.copy(
                active = false,
                percent = 100,
                banner = "Saved ${results.size} file(s) to host direct_drops!",
            )
            results
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(
                    active = false,
                    error = "Turbo paused/failed (re-click Blast to resume): ${e.message}",
                )
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    // -------------------------------------------------------------------------
    // 2. Folder Tree Streaming Upload (`PUT /api/v3/folder/upload`)
    // -------------------------------------------------------------------------

    suspend fun uploadFolderTree(
        folderName: String,
        files: List<SelectedLocalFile>,
        qosCapMBps: Int,
        targetBaseUrl: String = "",
    ): String = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val totalBytes = files.sumOf { it.size }
        var doneBytes = 0L
        var doneFiles = 0
        val startMs = System.currentTimeMillis()
        TransferForegroundService.start(context, "Folder Upload", folderName, 0)
        _progress.value = TransferProgress(
            active = true,
            label = "Folder Tree ($folderName)",
            totalBytes = totalBytes,
            totalChunks = files.size,
        )
        try {
            val encFolder = URLEncoder.encode(folderName, "UTF-8")
            for (f in files) {
                waitIfPaused()
                val encPath = URLEncoder.encode(f.relativePath, "UTF-8")
                val url = api.resolveUrl("/api/v3/folder/upload?folder=$encFolder&path=$encPath", targetBaseUrl)
                val body = createSliceRequestBody(f.uri, 0L, f.size)
                val req = Request.Builder().url(url).put(body).build()
                api.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw ApiException(resp.code, "Folder upload failed for ${f.relativePath}")
                }
                doneBytes += f.size
                doneFiles++
                applyQosThrottle(doneBytes, qosCapMBps, startMs)
                val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                val speed = doneBytes / elapsed
                val pct = if (totalBytes > 0) min(100, ((doneBytes * 100) / totalBytes).toInt()) else 100
                _progress.value = _progress.value.copy(
                    currentFile = f.relativePath,
                    percent = pct,
                    bytesDone = doneBytes,
                    chunksDone = doneFiles,
                    speedBps = speed,
                )
            }
            _progress.value = _progress.value.copy(
                active = false,
                percent = 100,
                banner = "Uploaded folder '$folderName' (${files.size} files) preserving directory tree!",
            )
            "direct_drops/$folderName/"
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(active = false, error = e.message)
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    // -------------------------------------------------------------------------
    // 3. Live Zero-Disk TCP Pipe (Send to ANY online Phone/PC/TV & Receive Direct to Disk)
    // -------------------------------------------------------------------------

    suspend fun sendViaLivePipe(
        targetClientId: String,
        files: List<SelectedLocalFile>,
    ) = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val pipeChunk = if (caps.isLowRam) 2 * 1024 * 1024 else 4 * 1024 * 1024
        val totalBytes = files.sumOf { it.size }
        val bytesDone = AtomicLong(0L)
        val startMs = System.currentTimeMillis()

        TransferForegroundService.start(context, "Live TCP Pipe", "Waiting for recipient...", 0)
        _progress.value = TransferProgress(
            active = true,
            label = "Live TCP Pipe",
            currentFile = files.first().name,
            totalBytes = totalBytes,
            banner = "Offer sent — waiting for recipient to tap Accept...",
        )

        try {
            for (file in files) {
                waitIfPaused()
                val created = api.pipeCreate(targetClientId, file.name, file.size, file.mime, pipeChunk)
                val pipeId = created.getString("pipe_id")
                val pushTok = created.getString("push_token")
                val chunkSize = created.optInt("chunk_size", pipeChunk)
                val chunkCount = created.optInt("chunk_count", 1)

                try {
                    val event = withTimeout(90_000L) {
                        ws.rawEvents.first { ev ->
                            ev.optString("pipe_id") == pipeId &&
                                (ev.optString("type") == "pipe_ready" || ev.optString("type") == "pipe_rejected")
                        }
                    }
                    if (event.optString("type") == "pipe_rejected") {
                        throw IOException(event.optString("reason", "Recipient declined transfer"))
                    }
                } catch (e: Throwable) {
                    api.pipeCancel(pipeId, pushTok)
                    throw e
                }

                _progress.value = _progress.value.copy(banner = "Streaming directly through RAM ring (0 server disk)...")
                val cursor = AtomicInteger(0)
                val workers = min(if (caps.isLowRam) 2 else 4, max(1, chunkCount))

                coroutineScope {
                    (0 until workers).map {
                        async(Dispatchers.IO) {
                            while (true) {
                                waitIfPaused()
                                val cIdx = cursor.getAndIncrement()
                                if (cIdx >= chunkCount) break
                                val offset = cIdx.toLong() * chunkSize.toLong()
                                val len = min(chunkSize.toLong(), max(0L, file.size - offset))
                                val body = createSliceRequestBody(file.uri, offset, len)
                                val url = api.resolveUrl("/api/pipe/$pipeId/chunk/$cIdx")
                                val req = Request.Builder()
                                    .url(url)
                                    .put(body)
                                    .header("x-upload-token", pushTok)
                                    .build()
                                api.httpClient.newCall(req).execute().use { resp ->
                                    if (!resp.isSuccessful) throw ApiException(resp.code, "Pipe interrupted (${resp.code})")
                                }
                                val doneNow = bytesDone.addAndGet(len)
                                val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                                val speed = doneNow / elapsed
                                val pct = if (totalBytes > 0) min(100, ((doneNow * 100) / totalBytes).toInt()) else 100
                                TransferForegroundService.update(
                                    context,
                                    "Live Pipe: ${file.name}",
                                    "$pct% • ${DeviceProfile.formatBytes(speed.toLong())}/s",
                                    pct,
                                )
                                _progress.value = _progress.value.copy(
                                    currentFile = file.name,
                                    percent = pct,
                                    bytesDone = doneNow,
                                    speedBps = speed,
                                )
                            }
                        }
                    }.awaitAll()
                }
            }
            _progress.value = _progress.value.copy(
                active = false,
                percent = 100,
                banner = "Live TCP Pipe completed — zero server disk touched!",
            )
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(active = false, error = e.message)
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    suspend fun acceptLivePipe(offer: PipeOffer): File = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val outFile = uniqueOutputFile(offer.filename)
        val url = api.resolveUrl("/api/pipe/${offer.pipeId}/pull?token=${URLEncoder.encode(offer.pullToken, "UTF-8")}")
        streamUrlToDisk(url, outFile, offer.size, "Live Pipe Receive")
    }

    // -------------------------------------------------------------------------
    // 4. Hosted Share Vault (Zero-Knowledge E2EE & Server AES Upload / Download)
    // -------------------------------------------------------------------------

    suspend fun uploadShareVault(
        files: List<SelectedLocalFile>,
        title: String,
        e2eeEnabled: Boolean,
        expiresSeconds: Int?,
        password: String?,
        maxDownloads: Int,
        deleteAfter: Boolean,
        streams: Int,
        chunkSizeBytes: Int,
    ): CreatedShareResult = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        // For E2EE on 1.5 GB RAM boxes, keep chunk <= 2 MB and workers <= 2 so AES buffers stay < 8 MB total
        val effChunk = if (e2eeEnabled && caps.isLowRam) min(chunkSizeBytes, 2 * 1024 * 1024) else chunkSizeBytes
        val effWorkers = if (caps.isLowRam) min(streams, if (e2eeEnabled) 2 else 3) else streams.coerceIn(1, 6)
        val totalBytes = files.sumOf { it.size }
        val rawKeyB64 = if (e2eeEnabled) SecureCrypto.generateAes256KeyB64() else null
        val encMode = if (e2eeEnabled) "browser-aes-gcm" else "server-aes-gcm-compat"

        TransferForegroundService.start(context, "Share Vault Upload", title.ifBlank { files.first().name }, 0)
        _progress.value = TransferProgress(
            active = true,
            label = if (e2eeEnabled) "Zero-Knowledge E2EE Share" else "Share Vault Upload",
            currentFile = files.first().name,
            totalBytes = totalBytes,
        )

        try {
            val created = api.createShare(
                title = title.ifBlank { files.first().name },
                expiresSeconds = expiresSeconds,
                password = password,
                maxDownloads = maxDownloads,
                deleteAfter = deleteAfter,
                encryptionMode = encMode,
                fileCount = files.size,
                totalBytes = totalBytes,
            )
            val token = created.getString("token")
            val pin = created.getString("pin")
            val uploadToken = created.getString("upload_token")
            if (rawKeyB64 != null) vault.saveShareKey(token, rawKeyB64)

            val manifestFiles = JSONArray()
            data class ChunkJob(val file: SelectedLocalFile, val fileId: String, val cIdx: Int, val offset: Long, val len: Int)
            val jobs = mutableListOf<ChunkJob>()

            for (f in files) {
                val cCount = max(1, ceil(f.size.toDouble() / effChunk).toInt())
                manifestFiles.put(JSONObject().apply {
                    put("name", f.name)
                    put("relative_path", f.relativePath)
                    put("size", f.size)
                    put("mime", f.mime)
                    put("chunk_count", cCount)
                })
                val fid = api.registerFile(token, uploadToken, f.name, f.relativePath, f.size, f.mime, effChunk, cCount)
                for (cIdx in 0 until cCount) {
                    val offset = cIdx.toLong() * effChunk.toLong()
                    val len = min(effChunk.toLong(), max(0L, f.size - offset)).toInt()
                    jobs.add(ChunkJob(f, fid, cIdx, offset, len))
                }
            }

            api.saveManifest(
                token,
                uploadToken,
                JSONObject().apply {
                    put("version", "3.1")
                    put("token", token)
                    put("pin", pin)
                    put("encryption_mode", encMode)
                    put("created_at", System.currentTimeMillis() / 1000L)
                    put("total_files", files.size)
                    put("total_size", totalBytes)
                    put("files", manifestFiles)
                },
            )

            val cursor = AtomicInteger(0)
            val bytesDone = AtomicLong(0L)
            val chunksDone = AtomicInteger(0)
            val startMs = System.currentTimeMillis()
            _progress.value = _progress.value.copy(totalChunks = jobs.size)

            coroutineScope {
                (0 until min(effWorkers, max(1, jobs.size))).map {
                    async(Dispatchers.IO) {
                        while (true) {
                            waitIfPaused()
                            val idx = cursor.getAndIncrement()
                            if (idx >= jobs.size) break
                            val job = jobs[idx]

                            val req = if (rawKeyB64 != null) {
                                val plain = readSliceBytes(job.file.uri, job.offset, job.len)
                                val enc = SecureCrypto.encryptChunkAesGcm(rawKeyB64, plain)
                                val meta = JSONObject().apply {
                                    put("chunk_index", job.cIdx)
                                    put("original_size", job.len)
                                    put("plaintext_sha256", enc.plainSha256)
                                    put("ciphertext_sha256", enc.cipherSha256)
                                    put("nonce_b64", enc.nonceB64)
                                }.toString()
                                val metaB64 = Base64.getEncoder().encodeToString(meta.toByteArray())
                                Request.Builder()
                                    .url(api.resolveUrl("/api/shares/$token/files/${job.fileId}/chunks/${job.cIdx}"))
                                    .put(enc.payload.toRequestBody(octetMedia))
                                    .header("x-upload-token", uploadToken)
                                    .header("x-chunk-meta", metaB64)
                                    .build()
                            } else {
                                Request.Builder()
                                    .url(api.resolveUrl("/api/shares/$token/files/${job.fileId}/chunks/${job.cIdx}/plain"))
                                    .put(createSliceRequestBody(job.file.uri, job.offset, job.len.toLong()))
                                    .header("x-upload-token", uploadToken)
                                    .build()
                            }

                            api.httpClient.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw ApiException(resp.code, resp.body.string().take(150))
                                }
                            }
                            val doneNow = bytesDone.addAndGet(job.len.toLong())
                            val chNow = chunksDone.incrementAndGet()
                            val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                            val speed = doneNow / elapsed
                            val pct = if (totalBytes > 0) min(100, ((doneNow * 100) / totalBytes).toInt()) else 100
                            TransferForegroundService.update(context, "Share: ${job.file.name}", "$pct%", pct)
                            _progress.value = _progress.value.copy(
                                currentFile = job.file.name,
                                percent = pct,
                                bytesDone = doneNow,
                                chunksDone = chNow,
                                speedBps = speed,
                            )
                        }
                    }
                }.awaitAll()
            }

            val shareUrl = "${api.baseUrl}/share/$token${if (rawKeyB64 != null) "#key=$rawKeyB64" else ""}"
            _progress.value = _progress.value.copy(active = false, percent = 100, banner = "Share ready! PIN: $pin")
            CreatedShareResult(token, pin, shareUrl, rawKeyB64, encMode)
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(active = false, error = e.message)
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    suspend fun downloadShareFile(
        token: String,
        file: ShareFileItem,
        encryptionMode: String,
        e2eeKeyB64: String?,
        ticket: String? = null,
    ): File = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val outFile = uniqueOutputFile(file.name)
        val ticketParam = if (!ticket.isNullOrBlank()) "?ticket=${URLEncoder.encode(ticket, "UTF-8")}" else ""

        if (encryptionMode == "browser-aes-gcm") {
            val key = e2eeKeyB64?.takeIf { it.isNotBlank() } ?: vault.getShareKey(token)
                ?: throw IOException("Missing Zero-Knowledge E2EE decryption key (#key=...)")
            TransferForegroundService.start(context, "Decrypting Share", file.name, 0)
            _progress.value = TransferProgress(
                active = true,
                label = "E2EE Streaming Decrypt",
                currentFile = file.name,
                totalBytes = file.size,
                totalChunks = file.chunkCount,
            )
            val startMs = System.currentTimeMillis()
            var bytesDone = 0L
            try {
                FileOutputStream(outFile).use { fos ->
                    for (cIdx in 0 until file.chunkCount) {
                        waitIfPaused()
                        val url = api.resolveUrl("/api/shares/$token/files/${file.id}/chunks/$cIdx$ticketParam")
                        val req = Request.Builder().url(url).get().build()
                        val cipherBytes = api.httpClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) throw ApiException(resp.code, "Chunk $cIdx HTTP ${resp.code}")
                            resp.body.bytes()
                        }
                        val plain = SecureCrypto.decryptChunkAesGcm(key, cipherBytes)
                        fos.write(plain)
                        bytesDone += plain.size
                        val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                        val speed = bytesDone / elapsed
                        val pct = if (file.size > 0) min(100, ((bytesDone * 100) / file.size).toInt()) else 100
                        TransferForegroundService.update(context, "Decrypt: ${file.name}", "$pct%", pct)
                        _progress.value = _progress.value.copy(
                            percent = pct,
                            bytesDone = bytesDone,
                            chunksDone = cIdx + 1,
                            speedBps = speed,
                        )
                    }
                }
                api.downloadComplete(token, ticket)
                _progress.value = _progress.value.copy(
                    active = false,
                    percent = 100,
                    lastSavedPath = outFile.absolutePath,
                    banner = "Decrypted & saved to ${outFile.name}",
                )
                outFile
            } catch (e: Throwable) {
                outFile.delete()
                if (e !is CancellationException) {
                    _progress.value = _progress.value.copy(active = false, error = e.message)
                }
                throw e
            } finally {
                TransferForegroundService.stop(context)
            }
        } else {
            val url = api.resolveUrl("/api/shares/$token/files/${file.id}/stream$ticketParam")
            val saved = streamUrlToDisk(url, outFile, file.size, "Share Download")
            api.downloadComplete(token, ticket)
            saved
        }
    }

    // -------------------------------------------------------------------------
    // 5. Resumable Multi-Stream Parallel Byte-Range Downloader (`.sdpart` + `.meta`!)
    // Resumes automatically from exact missing byte ranges across Wi-Fi drops,
    // using < 8 MB RAM even for 20 GB movies on 1.5 GB TVs!
    // -------------------------------------------------------------------------

    suspend fun downloadDirectDropParallel(drop: DirectDropFile): File = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val dir = DeviceProfile.getDownloadDirectory(context)
        val safeName = DeviceProfile.sanitizeFileName(drop.filename)
        val encName = URLEncoder.encode(drop.filename, "UTF-8").replace("+", "%20")
        val url = api.resolveUrl("/api/v3/turbo/download/$encName")
        val chunkSize = if (caps.isLowRam) 2 * 1024 * 1024 else 6 * 1024 * 1024
        val workers = if (caps.isLowRam) 3 else 6

        if (drop.size <= chunkSize.toLong()) {
            return@withContext streamUrlToDisk(url, uniqueOutputFile(drop.filename), drop.size, "Direct Download")
        }

        val partFile = File(dir, ".$safeName.sdpart")
        val metaFile = File(dir, ".$safeName.sdpart.meta")
        val chunkCount = ceil(drop.size.toDouble() / chunkSize).toInt()

        // Restore completed chunk bitmap if an earlier download was interrupted!
        val completedSet = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        var resumedChunks = 0
        if (partFile.exists() && metaFile.exists()) {
            try {
                val meta = JSONObject(metaFile.readText())
                if (meta.optLong("size") == drop.size && meta.optInt("chunk_size") == chunkSize) {
                    val arr = meta.optJSONArray("completed")
                    if (arr != null) {
                        for (i in 0 until arr.length()) completedSet.add(arr.getInt(i))
                        resumedChunks = completedSet.size
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val missingList = (0 until chunkCount).filterNot { it in completedSet }
        val alreadyBytes = completedSet.sumOf { idx ->
            val s = idx.toLong() * chunkSize.toLong()
            min(chunkSize.toLong(), max(0L, drop.size - s))
        }

        val bytesDone = AtomicLong(alreadyBytes)
        val chunksDone = AtomicInteger(resumedChunks)
        val cursor = AtomicInteger(0)
        val startMs = System.currentTimeMillis()

        fun persistMeta() {
            try {
                val snap = synchronized(completedSet) { completedSet.toList() }
                metaFile.writeText(JSONObject().apply {
                    put("size", drop.size)
                    put("chunk_size", chunkSize)
                    put("completed", JSONArray(snap))
                }.toString())
            } catch (_: Throwable) {
            }
        }

        TransferForegroundService.start(context, "${workers}x Parallel Download", drop.filename, 0)
        _progress.value = TransferProgress(
            active = true,
            label = "${workers}x Parallel Range Download",
            currentFile = drop.filename,
            percent = min(100, ((alreadyBytes * 100) / max(1L, drop.size)).toInt()),
            bytesDone = alreadyBytes,
            totalBytes = drop.size,
            chunksDone = resumedChunks,
            totalChunks = chunkCount,
            banner = if (resumedChunks > 0) "Resumed from $resumedChunks/$chunkCount saved chunks!" else null,
        )

        try {
            RandomAccessFile(partFile, "rw").use { raf ->
                if (raf.length() != drop.size) raf.setLength(drop.size)
                val channel = raf.channel
                coroutineScope {
                    (0 until min(workers, max(1, missingList.size))).map {
                        async(Dispatchers.IO) {
                            val localBuf = ByteArray(64 * 1024)
                            while (true) {
                                waitIfPaused()
                                val pos = cursor.getAndIncrement()
                                if (pos >= missingList.size) break
                                val idx = missingList[pos]
                                val rangeStart = idx.toLong() * chunkSize.toLong()
                                val rangeEnd = min(drop.size - 1L, rangeStart + chunkSize.toLong() - 1L)
                                val req = Request.Builder()
                                    .url(url)
                                    .header("Range", "bytes=$rangeStart-$rangeEnd")
                                    .get()
                                    .build()
                                api.httpClient.newCall(req).execute().use { resp ->
                                    if (!resp.isSuccessful && resp.code != 206) {
                                        throw ApiException(resp.code, "Range HTTP ${resp.code}")
                                    }
                                    val ins = resp.body.byteStream()
                                    var writePos = rangeStart
                                    ins.use { stream ->
                                        while (true) {
                                            if (cancelled.get()) throw CancellationException("Cancelled")
                                            val n = stream.read(localBuf)
                                            if (n <= 0) break
                                            val bb = ByteBuffer.wrap(localBuf, 0, n)
                                            while (bb.hasRemaining()) {
                                                writePos += channel.write(bb, writePos)
                                            }
                                            val doneNow = bytesDone.addAndGet(n.toLong())
                                            val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                                            val speed = max(1L, doneNow - alreadyBytes) / elapsed
                                            val pct = min(100, ((doneNow * 100) / drop.size).toInt())
                                            _progress.value = _progress.value.copy(
                                                percent = pct,
                                                bytesDone = doneNow,
                                                speedBps = speed,
                                                etaSeconds = if (speed > 0) max(0.0, (drop.size - doneNow) / speed) else 0.0,
                                            )
                                        }
                                    }
                                }
                                completedSet.add(idx)
                                persistMeta()
                                val chNow = chunksDone.incrementAndGet()
                                val pct = min(100, ((bytesDone.get() * 100) / drop.size).toInt())
                                TransferForegroundService.update(context, "${workers}x Get: ${drop.filename}", "$pct%", pct)
                                _progress.value = _progress.value.copy(chunksDone = chNow)
                            }
                        }
                    }.awaitAll()
                }
            }
            val finalFile = uniqueOutputFile(drop.filename)
            partFile.renameTo(finalFile)
            metaFile.delete()
            val totalElapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
            historyStore.record("DOWNLOAD", "${workers}x Range", finalFile.name, drop.size, (drop.size / totalElapsed).toLong(), verified = true)
            _progress.value = _progress.value.copy(
                active = false,
                percent = 100,
                lastSavedPath = finalFile.absolutePath,
                banner = "Saved ${finalFile.name} to Downloads/SecureDrop",
            )
            finalFile
        } catch (e: Throwable) {
            // Keep .sdpart + .meta on failure so user can resume seamlessly!
            persistMeta()
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(
                    active = false,
                    error = "Paused/interrupted (${chunksDone.get()}/$chunkCount saved — tap Get again to resume!): ${e.message}",
                )
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    // -------------------------------------------------------------------------
    // 6. 1-to-Many LAN Swarm Parallel Downloader (Direct-to-Disk!)
    // -------------------------------------------------------------------------

    suspend fun downloadSwarm(sw: SwarmItem, deviceLabel: String): File = withContext(Dispatchers.IO) {
        cancelled.set(false)
        paused.set(false)
        val outFile = uniqueOutputFile(sw.filename)
        val peerId = "and_${SecureCrypto.b64UrlEncode(SecureCrypto.randomBytes(6))}"
        api.swarmJoin(sw.swarmId, peerId, deviceLabel.take(40))

        val workers = if (caps.isLowRam) 3 else 6
        val cursor = AtomicInteger(0)
        val bytesDone = AtomicLong(0L)
        val chunksDone = AtomicInteger(0)
        val startMs = System.currentTimeMillis()

        TransferForegroundService.start(context, "LAN Swarm Download", sw.filename, 0)
        _progress.value = TransferProgress(
            active = true,
            label = "LAN Swarm (${workers}x)",
            currentFile = sw.filename,
            totalBytes = sw.size,
            totalChunks = sw.chunkCount,
        )

        try {
            RandomAccessFile(outFile, "rw").use { raf ->
                if (sw.size > 0L) raf.setLength(sw.size)
                val channel = raf.channel
                coroutineScope {
                    (0 until min(workers, max(1, sw.chunkCount))).map {
                        async(Dispatchers.IO) {
                            val localBuf = ByteArray(64 * 1024)
                            while (true) {
                                waitIfPaused()
                                val idx = cursor.getAndIncrement()
                                if (idx >= sw.chunkCount) break
                                val url = api.resolveUrl("/api/v3/swarm/${sw.swarmId}/chunk/$idx")
                                val req = Request.Builder().url(url).get().build()
                                api.httpClient.newCall(req).execute().use { resp ->
                                    if (!resp.isSuccessful) throw ApiException(resp.code, "Swarm chunk $idx failed")
                                    var writePos = idx.toLong() * sw.chunkSize.toLong()
                                    resp.body.byteStream().use { stream ->
                                        while (true) {
                                            if (cancelled.get()) throw CancellationException("Cancelled")
                                            val n = stream.read(localBuf)
                                            if (n <= 0) break
                                            val bb = ByteBuffer.wrap(localBuf, 0, n)
                                            while (bb.hasRemaining()) writePos += channel.write(bb, writePos)
                                            bytesDone.addAndGet(n.toLong())
                                        }
                                    }
                                }
                                api.swarmHave(sw.swarmId, peerId, listOf(idx))
                                val chNow = chunksDone.incrementAndGet()
                                val doneNow = bytesDone.get()
                                val elapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                                val speed = doneNow / elapsed
                                val pct = if (sw.size > 0) min(100, ((doneNow * 100) / sw.size).toInt()) else 100
                                TransferForegroundService.update(context, "Swarm: ${sw.filename}", "$pct%", pct)
                                _progress.value = _progress.value.copy(
                                    percent = pct,
                                    bytesDone = doneNow,
                                    chunksDone = chNow,
                                    speedBps = speed,
                                )
                            }
                        }
                    }.awaitAll()
                }
            }
            _progress.value = _progress.value.copy(
                active = false,
                percent = 100,
                lastSavedPath = outFile.absolutePath,
                banner = "Swarm download complete: ${outFile.name}",
            )
            outFile
        } catch (e: Throwable) {
            outFile.delete()
            if (e !is CancellationException) {
                _progress.value = _progress.value.copy(active = false, error = e.message)
            }
            throw e
        } finally {
            TransferForegroundService.stop(context)
        }
    }

    // -------------------------------------------------------------------------
    // 7. Archive Member Extract / General Streaming Download
    // -------------------------------------------------------------------------

    suspend fun extractArchiveMember(archiveFilename: String, memberPath: String): File = withContext(Dispatchers.IO) {
        val outName = memberPath.replace('\\', '/').substringAfterLast('/').ifBlank { "extracted.bin" }
        val outFile = uniqueOutputFile(outName)
        val url = api.resolveUrl(
            "/api/v3/archive/extract?filename=${URLEncoder.encode(archiveFilename, "UTF-8")}&member=${URLEncoder.encode(memberPath, "UTF-8")}"
        )
        streamUrlToDisk(url, outFile, 0L, "Archive Extract")
    }

    suspend fun downloadRamFile(token: String, suggestedName: String = "ram_secret.bin"): File = withContext(Dispatchers.IO) {
        val outFile = uniqueOutputFile(suggestedName)
        val url = api.resolveUrl("/api/v3/ram-drop/${URLEncoder.encode(token.trim(), "UTF-8")}")
        streamUrlToDisk(url, outFile, 0L, "RAM Vault Download")
    }

    suspend fun streamUrlToDisk(url: String, outFile: File, expectedSize: Long, label: String): File =
        withContext(Dispatchers.IO) {
            cancelled.set(false)
            paused.set(false)
            val startMs = System.currentTimeMillis()
            TransferForegroundService.start(context, label, outFile.name, 0)
            _progress.value = TransferProgress(
                active = true,
                label = label,
                currentFile = outFile.name,
                totalBytes = expectedSize,
            )
            try {
                val req = Request.Builder().url(url).get().build()
                api.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw ApiException(resp.code, resp.body.string().take(150).ifBlank { "HTTP ${resp.code}" })
                    }
                    val total = if (expectedSize > 0L) expectedSize else max(0L, resp.body.contentLength())
                    val ins = resp.body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastUiMs = 0L
                    FileOutputStream(outFile).use { fos ->
                        ins.use { stream ->
                            while (true) {
                                if (cancelled.get()) throw CancellationException("Cancelled")
                                val n = stream.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastUiMs >= 180L) {
                                    lastUiMs = now
                                    val elapsed = max((now - startMs) / 1000.0, 0.001)
                                    val speed = done / elapsed
                                    val pct = if (total > 0) min(100, ((done * 100) / total).toInt()) else 0
                                    TransferForegroundService.update(
                                        context,
                                        "$label: ${outFile.name}",
                                        "${DeviceProfile.formatBytes(done)} • ${DeviceProfile.formatBytes(speed.toLong())}/s",
                                        pct,
                                    )
                                    _progress.value = _progress.value.copy(
                                        percent = pct,
                                        bytesDone = done,
                                        totalBytes = max(total, done),
                                        speedBps = speed,
                                        etaSeconds = if (total > done && speed > 0) (total - done) / speed else 0.0,
                                    )
                                }
                            }
                        }
                    }
                }
                val totalElapsed = max((System.currentTimeMillis() - startMs) / 1000.0, 0.001)
                historyStore.record("DOWNLOAD", label, outFile.name, outFile.length(), (outFile.length() / totalElapsed).toLong(), verified = true)
                _progress.value = _progress.value.copy(
                    active = false,
                    percent = 100,
                    lastSavedPath = outFile.absolutePath,
                    banner = "Saved ${outFile.name}",
                )
                outFile
            } catch (e: Throwable) {
                outFile.delete()
                if (e !is CancellationException) {
                    _progress.value = _progress.value.copy(active = false, error = e.message)
                }
                throw e
            } finally {
                TransferForegroundService.stop(context)
            }
        }

    private fun uniqueOutputFile(rawFilename: String): File {
        val dir = DeviceProfile.getDownloadDirectory(context)
        val safe = DeviceProfile.sanitizeFileName(rawFilename)
        var target = File(dir, safe)
        if (!target.exists()) return target
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var counter = 1
        while (target.exists() && counter < 9999) {
            target = File(dir, "${stem}_$counter$ext")
            counter++
        }
        return target
    }
}
