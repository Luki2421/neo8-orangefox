/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-FileCopyrightText: Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 *
 * PowerInsight z PenguinOS (packages/apps/Settings, fuelgauge/powerinsight) przeniesiony do Franken Flashera:
 * zamiast uslugi systemowej power_insight (Binder) silnik PowerInsightEngine w procesie aplikacji.
 */

package pl.luki.frankenflasher.powerinsight

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.luki.frankenflasher.tr
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Immutable
data class PowerInsightConfig(
    val notificationEnabled: Boolean = false,
    val monitorInterval: Int = 10_000,
    val autoResetLevelEnabled: Boolean = false,
    val autoResetLevel: Int = 100,
    val resetOnPlugged: Boolean = false,
    val resetOnReboot: Boolean = false,
    val batteryAlarmEnabled: Boolean = false,
    val batteryLowThreshold: Int = 20,
    val batteryHighThreshold: Int = 80,
    val alarmFrequency: Int = 0,
    val alarmSound: String? = null,
    val alarmVibrate: Boolean = false,
    val fullChargeAlarmEnabled: Boolean = false,
    /** Franken: moc w watach zamiast pradu w mA. */
    val unitWatts: Boolean = false,
)

@Immutable
data class PowerInsightUiState(
    val loading: Boolean = true,
    val serviceAvailable: Boolean = false,
    val monitoringEnabled: Boolean = false,
    val stats: PowerInsightStats = PowerInsightStats(),
    val flow: List<PowerInsightFlowSample> = emptyList(),
    val history: List<PowerInsightHistoryBucket> = emptyList(),
    val apps: List<PowerInsightAppUsage> = emptyList(),
    val config: PowerInsightConfig = PowerInsightConfig(),
    /** Franken: uprawnienie BATTERY_STATS (zuzycie aplikacji, stan zdrowia baterii z BatteryManager). */
    val appUsageAvailable: Boolean = true,
    /** Franken: wynik nadania BATTERY_STATS przez roota (su -c pm grant). */
    val rootMessage: String? = null,
)

class PowerInsightViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        const val TAG = "PowerInsightVM"

        const val FAST_POLL_MS = 2_000L

        const val SLOW_POLL_MS = 15_000L

        /** Minuty probek pradu dla wykresu (getCurrentFlow przyjmuje minuty, jak w PenguinOS). */
        const val FLOW_SAMPLE_COUNT = 60
        const val APP_LIMIT = 50
        const val BATTERY_STATS = "android.permission.BATTERY_STATS"
    }

    private val engine = PowerInsightEngine.get(app)

    private val _state = MutableStateFlow(PowerInsightUiState())
    val state: StateFlow<PowerInsightUiState> = _state.asStateFlow()

    private val writeGeneration = AtomicInteger(0)

    init {
        viewModelScope.launch {
            _state.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collectLatest { active -> if (active) runPolling() }
        }
    }

    private suspend fun runPolling() {
        var lastSlowPoll = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val includeSlow = now - lastSlowPoll >= SLOW_POLL_MS
            if (includeSlow) lastSlowPoll = now
            refresh(includeSlow = includeSlow)
            delay(FAST_POLL_MS)
        }
    }

    private fun hasBatteryStats(): Boolean =
        getApplication<Application>().checkSelfPermission(BATTERY_STATS) == PackageManager.PERMISSION_GRANTED

    private suspend fun refresh(includeSlow: Boolean) = withContext(Dispatchers.IO) {
        try {
            val generation = writeGeneration.get()
            val stats = engine.batteryState
            val flow = engine.getCurrentFlow(FLOW_SAMPLE_COUNT).toList()
            val enabled = engine.isEnabled
            val history = if (includeSlow) engine.history.toList() else null
            val apps = if (includeSlow) engine.getAppUsageSinceLastCharge(APP_LIMIT).toList() else null
            val permission = hasBatteryStats()

            val stale = writeGeneration.get() != generation

            _state.update { current ->
                current.copy(
                    loading = false,
                    serviceAvailable = true,
                    monitoringEnabled = if (stale) current.monitoringEnabled else enabled,
                    stats = stats,
                    flow = flow,
                    history = history ?: current.history,
                    apps = apps ?: current.apps,
                    config = if (stale) current.config else stats.toConfig(),
                    appUsageAvailable = permission,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "refresh failed", e)
            _state.update { it.copy(loading = false) }
        }
    }

    private fun PowerInsightStats.toConfig() = PowerInsightConfig(
        notificationEnabled = isNotificationEnabled,
        monitorInterval = monitorInterval,
        autoResetLevelEnabled = isAutoResetLevelEnabled,
        autoResetLevel = autoResetLevel,
        resetOnPlugged = isResetOnPlugged,
        resetOnReboot = isResetOnReboot,
        batteryAlarmEnabled = isBatteryAlarmEnabled,
        batteryLowThreshold = batteryLowThreshold,
        batteryHighThreshold = batteryHighThreshold,
        alarmFrequency = alarmFrequency,
        alarmSound = batteryAlarmSound,
        alarmVibrate = isBatteryAlarmVibrate,
        fullChargeAlarmEnabled = isFullChargeAlarmEnabled,
        unitWatts = isUnitWatts,
    )

    private fun commit(
        optimistic: (PowerInsightConfig) -> PowerInsightConfig,
        push: (PowerInsightEngine) -> Unit,
    ) {
        writeGeneration.incrementAndGet()
        _state.update { it.copy(config = optimistic(it.config)) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                push(engine)
            } catch (e: Exception) {
                Log.e(TAG, "engine write failed", e)
            } finally {
                writeGeneration.incrementAndGet()
            }
        }
    }

    fun setEnabled(value: Boolean) {
        writeGeneration.incrementAndGet()
        _state.update { it.copy(monitoringEnabled = value) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                engine.setEnabled(value)
            } catch (e: Exception) {
                Log.e(TAG, "setEnabled failed", e)
            } finally {
                writeGeneration.incrementAndGet()
            }
        }
    }

    fun setNotificationEnabled(value: Boolean) = commit(
        { it.copy(notificationEnabled = value) },
        { it.setNotificationEnabled(value) },
    )

    fun setUnitWatts(value: Boolean) = commit(
        { it.copy(unitWatts = value) },
        { it.setUnitWatts(value) },
    )

    fun setMonitorInterval(value: Int) = commit(
        { it.copy(monitorInterval = value) },
        { it.setMonitorInterval(value) },
    )

    fun setAutoResetLevelEnabled(value: Boolean) = commit(
        { it.copy(autoResetLevelEnabled = value) },
        { it.setAutoResetLevelEnabled(value) },
    )

    fun setAutoResetLevel(value: Int) {
        val clamped = value.coerceIn(1, 100)
        commit({ it.copy(autoResetLevel = clamped) }, { it.setAutoResetLevel(clamped) })
    }

    fun setResetOnPlugged(value: Boolean) = commit(
        { it.copy(resetOnPlugged = value) },
        { it.setResetOnPlugged(value) },
    )

    fun setResetOnReboot(value: Boolean) = commit(
        { it.copy(resetOnReboot = value) },
        { it.setResetOnReboot(value) },
    )

    fun setBatteryAlarmEnabled(value: Boolean) = commit(
        { it.copy(batteryAlarmEnabled = value) },
        { it.setBatteryAlarmEnabled(value) },
    )

    fun setAlarmThresholds(low: Int, high: Int) {
        val safeLow = low.coerceIn(1, 99)
        val safeHigh = high.coerceIn(safeLow, 99)
        commit(
            { it.copy(batteryLowThreshold = safeLow, batteryHighThreshold = safeHigh) },
            {
                it.setBatteryLowThreshold(safeLow)
                it.setBatteryHighThreshold(safeHigh)
            },
        )
    }

    fun setAlarmFrequency(value: Int) = commit(
        { it.copy(alarmFrequency = value) },
        { it.setAlarmFrequency(value) },
    )

    fun setFullChargeAlarmEnabled(value: Boolean) = commit(
        { it.copy(fullChargeAlarmEnabled = value) },
        { it.setFullChargeAlarmEnabled(value) },
    )

    fun setAlarmVibrate(value: Boolean) = commit(
        { it.copy(alarmVibrate = value) },
        { it.setBatteryAlarmVibrate(value) },
    )

    fun setAlarmSound(uri: String?) = commit(
        { it.copy(alarmSound = uri) },
        { it.setBatteryAlarmSound(uri ?: "") },
    )

    fun resetStats() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                engine.resetStats()
            } catch (e: Exception) {
                Log.e(TAG, "resetStats failed", e)
                return@launch
            }
            refresh(includeSlow = true)
        }
    }

    /**
     * Franken: BATTERY_STATS ma poziom "development", wiec nadaje je "pm grant" z powloki (adb albo root) - takze gdy
     * aplikacja nie jest wbudowana w system albo miks byl zbudowany starszym Frankenem (bez wpisu w privapp-permissions).
     */
    fun grantWithRoot() {
        viewModelScope.launch(Dispatchers.IO) {
            val pkg = getApplication<Application>().packageName
            val msg = try {
                val p = ProcessBuilder("su", "-c", "pm grant $pkg $BATTERY_STATS").redirectErrorStream(true).start()
                val out = StringBuilder()
                val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } }
                reader.start()
                val done = p.waitFor(30, TimeUnit.SECONDS)
                if (!done) p.destroy()
                reader.join(1000)
                when {
                    hasBatteryStats() -> null
                    !done -> tr("su: brak odpowiedzi w 30 s - zgoda w menedzerze roota?",
                        "su: no answer in 30 s - allowed in the root manager?", "su: нет ответа за 30 с - разрешено в менеджере root?")
                    else -> "su: ${p.exitValue()} ${out.toString().trim()}".trim() + " - " +
                        tr("zezwol Franken Flasherowi na root (APatch/Magisk/KernelSU) albo z komputera: adb shell pm grant $pkg $BATTERY_STATS",
                            "allow root for Franken Flasher (APatch/Magisk/KernelSU) or from a computer: adb shell pm grant $pkg $BATTERY_STATS",
                            "разрешите root для Franken Flasher (APatch/Magisk/KernelSU) или с компьютера: adb shell pm grant $pkg $BATTERY_STATS")
                }
            } catch (e: Exception) {
                tr("brak roota (${e.message}) - z komputera: adb shell pm grant $pkg $BATTERY_STATS",
                    "no root (${e.message}) - from a computer: adb shell pm grant $pkg $BATTERY_STATS",
                    "нет root (${e.message}) - с компьютера: adb shell pm grant $pkg $BATTERY_STATS")
            }
            Log.i(TAG, "pm grant BATTERY_STATS: ${msg ?: "OK"}")
            _state.update { it.copy(rootMessage = msg, appUsageAvailable = hasBatteryStats()) }
            refresh(includeSlow = true)
        }
    }
}
