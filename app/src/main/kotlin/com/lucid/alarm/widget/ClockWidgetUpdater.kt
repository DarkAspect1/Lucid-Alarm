package com.lucid.alarm.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object ClockWidgetUpdater {
    const val ACTION_CLOCK_TICK = "com.lucid.alarm.widget.CLOCK_TICK"
    private const val REQUEST_CLOCK_TICK = 36000

    private val receiverRegistered = AtomicBoolean(false)
    private val lastTickMinute = AtomicLong(-1L)

    private val systemTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_TIME_TICK,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    val appWidgetIds = getClockWidgetIds(context)
                    if (appWidgetIds.isEmpty()) {
                        unregisterTickReceiver(context)
                        cancelTick(context)
                        return
                    }
                    val force = intent.action != Intent.ACTION_TIME_TICK
                    updateAllClockWidgets(context, forceRender = force)
                }
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_DATE_CHANGED,
                "android.intent.action.TIME_SET" -> {
                    updateAllClockWidgets(context, forceRender = true)
                }
            }
        }
    }

    fun initialize(context: Context) {
        if (getClockWidgetIds(context).isNotEmpty()) {
            scheduleTickIfNeeded(context)
        }
    }

    fun updateClockWidget(context: Context, appWidgetId: Int) {
        val appWidgetManager = AppWidgetManager.getInstance(context)
        lastTickMinute.set(System.currentTimeMillis() / 60_000L)
        ClockWidgetProvider.updateAppWidget(context, appWidgetManager, appWidgetId)
        scheduleTickIfNeeded(context)
    }

    fun updateAllClockWidgets(context: Context, forceRender: Boolean = true) {
        val appWidgetManager = AppWidgetManager.getInstance(context)
        val appWidgetIds = getClockWidgetIds(context)
        if (appWidgetIds.isEmpty()) {
            cancelTick(context)
            unregisterTickReceiver(context)
            return
        }

        val currentMinute = System.currentTimeMillis() / 60_000L
        if (!forceRender && lastTickMinute.get() == currentMinute) {
            scheduleTickIfNeeded(context)
            return
        }
        lastTickMinute.set(currentMinute)

        for (id in appWidgetIds) {
            ClockWidgetProvider.updateAppWidget(context, appWidgetManager, id)
        }
        scheduleTickIfNeeded(context)
    }

    fun scheduleTickIfNeeded(context: Context) {
        val appWidgetIds = getClockWidgetIds(context)
        if (appWidgetIds.isEmpty()) {
            cancelTick(context)
            unregisterTickReceiver(context)
            return
        }

        ensureTickReceiverRegistered(context)

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = tickPendingIntent(context)

        val now = System.currentTimeMillis()
        val nextMinute = ((now / 60_000L) + 1L) * 60_000L
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

        try {
            if (canExact) {
                alarmManager.setExact(AlarmManager.RTC, nextMinute, pi)
            } else {
                alarmManager.setWindow(AlarmManager.RTC, nextMinute, 5_000L, pi)
            }
        } catch (_: SecurityException) {
            runCatching { alarmManager.set(AlarmManager.RTC, nextMinute, pi) }
        }
    }

    fun cancelTick(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = PendingIntent.getBroadcast(
            context,
            REQUEST_CLOCK_TICK,
            Intent(context, ClockWidgetProvider::class.java).apply { action = ACTION_CLOCK_TICK },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            alarmManager?.cancel(pi)
            pi.cancel()
        }
        unregisterTickReceiver(context)
    }

    private fun getClockWidgetIds(context: Context): IntArray {
        val appWidgetManager = AppWidgetManager.getInstance(context)
        val componentName = ComponentName(context, ClockWidgetProvider::class.java)
        return appWidgetManager.getAppWidgetIds(componentName)
    }

    private fun tickPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ClockWidgetProvider::class.java).apply {
            action = ACTION_CLOCK_TICK
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CLOCK_TICK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureTickReceiverRegistered(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction("android.intent.action.TIME_SET")
        }
        runCatching {
            ContextCompat.registerReceiver(
                appCtx,
                systemTickReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            receiverRegistered.set(false)
        }
    }

    private fun unregisterTickReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(true, false)) return
        val appCtx = context.applicationContext ?: context
        runCatching { appCtx.unregisterReceiver(systemTickReceiver) }
    }
}
