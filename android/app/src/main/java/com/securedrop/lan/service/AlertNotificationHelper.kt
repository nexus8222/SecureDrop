package com.securedrop.lan.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.securedrop.lan.MainActivity
import com.securedrop.lan.R
import com.securedrop.lan.SecureDropApplication
import kotlinx.coroutines.launch

object AlertNotificationHelper {
    private const val CHANNEL_ID = "securedrop_alerts"

    private fun ensureChannel(context: Context): NotificationManager {
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.channel_alerts_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.channel_alerts_desc)
                }
            )
        }
        return nm
    }

    fun notifyClipboardPush(context: Context, from: String, text: String) {
        try {
            val nm = ensureChannel(context)
            val copyIntent = PendingIntent.getBroadcast(
                context,
                text.hashCode(),
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_COPY_CLIPBOARD
                    putExtra(NotificationActionReceiver.EXTRA_TEXT, text)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val openIntent = PendingIntent.getActivity(
                context, 21, Intent(context, MainActivity::class.java).putExtra("open_tab", "SOCIAL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Clipboard from $from")
                .setContentText(text.take(120))
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .addAction(android.R.drawable.ic_menu_set_as, "Copy Now", copyIntent)
                .build()
            nm.notify(4100 + (System.currentTimeMillis() % 100).toInt(), notif)
        } catch (_: Throwable) {
        }
    }

    fun notifyPipeOffer(context: Context, pipeId: String, from: String, filename: String, sizeLabel: String) {
        try {
            val nm = ensureChannel(context)
            val openIntent = PendingIntent.getActivity(
                context, 22, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val declineIntent = PendingIntent.getBroadcast(
                context,
                pipeId.hashCode(),
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_DECLINE_PIPE
                    putExtra(NotificationActionReceiver.EXTRA_PIPE_ID, pipeId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Incoming Stream from $from")
                .setContentText("$filename ($sizeLabel)")
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .addAction(android.R.drawable.ic_menu_save, "Open to Accept", openIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", declineIntent)
                .build()
            nm.notify(4200, notif)
        } catch (_: Throwable) {
        }
    }

    fun notifyChat(context: Context, title: String, body: String) {
        try {
            val nm = ensureChannel(context)
            val openIntent = PendingIntent.getActivity(
                context, 23, Intent(context, MainActivity::class.java).putExtra("open_tab", "SOCIAL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentTitle(title)
                .setContentText(body.take(140))
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            nm.notify(4300 + (title.hashCode() and 0x3F), notif)
        } catch (_: Throwable) {
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_COPY_CLIPBOARD -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: return
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SecureDrop", text))
            }
            ACTION_DECLINE_PIPE -> {
                val pipeId = intent.getStringExtra(EXTRA_PIPE_ID) ?: return
                val app = context.applicationContext as? SecureDropApplication ?: return
                app.wsClient.clearIncomingPipeOffer()
                app.appScope.launch {
                    try {
                        app.api.pipeReject(pipeId)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_COPY_CLIPBOARD = "com.securedrop.lan.ACTION_COPY_CLIPBOARD"
        const val ACTION_DECLINE_PIPE = "com.securedrop.lan.ACTION_DECLINE_PIPE"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PIPE_ID = "pipe_id"
    }
}
