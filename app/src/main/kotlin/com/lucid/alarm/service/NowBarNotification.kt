package com.lucid.alarm.service

import android.app.ActivityManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.lucid.alarm.MainActivity
import com.lucid.alarm.R
import com.lucid.alarm.receiver.NowBarActionReceiver

data class LiveNotificationStatus(
    val notificationsEnabled: Boolean,
    val channelBlocked: Boolean,
    val canPostPromoted: Boolean,
    val batteryRestricted: Boolean,
    val fgsBlocked: Boolean
) {
    val hasIssue: Boolean
        get() = !notificationsEnabled || channelBlocked || !canPostPromoted || batteryRestricted || fgsBlocked

    val hasNotificationIssue: Boolean
        get() = !notificationsEnabled || channelBlocked || !canPostPromoted
}

class NowBarNotification(private val context: Context) {

    enum class Kind { TIMER, STOPWATCH, ALARM }

    private val density = context.resources.displayMetrics.density

    private var cachedIcon: Bitmap? = null
    private var cachedIconKey: String? = null

    fun ensureChannel(baseChannelId: String, name: String, description: String): String {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.deleteNotificationChannel("lucid_timer_ongoing")
            manager.deleteNotificationChannel("lucid_stopwatch_ongoing")
        }

        val resolvedId = resolveMigratedChannelId(manager, baseChannelId)
        val existing = manager.getNotificationChannel(resolvedId)
        if (existing == null) {
            manager.createNotificationChannel(
                NotificationChannel(resolvedId, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
                    this.description = description
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
        return resolvedId
    }

    private fun resolveMigratedChannelId(manager: NotificationManager, baseChannelId: String): String {
        val candidates = listOf(baseChannelId, "${baseChannelId}_v2", "${baseChannelId}_v3")
        for (candidate in candidates) {
            val existing = manager.getNotificationChannel(candidate)
            if (existing == null) {
                return candidate
            }
            // If user explicitly blocked the channel (IMPORTANCE_NONE), keep it so we can surface the prompt
            // rather than bypassing user choice. Only migrate away from IMPORTANCE_MIN.
            if (existing.importance != NotificationManager.IMPORTANCE_MIN) {
                return candidate
            }
            Log.w(TAG, "Channel $candidate was permanently cached at IMPORTANCE_MIN; migrating to newer channel ID")
        }
        return candidates.last()
    }

    fun largeIcon(kind: Kind, accentColor: Int, isDark: Boolean = true): Bitmap {
        val badgeSize = BADGE_SIZE_DP * density
        val shadowMargin = 4f * density
        val totalSize = (badgeSize + shadowMargin * 2f).toInt().coerceAtLeast(1)
        val key = "$kind:$accentColor:$totalSize:$isDark"
        cachedIcon?.let { if (cachedIconKey == key) return it }

        val bitmap = Bitmap.createBitmap(totalSize, totalSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val radius = BADGE_CORNER_RADIUS_DP * density
        val squircleBounds = RectF(
            shadowMargin,
            shadowMargin - 1f * density,
            shadowMargin + badgeSize,
            shadowMargin + badgeSize - 1f * density
        )

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(60, 0, 0, 0)
            maskFilter = BlurMaskFilter(2.5f * density, BlurMaskFilter.Blur.NORMAL)
        }
        val shadowBounds = RectF(
            squircleBounds.left,
            squircleBounds.top + 2f * density,
            squircleBounds.right,
            squircleBounds.bottom + 2f * density
        )
        canvas.drawRoundRect(shadowBounds, radius, radius, shadowPaint)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            squircleBounds.left,
            squircleBounds.top,
            squircleBounds.left,
            squircleBounds.bottom,
            intArrayOf(blend(accentColor, Color.WHITE, 0.08f), blend(accentColor, Color.BLACK, 0.08f)),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(squircleBounds, radius, radius, paint)

        val glyphRes = when (kind) {
            Kind.STOPWATCH -> R.drawable.ic_stopwatch
            Kind.ALARM -> R.drawable.ic_alarm
            Kind.TIMER -> R.drawable.ic_hourglass
        }
        ResourcesCompat.getDrawable(context.resources, glyphRes, null)?.let { glyph ->
            val iconColor = if (isDark) Color.WHITE else 0xFF1E2024.toInt()
            glyph.setTint(iconColor)
            val glyphSize = (squircleBounds.width() * GLYPH_SIZE_FRACTION).toInt()
            val insetX = (squircleBounds.left + (squircleBounds.width() - glyphSize) / 2f).toInt()
            val insetY = (squircleBounds.top + (squircleBounds.height() - glyphSize) / 2f).toInt()
            glyph.setBounds(insetX, insetY, insetX + glyphSize, insetY + glyphSize)
            glyph.draw(canvas)
        }
        cachedIcon = bitmap
        cachedIconKey = key
        return bitmap
    }

    fun openAppPendingIntent(initialTab: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(EXTRA_INITIAL_TAB, initialTab)
        }
        val requestCode = if (initialTab == INITIAL_TAB_STOPWATCH) {
            OPEN_STOPWATCH_REQUEST
        } else {
            OPEN_TIMER_REQUEST
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun actionPendingIntent(
        action: String,
        targetService: String,
        requestCode: Int,
        extras: Bundle? = null
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode,
        Intent(context, NowBarActionReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_TARGET_SERVICE, targetService)
            if (extras != null) putExtras(extras)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun buildLiveUpdateExtras(
        formattedTime: String,
        subtitleText: String,
        accentColorInt: Int,
        badgeBitmap: Bitmap,
        pausedChipText: String? = null
    ): Bundle = Bundle().apply {
        // androidx.core is 1.10.1 (< 1.17.0), so request promotion via the platform extra
        // (and never set Notification.FLAG_PROMOTED_ONGOING manually).
        putBoolean("android.requestPromotedOngoing", true)
        val chipText = compactChipText(pausedChipText ?: formattedTime)
        if (chipText.isNotEmpty()) {
            putString("android.shortCriticalText", chipText)
        }
        putInt("android.ongoingActivityNoti.style", 1)
        putString("android.ongoingActivityNoti.primaryInfo", formattedTime)
        putString("android.ongoingActivityNoti.secondaryInfo", subtitleText)
        putString("android.ongoingActivityNoti.nowbarPrimaryInfo", formattedTime)
        putString("android.ongoingActivityNoti.nowbarSecondaryInfo", subtitleText)
        putInt("android.ongoingActivityNoti.chipBgColor", accentColorInt)
        runCatching {
            Icon.createWithBitmap(badgeBitmap)
        }.getOrNull()?.let { icon ->
            putParcelable("android.ongoingActivityNoti.chipIcon", icon)
            putParcelable("android.ongoingActivityNoti.secondaryInfoIcon", icon)
        }
        putString("android.ongoingActivityNoti.chipExpandedText", formattedTime)
        putInt("android.ongoingActivityNoti.actionType", 1)
        putInt("android.ongoingActivityNoti.actionPrimarySet", 0)
    }

    fun logPromotionDiagnostics(
        tag: String,
        notification: Notification,
        notificationId: Int,
        channelId: String
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notificationsEnabled = manager.areNotificationsEnabled()
        val channel = manager.getNotificationChannel(channelId)
        val channelImportance = channel?.importance ?: -1

        val canPostPromoted: Boolean? = if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                NotificationManager::class.java
                    .getMethod("canPostPromotedNotifications")
                    .invoke(manager) as? Boolean
            }.getOrNull()
        } else null

        val hasPromotableCharacteristics: Boolean? = if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                Notification::class.java
                    .getMethod("hasPromotableCharacteristics")
                    .invoke(notification) as? Boolean
            }.getOrNull()
        } else null

        val hasPromotedFlagOnActive: Boolean? = if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                val flag = Notification::class.java.getField("FLAG_PROMOTED_ONGOING").getInt(null)
                val active = manager.activeNotifications.firstOrNull { it.id == notificationId }?.notification
                if (active != null) (active.flags and flag) != 0 else null
            }.getOrNull()
        } else null

        if (!notificationsEnabled || channelImportance == NotificationManager.IMPORTANCE_NONE ||
            canPostPromoted == false || hasPromotableCharacteristics == false
        ) {
            Log.w(
                tag,
                "LiveNotif diagnostics id=$notificationId channel=$channelId " +
                    "areNotificationsEnabled=$notificationsEnabled " +
                    "channelImportance=$channelImportance " +
                    "canPostPromoted=$canPostPromoted " +
                    "hasPromotableCharacteristics=$hasPromotableCharacteristics " +
                    "flagPromotedOngoing=$hasPromotedFlagOnActive"
            )
        } else {
            Log.d(
                tag,
                "LiveNotif diagnostics id=$notificationId channel=$channelId " +
                    "areNotificationsEnabled=$notificationsEnabled " +
                    "channelImportance=$channelImportance " +
                    "canPostPromoted=$canPostPromoted " +
                    "hasPromotableCharacteristics=$hasPromotableCharacteristics " +
                    "flagPromotedOngoing=$hasPromotedFlagOnActive"
            )
        }
    }

    private fun blend(color: Int, towards: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val r = (Color.red(color) + (Color.red(towards) - Color.red(color)) * f).toInt()
        val g = (Color.green(color) + (Color.green(towards) - Color.green(color)) * f).toInt()
        val b = (Color.blue(color) + (Color.blue(towards) - Color.blue(color)) * f).toInt()
        return Color.argb(Color.alpha(color), r, g, b)
    }

    companion object {
        private const val TAG = "NowBarNotification"
        private const val PREFS_DIAG = "lucid_live_notif_diag"
        private const val KEY_FGS_BLOCKED = "fgs_blocked"
        private const val ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS =
            "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"

        const val EXTRA_INITIAL_TAB = "INITIAL_TAB"

        const val INITIAL_TAB_ALARMS = "ALARMS"
        const val INITIAL_TAB_WORLD_CLOCK = "WORLD_CLOCK"
        const val INITIAL_TAB_TIMER = "TIMER"
        const val INITIAL_TAB_STOPWATCH = "STOPWATCH"

        const val EXTRA_TARGET_SERVICE = "com.lucid.alarm.nowbar.TARGET_SERVICE"

        const val TARGET_TIMER = "timer"
        const val TARGET_STOPWATCH = "stopwatch"

        const val LEFT_TIMER_REQUEST = 9102
        const val RIGHT_TIMER_REQUEST = 9103
        const val DELETE_TIMER_REQUEST = 9108

        const val LEFT_STOPWATCH_REQUEST = 9106
        const val RIGHT_STOPWATCH_REQUEST = 9107
        const val DELETE_STOPWATCH_REQUEST = 9109

        private const val OPEN_TIMER_REQUEST = 9104
        private const val OPEN_STOPWATCH_REQUEST = 9105

        private const val BADGE_CORNER_RADIUS_DP = 18f
        private const val BADGE_SIZE_DP = 54f
        private const val GLYPH_SIZE_FRACTION = 0.56f

        fun compactChipText(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length < 7) return trimmed
            // Keep under 7 characters so it fits the 96dp Live chip cleanly
            return trimmed.take(6)
        }

        fun safeStartForegroundService(context: Context, intent: Intent): Boolean {
            return try {
                ContextCompat.startForegroundService(context, intent)
                clearFgsBlocked(context)
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.e(
                    TAG,
                    "ForegroundServiceStartNotAllowedException starting ${intent.component?.className} action=${intent.action}; app may be in Samsung Sleeping/Deep Sleeping apps",
                    e
                )
                recordFgsBlocked(context)
                false
            } catch (e: IllegalStateException) {
                Log.e(TAG, "IllegalStateException starting foreground service action=${intent.action}", e)
                recordFgsBlocked(context)
                false
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException starting foreground service action=${intent.action}", e)
                false
            }
        }

        fun recordFgsBlocked(context: Context) {
            context.applicationContext
                .getSharedPreferences(PREFS_DIAG, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FGS_BLOCKED, true)
                .apply()
        }

        fun clearFgsBlocked(context: Context) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_DIAG, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_FGS_BLOCKED, false)) {
                prefs.edit().putBoolean(KEY_FGS_BLOCKED, false).apply()
            }
        }

        fun inspectLiveNotificationStatus(context: Context): LiveNotificationStatus {
            val appCtx = context.applicationContext
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notificationsEnabled = manager.areNotificationsEnabled()

            val timerChannels = listOf(
                TimerService.CHANNEL_ID,
                "${TimerService.CHANNEL_ID}_v2",
                "${TimerService.CHANNEL_ID}_v3"
            )
            val stopwatchChannels = listOf(
                StopwatchService.CHANNEL_ID,
                "${StopwatchService.CHANNEL_ID}_v2",
                "${StopwatchService.CHANNEL_ID}_v3"
            )
            val channelBlocked = (timerChannels + stopwatchChannels).any { id ->
                manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE
            }

            val canPostPromoted = if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    NotificationManager::class.java
                        .getMethod("canPostPromotedNotifications")
                        .invoke(manager) as? Boolean
                }.getOrNull() ?: true
            } else {
                true
            }

            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val bgRestricted = am?.isBackgroundRestricted == true
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val ignoringBattery = pm?.isIgnoringBatteryOptimizations(appCtx.packageName) ?: true
            val batteryRestricted = bgRestricted || !ignoringBattery

            val fgsBlocked = appCtx
                .getSharedPreferences(PREFS_DIAG, Context.MODE_PRIVATE)
                .getBoolean(KEY_FGS_BLOCKED, false)

            return LiveNotificationStatus(
                notificationsEnabled = notificationsEnabled,
                channelBlocked = channelBlocked,
                canPostPromoted = canPostPromoted,
                batteryRestricted = batteryRestricted,
                fgsBlocked = fgsBlocked
            )
        }

        fun openLiveNotificationSettings(context: Context) {
            val promotionIntent = Intent(ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(promotionIntent)
            } catch (_: ActivityNotFoundException) {
                val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(fallback) }
            }
        }

        fun openBatterySettings(context: Context) {
            val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(requestIntent)
            } catch (_: Exception) {
                val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(fallback) }
            }
        }
    }
}
