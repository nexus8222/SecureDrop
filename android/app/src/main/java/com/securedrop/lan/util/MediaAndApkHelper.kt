package com.securedrop.lan.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.FileProvider
import com.securedrop.lan.server.TvRemoteCommand
import java.io.File
import java.util.Locale

object MediaAndApkHelper {

    /**
     * Direct Media Streaming WITHOUT downloading! Launches VLC / Kodi / MX / Nova / TV Player
     * directly against the HTTP Range stream URL (0 MB local TV storage used).
     */
    fun streamUrlInExternalPlayer(context: Context, streamUrl: String, mime: String? = null): Boolean {
        return try {
            val effectiveMime = when {
                !mime.isNullOrBlank() && mime != "application/octet-stream" -> mime
                streamUrl.endsWith(".mp4", true) || streamUrl.endsWith(".mkv", true) || streamUrl.endsWith(".webm", true) -> "video/*"
                streamUrl.endsWith(".mp3", true) || streamUrl.endsWith(".flac", true) || streamUrl.endsWith(".aac", true) -> "audio/*"
                streamUrl.endsWith(".jpg", true) || streamUrl.endsWith(".jpeg", true) || streamUrl.endsWith(".png", true) -> "image/*"
                else -> "video/*"
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), effectiveMime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Stream with Media Player").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 1-Click APK Sideloader for Android Phone & Android TV (API 28–37 safe).
     */
    fun installApk(context: Context, apkFile: File): String {
        if (!apkFile.exists()) return "APK file not found"
        return try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                return "Enable 'Install unknown apps' for SecureDrop, then tap Install APK again."
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Launched installer for ${apkFile.name}"
        } catch (e: Throwable) {
            "APK install failed: ${e.message}"
        }
    }

    /**
     * Auto-Expiring Received Files Cleaner for low-storage Android TVs.
     * Returns number of expired files deleted.
     */
    fun sweepExpiredDownloads(context: Context, maxAgeHours: Int): Int {
        if (maxAgeHours <= 0) return 0
        val cutoffMs = System.currentTimeMillis() - (maxAgeHours.toLong() * 3600L * 1000L)
        val dir = DeviceProfile.getDownloadDirectory(context)
        var deleted = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.endsWith(".sdpart") && f.lastModified() in 1 until cutoffMs) {
                if (f.delete()) deleted++
            }
        }
        return deleted
    }

    /**
     * Executes incoming TV Remote & Keyboard commands sent from a Phone or Browser!
     */
    fun executeTvRemoteAction(context: Context, cmd: TvRemoteCommand): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return when (cmd.action.lowercase(Locale.US)) {
            "clipboard", "text" -> {
                if (cmd.text.isNotBlank()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TV Remote", cmd.text))
                    "Copied from ${cmd.from}: ${cmd.text.take(40)}"
                } else "Empty text ignored"
            }
            "open_url" -> {
                val target = cmd.url.ifBlank { cmd.text }.trim()
                if (target.startsWith("http://") || target.startsWith("https://")) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "Opened URL on TV"
                    } catch (_: Throwable) {
                        "No browser on TV to open URL"
                    }
                } else "Invalid URL"
            }
            "cast_media" -> {
                val mediaUrl = cmd.url.ifBlank { cmd.text }.trim()
                if (streamUrlInExternalPlayer(context, mediaUrl)) "Casting media on TV!" else "Could not open media player"
            }
            "vol_up" -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Volume Up"
            }
            "vol_down" -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Volume Down"
            }
            "mute" -> {
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                "Toggled Mute"
            }
            "play_pause" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                "Play / Pause"
            }
            "next" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
                "Next Track"
            }
            "prev" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "Previous Track"
            }
            else -> "Received: ${cmd.action}"
        }
    }

    private fun dispatchMediaKey(am: AudioManager?, keyCode: Int) {
        if (am == null) return
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
    }
}
