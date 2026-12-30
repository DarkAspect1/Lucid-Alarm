package com.lucid.alarm.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager
import android.util.Log
import com.lucid.alarm.AlarmApplication
import com.lucid.alarm.MainActivity
import com.lucid.alarm.data.prefs.SettingsDataStore
import com.lucid.alarm.service.NowBarNotification
import com.lucid.alarm.service.TimerService
import com.lucid.alarm.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.intent.action.TIME_SET",
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
        if (action !in validActions) return

        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (userManager != null && !userManager.isUserUnlocked) {
            return
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Lucid:BootWakeLock"
        ).apply { setReferenceCounted(false) }
        wakeLock.acquire(30_000L)

        val pendingResult = goAsync()
        val app = context.applicationContext as AlarmApplication
        val alarmDao = app.database.alarmDao()
        val timerRepository = app.timerRepository
        val settings = SettingsDataStore(context.applicationContext)
        val scheduler = AlarmScheduler(context.applicationContext)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val globalUpcomingEnabled = runCatching { settings.upcomingAlarmEnabledFlow.first() }.getOrDefault(false)
                val rawUpcomingMinutes = runCatching { settings.rawUpcomingAlarmMinutesFlow.first() }.getOrDefault(0)
                val now = System.currentTimeMillis()

                val activeOrSkippedAlarms = alarmDao.getActiveOrSkippedAlarmsSync()
                for (alarm in activeOrSkippedAlarms) {
                    val lead = if (!alarm.effectiveUpcomingNotification(globalUpcomingEnabled)) {
                        0
                    } else if (alarm.upcomingNotificationLeadMinutes > 0) {
                        alarm.upcomingNotificationLeadMinutes
                    } else {
                        rawUpcomingMinutes
                    }
                    runCatching {
                        if (!alarm.isEnabled && alarm.skipUntilEpochMillis > 0L) {
                            if (alarm.skipUntilEpochMillis > now) {
                                scheduler.scheduleAlarm(alarm, lead)
                            } else if (alarm.daysOfWeek.isNotEmpty()) {
                                val reactivated = alarm.copy(isEnabled = true, skipUntilEpochMillis = 0L)
                                alarmDao.update(reactivated)
                                scheduler.scheduleAlarm(reactivated, lead)
                            } else {
                                alarmDao.update(alarm.copy(skipUntilEpochMillis = 0L))
                            }
                        } else if (alarm.isEnabled) {
                            scheduler.scheduleAlarm(alarm, lead)
                        }
                    }.onFailure { e ->
                        Log.e("BootReceiver", "Unable to reschedule alarm ${alarm.id} for $action", e)
                    }
                }

                // Sanitize and restore any running/paused timers from DB
                val allStoredTimers = runCatching { timerRepository.getRunningOrPausedTimers() }
                    .getOrDefault(emptyList())
                for (timer in allStoredTimers) {
                    if (timer.durationMillis <= 0L || (timer.isPaused && timer.remainingMillis <= 0L)) {
                        runCatching {
                            timerRepository.updateTimerState(
                                timer.id,
                                timer.durationMillis.coerceAtLeast(0L),
                                0L,
                                isRunning = false,
                                isPaused = false
                            )
                        }
                    } else if (timer.isRunning && (timer.endTimestamp <= 0L || timer.endTimestamp < now - 60_000L)) {
                        runCatching {
                            timerRepository.updateTimerState(
                                timer.id,
                                timer.durationMillis,
                                0L,
                                isRunning = false,
                                isPaused = false
                            )
                        }
                    }
                }

                val runningTimers = runCatching { timerRepository.getRunningOrPausedTimers() }
                    .getOrDefault(emptyList())
                    .filter { it.isRunning && it.endTimestamp > now - 60_000L }
                if (runningTimers.isNotEmpty()) {
                    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                    for (timer in runningTimers) {
                        if (timer.endTimestamp <= now) {
                            val fireIntent = Intent(context.applicationContext, TimerReceiver::class.java).apply {
                                this.action = TimerReceiver.ACTION_TIMER_EXPIRED
                                putExtra(TimerService.EXTRA_TIMER_ID, timer.id)
                                putExtra(TimerService.EXTRA_LABEL, timer.label)
                                putExtra(TimerService.EXTRA_TOTAL_SECONDS, (timer.durationMillis / 1000L).toInt())
                            }
                            context.applicationContext.sendBroadcast(fireIntent)
                        } else {
                            val timerIntent = Intent(context.applicationContext, TimerReceiver::class.java).apply {
                                this.action = TimerReceiver.ACTION_TIMER_EXPIRED
                                putExtra(TimerService.EXTRA_TIMER_ID, timer.id)
                                putExtra(TimerService.EXTRA_LABEL, timer.label)
                                putExtra(TimerService.EXTRA_TOTAL_SECONDS, (timer.durationMillis / 1000L).toInt())
                            }
                            val pi = PendingIntent.getBroadcast(
                                context.applicationContext,
                                TimerService.timerAlarmRequestCode(timer.id),
                                timerIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            runCatching {
                                if (scheduler.canScheduleExactAlarms()) {
                                    val showIntent = PendingIntent.getActivity(
                                        context.applicationContext,
                                        TimerService.timerShowRequestCode(timer.id),
                                        Intent(context.applicationContext, MainActivity::class.java).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                            putExtra(NowBarNotification.EXTRA_INITIAL_TAB, NowBarNotification.INITIAL_TAB_TIMER)
                                        },
                                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                    )
                                    alarmManager.setAlarmClock(
                                        AlarmManager.AlarmClockInfo(timer.endTimestamp, showIntent),
                                        pi
                                    )
                                } else {
                                    alarmManager.setAndAllowWhileIdle(
                                        AlarmManager.RTC_WAKEUP,
                                        timer.endTimestamp,
                                        pi
                                    )
                                }
                            }
                        }
                    }
                    if (runningTimers.any { it.endTimestamp > now }) {
                        runCatching { TimerService.syncActiveTimers(context.applicationContext) }
                    }
                }

                WidgetUpdater.updateAllWidgets(context.applicationContext)
            } finally {
                pendingResult.finish()
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
            }
        }
    }
}
