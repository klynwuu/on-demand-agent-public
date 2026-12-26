package dev.r1reborn.agent0.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R

/** Notification channels: the ongoing recording, new bot replies, and recordings that stopped on their own. */
class Notifier(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    private val texts: Context get() = App.get(context).texts

    /** Also called after a language switch: re-creating a channel only renames it. */
    fun createChannels() {
        val t = texts
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECORDING, t.getString(R.string.channel_recording), NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_REPLIES, t.getString(R.string.channel_replies), NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, t.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH).apply {
                description = t.getString(R.string.channel_alerts_description)
                enableVibration(true)
            },
        )
    }

    /** A bot replied while the chat was not on screen. */
    fun newReplies(count: Int) {
        if (count <= 0) return
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(
            context, 3, Intent(context, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL_REPLIES)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(texts.getString(R.string.new_replies_title, App.get(context).settings.currentBotName()))
            .setContentText(texts.getString(R.string.new_replies_text, count))
            .setNumber(count)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(REPLIES_ID, n)
    }

    fun clearReplies() = nm.cancel(REPLIES_ID)

    companion object {
        const val CHANNEL_RECORDING = "recording"
        const val CHANNEL_REPLIES = "replies"
        const val CHANNEL_ALERTS = "alerts"
        const val RECORDING_ID = 1
        const val REPLIES_ID = 2
        const val ALERT_ID = 3
    }
}
