package com.lucid.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.lucid.alarm.data.prefs.AccentColor
import com.lucid.alarm.data.prefs.AppFontStyle
import com.lucid.alarm.data.prefs.BackgroundPalette
import com.lucid.alarm.data.prefs.SettingsDataStore
import com.lucid.alarm.data.prefs.ThemeMode
import com.lucid.alarm.service.TimerService
import com.lucid.alarm.service.TimerStopwatchManager
import com.lucid.alarm.ui.NowBarFormatting
import com.lucid.alarm.ui.theme.LucidAlarmTheme
import com.lucid.alarm.ui.theme.OneUiAppBackground
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class TimerRingingActivity : ComponentActivity() {

    private var timerId by mutableLongStateOf(0L)
    private var timerLabel by mutableStateOf("")
    private var totalSeconds by mutableIntStateOf(0)

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TimerService.ACTION_TIMER_RINGING_DISMISSED) {
                finishAndRemoveTask()
            }
        }
    }

    private fun getSystemLocale(): Locale {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            android.content.res.Resources.getSystem().configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            android.content.res.Resources.getSystem().configuration.locale
        }
    }

    private fun resolveTargetLocale(langCode: String): Locale {
        if (langCode.isBlank() || langCode.equals("system", ignoreCase = true)) {
            return getSystemLocale()
        }
        return Locale.forLanguageTag(langCode)
    }

    override fun attachBaseContext(newBase: Context) {
        val settings = SettingsDataStore(newBase)
        val lang = runBlocking { settings.appLanguageFlow.first() }
        val targetLocale = resolveTargetLocale(lang)
        Locale.setDefault(targetLocale)
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(targetLocale)
        config.setLayoutDirection(targetLocale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        configureLockScreenWakeup()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            window.isNavigationBarContrastEnforced = false
            @Suppress("DEPRECATION")
            window.isStatusBarContrastEnforced = false
        }

        val filter = IntentFilter(TimerService.ACTION_TIMER_RINGING_DISMISSED)
        ContextCompat.registerReceiver(
            this,
            dismissReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        applyIntent(intent)

        val settingsDataStore = SettingsDataStore(applicationContext)
        val lang = runBlocking { settingsDataStore.appLanguageFlow.first() }
        val targetLocale = resolveTargetLocale(lang)
        Locale.setDefault(targetLocale)
        val config = Configuration(resources.configuration)
        config.setLocale(targetLocale)
        config.setLayoutDirection(targetLocale)
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)

        val isRtl = android.text.TextUtils.getLayoutDirectionFromLocale(targetLocale) == android.view.View.LAYOUT_DIRECTION_RTL
        window.decorView.layoutDirection = if (isRtl) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR

        setContent {
            val timerState by TimerStopwatchManager.timer.collectAsState()
            LaunchedEffect(timerState.ringing) {
                if (timerState.ringing) {
                    timerId = timerState.timerId
                    if (timerState.label.isNotBlank()) timerLabel = timerState.label
                    if (timerState.totalSeconds > 0) totalSeconds = timerState.totalSeconds
                }
            }

            val appFontStyle by settingsDataStore.appFontStyleFlow.collectAsState(
                initial = AppFontStyle.SYSTEM_DEFAULT
            )
            val accentColor by settingsDataStore.accentColorFlow.collectAsState(
                initial = AccentColor.DEFAULT
            )
            val backgroundPalette by settingsDataStore.backgroundPaletteFlow.collectAsState(
                initial = BackgroundPalette.OBSIDIAN
            )
            val themeMode by settingsDataStore.themeModeFlow.collectAsState(
                initial = ThemeMode.SYSTEM
            )
            val darkTheme = when (themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            val uiScale by settingsDataStore.uiScaleFlow.collectAsState(
                initial = SettingsDataStore.DEFAULT_UI_SCALE
            )
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = baseDensity.density * uiScale,
                    fontScale = baseDensity.fontScale * uiScale
                )
            ) {
                LucidAlarmTheme(
                    accentColor = accentColor,
                    backgroundPalette = backgroundPalette,
                    appFontStyle = appFontStyle,
                    dark = darkTheme,
                    settingsDataStore = settingsDataStore
                ) {
                    TimerRingingScreen(
                        label = timerLabel,
                        totalSeconds = totalSeconds,
                        onDismiss = {
                            TimerService.dismiss(this)
                            finishAndRemoveTask()
                        },
                        onAddOneMinute = {
                            TimerService.addOneMinute(this)
                            finishAndRemoveTask()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent?) {
        val currentState = TimerStopwatchManager.timer.value
        timerId = intent?.getLongExtra(TimerService.EXTRA_TIMER_ID, currentState.timerId)
            ?: currentState.timerId
        timerLabel = intent?.getStringExtra(TimerService.EXTRA_LABEL)
            ?.takeIf { it.isNotBlank() }
            ?: currentState.label
        totalSeconds = intent?.getIntExtra(TimerService.EXTRA_TOTAL_SECONDS, currentState.totalSeconds)
            ?.takeIf { it > 0 }
            ?: currentState.totalSeconds
    }

    private fun configureLockScreenWakeup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(dismissReceiver) }
        super.onDestroy()
    }
}

@Composable
private fun TimerRingingScreen(
    label: String,
    totalSeconds: Int,
    onDismiss: () -> Unit,
    onAddOneMinute: () -> Unit
) {
    val accent = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onBackground
    val isLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val isDark = !isLight
    val innerColor = if (isLight) Color(0xFFF3F4F6) else Color(0xFF23242C)
    val trackColor = if (isLight) Color(0xFFD1D5DB) else Color(0xFF3A3B45)
    val secondary = textColor.copy(alpha = 0.75f)
    val redColor = Color(0xFFEF4444)

    Box(modifier = Modifier.fillMaxSize()) {
        OneUiAppBackground(dark = isDark, accentColor = accent, modifier = Modifier.fillMaxSize())

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 28.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = 24.dp)
            ) {
                Text(
                    text = label.ifBlank { stringResource(R.string.tab_timer) },
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth(0.76f)
                    .aspectRatio(1f),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokePx = 3.dp.toPx()
                    val tickLength = 10.dp.toPx()
                    val radius = min(size.width, size.height) / 2f - strokePx
                    val center = Offset(size.width / 2f, size.height / 2f)

                    drawCircle(
                        color = innerColor,
                        radius = (radius - tickLength - 6.dp.toPx()).coerceAtLeast(0f),
                        center = center
                    )

                    for (i in 0 until 60) {
                        val fraction = i / 60f
                        val angle = (-90f + 360f * fraction) * (PI / 180f).toFloat()
                        val outer = Offset(
                            center.x + radius * cos(angle),
                            center.y + radius * sin(angle)
                        )
                        val inner = Offset(
                            center.x + (radius - tickLength) * cos(angle),
                            center.y + (radius - tickLength) * sin(angle)
                        )
                        drawLine(
                            color = trackColor,
                            start = inner,
                            end = outer,
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (totalSeconds > 0) {
                        Text(
                            text = NowBarFormatting.durationShort(totalSeconds * 1000L),
                            fontSize = 18.sp,
                            color = secondary,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    Text(
                        text = if (totalSeconds >= 3600) "00:00:00" else "00:00",
                        style = TextStyle(
                            fontSize = 54.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum"
                        ),
                        color = textColor,
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Notifications,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.timer_times_up),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = accent,
                            maxLines = 1
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                FilledTonalButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = redColor,
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 40.dp, vertical = 16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.action_dismiss),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                }

                Surface(
                    onClick = onAddOneMinute,
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.2f),
                    contentColor = accent,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 15.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.timer_add_1_min),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }
                }
            }
        }
    }
}
