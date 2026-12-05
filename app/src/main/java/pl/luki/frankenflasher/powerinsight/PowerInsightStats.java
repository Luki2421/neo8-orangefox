/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 *
 * Przeniesione do Franken Flashera z PenguinOS (com.android.internal.os) - zwykla klasa danych w procesie aplikacji
 * zamiast klasy przekazywanej przez Binder.
 */

package pl.luki.frankenflasher.powerinsight;

public class PowerInsightStats implements Cloneable {
    public int level;
    public boolean isCharging;
    public int temp;
    public int voltage;
    public int currentNow;
    public String health = "Unknown";
    public long screenOnTime;
    public long screenOffTime;
    public long deepSleepTime;
    public float activeDrainRate;
    public float idleDrainRate;
    public int totalCapacity;
    public int currentCapacity;
    public float healthPercent;
    public int cycleCount;
    public float capacityHealth;
    public float cycleHealth;
    public int status;
    public int plugged;
    public long awakeTime;
    public int batteryDrainScreenOn;
    public int batteryDrainScreenOff;
    public int minCurrent;
    public int maxCurrent;
    public int avgCurrent;
    public float powerWatts;
    /** Franken: moc jak prad - minimum, maksimum i srednia [mW] (|prad| x napiecie z tej samej chwili). */
    public int minPowerMw;
    public int maxPowerMw;
    public int avgPowerMw;
    /** Franken: ekran i powiadomienie w watach zamiast miliamperow. */
    public boolean isUnitWatts;
    
    // Settings state
    public boolean isNotificationEnabled;
    public int monitorInterval;
    public boolean isAutoResetLevelEnabled;
    public int autoResetLevel;
    public boolean isResetOnPlugged;
    public boolean isResetOnReboot;
    public boolean isBatteryAlarmEnabled;
    public int batteryLowThreshold;
    public int batteryHighThreshold;
    public int alarmFrequency;
    public boolean isFullChargeAlarmEnabled;
    public String batteryAlarmSound;
    public boolean isBatteryAlarmVibrate;

    // Charging stats
    public long chargingStartTime;
    public long chargingEndTime;
    public long chargingDurationTime;
    public int chargingLevelCharged;
    public int chargingMahCharged;
    public float chargingRatePercentPerHour;
    public long chargingScreenOnTime;
    public int chargingScreenOnLevelCharged;
    public int chargingScreenOnMahCharged;
    public float chargingScreenOnRatePercentPerHour;
    public long chargingScreenOffTime;
    public int chargingScreenOffLevelCharged;
    public int chargingScreenOffMahCharged;
    public float chargingScreenOffRatePercentPerHour;

    // Franken: skad pochodza dane w wersji aplikacji (bez uprawnien systemu PenguinOS)
    /** "sysfs" - pliki /sys/class/power_supply (jak w PenguinOS), "api" - BatteryManager, gdy plikow nie da sie czytac. */
    public String dataSource = "?";
    /** Kondycja znana (charge_full/charge_full_design albo stan zdrowia z BatteryManager); inaczej healthPercent = NaN. */
    public boolean healthAvailable;
    /** Zuzycie wg aplikacji dostepne (uprawnienie BATTERY_STATS - aplikacja wbudowana w system przez miks Franken). */
    public boolean appUsageAvailable;

    public PowerInsightStats() {}

    /** Plytka kopia (pola proste i String) - dla UI, zeby silnik nie zmienial obiektu pokazywanego na ekranie. */
    public PowerInsightStats copy() {
        try {
            return (PowerInsightStats) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
