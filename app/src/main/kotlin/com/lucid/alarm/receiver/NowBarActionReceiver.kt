package com.lucid.alarm.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lucid.alarm.service.NowBarNotification
import com.lucid.alarm.service.StopwatchService
import com.lucid.alarm.service.TimerService
import com.lucid.alarm.service.TimerStopwatchManager

class NowBarActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val target = intent.getStringExtra(NowBarNotification.EXTRA_TARGET_SERVICE)

        if (action == TimerService.ACTION_NOTIFICATION_DISMISSED && target == NowBarNotification.TARGET_TIMER) {
            TimerStopwatchManager.timerNotificationDismissedByUser = true
            return
        }
        if (action == StopwatchService.ACTION_NOTIFICATION_DISMISSED && target == NowBarNotification.TARGET_STOPWATCH) {
            TimerStopwatchManager.stopwatchNotificationDismissedByUser = true
            return
        }

        val serviceClass = when (target) {
            NowBarNotification.TARGET_TIMER -> TimerService::class.java
            NowBarNotification.TARGET_STOPWATCH -> StopwatchService::class.java
            else -> return
        }

        val forward = Intent(context, serviceClass).apply {
            this.action = action
            putExtras(intent)
        }
        NowBarNotification.safeStartForegroundService(context, forward)
    }
}
