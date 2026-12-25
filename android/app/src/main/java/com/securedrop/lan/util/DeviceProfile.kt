package com.securedrop.lan.util

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

data class DeviceCapabilities(
    val isTelevision: Boolean,
    val isLowRam: Boolean,
    val totalRamMb: Long,
    val heapLimitMb: Long,
    val hasCamera: Boolean,
    val hasTouchscreen: Boolean,
    val apiLevel: Int,
    val recommendedChunkBytes: Int,
    val recommendedStreams: Int,
    val recommendedScanConcurrency: Int,
    val deviceLabel: String,
)

object DeviceProfile {
    fun detect(context: Context): DeviceCapabilities {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val heapLimitMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        val memoryClassMb = am.memoryClass

        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isUiTv = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val pm = context.packageManager
        val hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature("android.software.leanback_only")
        val hasTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        val hasCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        val isTelevision = isUiTv || pm.hasSystemFeature("android.software.leanback_only") || (hasLeanback && !hasTouch)

        // Treat <= 2.1 GB RAM boxes (like 1.5 GB Android 9 TVs) or <= 192 MB Java heap as Low-RAM
        val isLowRam = am.isLowRamDevice || totalRamMb <= 2150L || memoryClassMb <= 192 || heapLimitMb <= 192L

        val chunkBytes = if (isLowRam) 2 * 1024 * 1024 else 8 * 1024 * 1024
        val streams = if (isLowRam) 3 else 6
        val scanConc = if (isLowRam) 16 else 40

        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val form = if (isTelevision) "Android TV" else "Android"
        return DeviceCapabilities(
            isTelevision = isTelevision,
            isLowRam = isLowRam,
            totalRamMb = totalRamMb,
            heapLimitMb = heapLimitMb,
            hasCamera = hasCamera,
            hasTouchscreen = hasTouch,
            apiLevel = Build.VERSION.SDK_INT,
            recommendedChunkBytes = chunkBytes,
            recommendedStreams = streams,
            recommendedScanConcurrency = scanConc,
            deviceLabel = "$model ($form ${Build.VERSION.RELEASE})",
        )
    }

    fun currentHeapUsedMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val idx = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, units.lastIndex)
        val value = bytes / 1024.0.pow(idx.toDouble())
        return if (idx == 0) "${bytes} B" else String.format(Locale.US, "%.1f %s", value, units[idx])
    }

    fun formatEta(seconds: Double): String {
        if (!seconds.isFinite() || seconds <= 0.0) return "< 1s"
        val total = seconds.toLong()
        return when {
            total < 60 -> "${total}s"
            total < 3600 -> "${total / 60}m ${total % 60}s"
            else -> "${total / 3600}h ${(total % 3600) / 60}m"
        }
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/').trim()
        val cleaned = base.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
        return cleaned.take(180).ifBlank { "securedrop_${System.currentTimeMillis()}.bin" }
    }

    fun getDownloadDirectory(context: Context): File {
        // Android 9 (API 28) & below can write public Downloads/SecureDrop when permission is granted;
        // fallback cleanly to app-scoped external Downloads dir (no permission ever required).
        val publicDir = try {
            val d = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SecureDrop"
            )
            if ((d.exists() || d.mkdirs()) && d.canWrite()) d else null
        } catch (_: Throwable) {
            null
        }
        if (publicDir != null) return publicDir

        val appDownloads = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "SecureDrop"
        )
        appDownloads.mkdirs()
        return appDownloads
    }

    fun openFileInExternalApp(context: Context, file: File): Boolean {
        return try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val ext = file.extension.lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Open ${file.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }
}
