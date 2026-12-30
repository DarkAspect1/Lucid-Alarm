package com.lucid.alarm.service

import android.os.SystemClock
import com.lucid.alarm.AlarmApplication
import com.lucid.alarm.widget.WidgetUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class TimerSessionState(
    val running: Boolean = false,
    val totalSeconds: Int = 0,
    val secondsLeft: Int = 0,
    val endRealtime: Long = 0L,
    val finished: Boolean = false,
    val ringing: Boolean = false,
    val timerId: Long = 0L,
    val label: String = "",
    val endTimestamp: Long = 0L
) {

    val hasSession: Boolean get() = running || secondsLeft > 0 || ringing
}

data class ActiveTimerLiveState(
    val id: Long,
    val label: String,
    val durationMillis: Long,
    val remainingMillis: Long,
    val endTimestamp: Long,
    val isRunning: Boolean,
    val isPaused: Boolean,
    val isRinging: Boolean
)

data class StopwatchSessionState(
    val running: Boolean = false,
    val startRealtime: Long = 0L,
    val elapsedMillis: Long = 0L,
    val laps: List<Long> = emptyList()
) {

    val hasSession: Boolean get() = running || elapsedMillis > 0L || startRealtime != 0L

    val liveMillis: Long
        get() = if (running && startRealtime != 0L) {
            (SystemClock.elapsedRealtime() - startRealtime).coerceAtLeast(0L)
        } else {
            elapsedMillis
        }

    val latestLapSplit: Long
        get() = when {
            laps.isEmpty() -> 0L
            laps.size == 1 -> laps[0]
            else -> (laps[0] - laps[1]).coerceAtLeast(0L)
        }
}

object TimerStopwatchManager {

    private val _timer = MutableStateFlow(TimerSessionState())
    val timer: StateFlow<TimerSessionState> = _timer.asStateFlow()

    private val _stopwatch = MutableStateFlow(StopwatchSessionState())
    val stopwatch: StateFlow<StopwatchSessionState> = _stopwatch.asStateFlow()

    private val _ringingTimerIds = MutableStateFlow<Set<Long>>(emptySet())
    val ringingTimerIds: StateFlow<Set<Long>> = _ringingTimerIds.asStateFlow()

    private val _activeTimersLive = MutableStateFlow<Map<Long, ActiveTimerLiveState>>(emptyMap())
    val activeTimersLive: StateFlow<Map<Long, ActiveTimerLiveState>> = _activeTimersLive.asStateFlow()

    @Volatile
    var timerNotificationDismissedByUser: Boolean = false

    @Volatile
    var stopwatchNotificationDismissedByUser: Boolean = false

    fun markTimerRinging(
        timerId: Long = _timer.value.timerId,
        totalSeconds: Int = _timer.value.totalSeconds,
        label: String = _timer.value.label
    ) {
        _ringingTimerIds.update { it + timerId }
        val current = _timer.value
        _timer.value = current.copy(
            running = false,
            totalSeconds = if (totalSeconds > 0) totalSeconds else current.totalSeconds,
            secondsLeft = 0,
            endRealtime = 0L,
            finished = true,
            ringing = true,
            timerId = timerId,
            label = if (label.isNotBlank() || current.timerId != timerId) label else current.label,
            endTimestamp = 0L
        )
        notifyTimerWidgets()
    }

    fun clearTimerRinging(timerId: Long) {
        _ringingTimerIds.update { it - timerId }
        if (_timer.value.timerId == timerId) {
            _timer.value = _timer.value.copy(ringing = false, finished = false)
        }
        notifyTimerWidgets()
    }

    fun clearAllRinging() {
        _ringingTimerIds.value = emptySet()
        if (_timer.value.ringing) {
            _timer.value = _timer.value.copy(ringing = false, finished = false)
        }
        notifyTimerWidgets()
    }

    fun updateActiveTimersLive(map: Map<Long, ActiveTimerLiveState>) {
        _activeTimersLive.value = map
    }

    fun setTimer(
        running: Boolean,
        totalSeconds: Int,
        secondsLeft: Int,
        endRealtime: Long,
        finished: Boolean = false,
        ringing: Boolean = false,
        timerId: Long = 0L,
        label: String = "",
        endTimestamp: Long = 0L
    ) {
        _timer.value = TimerSessionState(
            running = running,
            totalSeconds = totalSeconds,
            secondsLeft = secondsLeft,
            endRealtime = endRealtime,
            finished = finished,
            ringing = ringing,
            timerId = timerId,
            label = label,
            endTimestamp = endTimestamp
        )
        notifyTimerWidgets()
    }

    fun updateTimerSecondsLeft(secondsLeft: Int) {
        val safe = secondsLeft.coerceAtLeast(0)
        if (_timer.value.secondsLeft == safe) return
        _timer.value = _timer.value.copy(secondsLeft = safe)
    }

    fun setStopwatch(
        running: Boolean,
        startRealtime: Long,
        elapsedMillis: Long,
        laps: List<Long>
    ) {
        _stopwatch.value = StopwatchSessionState(
            running = running,
            startRealtime = startRealtime,
            elapsedMillis = elapsedMillis,
            laps = laps
        )
        notifyStopwatchWidgets()
    }

    fun addStopwatchLap(lap: Long) {
        val current = _stopwatch.value
        _stopwatch.value = current.copy(laps = listOf(lap) + current.laps)
        notifyStopwatchWidgets()
    }

    fun resetAll() {
        _timer.value = TimerSessionState()
        _stopwatch.value = StopwatchSessionState()
        _ringingTimerIds.value = emptySet()
        _activeTimersLive.value = emptyMap()
        notifyTimerWidgets()
        notifyStopwatchWidgets()
    }

    private fun notifyTimerWidgets() {
        runCatching {
            if (AlarmApplication.isInitialized) {
                WidgetUpdater.updateTimerWidgets(AlarmApplication.instance)
            }
        }
    }

    private fun notifyStopwatchWidgets() {
        runCatching {
            if (AlarmApplication.isInitialized) {
                WidgetUpdater.updateStopwatchWidgets(AlarmApplication.instance)
            }
        }
    }
}
