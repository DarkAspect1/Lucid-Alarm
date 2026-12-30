package com.lucid.alarm.receiver

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lucid.alarm.R
import com.lucid.alarm.TimerRingingActivity
import com.lucid.alarm.service.TimerService
import com.lucid.alarm.ui.NowBarFormatting

class TimerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TIMER_EXPIRED) return

        val timerId = intent.getLongExtra(TimerService.EXTRA_TIMER_ID, 0L)
        val label = intent.getStringExtra(TimerService.EXTRA_LABEL).orEmpty()
        val totalSeconds = intent.getIntExtra(TimerService.EXTRA_TOTAL_SECONDS, 0)

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Lucid:TimerReceiverWakeLock"
        ).apply { setReferenceCounted(false) }
        wakeLock.acquire(15_000L)

        try {
            val serviceIntent = Intent(context, TimerService::class.java).apply {
                action = TimerService.ACTION_TIMER_EXPIRED
                putExtra(TimerService.EXTRA_TIMER_ID, timerId)
                putExtra(TimerService.EXTRA_LABEL, label)
                putExtra(TimerService.EXTRA_TOTAL_SECONDS, totalSeconds)
            }
            try {
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start TimerService on expiration; posting fallback", e)
                postFallbackRingingNotification(context, timerId, label, totalSeconds)
            }
        } finally {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    private fun postFallbackRingingNotification(
        context: Context,
        timerId: Long,
        label: String,
        totalSeconds: Int
    ) {
        val canPost = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        if (!canPost) return

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val fullScreenIntent = Intent(context, TimerRingingActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(TimerService.EXTRA_TIMER_ID, timerId)
            putExtra(TimerService.EXTRA_LABEL, label)
            putExtra(TimerService.EXTRA_TOTAL_SECONDS, totalSeconds)
        }
        val fullScreenPi = PendingIntent.getActivity(
            context,
            FALLBACK_RINGING_REQUEST,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val durationText = NowBarFormatting.durationShort(totalSeconds * 1000L, context)
        val subtitle = if (label.isNotBlank()) {
            "$label \u2022 ${context.getString(R.string.timer_times_up)} ($durationText)"
        } else {
            "${context.getString(R.string.timer_times_up)} ($durationText)"
        }

        val notification = NotificationCompat.Builder(context, TimerService.RING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nowbar)
            .setContentTitle(if (label.isNotBlank()) label else NowBarFormatting.timerTime(0))
            .setContentText(subtitle)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(false)
            .setShowWhen(false)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .build()

        notificationManager.notify(TimerService.NOTIFICATION_ID, notification)
    }

    companion object {
        private const val TAG = "TimerReceiver"
        const val ACTION_TIMER_EXPIRED = "com.lucid.alarm.timer.EXPIRED"
        private const val FALLBACK_RINGING_REQUEST = 9210
    }
}
