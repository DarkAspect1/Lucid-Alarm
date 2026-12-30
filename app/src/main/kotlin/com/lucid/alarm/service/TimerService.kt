package com.lucid.alarm.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.lucid.alarm.AlarmApplication
import com.lucid.alarm.MainActivity
import com.lucid.alarm.R
import com.lucid.alarm.TimerRingingActivity
import com.lucid.alarm.data.TimerEntity
import com.lucid.alarm.data.TimerRepository
import com.lucid.alarm.data.prefs.AccentColor
import com.lucid.alarm.data.prefs.SettingsDataStore
import com.lucid.alarm.data.prefs.TimerVibrationPattern
import com.lucid.alarm.data.prefs.TimerVibrationPolicy
import com.lucid.alarm.data.prefs.TimerVolumePolicy
import com.lucid.alarm.receiver.AlarmScheduler
import com.lucid.alarm.receiver.TimerReceiver
import com.lucid.alarm.ui.NowBarFormatting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TimerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var uiTickerJob: Job? = null

    private var isForeground = false
    private var activeChannelId: String = CHANNEL_ID
    private val postedSecondaryNotifIds = mutableSetOf<Int>()
    private val timerSlotAssignments = mutableMapOf<Long, Int>()
    private val lastDisplayedSecond = mutableMapOf<Long, Long>()
    private val lastPausedPostedTimerIds = mutableSetOf<Long>()

    private lateinit var nowBar: NowBarNotification
    private lateinit var settings: SettingsDataStore

    private val repository: TimerRepository by lazy {
        (applicationContext as AlarmApplication).timerRepository
    }

    private var mediaPlayer: MediaPlayer? = null
    private var ringtone: Ringtone? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val vibrator: Vibrator? by lazy { resolveVibrator() }
    private var wakeLock: PowerManager.WakeLock? = null

    private val scheduledAlarmTargets = ConcurrentHashMap<Long, Long>()
    private val expirationLock = Any()
    @Volatile
    private var activeRingingTimerId: Long? = null

    @Volatile
    private var preferences = SettingsDataStore.NowBarPreferences(
        accentArgb = AccentColor.DEFAULT.argb.toInt(),
        is24Hour = false,
        removeLeadingZero = true
    )

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        nowBar = NowBarNotification(this)
        settings = SettingsDataStore(applicationContext)
        activeChannelId = nowBar.ensureChannel(
            CHANNEL_ID,
            getString(R.string.now_bar_channel_timer),
            getString(R.string.now_bar_channel_description)
        )
        ensureRingingChannel()

        scope.launch { preferences = settings.currentNowBarPreferences() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val timerId = intent?.getLongExtra(EXTRA_TIMER_ID, 0L) ?: 0L

        if (action == ACTION_NOTIFICATION_DISMISSED) {
            TimerStopwatchManager.timerNotificationDismissedByUser = true
            return if (TimerStopwatchManager.timer.value.hasSession) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_DISMISS_TIMER) {
            dismissRinging()
            if (timerId != 0L) {
                TimerStopwatchManager.clearTimerRinging(timerId)
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_TIMER_EXPIRED) {
            TimerStopwatchManager.timerNotificationDismissedByUser = false
            val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
            val totalSeconds = intent.getIntExtra(EXTRA_TOTAL_SECONDS, 0)
            acquireRingingWakeLock()
            if (!isForeground) {
                promoteToForeground(buildRingingNotification(timerId, label, totalSeconds))
            }
            scope.launch { handleTimerExpiredFromAlarm(timerId, label, totalSeconds) }
            return START_STICKY
        }

        if (action == ACTION_START || action == ACTION_START_MULTI || action == ACTION_RESUME || action == ACTION_ADD_ONE_MINUTE) {
            TimerStopwatchManager.timerNotificationDismissedByUser = false
            if (action == ACTION_START || action == ACTION_START_MULTI) {
                cancelMainNotification()
            }
        }

        ensureForeground()

        when (action) {
            ACTION_START -> {
                clearPreviousRingingSession()
                val seconds = intent.getIntExtra(EXTRA_SECONDS, 0).coerceAtLeast(0)
                startTimer(seconds)
            }

            ACTION_START_MULTI -> {
                clearPreviousRingingSession()
                val label = intent.getStringExtra(EXTRA_LABEL) ?: ""
                val seconds = intent.getIntExtra(EXTRA_SECONDS, 0).coerceAtLeast(0)
                val totalSeconds = intent.getIntExtra(EXTRA_TOTAL_SECONDS, seconds).coerceAtLeast(seconds)
                if (timerId != 0L && seconds <= 0) {
                    resumeMultiTimerSession(timerId)
                } else {
                    startMultiTimerSession(timerId, label, seconds, totalSeconds)
                }
            }

            ACTION_FOCUS_TIMER -> {
                val label = intent.getStringExtra(EXTRA_LABEL) ?: ""
                val seconds = intent.getIntExtra(EXTRA_SECONDS, 0).coerceAtLeast(0)
                val totalSeconds = intent.getIntExtra(EXTRA_TOTAL_SECONDS, seconds).coerceAtLeast(seconds)
                val remMillis = intent.getLongExtra(EXTRA_REMAINING_MILLIS, 0L).coerceAtLeast(0L)
                val endRealtime = intent.getLongExtra(EXTRA_END_REALTIME, 0L)
                val endTimestamp = intent.getLongExtra(EXTRA_END_TIMESTAMP, 0L)
                focusTimerSession(timerId, label, seconds, totalSeconds, remMillis, endRealtime, endTimestamp)
            }

            ACTION_PAUSE -> pauseTimer()

            ACTION_PAUSE_MULTI -> pauseMultiTimerSession(timerId)

            ACTION_RESUME -> resumeTimer()

            ACTION_ADJUST -> {
                TimerStopwatchManager.timerNotificationDismissedByUser = false
                val delta = intent.getIntExtra(EXTRA_DELTA_SECONDS, 0)
                if (TimerStopwatchManager.timer.value.ringing) {
                    extendExpiredTimer(delta)
                } else {
                    adjustTimer(delta)
                }
            }

            ACTION_ADD_ONE_MINUTE -> extendExpiredTimer(60)

            ACTION_CANCEL -> {
                TimerStopwatchManager.timerNotificationDismissedByUser = false
                val state = TimerStopwatchManager.timer.value
                cancelTimerAlarm(state.timerId)
                clearPreviousRingingSession()
                lastDisplayedSecond.remove(state.timerId)
                lastPausedPostedTimerIds.remove(state.timerId)
                TimerStopwatchManager.setTimer(
                    running = false,
                    totalSeconds = 0,
                    secondsLeft = 0,
                    endRealtime = 0L,
                    endTimestamp = 0L
                )
                checkRemainingTimersOrShutdown()
            }

            ACTION_CANCEL_MULTI -> {
                cancelMultiTimerSession(timerId)
            }

            ACTION_SYNC_MULTI -> {
                scope.launch {
                    sanitizeAndSyncAfterTransition()
                    startLoops()
                }
                return START_STICKY
            }

            else -> {
                if (!TimerStopwatchManager.timer.value.hasSession) {
                    checkRemainingTimersOrShutdown()
                    return START_NOT_STICKY
                }
            }
        }

        if (TimerStopwatchManager.timer.value.ringing) return START_STICKY

        startLoops()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopLoops()
        cancelAllTimerAlarms()
        stopRingAudio(releaseWakeLock = true)
        timerSlotAssignments.clear()
        try {
            BaseMultiTimerSlotService.stopAllSlots(this)
        } catch (_: Exception) {}
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            for (id in postedSecondaryNotifIds) {
                try { manager.cancel(id) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        postedSecondaryNotifIds.clear()
        lastDisplayedSecond.clear()
        lastPausedPostedTimerIds.clear()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    private fun startTimer(seconds: Int) {
        val safe = seconds.coerceAtLeast(0)
        if (safe <= 0) return
        val end = SystemClock.elapsedRealtime() + safe * 1000L
        val endTs = System.currentTimeMillis() + safe * 1000L
        lastPausedPostedTimerIds.remove(0L)
        TimerStopwatchManager.setTimer(
            running = true,
            totalSeconds = safe,
            secondsLeft = safe,
            endRealtime = end,
            timerId = 0L,
            label = "",
            endTimestamp = endTs
        )
        scheduleTimerAlarmFor(0L, "", safe, endTs)

        postTransitionNotification()
        startLoops()
    }

    private fun startMultiTimerSession(timerId: Long, label: String, seconds: Int, totalSeconds: Int) {
        val safe = seconds.coerceAtLeast(0)
        if (safe <= 0) return
        val end = SystemClock.elapsedRealtime() + safe * 1000L
        val endTs = System.currentTimeMillis() + safe * 1000L
        val prevSlot = timerSlotAssignments.remove(timerId)
        if (prevSlot != null) {
            BaseMultiTimerSlotService.stopSlot(this, prevSlot)
        }
        val oldSecondaryNotifId = (NOTIFICATION_BASE_MULTI_ID + timerId).toInt()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(oldSecondaryNotifId)
        } catch (_: Exception) {}
        postedSecondaryNotifIds.remove(oldSecondaryNotifId)
        lastPausedPostedTimerIds.remove(timerId)
        val prevPrimaryId = TimerStopwatchManager.timer.value.timerId
        if (prevPrimaryId != 0L && prevPrimaryId != timerId) {
            lastPausedPostedTimerIds.remove(prevPrimaryId)
            lastDisplayedSecond.remove(prevPrimaryId)
        }
        TimerStopwatchManager.setTimer(
            running = true,
            totalSeconds = totalSeconds,
            secondsLeft = safe,
            endRealtime = end,
            timerId = timerId,
            label = label,
            endTimestamp = endTs
        )
        if (timerId != 0L) {
            scope.launch(Dispatchers.IO) {
                repository.updateTimerState(
                    id = timerId,
                    remainingMillis = safe * 1000L,
                    endTimestamp = endTs,
                    isRunning = true,
                    isPaused = false
                )
            }
        }
        scheduleTimerAlarmFor(timerId, label, totalSeconds, endTs)

        postTransitionNotification()
        startLoops()
    }

    private fun focusTimerSession(
        timerId: Long,
        label: String,
        seconds: Int,
        totalSeconds: Int,
        remMillis: Long = 0L,
        endRealtime: Long = 0L,
        endTimestamp: Long = 0L
    ) {
        val safe = seconds.coerceAtLeast(0)
        val end = if (endRealtime > 0L) {
            endRealtime
        } else if (remMillis > 0L) {
            SystemClock.elapsedRealtime() + remMillis
        } else if (safe > 0) {
            SystemClock.elapsedRealtime() + safe * 1000L
        } else {
            0L
        }
        val endTs = if (endTimestamp > 0L) {
            endTimestamp
        } else if (remMillis > 0L) {
            System.currentTimeMillis() + remMillis
        } else if (safe > 0) {
            System.currentTimeMillis() + safe * 1000L
        } else {
            0L
        }
        val prevSlot = timerSlotAssignments.remove(timerId)
        if (prevSlot != null) {
            BaseMultiTimerSlotService.stopSlot(this, prevSlot)
        }
        val oldSecondaryNotifId = (NOTIFICATION_BASE_MULTI_ID + timerId).toInt()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(oldSecondaryNotifId)
        } catch (_: Exception) {}
        postedSecondaryNotifIds.remove(oldSecondaryNotifId)
        lastPausedPostedTimerIds.remove(timerId)

        TimerStopwatchManager.setTimer(
            running = safe > 0,
            totalSeconds = totalSeconds,
            secondsLeft = safe,
            endRealtime = end,
            timerId = timerId,
            label = label,
            endTimestamp = endTs
        )
        if (end > 0L && endTs > 0L) {
            scheduleTimerAlarmFor(timerId, label, totalSeconds, endTs)
        }
        postTransitionNotification()
        startLoops()
    }

    private fun pauseTimer() {
        val state = TimerStopwatchManager.timer.value
        cancelTimerAlarm(state.timerId)
        if (!state.hasSession) return
        val remaining = if (state.running) {
            ((state.endRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 999L) / 1000L
        } else {
            state.secondsLeft.toLong()
        }
        lastPausedPostedTimerIds.remove(state.timerId)
        TimerStopwatchManager.setTimer(
            running = false,
            totalSeconds = state.totalSeconds,
            secondsLeft = remaining.toInt(),
            endRealtime = 0L,
            timerId = state.timerId,
            label = state.label,
            endTimestamp = 0L
        )
        if (state.timerId != 0L) {
            scope.launch {
                repository.updateTimerState(
                    id = state.timerId,
                    remainingMillis = remaining * 1000L,
                    endTimestamp = 0L,
                    isRunning = false,
                    isPaused = true
                )
                postTransitionNotification()
                startLoops()
            }
        } else {
            postTransitionNotification()
            startLoops()
        }
    }

    private fun pauseMultiTimerSession(timerId: Long) {
        cancelTimerAlarm(timerId)
        scope.launch {
            val timer = repository.getTimerById(timerId)
            if (timer != null && timer.isRunning) {
                val now = System.currentTimeMillis()
                val rem = (timer.endTimestamp - now).coerceAtLeast(0L)
                repository.updateTimerState(
                    id = timerId,
                    remainingMillis = rem,
                    endTimestamp = 0L,
                    isRunning = false,
                    isPaused = true
                )
            }
            lastPausedPostedTimerIds.remove(timerId)
            val current = TimerStopwatchManager.timer.value
            if (current.timerId == timerId) {
                val prevSlot = timerSlotAssignments.remove(timerId)
                if (prevSlot != null) {
                    BaseMultiTimerSlotService.stopSlot(this@TimerService, prevSlot)
                }
                val secNotifId = (NOTIFICATION_BASE_MULTI_ID + timerId).toInt()
                try {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(secNotifId)
                } catch (_: Exception) {}
                postedSecondaryNotifIds.remove(secNotifId)
                pauseTimer()
            } else {
                postTransitionNotification()
                startLoops()
            }
        }
    }

    private fun resumeTimer() {
        val state = TimerStopwatchManager.timer.value
        if (state.secondsLeft <= 0) return
        val end = SystemClock.elapsedRealtime() + state.secondsLeft * 1000L
        val endTs = System.currentTimeMillis() + state.secondsLeft * 1000L
        lastPausedPostedTimerIds.remove(state.timerId)
        TimerStopwatchManager.setTimer(
            running = true,
            totalSeconds = state.totalSeconds,
            secondsLeft = state.secondsLeft,
            endRealtime = end,
            timerId = state.timerId,
            label = state.label,
            endTimestamp = endTs
        )
        if (state.timerId != 0L) {
            scope.launch {
                repository.updateTimerState(
                    id = state.timerId,
                    remainingMillis = state.secondsLeft * 1000L,
                    endTimestamp = endTs,
                    isRunning = true,
                    isPaused = false
                )
                postTransitionNotification()
            }
        } else {
            postTransitionNotification()
        }
        scheduleTimerAlarmFor(state.timerId, state.label, state.totalSeconds, endTs)
        startLoops()
    }

    private fun adjustTimer(deltaSeconds: Int) {
        val state = TimerStopwatchManager.timer.value
        if (deltaSeconds == 0) return
        if (!state.hasSession) {
            val armed = deltaSeconds.coerceAtLeast(0)
            if (armed == 0) return
            TimerStopwatchManager.setTimer(
                running = false,
                totalSeconds = armed,
                secondsLeft = armed,
                endRealtime = 0L,
                timerId = state.timerId,
                label = state.label,
                endTimestamp = 0L
            )
            cancelTimerAlarm(state.timerId)
            return
        }
        val currentSecondsLeft = if (state.running) {
            ((state.endRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 999L) / 1000L
        } else {
            state.secondsLeft.toLong()
        }
        val newLeft = (currentSecondsLeft.toInt() + deltaSeconds).coerceAtLeast(0)
        val newTotal = (state.totalSeconds + deltaSeconds).coerceAtLeast(0)
        val end = if (state.running) {
            SystemClock.elapsedRealtime() + newLeft * 1000L
        } else {
            0L
        }
        val endTs = if (state.running) {
            System.currentTimeMillis() + newLeft * 1000L
        } else {
            0L
        }
        lastPausedPostedTimerIds.remove(state.timerId)
        TimerStopwatchManager.setTimer(
            running = state.running,
            totalSeconds = newTotal,
            secondsLeft = newLeft,
            endRealtime = end,
            timerId = state.timerId,
            label = state.label,
            endTimestamp = endTs
        )
        if (state.timerId != 0L) {
            scope.launch(Dispatchers.IO) {
                repository.updateTimerDurationAndState(
                    id = state.timerId,
                    durationMillis = newTotal * 1000L,
                    remainingMillis = newLeft * 1000L,
                    endTimestamp = endTs,
                    isRunning = state.running,
                    isPaused = !state.running
                )
            }
        }
        if (state.running) {
            scheduleTimerAlarmFor(state.timerId, state.label, newTotal, endTs)
        } else {
            cancelTimerAlarm(state.timerId)
        }
        postTransitionNotification()
        startLoops()
    }

    private fun extendExpiredTimer(deltaSeconds: Int) {
        stopRingAudio(releaseWakeLock = true)
        activeRingingTimerId = null
        sendBroadcast(Intent(ACTION_TIMER_RINGING_DISMISSED).setPackage(packageName))
        val state = TimerStopwatchManager.timer.value
        TimerStopwatchManager.clearTimerRinging(state.timerId)
        val added = deltaSeconds.coerceAtLeast(1)
        val newLeft = if (state.ringing) added else (state.secondsLeft + added).coerceAtLeast(1)
        val newTotal = maxOf(state.totalSeconds, newLeft)
        val end = SystemClock.elapsedRealtime() + newLeft * 1000L
        val endTs = System.currentTimeMillis() + newLeft * 1000L
        lastPausedPostedTimerIds.remove(state.timerId)
        TimerStopwatchManager.setTimer(
            running = true,
            totalSeconds = newTotal,
            secondsLeft = newLeft,
            endRealtime = end,
            timerId = state.timerId,
            label = state.label,
            endTimestamp = endTs
        )
        if (state.timerId != 0L) {
            scope.launch(Dispatchers.IO) {
                repository.updateTimerDurationAndState(
                    id = state.timerId,
                    durationMillis = newTotal * 1000L,
                    remainingMillis = newLeft * 1000L,
                    endTimestamp = endTs,
                    isRunning = true,
                    isPaused = false
                )
            }
        }
        scheduleTimerAlarmFor(state.timerId, state.label, newTotal, endTs)

        postTransitionNotification()
        startLoops()
    }

    private fun resumeMultiTimerSession(timerId: Long) {
        scope.launch {
            val timer = repository.getTimerById(timerId)
            if (timer != null) {
                val now = System.currentTimeMillis()
                val rem = if (timer.remainingMillis > 0L) timer.remainingMillis else timer.durationMillis
                val remSeconds = ((rem + 999L) / 1000L).coerceAtLeast(0L)
                val alignedMillis = remSeconds * 1000L
                val endTs = now + alignedMillis
                repository.updateTimerState(
                    id = timer.id,
                    remainingMillis = alignedMillis,
                    endTimestamp = endTs,
                    isRunning = true,
                    isPaused = false
                )
                lastPausedPostedTimerIds.remove(timerId)
                val current = TimerStopwatchManager.timer.value
                if (current.timerId == timerId) {
                    TimerStopwatchManager.setTimer(
                        running = true,
                        totalSeconds = (timer.durationMillis / 1000L).toInt(),
                        secondsLeft = remSeconds.toInt(),
                        endRealtime = SystemClock.elapsedRealtime() + alignedMillis,
                        timerId = timer.id,
                        label = timer.label,
                        endTimestamp = endTs
                    )
                    scheduleTimerAlarmFor(timer.id, timer.label, (timer.durationMillis / 1000L).toInt(), endTs)
                } else {
                    scheduleTimerAlarmFor(timer.id, timer.label, (timer.durationMillis / 1000L).toInt(), endTs)
                }
                postTransitionNotification()
                startLoops()
            }
        }
    }

    private fun cancelMultiTimerSession(timerId: Long) {
        cancelTimerAlarm(timerId)
        scope.launch {
            val timer = repository.getTimerById(timerId)
            if (timer != null) {
                repository.updateTimerState(
                    id = timerId,
                    remainingMillis = timer.durationMillis,
                    endTimestamp = 0L,
                    isRunning = false,
                    isPaused = false
                )
            }
            val slot = timerSlotAssignments.remove(timerId)
            if (slot != null) {
                BaseMultiTimerSlotService.stopSlot(this@TimerService, slot)
            }
            val notifId = (NOTIFICATION_BASE_MULTI_ID + timerId).toInt()
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notifId)
            } catch (_: Exception) {}
            postedSecondaryNotifIds.remove(notifId)
            lastDisplayedSecond.remove(timerId)
            lastPausedPostedTimerIds.remove(timerId)

            val current = TimerStopwatchManager.timer.value
            if (current.timerId == timerId) {
                cancelTimerAlarm(timerId)
                clearPreviousRingingSession()
                TimerStopwatchManager.setTimer(
                    running = false,
                    totalSeconds = 0,
                    secondsLeft = 0,
                    endRealtime = 0L,
                    endTimestamp = 0L
                )
            }
            checkRemainingTimersOrShutdown()
        }
    }

    private fun checkRemainingTimersOrShutdown() {
        scope.launch {
            val runningOrPaused = repository.getRunningOrPausedTimers()
            val next = runningOrPaused.firstOrNull { it.isRunning } ?: runningOrPaused.firstOrNull()
            if (next != null) {
                val now = System.currentTimeMillis()
                val rem = if (next.isRunning) (next.endTimestamp - now).coerceAtLeast(0L) else next.remainingMillis
                val secondsLeft = ((rem + 999L) / 1000L).toInt()
                val totalSeconds = (next.durationMillis / 1000L).toInt()
                focusTimerSession(
                    next.id,
                    next.label,
                    secondsLeft,
                    totalSeconds,
                    rem,
                    0L,
                    if (next.isRunning) next.endTimestamp else 0L
                )
            } else if (runningOrPaused.isEmpty() && !TimerStopwatchManager.timer.value.hasSession) {
                shutdown()
            }
        }
    }

    private fun startLoops() {
        startUiTicker()
    }

    private fun stopLoops() {
        uiTickerJob?.cancel()
        uiTickerJob = null
    }

    private fun startUiTicker() {
        if (uiTickerJob?.isActive == true) return
        uiTickerJob = scope.launch {
            while (isActive) {
                if (!fastUiTick()) break
                delay(200L)
            }
        }
    }

    private suspend fun sanitizeAndSyncAfterTransition() {
        val now = System.currentTimeMillis()
        sanitizePersistedTimers(now)
        val runningInDb = withContext(Dispatchers.IO) { repository.getRunningOrPausedTimers() }
        for (timer in runningInDb) {
            if (timer.isRunning && timer.endTimestamp > now && !scheduledAlarmTargets.containsKey(timer.id)) {
                scheduleTimerAlarmFor(
                    timer.id,
                    timer.label,
                    (timer.durationMillis / 1000L).toInt(),
                    timer.endTimestamp
                )
            }
        }
        val runningDbIds = runningInDb.filter { it.isRunning }.map { it.id }.toSet()
        for (scheduledId in scheduledAlarmTargets.keys.toList()) {
            if (scheduledId > 0L && scheduledId !in runningDbIds) {
                cancelTimerAlarm(scheduledId)
            }
        }
        val state = TimerStopwatchManager.timer.value
        val anyActive = (state.hasSession && (state.running || state.secondsLeft > 0)) ||
            runningInDb.any { it.isRunning || it.isPaused }
        if (!anyActive && !state.ringing) {
            shutdown()
            return
        }
        postTransitionNotificationAsync()
    }

    private suspend fun sanitizePersistedTimers(now: Long = System.currentTimeMillis()): List<TimerEntity> {
        val state = TimerStopwatchManager.timer.value
        if (state.hasSession && state.running && state.endRealtime <= 0L &&
            (state.endTimestamp <= now - 60_000L || state.totalSeconds <= 0)
        ) {
            TimerStopwatchManager.setTimer(
                running = false,
                totalSeconds = 0,
                secondsLeft = 0,
                endRealtime = 0L,
                endTimestamp = 0L
            )
        }

        val list = withContext(Dispatchers.IO) { repository.getRunningOrPausedTimers() }
        for (t in list) {
            if (t.durationMillis <= 0L || (t.isPaused && t.remainingMillis <= 0L)) {
                withContext(Dispatchers.IO) {
                    repository.updateTimerState(t.id, t.durationMillis.coerceAtLeast(0L), 0L, false, false)
                }
            } else if (t.isRunning && (t.endTimestamp <= 0L || t.endTimestamp < now - 60_000L)) {
                // Stale running timer from past session; mark finished so a past timestamp never enters setWhen()
                withContext(Dispatchers.IO) {
                    repository.updateTimerState(t.id, t.durationMillis, 0L, false, false)
                }
                cancelTimerAlarm(t.id)
            }
        }
        return withContext(Dispatchers.IO) { repository.getRunningOrPausedTimers() }
    }

    private suspend fun fastUiTick(): Boolean {
        val state = TimerStopwatchManager.timer.value
        val runningInDb = withContext(Dispatchers.IO) { repository.getRunningOrPausedTimers() }
        val now = System.currentTimeMillis()

        var expiredTimer: TimerEntity? = null
        for (t in runningInDb) {
            if (t.isRunning && t.endTimestamp > 0L) {
                val rem = t.endTimestamp - now
                if (rem <= 0L) {
                    expiredTimer = t
                    break
                }
            }
        }

        if (expiredTimer != null) {
            triggerExpiration(
                timerId = expiredTimer.id,
                label = expiredTimer.label,
                totalSeconds = (expiredTimer.durationMillis / 1000L).toInt()
            )
            return false
        }

        if (state.hasSession && state.running) {
            val remainingMillis = state.endRealtime - SystemClock.elapsedRealtime()
            val secondsLeft = if (remainingMillis <= 0L) {
                0
            } else {
                ((remainingMillis + 999L) / 1000L).toInt()
            }
            TimerStopwatchManager.updateTimerSecondsLeft(secondsLeft)
            if (secondsLeft <= 0) {
                triggerExpiration(
                    timerId = state.timerId,
                    label = state.label,
                    totalSeconds = state.totalSeconds
                )
                return false
            }
        }

        val anyActive = (state.hasSession && (state.running || state.secondsLeft > 0)) || runningInDb.any { it.isRunning || it.isPaused }
        if (!anyActive && !state.ringing) {
            shutdown()
            return false
        }

        if (state.hasSession && state.running && state.endRealtime > 0L && !scheduledAlarmTargets.containsKey(state.timerId)) {
            val rem = (state.endRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (rem > 0L) {
                scheduleTimerAlarmFor(
                    state.timerId,
                    state.label,
                    state.totalSeconds,
                    System.currentTimeMillis() + rem
                )
            }
        }
        for (timer in runningInDb) {
            if (timer.isRunning && timer.endTimestamp > now && !scheduledAlarmTargets.containsKey(timer.id)) {
                scheduleTimerAlarmFor(
                    timer.id,
                    timer.label,
                    (timer.durationMillis / 1000L).toInt(),
                    timer.endTimestamp
                )
            }
        }
        val runningDbIds = runningInDb.filter { it.isRunning }.map { it.id }.toSet()
        for (scheduledId in scheduledAlarmTargets.keys.toList()) {
            if (scheduledId > 0L && scheduledId !in runningDbIds) {
                cancelTimerAlarm(scheduledId)
            }
        }

        return true
    }

    private fun acquireRingingWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (wakeLock == null) {
            wakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "Lucid:TimerServiceRingingWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(60 * 60_000L)
            }
        } else if (wakeLock?.isHeld != true) {
            wakeLock?.acquire(60 * 60_000L)
        }
    }

    private fun clearPreviousRingingSession() {
        val wasRinging = activeRingingTimerId != null || TimerStopwatchManager.timer.value.ringing
        activeRingingTimerId = null
        stopRingAudio(releaseWakeLock = true)
        TimerStopwatchManager.clearAllRinging()
        if (wasRinging) {
            sendBroadcast(Intent(ACTION_TIMER_RINGING_DISMISSED).setPackage(packageName))
        }
    }

    private fun triggerExpiration(timerId: Long, label: String, totalSeconds: Int) {
        scope.launch {
            enterRinging(timerId, label, totalSeconds)
        }
    }

    private suspend fun handleTimerExpiredFromAlarm(
        timerId: Long,
        intentLabel: String,
        intentTotalSeconds: Int
    ) {
        val state = TimerStopwatchManager.timer.value
        if (state.ringing && state.timerId == timerId) {
            withContext(Dispatchers.Main) {
                postRingingNotification()
                launchTimerRingingActivity(timerId, state.label, state.totalSeconds)
            }
            return
        }

        if (timerId > 0L) {
            val dbTimer = withContext(Dispatchers.IO) { repository.getTimerById(timerId) }
            if (dbTimer == null || !dbTimer.isRunning) {
                checkRemainingTimersOrShutdown()
                return
            }
            enterRinging(
                timerId = dbTimer.id,
                label = dbTimer.label.ifBlank { intentLabel },
                totalSeconds = (dbTimer.durationMillis / 1000L).toInt().coerceAtLeast(intentTotalSeconds)
            )
            return
        }

        val hasValidSession = (state.timerId == 0L && (state.running || state.ringing)) || intentTotalSeconds > 0
        if (!hasValidSession) {
            checkRemainingTimersOrShutdown()
            return
        }
        val resolvedLabel = state.label.ifBlank { intentLabel }
        val resolvedTotal = if (state.totalSeconds > 0) state.totalSeconds else intentTotalSeconds
        enterRinging(timerId = 0L, label = resolvedLabel, totalSeconds = resolvedTotal)
    }

    private suspend fun enterRinging(
        timerId: Long,
        label: String,
        totalSeconds: Int
    ) {
        val alreadyRingingSame = synchronized(expirationLock) {
            if (activeRingingTimerId == timerId && TimerStopwatchManager.timer.value.ringing) {
                true
            } else {
                activeRingingTimerId = timerId
                false
            }
        }
        if (alreadyRingingSame) {
            withContext(Dispatchers.Main) {
                postRingingNotification()
                launchTimerRingingActivity(timerId, label, totalSeconds)
            }
            return
        }

        stopLoops()
        cancelTimerAlarm(timerId)
        acquireRingingWakeLock()

        var resolvedLabel = label
        var resolvedTotal = totalSeconds
        if (timerId > 0L) {
            val slot = timerSlotAssignments.remove(timerId)
            if (slot != null) {
                BaseMultiTimerSlotService.stopSlot(this, slot)
            }
            val notifId = (NOTIFICATION_BASE_MULTI_ID + timerId).toInt()
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notifId)
            } catch (_: Exception) {}
            postedSecondaryNotifIds.remove(notifId)

            withContext(Dispatchers.IO) {
                val entity = repository.getTimerById(timerId)
                if (entity != null) {
                    if (resolvedLabel.isBlank()) resolvedLabel = entity.label
                    if (resolvedTotal <= 0) resolvedTotal = (entity.durationMillis / 1000L).toInt()
                    repository.updateTimerState(entity.id, entity.durationMillis, 0L, false, false)
                }
            }
        }
        lastDisplayedSecond.remove(timerId)
        lastPausedPostedTimerIds.remove(timerId)

        TimerStopwatchManager.markTimerRinging(
            timerId = timerId,
            totalSeconds = resolvedTotal,
            label = resolvedLabel
        )
        preferences = settings.currentNowBarPreferences()
        withContext(Dispatchers.Main) {
            postRingingNotification()
            launchTimerRingingActivity(timerId, resolvedLabel, resolvedTotal)
        }
        startRingAudio()
    }

    private fun launchTimerRingingActivity(timerId: Long, label: String, totalSeconds: Int) {
        val intent = Intent(this, TimerRingingActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TIMER_ID, timerId)
            putExtra(EXTRA_LABEL, label)
            putExtra(EXTRA_TOTAL_SECONDS, totalSeconds)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "Direct TimerRingingActivity launch deferred to full-screen intent", it) }
    }

    private fun buildRingingNotification(
        timerId: Long = TimerStopwatchManager.timer.value.timerId,
        label: String = TimerStopwatchManager.timer.value.label,
        totalSeconds: Int = TimerStopwatchManager.timer.value.totalSeconds
    ): Notification {
        val large = nowBar.largeIcon(NowBarNotification.Kind.TIMER, preferences.accentArgb, preferences.isDark)
        val timeText = NowBarFormatting.timerTime(0)
        val durationText = NowBarFormatting.durationShort(totalSeconds * 1000L, this)
        val subtitle = if (label.isNotBlank()) {
            "$label • ${getString(R.string.timer_times_up)} ($durationText)"
        } else {
            "${getString(R.string.timer_times_up)} ($durationText)"
        }

        val fullScreenIntent = Intent(this, TimerRingingActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TIMER_ID, timerId)
            putExtra(EXTRA_LABEL, label)
            putExtra(EXTRA_TOTAL_SECONDS, totalSeconds)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            RING_FULLSCREEN_REQUEST,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, RING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nowbar)
            .setContentTitle(if (label.isNotBlank()) label else timeText)
            .setContentText(subtitle)
            .setLargeIcon(large)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setUsesChronometer(false)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(preferences.accentArgb)
            .addAction(
                buildNotificationAction(
                    this,
                    R.drawable.ic_action_stop,
                    getString(R.string.action_dismiss),
                    nowBar.actionPendingIntent(
                        ACTION_DISMISS_TIMER,
                        NowBarNotification.TARGET_TIMER,
                        RING_DISMISS_REQUEST,
                        Bundle().apply { putLong(EXTRA_TIMER_ID, timerId) }
                    )
                )
            )
            .addAction(
                buildNotificationAction(
                    this,
                    R.drawable.ic_action_add,
                    getString(R.string.timer_add_1_min),
                    nowBar.actionPendingIntent(
                        ACTION_ADD_ONE_MINUTE,
                        NowBarNotification.TARGET_TIMER,
                        RING_ADD_REQUEST,
                        Bundle().apply { putLong(EXTRA_TIMER_ID, timerId) }
                    )
                )
            )
            .setDeleteIntent(
                nowBar.actionPendingIntent(
                    ACTION_DISMISS_TIMER,
                    NowBarNotification.TARGET_TIMER,
                    RING_DELETE_REQUEST,
                    Bundle().apply { putLong(EXTRA_TIMER_ID, timerId) }
                )
            )

        builder.addExtras(
            nowBar.buildLiveUpdateExtras(
                formattedTime = timeText,
                subtitleText = subtitle,
                accentColorInt = preferences.accentArgb,
                badgeBitmap = large,
                pausedChipText = timeText
            )
        )

        return builder.build()
    }

    private fun postRingingNotification() {
        promoteToForeground(buildRingingNotification())
    }

    private fun dismissRinging() {
        stopLoops()
        val timerId = TimerStopwatchManager.timer.value.timerId
        cancelTimerAlarm(timerId)
        activeRingingTimerId = null
        stopRingAudio(releaseWakeLock = true)
        sendBroadcast(Intent(ACTION_TIMER_RINGING_DISMISSED).setPackage(packageName))
        TimerStopwatchManager.clearAllRinging()
        TimerStopwatchManager.setTimer(
            running = false,
            totalSeconds = 0,
            secondsLeft = 0,
            endRealtime = 0L,
            endTimestamp = 0L
        )
        lastDisplayedSecond.remove(timerId)
        lastPausedPostedTimerIds.remove(timerId)
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to cancel the timer notification", e)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        isForeground = false
        if (timerId != 0L) {
            checkRemainingTimersOrShutdown()
        } else {
            scope.launch {
                val remaining = withContext(Dispatchers.IO) { repository.getRunningOrPausedTimers() }
                if (remaining.isNotEmpty()) {
                    checkRemainingTimersOrShutdown()
                } else {
                    withContext(Dispatchers.Main) { stopSelf() }
                }
            }
        }
    }

    private suspend fun startRingAudio() {
        val soundEnabled = runCatching { settings.timerSoundEnabledFlow.first() }.getOrDefault(true)
        val ringtoneUri = runCatching { settings.timerRingtoneUriFlow.first() }.getOrDefault("")
        val vibePolicy = runCatching {
            settings.timerVibrationPolicyFlow.first()
        }.getOrDefault(TimerVibrationPolicy.UNIFIED)

        val state = TimerStopwatchManager.timer.value
        val (vibrationEnabled, vibrationPattern) = if (vibePolicy == TimerVibrationPolicy.PER_TIMER) {
            val dbTimer = if (state.timerId != 0L) withContext(Dispatchers.IO) { repository.getTimerById(state.timerId) } else null
            val enabled = dbTimer?.vibrate ?: true
            val patternName = dbTimer?.vibrationPattern ?: TimerVibrationPattern.TICK_TICK.name
            val pattern = runCatching { TimerVibrationPattern.valueOf(patternName) }.getOrDefault(TimerVibrationPattern.TICK_TICK)
            Pair(enabled, pattern)
        } else {
            val enabled = runCatching { settings.timerVibrationEnabledFlow.first() }.getOrDefault(true)
            val pattern = runCatching { settings.timerVibrationPatternFlow.first() }.getOrDefault(TimerVibrationPattern.TICK_TICK)
            Pair(enabled, pattern)
        }

        stopRingAudio(releaseWakeLock = false)

        val policy = runCatching {
            settings.timerVolumePolicyFlow.first()
        }.getOrDefault(TimerVolumePolicy.UNIFIED)

        val targetVol = if (policy == TimerVolumePolicy.PER_TIMER) {
            val dbTimer = if (state.timerId != 0L) withContext(Dispatchers.IO) { repository.getTimerById(state.timerId) } else null
            dbTimer?.volume ?: 1.0f
        } else {
            runCatching {
                settings.timerUnifiedVolumeFlow.first()
            }.getOrDefault(0.85f)
        }

        if (soundEnabled && targetVol > 0.001f && ringtoneUri != "silent") {
            val uri: Uri? = ringtoneUri.takeIf { it.isNotBlank() }?.let {
                runCatching { Uri.parse(it) }.getOrNull()
            }
            val source = uri
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            if (source != null) {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val focusReq = AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attributes)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                audioFocusRequest = focusReq
                runCatching { audioManager?.requestAudioFocus(focusReq) }

                val player = MediaPlayer()
                var started = false
                try {
                    player.setAudioAttributes(attributes)
                    player.setDataSource(applicationContext, source)
                    player.isLooping = true
                    player.setVolume(targetVol, targetVol)
                    player.prepare()
                    player.start()
                    mediaPlayer = player
                    started = true
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to play the timer ringtone", e)
                    runCatching { player.release() }
                }

                if (!started) {
                    try {
                        val fallback = RingtoneManager.getRingtone(applicationContext, source)
                        fallback?.audioAttributes = attributes
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            fallback?.volume = targetVol
                        }
                        fallback?.play()
                        ringtone = fallback
                    } catch (e: Exception) {
                        Log.e(TAG, "Unable to play the fallback ringtone", e)
                    }
                }
            }
        }

        if (vibrationEnabled) {
            vibrate(vibrationPattern)
        }
    }

    private fun vibrate(pattern: TimerVibrationPattern) {
        val effect = VibrationEffect.createWaveform(pattern.waveform, 0)
        val vibrator = this.vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(
                    effect,
                    VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to vibrate for the expired timer", e)
        }
    }

    private fun stopRingAudio(releaseWakeLock: Boolean = true) {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        audioFocusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        audioFocusRequest = null
        if (releaseWakeLock) {
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveVibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun ensureRingingChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(RING_CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                RING_CHANNEL_ID,
                getString(R.string.timer_ringing_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.timer_ringing_channel_description)
                setShowBadge(true)
                enableVibration(true)
                setBypassDnd(true)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    private fun ensureForeground() {
        if (isForeground) return
        promoteToForeground(buildNotification(preferences))
    }

    private fun cancelMainNotification() {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        }
    }

    private fun postTransitionNotification() {
        scope.launch { postTransitionNotificationAsync() }
    }

    private suspend fun postTransitionNotificationAsync() {
        if (TimerStopwatchManager.timer.value.ringing) return
        if (TimerStopwatchManager.timerNotificationDismissedByUser) return

        activeChannelId = nowBar.ensureChannel(
            CHANNEL_ID,
            getString(R.string.now_bar_channel_timer),
            getString(R.string.now_bar_channel_description)
        )
        preferences = settings.currentNowBarPreferences()
        val now = System.currentTimeMillis()
        val runningInDb = sanitizePersistedTimers(now)
        val notification = buildSoonestNotification(preferences, runningInDb, now) ?: run {
            withContext(Dispatchers.Main) { shutdown() }
            return
        }
        withContext(Dispatchers.Main) {
            if (TimerStopwatchManager.timer.value.ringing) return@withContext
            if (TimerStopwatchManager.timerNotificationDismissedByUser) return@withContext
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                if (!isForeground) {
                    promoteToForeground(notification)
                } else {
                    manager.notify(NOTIFICATION_ID, notification)
                    nowBar.logPromotionDiagnostics(TAG, notification, NOTIFICATION_ID, activeChannelId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to update timer notification", e)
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
            NotificationRateLimiter.markPostedFromMainThread()
            nowBar.logPromotionDiagnostics(TAG, notification, NOTIFICATION_ID, activeChannelId)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to enter the foreground", e)
            stopSelf()
        }
    }

    private fun shutdown() {
        stopLoops()
        cancelAllTimerAlarms()
        stopRingAudio(releaseWakeLock = true)
        timerSlotAssignments.clear()
        try {
            BaseMultiTimerSlotService.stopAllSlots(this)
        } catch (_: Exception) {}
        cancelMainNotification()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        isForeground = false
        lastDisplayedSecond.clear()
        lastPausedPostedTimerIds.clear()
        stopSelf()
    }

    private fun buildSoonestNotification(
        preferences: SettingsDataStore.NowBarPreferences,
        runningInDb: List<TimerEntity>,
        now: Long
    ): Notification? {
        val state = TimerStopwatchManager.timer.value

        data class Candidate(
            val timerId: Long,
            val label: String,
            val secondsLeft: Int,
            val totalSeconds: Int,
            val running: Boolean,
            val endTimestamp: Long
        )

        val candidates = mutableListOf<Candidate>()
        if (state.hasSession && !state.ringing) {
            val endTs = if (state.running) {
                when {
                    state.endTimestamp > now -> state.endTimestamp
                    state.endRealtime > 0L -> now + (state.endRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    state.secondsLeft > 0 -> now + state.secondsLeft * 1000L
                    else -> 0L
                }
            } else 0L
            val remSec = if (state.running && endTs > now) {
                (((endTs - now) + 999L) / 1000L).toInt()
            } else {
                state.secondsLeft.coerceAtLeast(0)
            }
            if ((state.running && endTs > now) || (!state.running && remSec > 0)) {
                candidates += Candidate(
                    timerId = state.timerId,
                    label = state.label,
                    secondsLeft = remSec,
                    totalSeconds = state.totalSeconds,
                    running = state.running,
                    endTimestamp = endTs
                )
            }
        }
        for (t in runningInDb) {
            if (t.id == state.timerId && candidates.any { it.timerId == t.id }) continue
            if (t.isRunning && t.endTimestamp > now) {
                val remMs = (t.endTimestamp - now).coerceAtLeast(0L)
                candidates += Candidate(
                    timerId = t.id,
                    label = t.label,
                    secondsLeft = ((remMs + 999L) / 1000L).toInt(),
                    totalSeconds = (t.durationMillis / 1000L).toInt(),
                    running = true,
                    endTimestamp = t.endTimestamp
                )
            } else if (t.isPaused && t.remainingMillis > 0L) {
                candidates += Candidate(
                    timerId = t.id,
                    label = t.label,
                    secondsLeft = ((t.remainingMillis + 999L) / 1000L).toInt(),
                    totalSeconds = (t.durationMillis / 1000L).toInt(),
                    running = false,
                    endTimestamp = 0L
                )
            }
        }

        val chosen = candidates.filter { it.running }.minByOrNull { it.endTimestamp }
            ?: candidates.firstOrNull { !it.running }
            ?: return null

        return buildTimerNotification(
            timerId = chosen.timerId,
            label = chosen.label,
            secondsLeft = chosen.secondsLeft,
            totalSeconds = chosen.totalSeconds,
            running = chosen.running,
            preferences = preferences,
            isPromotedNowBar = true,
            endTimestamp = chosen.endTimestamp
        )
    }

    private fun buildNotification(preferences: SettingsDataStore.NowBarPreferences): Notification {
        val state = TimerStopwatchManager.timer.value
        val now = System.currentTimeMillis()
        val endTs = if (state.running) {
            if (state.endTimestamp > now) {
                state.endTimestamp
            } else if (state.endRealtime > 0L) {
                now + (state.endRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            } else 0L
        } else 0L
        val currentSecondsLeft = if (state.running && endTs > now) {
            (((endTs - now) + 999L) / 1000L).toInt()
        } else {
            state.secondsLeft.coerceAtLeast(0)
        }
        return buildTimerNotification(
            timerId = state.timerId,
            label = state.label,
            secondsLeft = currentSecondsLeft,
            totalSeconds = state.totalSeconds,
            running = state.running && endTs > now,
            preferences = preferences,
            isPromotedNowBar = true,
            endTimestamp = endTs
        )
    }

    private fun buildTimerNotification(
        timerId: Long,
        label: String,
        secondsLeft: Int,
        totalSeconds: Int,
        running: Boolean,
        preferences: SettingsDataStore.NowBarPreferences,
        isPromotedNowBar: Boolean = false,
        endTimestamp: Long = 0L
    ): Notification {
        val accent = preferences.accentArgb

        val timeText = NowBarFormatting.timerTime(secondsLeft)
        val durationText = NowBarFormatting.durationShort(totalSeconds * 1000L, this)
        val subtitle = if (label.isNotBlank()) {
            if (running) {
                "$label • $durationText / ${NowBarFormatting.estimatedEndTime(secondsLeft * 1000L, preferences.is24Hour, preferences.removeLeadingZero, this)}"
            } else {
                "$label • $durationText"
            }
        } else {
            NowBarFormatting.timerSubtitle(
                totalSeconds = totalSeconds,
                secondsLeft = secondsLeft,
                running = running,
                is24Hour = preferences.is24Hour,
                removeLeadingZero = preferences.removeLeadingZero,
                context = this
            )
        }

        val badgeIcon = nowBar.largeIcon(NowBarNotification.Kind.TIMER, accent, preferences.isDark)
        val contentTitle = if (label.isNotBlank()) label else getString(R.string.tab_timer)

        val leftRequestCode = if (timerId != 0L) (30000 + timerId * 2).toInt() else NowBarNotification.LEFT_TIMER_REQUEST
        val rightRequestCode = if (timerId != 0L) (30000 + timerId * 2 + 1).toInt() else NowBarNotification.RIGHT_TIMER_REQUEST

        val builder = NotificationCompat.Builder(this, activeChannelId)
            .setSmallIcon(R.drawable.ic_stat_nowbar)
            .setContentTitle(contentTitle)
            .setContentText(timeText)
            .setSubText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(timeText).setSummaryText(subtitle))
            .setLargeIcon(badgeIcon)
            .setContentIntent(nowBar.openAppPendingIntent(NowBarNotification.INITIAL_TAB_TIMER))
            .setDeleteIntent(
                nowBar.actionPendingIntent(
                    ACTION_NOTIFICATION_DISMISSED,
                    NowBarNotification.TARGET_TIMER,
                    NowBarNotification.DELETE_TIMER_REQUEST,
                    Bundle().apply { putLong(EXTRA_TIMER_ID, timerId) }
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(accent)

        val now = System.currentTimeMillis()
        val pausedChipLabel: String?
        if (running && secondsLeft > 0) {
            val endTimeMs = if (endTimestamp > now) endTimestamp else (now + secondsLeft * 1000L)
            builder.setWhen(endTimeMs)
            builder.setUsesChronometer(true)
            builder.setChronometerCountDown(true)
            builder.setShowWhen(true)
            pausedChipLabel = null
        } else {
            builder.setShowWhen(false)
            builder.setUsesChronometer(false)
            pausedChipLabel = getString(R.string.now_bar_paused_chip)
        }

        builder.addAction(
            buildNotificationAction(
                this,
                R.drawable.ic_action_close,
                getString(R.string.action_cancel),
                nowBar.actionPendingIntent(
                    if (timerId != 0L) ACTION_CANCEL_MULTI else ACTION_CANCEL,
                    NowBarNotification.TARGET_TIMER,
                    leftRequestCode,
                    Bundle().apply { putLong(EXTRA_TIMER_ID, timerId) }
                )
            )
        )
        builder.addAction(
            buildNotificationAction(
                this,
                if (running) R.drawable.ic_action_pause else R.drawable.ic_action_play,
                if (running) getString(R.string.action_pause) else getString(R.string.action_resume),
                nowBar.actionPendingIntent(
                    if (timerId != 0L) {
                        if (running) ACTION_PAUSE_MULTI else ACTION_START_MULTI
                    } else {
                        if (running) ACTION_PAUSE else ACTION_RESUME
                    },
                    NowBarNotification.TARGET_TIMER,
                    rightRequestCode,
                    Bundle().apply {
                        putLong(EXTRA_TIMER_ID, timerId)
                        putString(EXTRA_LABEL, label)
                        putInt(EXTRA_SECONDS, secondsLeft)
                        putInt(EXTRA_TOTAL_SECONDS, totalSeconds)
                    }
                )
            )
        )

        if (isPromotedNowBar) {
            builder.addExtras(
                nowBar.buildLiveUpdateExtras(
                    formattedTime = timeText,
                    subtitleText = subtitle,
                    accentColorInt = accent,
                    badgeBitmap = badgeIcon,
                    pausedChipText = pausedChipLabel
                )
            )
        }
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

    private fun scheduleTimerAlarmFor(
        timerId: Long,
        label: String,
        totalSeconds: Int,
        triggerAtMillis: Long
    ) {
        val prev = scheduledAlarmTargets[timerId]
        val reqCode = timerAlarmRequestCode(timerId)
        val intent = Intent(this, TimerReceiver::class.java).apply {
            action = TimerReceiver.ACTION_TIMER_EXPIRED
            putExtra(EXTRA_TIMER_ID, timerId)
            putExtra(EXTRA_LABEL, label)
            putExtra(EXTRA_TOTAL_SECONDS, totalSeconds)
        }
        if (prev != null && kotlin.math.abs(prev - triggerAtMillis) < 500L) {
            val existing = PendingIntent.getBroadcast(
                this,
                reqCode,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (existing != null) return
        }
        scheduledAlarmTargets[timerId] = triggerAtMillis

        val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val canExact = AlarmScheduler(this).canScheduleExactAlarms()
        try {
            if (canExact) {
                val showIntent = PendingIntent.getActivity(
                    this,
                    timerShowRequestCode(timerId),
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra(NowBarNotification.EXTRA_INITIAL_TAB, NowBarNotification.INITIAL_TAB_TIMER)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent),
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } catch (_: SecurityException) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        }
    }

    private fun cancelTimerAlarm(timerId: Long = 0L) {
        scheduledAlarmTargets.remove(timerId)
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(this, TimerReceiver::class.java).apply {
            action = TimerReceiver.ACTION_TIMER_EXPIRED
        }
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            timerAlarmRequestCode(timerId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
        val showPi = PendingIntent.getActivity(
            this,
            timerShowRequestCode(timerId),
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (showPi != null) {
            showPi.cancel()
        }
    }

    private fun cancelAllTimerAlarms() {
        val ids = (scheduledAlarmTargets.keys + 0L).toSet()
        for (id in ids) {
            cancelTimerAlarm(id)
        }
    }

    companion object {
        private const val TAG = "TimerService"

        const val NOTIFICATION_ID = 42001
        const val CHANNEL_ID = "lucid_timer_nowbar"
        const val RING_CHANNEL_ID = "lucid_timer_ringing"

        const val ACTION_START = "com.lucid.alarm.timer.START"
        const val ACTION_START_MULTI = "com.lucid.alarm.timer.START_MULTI"
        const val ACTION_FOCUS_TIMER = "com.lucid.alarm.timer.FOCUS_TIMER"
        const val ACTION_PAUSE = "com.lucid.alarm.timer.PAUSE"
        const val ACTION_PAUSE_MULTI = "com.lucid.alarm.timer.PAUSE_MULTI"
        const val ACTION_RESUME = "com.lucid.alarm.timer.RESUME"
        const val ACTION_ADJUST = "com.lucid.alarm.timer.ADJUST"
        const val ACTION_CANCEL = "com.lucid.alarm.timer.CANCEL"
        const val ACTION_CANCEL_MULTI = "com.lucid.alarm.timer.CANCEL_MULTI"
        const val ACTION_SYNC_MULTI = "com.lucid.alarm.timer.SYNC_MULTI"
        const val ACTION_DISMISS_TIMER = "com.lucid.alarm.timer.DISMISS"
        const val ACTION_ADD_ONE_MINUTE = "com.lucid.alarm.timer.ADD_ONE_MINUTE"
        const val ACTION_TIMER_EXPIRED = TimerReceiver.ACTION_TIMER_EXPIRED
        const val ACTION_TIMER_RINGING_DISMISSED = "com.lucid.alarm.timer.RINGING_DISMISSED"
        const val ACTION_NOTIFICATION_DISMISSED = "com.lucid.alarm.timer.NOTIFICATION_DISMISSED"

        const val EXTRA_SECONDS = "extra_seconds"
        const val EXTRA_TOTAL_SECONDS = "extra_total_seconds"
        const val EXTRA_DELTA_SECONDS = "extra_delta_seconds"
        const val EXTRA_TIMER_ID = "extra_timer_id"
        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_REMAINING_MILLIS = "extra_remaining_millis"
        const val EXTRA_END_REALTIME = "extra_end_realtime"
        const val EXTRA_END_TIMESTAMP = "extra_end_timestamp"

        const val NOTIFICATION_BASE_MULTI_ID = 20000

        private const val RING_DISMISS_REQUEST = 9201
        private const val RING_ADD_REQUEST = 9202
        private const val RING_DELETE_REQUEST = 9203
        private const val RING_FULLSCREEN_REQUEST = 9204
        private const val TIMER_ALARM_REQUEST_BASE = 100_000
        private const val TIMER_SHOW_REQUEST_BASE = 200_000

        fun timerAlarmRequestCode(timerId: Long): Int =
            TIMER_ALARM_REQUEST_BASE + (timerId.coerceAtLeast(0L) % 50_000L).toInt()

        fun timerShowRequestCode(timerId: Long): Int =
            TIMER_SHOW_REQUEST_BASE + (timerId.coerceAtLeast(0L) % 50_000L).toInt()

        fun start(context: Context, seconds: Int) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SECONDS, seconds)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun startMultiTimer(context: Context, timerId: Long, label: String, secondsLeft: Int, totalSeconds: Int) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_START_MULTI
                putExtra(EXTRA_TIMER_ID, timerId)
                putExtra(EXTRA_LABEL, label)
                putExtra(EXTRA_SECONDS, secondsLeft)
                putExtra(EXTRA_TOTAL_SECONDS, totalSeconds)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun focusTimer(
            context: Context,
            timerId: Long,
            label: String,
            secondsLeft: Int,
            totalSeconds: Int,
            remainingMillis: Long = 0L,
            endRealtime: Long = 0L,
            endTimestamp: Long = 0L
        ) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_FOCUS_TIMER
                putExtra(EXTRA_TIMER_ID, timerId)
                putExtra(EXTRA_LABEL, label)
                putExtra(EXTRA_SECONDS, secondsLeft)
                putExtra(EXTRA_TOTAL_SECONDS, totalSeconds)
                putExtra(EXTRA_REMAINING_MILLIS, remainingMillis)
                putExtra(EXTRA_END_REALTIME, endRealtime)
                putExtra(EXTRA_END_TIMESTAMP, endTimestamp)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun pause(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply { action = ACTION_PAUSE }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun pauseMultiTimer(context: Context, timerId: Long) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_PAUSE_MULTI
                putExtra(EXTRA_TIMER_ID, timerId)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun resume(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply { action = ACTION_RESUME }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun adjust(context: Context, deltaSeconds: Int) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_ADJUST
                putExtra(EXTRA_DELTA_SECONDS, deltaSeconds)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply { action = ACTION_CANCEL }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun stopMultiTimer(context: Context, timerId: Long) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_CANCEL_MULTI
                putExtra(EXTRA_TIMER_ID, timerId)
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun syncActiveTimers(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply { action = ACTION_SYNC_MULTI }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun dismiss(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_DISMISS_TIMER
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }

        fun addOneMinute(context: Context) {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_ADD_ONE_MINUTE
            }
            NowBarNotification.safeStartForegroundService(context, intent)
        }
    }
}
