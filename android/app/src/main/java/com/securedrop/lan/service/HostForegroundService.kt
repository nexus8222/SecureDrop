package com.securedrop.lan.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.securedrop.lan.MainActivity
import com.securedrop.lan.SecureDropApplication

class HostForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? SecureDropApplication
        if (intent?.action == ACTION_STOP) {
            app?.embeddedHost?.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val url = app?.embeddedHost?.start(8088) ?: "Offline"
        ensureChannel()
        val notif = buildNotification(url)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        (application as? SecureDropApplication)?.embeddedHost?.stop()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Serverless LAN Micro-Host", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(url: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 11, Intent(this, HostForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SecureDrop Micro-Host Active")
            .setContentText("Receiving direct drops at $url")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Host", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "securedrop_micro_host"
        private const val NOTIF_ID = 3201
        private const val ACTION_START = "com.securedrop.lan.HOST_START"
        private const val ACTION_STOP = "com.securedrop.lan.HOST_STOP"

        fun start(context: Context) {
            try {
                context.applicationContext.startForegroundService(
                    Intent(context.applicationContext, HostForegroundService::class.java).setAction(ACTION_START)
                )
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            try {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, HostForegroundService::class.java)
                )
            } catch (_: Throwable) {
            }
        }
    }
}
