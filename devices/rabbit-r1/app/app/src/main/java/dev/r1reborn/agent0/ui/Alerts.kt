package dev.r1reborn.agent0.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import android.widget.Toast
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R

/**
 * A recording that stopped without being asked to (microphone gone for good, disk nearly full,
 * length limit). The user may be in a meeting with the screen off, so it is said three ways:
 * vibration, a short tone and a high-priority notification. Never silently.
 */
class Alerts(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

    fun recordingStopped(text: String, savedItemId: String?) {
        notify(text, savedItemId)
        vibrate()
        tone()
        main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    private fun notify(text: String, savedItemId: String?) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val target = if (savedItemId != null) {
            Intent(context, StatusActivity::class.java).putExtra(StatusActivity.EXTRA_ITEM, savedItemId)
        } else {
            Intent(context, HomeActivity::class.java)
        }
        val open = PendingIntent.getActivity(
            context, 4, target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, Notifier.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(App.get(context).texts.getString(R.string.alert_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(Notifier.ALERT_ID, n)
    }

    private fun vibrate() {
        try {
            val v = context.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
            if (!v.hasVibrator()) return
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 600), -1))
        } catch (e: Exception) {
            Log.w("agent0", "vibration failed", e)
        }
    }

    private fun tone() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1_200)
            main.postDelayed({ tg.release() }, 1_600)
        } catch (e: Exception) {
            Log.w("agent0", "alert tone failed", e)
        }
    }
}
