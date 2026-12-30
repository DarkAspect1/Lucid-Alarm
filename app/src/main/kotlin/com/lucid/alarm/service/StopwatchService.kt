package com.lucid.alarm.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.lucid.alarm.R
import com.lucid.alarm.data.prefs.AccentColor
import com.lucid.alarm.data.prefs.SettingsDataStore
import com.lucid.alarm.ui.NowBarFormatting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StopwatchService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var isForeground = false
    private var activeChannelId: String = CHANNEL_ID

    private lateinit var nowBar: NowBarNotification
    private lateinit var settings: SettingsDataStore

    @Volatile
    private var preferences = SettingsDataStore.NowBarPreferences(
        accentArgb = AccentColor.DEFAULT.argb.toInt(),
        is24Hour = false,
        removeLeadingZero = true
    )

    override fun onCreate() {
        super.onCreate()
        nowBar = NowBarNotification(this)
        settings = SettingsDataStore(applicationContext)
        activeChannelId = nowBar.ensureChannel(
            CHANNEL_ID,
            getString(R.string.now_bar_channel_stopwatch),
            getString(R.string.now_bar_channel_stopwatch_description)
        )
        scope.launch { preferences = settings.currentNowBarPreferences() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        if (action == ACTION_NOTIFICATION_DISMISSED) {
            TimerStopwatchManager.stopwatchNotificationDismissedByUser = true
            return if (TimerStopwatchManager.stopwatch.value.hasSession) START_STICKY else START_NOT_STICKY
        }

        // Sanitize stale or corrupted stopwatch state before posting
        sanitizeStopwatchState()

        val isNewUserStart = action == ACTION_START || action == ACTION_RESUME
        if (isNewUserStart) {
            TimerStopwatchManager.stopwatchNotificationDismissedByUser = false
            cancelStaleNotification()
        }

        when (action) {
            ACTION_START -> startStopwatch()
            ACTION_STOP -> stopStopwatch()
            ACTION_RESUME -> resumeStopwatch()
            ACTION_LAP -> recordLap()
            ACTION_CANCEL -> {
                TimerStopwatchManager.stopwatchNotificationDismissedByUser = false
                TimerStopwatchManager.setStopwatch(
                    running = false,
                    startRealtime = 0L,
                    elapsedMillis = 0L,
                    laps = emptyList()
                )
            }
            else -> {
                if (!TimerStopwatchManager.stopwatch.value.hasSession) {
                    shutdown()
                    return START_NOT_STICKY
                }
            }
        }

        if (!TimerStopwatchManager.stopwatch.value.hasSession) {
            shutdown()
            return START_NOT_STICKY
        }

        // Ensure foreground contract on service entry, and only update notification on actual state transitions
        if (!isForeground) {
            promoteToForeground(buildNotification(preferences))
        }
        if (!TimerStopwatchManager.stopwatchNotificationDismissedByUser) {
            scope.launch { postTransitionNotification() }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isForeground = false
        scope.cancel()
        super.onDestroy()
    }

    private fun sanitizeStopwatchState() {
        val state = TimerStopwatchManager.stopwatch.value
        if (state.running && state.startRealtime <= 0L) {
            TimerStopwatchManager.setStopwatch(
                running = false,
                startRealtime = 0L,
                elapsedMillis = state.elapsedMillis.coerceAtLeast(0L),
                laps = state.laps
            )
        }
    }

    private fun startStopwatch() {
        val state = TimerStopwatchManager.stopwatch.value
        if (state.running) return
        val elapsed = state.elapsedMillis.coerceAtLeast(0L)
        val base = SystemClock.elapsedRealtime() - elapsed
        TimerStopwatchManager.setStopwatch(
            running = true,
            startRealtime = base,
            elapsedMillis = elapsed,
            laps = state.laps
        )
    }

    private fun stopStopwatch() {
        val state = TimerStopwatchManager.stopwatch.value
        if (!state.running) return
        val elapsed = state.liveMillis.coerceAtLeast(0L)
        TimerStopwatchManager.setStopwatch(
            running = false,
            startRealtime = 0L,
            elapsedMillis = elapsed,
            laps = state.laps
        )
    }

    private fun resumeStopwatch() {
        val state = TimerStopwatchManager.stopwatch.value
        if (state.running || state.elapsedMillis <= 0L) return
        val elapsed = state.elapsedMillis.coerceAtLeast(0L)
        TimerStopwatchManager.setStopwatch(
            running = true,
            startRealtime = SystemClock.elapsedRealtime() - elapsed,
            elapsedMillis = elapsed,
            laps = state.laps
        )
    }

    private fun recordLap() {
        val state = TimerStopwatchManager.stopwatch.value
        if (!state.running) return
        TimerStopwatchManager.addStopwatchLap(state.liveMillis.coerceAtLeast(0L))
    }

    private fun cancelStaleNotification() {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        }
    }

    private suspend fun postTransitionNotification() {
        if (!TimerStopwatchManager.stopwatch.value.hasSession) return
        if (TimerStopwatchManager.stopwatchNotificationDismissedByUser) return

        activeChannelId = nowBar.ensureChannel(
            CHANNEL_ID,
            getString(R.string.now_bar_channel_stopwatch),
            getString(R.string.now_bar_channel_stopwatch_description)
        )
        preferences = settings.currentNowBarPreferences()
        val notification = buildNotification(preferences)
        withContext(Dispatchers.Main) {
            if (!TimerStopwatchManager.stopwatch.value.hasSession) return@withContext
            if (TimerStopwatchManager.stopwatchNotificationDismissedByUser) return@withContext
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                if (!isForeground) {
                    promoteToForeground(notification)
                } else {
                    manager.notify(NOTIFICATION_ID, notification)
                }
                nowBar.logPromotionDiagnostics(TAG, notification, NOTIFICATION_ID, activeChannelId)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to post stopwatch notification", e)
            }
        }
    }

    private fun promoteToForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
            nowBar.logPromotionDiagnostics(TAG, notification, NOTIFICATION_ID, activeChannelId)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to enter the foreground", e)
            isForeground = false
            stopSelf()
        }
    }

    private fun shutdown() {
        cancelStaleNotification()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        isForeground = false
        stopSelf()
    }

    private fun buildNotification(preferences: SettingsDataStore.NowBarPreferences): Notification {
        val state = TimerStopwatchManager.stopwatch.value
        val accent = preferences.accentArgb

        val elapsedMs = state.liveMillis.coerceAtLeast(0L)
        val timeText = NowBarFormatting.stopwatchTime(elapsedMs)
        val subtitle = NowBarFormatting.stopwatchSubtitle(
            lapCount = state.laps.size,
            latestLapSplit = state.latestLapSplit,
            context = this
        )

        val leftIcon: Int
        val leftLabel: String
        val leftAction: String
        val rightIcon: Int
        val rightLabel: String
        val rightAction: String
        if (state.running) {
            leftIcon = R.drawable.ic_action_lap
            leftLabel = getString(R.string.action_lap)
            leftAction = ACTION_LAP
            rightIcon = R.drawable.ic_action_pause
            rightLabel = getString(R.string.action_stop)
            rightAction = ACTION_STOP
        } else {
            leftIcon = R.drawable.ic_action_close
            leftLabel = getString(R.string.action_cancel)
            leftAction = ACTION_CANCEL
            rightIcon = R.drawable.ic_action_play
            rightLabel = getString(R.string.action_resume)
            rightAction = ACTION_RESUME
        }

        val badgeIcon = nowBar.largeIcon(NowBarNotification.Kind.STOPWATCH, accent, preferences.isDark)

        val builder = NotificationCompat.Builder(this, activeChannelId)
            .setSmallIcon(R.drawable.ic_stat_nowbar)
            .setContentTitle(getString(R.string.tab_stopwatch))
            .setContentText(timeText)
            .setSubText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(timeText).setSummaryText(subtitle))
            .setLargeIcon(badgeIcon)
            .setContentIntent(nowBar.openAppPendingIntent(NowBarNotification.INITIAL_TAB_STOPWATCH))
            .setDeleteIntent(
                nowBar.actionPendingIntent(
                    ACTION_NOTIFICATION_DISMISSED,
                    NowBarNotification.TARGET_STOPWATCH,
                    NowBarNotification.DELETE_STOPWATCH_REQUEST
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(accent)
            .addAction(
                buildNotificationAction(
                    this,
                    leftIcon,
                    leftLabel,
                    nowBar.actionPendingIntent(
                        leftAction,
                        NowBarNotification.TARGET_STOPWATCH,
                        NowBarNotification.LEFT_STOPWATCH_REQUEST
                    )
                )
            )
            .addAction(
                buildNotificationAction(
                    this,
                    rightIcon,
                    rightLabel,
                    nowBar.actionPendingIntent(
                        rightAction,
                        NowBarNotification.TARGET_STOPWATCH,
                        NowBarNotification.RIGHT_STOPWATCH_REQUEST
                    )
                )
            )

        val pausedChipLabel: String?
        if (state.running) {
            val startBaseMs = (System.currentTimeMillis() - elapsedMs).coerceAtLeast(0L)
            builder.setWhen(startBaseMs)
            builder.setUsesChronometer(true)
            builder.setChronometerCountDown(false)
            builder.setShowWhen(true)
            pausedChipLabel = null
        } else {
            builder.setUsesChronometer(false)
            builder.setShowWhen(false)
            pausedChipLabel = getString(R.string.now_bar_paused_chip)
        }

        builder.addExtras(
            nowBar.buildLiveUpdateExtras(
                formattedTime = timeText,
                subtitleText = subtitle,
                accentColorInt = accent,
                badgeBitmap = badgeIcon,
                pausedChipText = pausedChipLabel
            )
        )
        return builder.build()
    }

    private fun buildNotificationAction(
        context: Context,
        @DrawableRes iconRes: Int,
        title: String,
        pendingIntent: PendingIntent
    ): NotificationCompat.Action =
        NotificationCompat.Action.Builder(
            IconCompat.createWithResource(context, iconRes),
            title,
            pendingIntent
        )
            .setShowsUserInterface(false)
            .build()

    companion object {
        private const val TAG = "StopwatchService"

        const val NOTIFICATION_ID = 42002
        const val CHANNEL_ID = "lucid_stopwatch_nowbar"

        const val ACTION_START = "com.lucid.alarm.stopwatch.START"
        const val ACTION_STOP = "com.lucid.alarm.stopwatch.STOP"
        const val ACTION_RESUME = "com.lucid.alarm.stopwatch.RESUME"
        const val ACTION_LAP = "com.lucid.alarm.stopwatch.LAP"
        const val ACTION_CANCEL = "com.lucid.alarm.stopwatch.CANCEL"
        const val ACTION_NOTIFICATION_DISMISSED = "com.lucid.alarm.stopwatch.NOTIFICATION_DISMISSED"

        fun start(context: Context) {
            val intent = Intent(context, StopwatchService::class.java).apply { action = ACTION_START }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, StopwatchService::class.java).apply { action = ACTION_STOP }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun resume(context: Context) {
            val intent = Intent(context, StopwatchService::class.java).apply { action = ACTION_RESUME }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun lap(context: Context) {
            val intent = Intent(context, StopwatchService::class.java).apply { action = ACTION_LAP }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, StopwatchService::class.java).apply { action = ACTION_CANCEL }
            NowBarNotification.safeStartForegroundService(context, intent)
        }
    }
}
