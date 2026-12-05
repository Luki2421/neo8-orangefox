/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 *
 * PowerInsightService z PenguinOS (frameworks_base: services/core/java/com/android/server/powerinsight) przeniesiony
 * do Franken Flashera. W PenguinOS dziala w system_server; tu w procesie aplikacji, ktory trzyma usluga
 * pierwszoplanowa (PowerInsightService.kt) - dzieki temu dziala tez na miksie z ColorOS i na zwyklym Androidzie.
 * Zmiany wzgledem oryginalu:
 *  - ustawienia w SharedPreferences (pamiec dostepna przed odblokowaniem) zamiast Settings.System,
 *  - plik statystyk w pamieci aplikacji zamiast /data/system,
 *  - odczyt baterii z /sys/class/power_supply jak w oryginale, a gdy SELinux tego nie daje - z BatteryManager
 *    (prad, licznik ladunku, stan zdrowia) i z ACTION_BATTERY_CHANGED (napiecie, temperatura, cykle),
 *  - zuzycie aplikacji przez BatteryStatsManager przez refleksje (API systemowe, wymaga BATTERY_STATS),
 *  - "zeruj po restarcie" wg licznika startow systemu (proces aplikacji moze wstac ponownie bez restartu),
 *  - powiadomienie wspolne z usluga pierwszoplanowa (gdy wylaczone - male powiadomienie uslugi),
 *  - kopie obiektow dla UI (w PenguinOS kopiowal je Binder).
 */

package pl.luki.frankenflasher.powerinsight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.AtomicFile;
import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import pl.luki.frankenflasher.R;

public final class PowerInsightEngine {
    private static final String TAG = "PowerInsight";
    private static final boolean DEBUG = false;

    private static final String STATS_FILE = "power_insight_stats.xml";
    private static final String PREFS = "power_insight";
    static final String CHANNEL_INSIGHT = "power_insight";
    static final String CHANNEL_SERVICE = "power_insight_service";
    static final String CHANNEL_ALARM = "power_insight_alarm";
    public static final int NOTIF_ID = 1001;
    private static final int ALARM_NOTIF_ID = 1002;

    private static final int MAX_FLOW_SAMPLES = 1440;
    private static final long FLOW_SAMPLE_INTERVAL_MS = 2000;

    // Settings Keys (jak w PenguinOS, tu w SharedPreferences)
    private static final String KEY_ENABLED = "power_insight_enabled";
    private static final String KEY_NOTIF_ENABLED = "power_insight_notif_enabled";
    private static final String KEY_AUTO_RESET_LEVEL_ENABLED = "power_insight_auto_reset_level_enabled";
    private static final String KEY_AUTO_RESET_LEVEL = "power_insight_auto_reset_level";
    private static final String KEY_RESET_ON_PLUGGED = "power_insight_reset_on_plugged";
    private static final String KEY_RESET_ON_REBOOT = "power_insight_reset_on_reboot";
    private static final String KEY_MONITOR_INTERVAL = "power_insight_monitor_interval";
    private static final String KEY_BATTERY_ALARM_ENABLED = "power_insight_battery_alarm_enabled";
    private static final String KEY_BATTERY_LOW_THRESHOLD = "power_insight_battery_low_threshold";
    private static final String KEY_BATTERY_HIGH_THRESHOLD = "power_insight_battery_high_threshold";
    private static final String KEY_ALARM_FREQUENCY = "power_insight_alarm_frequency";
    private static final String KEY_FULL_CHARGE_ALARM_ENABLED = "power_insight_full_charge_alarm_enabled";
    private static final String KEY_BATTERY_ALARM_SOUND = "power_insight_battery_alarm_sound";
    private static final String KEY_BATTERY_ALARM_VIBRATE = "power_insight_battery_alarm_vibrate";
    private static final String KEY_UNIT_WATTS = "power_insight_unit_watts";
    private static final String KEY_BOOT_COUNT = "power_insight_boot_count";
    private static final int DEFAULT_MONITOR_INTERVAL = 10000;
    private static final int STATS_VERSION = 2;

    /** BatteryManager.BATTERY_PROPERTY_STATE_OF_HEALTH (API 34, systemowe - wymaga BATTERY_STATS). */
    private static final int BATTERY_PROPERTY_STATE_OF_HEALTH = 10;
    /** BatteryManager.EXTRA_CYCLE_COUNT (API 34). */
    private static final String EXTRA_CYCLE_COUNT = "android.os.extra.CYCLE_COUNT";
    private static final String PERM_BATTERY_STATS = "android.permission.BATTERY_STATS";

    private static volatile PowerInsightEngine sInstance;

    /** Silnik jest jeden na proces: tworzy go usluga albo ekran PowerInsight (co bedzie pierwsze). */
    public static PowerInsightEngine get(Context context) {
        PowerInsightEngine e = sInstance;
        if (e == null) {
            synchronized (PowerInsightEngine.class) {
                e = sInstance;
                if (e == null) {
                    e = new PowerInsightEngine(context.getApplicationContext() != null ? context.getApplicationContext() : context);
                    sInstance = e;
                }
            }
        }
        return e;
    }

    private final Context mContext;
    private final Handler mHandler;
    private final PowerManager mPowerManager;
    private final BatteryManager mBatteryManager;
    private final SharedPreferences mPrefs;
    private final AtomicFile mAtomicFile;
    private final Object mLock = new Object();
    private boolean mChannelsCreated;
    /** Franken: kontekst z tekstami w jezyku PowerInsight (jezyk Franken Flashera, PiLocale) i jego jezyk. */
    private volatile Context mLocContext;
    private volatile String mLocLang;
    private volatile boolean mServiceRunning;
    /** Pokazane pelne powiadomienie PowerInsight (a nie male powiadomienie uslugi). */
    private volatile boolean mRichPosted;

    private final List<PowerInsightFlowSample> mFlowSamples = Collections.synchronizedList(new ArrayList<>());
    private final List<PowerInsightHistoryBucket> mHistoryBuckets = Collections.synchronizedList(new ArrayList<>());

    private final PowerInsightStats mCurrentStats = new PowerInsightStats();
    private long mLastFlowSampleTime = 0;
    private int mLastBatteryLevel = -1;
    private long mLastHistoryUpdate = 0;

    // Internal trackers
    private long mScreenOnTime = 0;
    private long mScreenOffTime = 0;
    private long mDeepSleepTime = 0;
    private int mBatteryDrainOn = 0;
    private int mBatteryDrainOff = 0;
    private long mLastScreenToggleTime = 0;
    private long mBootDeepSleepAtLastCheck = 0;
    private long mLastDiskSaveTime = 0;

    // Charging session trackers
    private long mChargingStartTime = 0;
    private long mChargingEndTime = 0;
    private int mChargingStartLevel = -1;
    private int mChargingEndLevel = -1;
    private int mChargingStartCapacity = 0;
    private int mChargingEndCapacity = 0;

    private long mChargingScreenOnTime = 0;
    private int mChargingScreenOnLevelCharged = 0;
    private int mChargingScreenOnMahCharged = 0;

    private long mChargingScreenOffTime = 0;
    private int mChargingScreenOffLevelCharged = 0;
    private int mChargingScreenOffMahCharged = 0;

    private long mLastChargingScreenToggleTime = 0;

    private String mBatteryBasePath;
    private boolean mCurrentNodeIsMicroAmps = false;
    private String mCycleCountPath;
    private boolean mIsCharging = false;
    private boolean mIsPlugged = false;

    private int mMinCurrent = Integer.MAX_VALUE;
    private int mMaxCurrent = Integer.MIN_VALUE;
    private long mTotalCurrent = 0;
    private int mSampleCount = 0;
    // Franken: moc [mW] liczona jak prad
    private int mMinPowerMw = Integer.MAX_VALUE;
    private int mMaxPowerMw = Integer.MIN_VALUE;
    private long mTotalPowerMw = 0;
    private int mPowerCount = 0;

    private int mLastAlarmNotifiedLevel = -1;
    private long mLastAlarmNotifiedTime = 0;
    private boolean mFullChargeAlarmTriggered = false;

    // Franken: zapasowe zrodla (gdy plikow /sys nie da sie czytac) i stan do diagnozy
    private int mIntentVoltageMv = 0;
    private int mIntentTemp = 0;
    private int mIntentCycleCount = -1;
    private volatile int mApiDesignCapacity = 0;
    private volatile boolean mAppUsageAvailable = false;
    private volatile int mLastAppUsageCount = -1;
    private volatile String mLastAppUsageError = null;
    private volatile String mLastSource = "?";
    private volatile String mSysfsState = "?";
    private volatile int mLastSoh = Integer.MIN_VALUE;
    private final long mCreatedAt = System.currentTimeMillis();

    private PowerInsightEngine(Context context) {
        mContext = context;
        Context de = context.createDeviceProtectedStorageContext();
        mPrefs = de.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mPowerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        mBatteryManager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
        mAtomicFile = new AtomicFile(new File(de.getFilesDir(), STATS_FILE));
        Log.i(TAG, "Initializing PowerInsight engine");

        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new PowerInsightHandler(thread.getLooper());

        detectHardwarePaths();

        mLastScreenToggleTime = SystemClock.elapsedRealtime();
        mBootDeepSleepAtLastCheck = getSystemDeepSleepTimeSafe();
        mLastDiskSaveTime = System.currentTimeMillis();

        // odbiornik rejestruje MSG_INIT po wczytaniu statystyk: przyklejone ACTION_BATTERY_CHANGED trafia wtedy na stan z
        // pliku (np. trwajaca sesja ladowania), a nie zostaje nadpisane wczytaniem
        mHandler.sendEmptyMessage(MSG_INIT);
    }

    private void registerReceivers() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_REBOOT);
        filter.addAction(Intent.ACTION_SHUTDOWN);

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                handleBroadcast(intent);
            }
        };
        // Handle broadcasts on handler thread to avoid blocking main thread
        if (Build.VERSION.SDK_INT >= 33) {
            mContext.registerReceiver(receiver, filter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
        } else {
            mContext.registerReceiver(receiver, filter, null, mHandler);
        }
    }

    /** Usluga pierwszoplanowa dziala (jej powiadomienie ma ten sam numer co powiadomienie PowerInsight). */
    public void setServiceRunning(boolean running) {
        mServiceRunning = running;
    }

    private void updateScreenTimeDeltas(long now) {
        long delta = now - mLastScreenToggleTime;
        if (delta > 0 && !mIsCharging) {
            if (mPowerManager.isInteractive()) {
                mScreenOnTime += delta;
            } else {
                mScreenOffTime += delta;
            }
        }
        mLastScreenToggleTime = now;
    }

    private void updateDeepSleepDelta() {
        long currentBootDeepSleep = getSystemDeepSleepTimeSafe();
        long deltaDeepSleep = currentBootDeepSleep - mBootDeepSleepAtLastCheck;
        if (deltaDeepSleep > 0 && !mIsCharging) {
            mDeepSleepTime += deltaDeepSleep;
        }
        mBootDeepSleepAtLastCheck = currentBootDeepSleep;
    }

    private void handleBroadcast(Intent intent) {
        synchronized (mLock) {
            handleBroadcastLocked(intent);
        }
    }

    private void handleBroadcastLocked(Intent intent) {
        String action = intent.getAction();
        long now = SystemClock.elapsedRealtime();

        if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            mIntentVoltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, mIntentVoltageMv);
            mIntentTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, mIntentTemp);
            mIntentCycleCount = intent.getIntExtra(EXTRA_CYCLE_COUNT, mIntentCycleCount);

            boolean wasPlugged = mIsPlugged;
            mIsPlugged = plugged != 0;
            boolean isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;

            if (isCharging != mIsCharging) {
                // Flush the screen time delta accumulated under the OLD charging state before transition
                long delta = now - mLastScreenToggleTime;
                if (delta > 0 && !mIsCharging) {
                    if (mPowerManager.isInteractive()) {
                        mScreenOnTime += delta;
                    } else {
                        mScreenOffTime += delta;
                    }
                }

                // Flush deep sleep delta under the OLD charging state before transition
                updateDeepSleepDelta();

                if (isCharging) {
                    mChargingStartTime = System.currentTimeMillis();
                    mChargingEndTime = 0;
                    mChargingStartLevel = level;
                    mChargingEndLevel = level;
                    mChargingStartCapacity = getCurrentCapacityMah();
                    mChargingEndCapacity = mChargingStartCapacity;
                    mChargingScreenOnTime = 0;
                    mChargingScreenOffTime = 0;
                    mChargingScreenOnLevelCharged = 0;
                    mChargingScreenOnMahCharged = 0;
                    mChargingScreenOffLevelCharged = 0;
                    mChargingScreenOffMahCharged = 0;
                    mLastChargingScreenToggleTime = now;
                } else {
                    long chgDelta = now - mLastChargingScreenToggleTime;
                    if (chgDelta > 0) {
                        if (mPowerManager.isInteractive()) {
                            mChargingScreenOnTime += chgDelta;
                        } else {
                            mChargingScreenOffTime += chgDelta;
                        }
                    }
                    mChargingEndTime = System.currentTimeMillis();
                    mChargingEndLevel = level;
                    mChargingEndCapacity = getCurrentCapacityMah();
                }

                mLastScreenToggleTime = now;
                mIsCharging = isCharging;
            }

            if (mIsCharging) {
                mChargingEndLevel = level;
                mChargingEndTime = System.currentTimeMillis();

                if (mLastBatteryLevel != -1 && level > mLastBatteryLevel) {
                    int levelDiff = level - mLastBatteryLevel;
                    int totalCap = getTotalCapacityMah();
                    int mahDiff = levelDiff * totalCap / 100;
                    if (mPowerManager.isInteractive()) {
                        mChargingScreenOnLevelCharged += levelDiff;
                        mChargingScreenOnMahCharged += mahDiff;
                    } else {
                        mChargingScreenOffLevelCharged += levelDiff;
                        mChargingScreenOffMahCharged += mahDiff;
                    }
                }
            } else if (mLastBatteryLevel != -1 && level < mLastBatteryLevel) {
                int drain = mLastBatteryLevel - level;
                if (mPowerManager.isInteractive()) mBatteryDrainOn += drain;
                else mBatteryDrainOff += drain;
                updateHistoryDrain(drain);
            }

            if (!wasPlugged && mIsPlugged && getResetOnPlugged()) {
                resetStatsInternal("Plugged in reset");
            }

            if (getAutoResetLevelEnabled()) {
                int target = getAutoResetLevel();
                if (level >= target && mLastBatteryLevel < target) {
                    resetStatsInternal("Battery level reset (" + target + "%)");
                }
            }

            checkBatteryAlarms(level);

            mLastBatteryLevel = level;
            updateRealtimeMetrics(intent);
            if (isNotificationEnabled()) updateNotification();

        } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
            long delta = now - mLastScreenToggleTime;
            if (delta > 0 && !mIsCharging) {
                mScreenOffTime += delta;
            }
            if (mIsCharging) {
                long chgDelta = now - mLastChargingScreenToggleTime;
                if (chgDelta > 0) mChargingScreenOffTime += chgDelta;
                mLastChargingScreenToggleTime = now;
            }
            mLastScreenToggleTime = now;
            mLastHistoryUpdate = now;
            updateDeepSleepDelta();

            // Resume polling when screen is interactive
            mHandler.removeMessages(MSG_MONITOR);
            if (isEnabled()) {
                mHandler.sendEmptyMessage(MSG_MONITOR);
            }
        } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
            long delta = now - mLastScreenToggleTime;
            if (delta > 0 && !mIsCharging) {
                mScreenOnTime += delta;
            }
            if (mIsCharging) {
                long chgDelta = now - mLastChargingScreenToggleTime;
                if (chgDelta > 0) mChargingScreenOnTime += chgDelta;
                mLastChargingScreenToggleTime = now;
            }
            mLastScreenToggleTime = now;
            updateHistorySot(now);
            updateDeepSleepDelta();

            // Save immediately on screen off and stop background CPU polling
            saveStats();
            mHandler.removeMessages(MSG_MONITOR);
        } else if (Intent.ACTION_REBOOT.equals(action) || Intent.ACTION_SHUTDOWN.equals(action)) {
            updateScreenTimeDeltas(now);
            updateDeepSleepDelta();
            if (mIsCharging) {
                long chgDelta = now - mLastChargingScreenToggleTime;
                if (chgDelta > 0) {
                    if (mPowerManager.isInteractive()) {
                        mChargingScreenOnTime += chgDelta;
                    } else {
                        mChargingScreenOffTime += chgDelta;
                    }
                }
                mChargingEndLevel = getBatteryLevelInternal();
                mChargingEndCapacity = getCurrentCapacityMah();
                mChargingEndTime = System.currentTimeMillis();
            }
            saveStats();
        }
    }

    private void detectHardwarePaths() {
        String[] possibleBatteryPaths = {"/sys/class/power_supply/battery", "/sys/class/power_supply/bms", "/sys/class/power_supply/BAT0"};
        for (String path : possibleBatteryPaths) {
            if (new File(path).isDirectory()) {
                mBatteryBasePath = path;
                Log.i(TAG, "Found battery base path: " + path);
                break;
            }
        }
        if (mBatteryBasePath == null) {
            mBatteryBasePath = "/sys/class/power_supply/battery";
            Log.w(TAG, "No battery base path found, defaulting to: " + mBatteryBasePath);
        }

        String[] cyclePaths = {
            mBatteryBasePath + "/cycle_count",
            mBatteryBasePath + "/battery_cycle_count",
            "/sys/class/power_supply/bms/cycle_count",
            "/sys/class/power_supply/battery/cycle_count"
        };
        for (String path : cyclePaths) {
            if (new File(path).exists()) {
                mCycleCountPath = path;
                Log.i(TAG, "Found cycle count path: " + path);
                break;
            }
        }
    }

    /** Stan baterii i statystyki - kopia (UI moze ja trzymac). */
    public PowerInsightStats getBatteryState() {
        synchronized (mLock) {
            fillStats(mCurrentStats);
            return mCurrentStats.copy();
        }
    }

    private void fillStats(PowerInsightStats stats) {
        long now = SystemClock.elapsedRealtime();
        long delta = now - mLastScreenToggleTime;
        boolean screenOn = mPowerManager.isInteractive();

        stats.screenOnTime = mScreenOnTime + (screenOn && !mIsCharging ? delta : 0);
        stats.screenOffTime = mScreenOffTime + (!screenOn && !mIsCharging ? delta : 0);

        updateDeepSleepDelta();

        stats.deepSleepTime = mDeepSleepTime;
        stats.awakeTime = Math.max(0, stats.screenOffTime - stats.deepSleepTime);

        stats.batteryDrainScreenOn = mBatteryDrainOn;
        stats.batteryDrainScreenOff = mBatteryDrainOff;

        float hoursOn = stats.screenOnTime / 3600000f;
        float hoursOff = stats.screenOffTime / 3600000f;
        stats.activeDrainRate = hoursOn > 0.01f ? mBatteryDrainOn / hoursOn : 0;
        stats.idleDrainRate = hoursOff > 0.01f ? mBatteryDrainOff / hoursOff : 0;

        // HW metrics: pliki /sys jak w PenguinOS; gdy ich nie da sie czytac (SELinux) - API Androida
        boolean sysfs = true;
        Integer rawCurrent = readSysfs(mBatteryBasePath + "/current_now");
        if (rawCurrent == null || rawCurrent == 0) {
            Integer bms = readSysfs("/sys/class/power_supply/bms/current_now");
            if (bms != null && bms != 0) rawCurrent = bms;
        }
        if (rawCurrent == null) {
            sysfs = false;
            int api = mBatteryManager != null ? mBatteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) : Integer.MIN_VALUE;
            rawCurrent = api == Integer.MIN_VALUE ? 0 : api;
        }
        // Drivers disagree on sign (oplus reports charging as negative); follow the
        // framework convention of positive while charging.
        int ma = Math.abs(toMilliamps(rawCurrent));
        stats.currentNow = mIsCharging ? ma : -ma;

        Integer voltage = readSysfs(mBatteryBasePath + "/voltage_now");
        if (voltage == null || voltage == 0) voltage = readSysfs(mBatteryBasePath + "/voltage_avg");
        if (voltage == null || voltage == 0) voltage = readSysfs("/sys/class/power_supply/bms/voltage_now");
        if (voltage != null && voltage != 0) {
            stats.voltage = voltage > 100000 ? voltage / 1000 : voltage;   // uV -> mV
        } else {
            stats.voltage = mIntentVoltageMv;
        }

        Integer temp = readSysfs(mBatteryBasePath + "/temp");
        if (temp == null || temp == 0) temp = readSysfs("/sys/class/power_supply/bms/temp");
        stats.temp = temp != null && temp != 0 ? temp : mIntentTemp;

        Integer cycles = mCycleCountPath != null ? readSysfs(mCycleCountPath) : null;
        stats.cycleCount = cycles != null ? cycles : Math.max(0, mIntentCycleCount);

        int chargeFull = orZero(readSysfs(mBatteryBasePath + "/charge_full"));
        if (chargeFull == 0) chargeFull = orZero(readSysfs("/sys/class/power_supply/bms/charge_full"));

        int chargeDesign = orZero(readSysfs(mBatteryBasePath + "/charge_full_design"));
        if (chargeDesign == 0) chargeDesign = orZero(readSysfs("/sys/class/power_supply/bms/charge_full_design"));

        // Handle both mAh and uAh (some kernels use uAh)
        if (chargeFull > 20000) chargeFull /= 1000;
        if (chargeDesign > 20000) chargeDesign /= 1000;

        float cycleHealth = Math.max(0, 100f - ((stats.cycleCount / 800f) * 20f));
        stats.cycleHealth = cycleHealth;
        if (chargeDesign > 0 && chargeFull > 0) {
            stats.totalCapacity = chargeDesign;
            stats.currentCapacity = chargeFull;
            stats.capacityHealth = (float) chargeFull * 100f / chargeDesign;
            stats.healthPercent = (stats.capacityHealth * 0.7f) + (cycleHealth * 0.3f);
            stats.healthAvailable = true;
        } else {
            // PenguinOS liczyl tu charge_counter / capacity_full - to stan naladowania, nie kondycja; zamiast tego stan
            // zdrowia z BatteryManager (Android 14+, BATTERY_STATS), a gdy go nie ma - kondycja nieznana (NaN, w UI kreska)
            int design = chargeDesign > 0 ? chargeDesign : getTotalCapacityMah();
            int soh = getStateOfHealth();
            stats.totalCapacity = design;
            if (soh > 0 && soh <= 100) {
                stats.capacityHealth = soh;
                stats.currentCapacity = design > 0 ? design * soh / 100 : 0;
                stats.healthPercent = (stats.capacityHealth * 0.7f) + (cycleHealth * 0.3f);
                stats.healthAvailable = true;
            } else {
                stats.currentCapacity = 0;
                stats.capacityHealth = Float.NaN;
                stats.healthPercent = Float.NaN;
                stats.healthAvailable = false;
            }
        }

        if (stats.totalCapacity <= 0) stats.totalCapacity = 5000;
        if (stats.currentCapacity <= 0) stats.currentCapacity = stats.totalCapacity;

        stats.dataSource = sysfs ? "sysfs" : "api";
        mLastSource = stats.dataSource;
        stats.appUsageAvailable = mAppUsageAvailable;

        stats.isNotificationEnabled = isNotificationEnabled();
        stats.monitorInterval = getMonitorInterval();
        stats.isAutoResetLevelEnabled = getAutoResetLevelEnabled();
        stats.autoResetLevel = getAutoResetLevel();
        stats.isResetOnPlugged = getResetOnPlugged();
        stats.isResetOnReboot = getResetOnReboot();
        stats.isBatteryAlarmEnabled = isBatteryAlarmEnabled();
        stats.batteryLowThreshold = getBatteryLowThreshold();
        stats.batteryHighThreshold = getBatteryHighThreshold();
        stats.alarmFrequency = getAlarmFrequency();
        stats.isFullChargeAlarmEnabled = isFullChargeAlarmEnabled();
        stats.batteryAlarmSound = getBatteryAlarmSound();
        stats.isBatteryAlarmVibrate = isBatteryAlarmVibrate();

        // Populate charging session details
        long wallNow = System.currentTimeMillis();
        long elapsedNow = SystemClock.elapsedRealtime();

        long chargingDelta = elapsedNow - mLastChargingScreenToggleTime;
        long curChargingScreenOn = mChargingScreenOnTime + (mIsCharging && screenOn ? chargingDelta : 0);
        long curChargingScreenOff = mChargingScreenOffTime + (mIsCharging && !screenOn ? chargingDelta : 0);

        stats.chargingStartTime = mChargingStartTime;
        stats.chargingEndTime = mChargingEndTime == 0 && mIsCharging ? wallNow : mChargingEndTime;
        stats.chargingScreenOnTime = curChargingScreenOn;
        stats.chargingScreenOffTime = curChargingScreenOff;
        stats.chargingDurationTime = curChargingScreenOn + curChargingScreenOff;

        stats.chargingScreenOnLevelCharged = mChargingScreenOnLevelCharged;
        stats.chargingScreenOnMahCharged = mChargingScreenOnMahCharged;
        stats.chargingScreenOffLevelCharged = mChargingScreenOffLevelCharged;
        stats.chargingScreenOffMahCharged = mChargingScreenOffMahCharged;

        stats.chargingLevelCharged = mChargingScreenOnLevelCharged + mChargingScreenOffLevelCharged;
        stats.chargingMahCharged = mChargingScreenOnMahCharged + mChargingScreenOffMahCharged;

        float chargingHours = stats.chargingDurationTime / 3600000f;
        float chargingOnHours = stats.chargingScreenOnTime / 3600000f;
        float chargingOffHours = stats.chargingScreenOffTime / 3600000f;

        stats.chargingRatePercentPerHour = chargingHours > 0.01f ? stats.chargingLevelCharged / chargingHours : 0f;
        stats.chargingScreenOnRatePercentPerHour = chargingOnHours > 0.01f ? stats.chargingScreenOnLevelCharged / chargingOnHours : 0f;
        stats.chargingScreenOffRatePercentPerHour = chargingOffHours > 0.01f ? stats.chargingScreenOffLevelCharged / chargingOffHours : 0f;

        // Analytics
        // Track magnitudes so min/max keep their meaning whatever sign the driver uses.
        int current = Math.abs(stats.currentNow);
        if (current != 0) {
            if (current < mMinCurrent) mMinCurrent = current;
            if (current > mMaxCurrent) mMaxCurrent = current;
            mTotalCurrent += current;
            mSampleCount++;
        }

        stats.minCurrent = mMinCurrent == Integer.MAX_VALUE ? 0 : mMinCurrent;
        stats.maxCurrent = mMaxCurrent == Integer.MIN_VALUE ? 0 : mMaxCurrent;
        stats.avgCurrent = mSampleCount > 0 ? (int) (mTotalCurrent / mSampleCount) : 0;
        stats.powerWatts = (Math.abs(stats.currentNow) * stats.voltage) / 1000000f;

        // Franken: moc z tej samej chwili co prad (napiecie spada przy obciazeniu, wiec nie prad x srednie napiecie)
        if (current != 0 && stats.voltage > 0) {
            int mw = Math.round(current * (float) stats.voltage / 1000f);
            if (mw < mMinPowerMw) mMinPowerMw = mw;
            if (mw > mMaxPowerMw) mMaxPowerMw = mw;
            mTotalPowerMw += mw;
            mPowerCount++;
        }
        stats.minPowerMw = mMinPowerMw == Integer.MAX_VALUE ? 0 : mMinPowerMw;
        stats.maxPowerMw = mMaxPowerMw == Integer.MIN_VALUE ? 0 : mMaxPowerMw;
        stats.avgPowerMw = mPowerCount > 0 ? (int) (mTotalPowerMw / mPowerCount) : 0;
        stats.isUnitWatts = isUnitWatts();
    }

    private void updateRealtimeMetrics(Intent batteryIntent) {
        mCurrentStats.level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
        mCurrentStats.isCharging = mIsCharging;
        mCurrentStats.status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        mCurrentStats.plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        mCurrentStats.health = readBatteryHealth(batteryIntent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1));
        fillStats(mCurrentStats);
    }

    private void monitor() {
        if (!isEnabled() || !mPowerManager.isInteractive()) return;

        synchronized (mLock) {
            long wallNow = System.currentTimeMillis();
            if (wallNow - mLastFlowSampleTime >= FLOW_SAMPLE_INTERVAL_MS) {
                fillStats(mCurrentStats);
                addFlowSample(new PowerInsightFlowSample(wallNow, mCurrentStats.currentNow, mIsCharging, mCurrentStats.voltage));
                mLastFlowSampleTime = wallNow;
                updateHistoryBuckets(wallNow);

                // Save to disk periodically
                if (wallNow - mLastDiskSaveTime >= 5 * 60 * 1000) {
                    saveStats();
                    mLastDiskSaveTime = wallNow;
                }
            }

            if (isNotificationEnabled()) updateNotification();
        }
        mHandler.sendEmptyMessageDelayed(MSG_MONITOR, getMonitorInterval());
    }

    private void addFlowSample(PowerInsightFlowSample sample) {
        synchronized (mFlowSamples) {
            mFlowSamples.add(sample);
            if (mFlowSamples.size() > MAX_FLOW_SAMPLES) mFlowSamples.remove(0);
        }
    }

    private void updateHistoryBuckets(long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);

        synchronized (mHistoryBuckets) {
            PowerInsightHistoryBucket current = null;
            if (!mHistoryBuckets.isEmpty()) {
                PowerInsightHistoryBucket last = mHistoryBuckets.get(mHistoryBuckets.size() - 1);
                if (last.hour == hour) current = last;
            }
            if (current == null) {
                current = new PowerInsightHistoryBucket(hour);
                mHistoryBuckets.add(current);
                if (mHistoryBuckets.size() > 24) mHistoryBuckets.remove(0);
            }
            updateHistorySot(SystemClock.elapsedRealtime());
        }
    }

    private void updateHistorySot(long now) {
        if (mLastHistoryUpdate == 0) { mLastHistoryUpdate = now; return; }
        if (!mPowerManager.isInteractive()) { mLastHistoryUpdate = now; return; }
        long delta = now - mLastHistoryUpdate;
        if (delta > 0) {
            synchronized (mHistoryBuckets) {
                if (!mHistoryBuckets.isEmpty()) {
                    mHistoryBuckets.get(mHistoryBuckets.size() - 1).screenOnMs += delta;
                }
            }
            mLastHistoryUpdate = now;
        }
    }

    private void updateHistoryDrain(int drain) {
        synchronized (mHistoryBuckets) {
            if (!mHistoryBuckets.isEmpty()) {
                mHistoryBuckets.get(mHistoryBuckets.size() - 1).drainPercent += drain;
            }
        }
    }

    // ------------------------------------------------------------------ powiadomienia

    /** Teksty powiadomien w jezyku PowerInsight; zmiana jezyka odswieza tez nazwy kanalow. */
    private Context loc() {
        String lang = PiLocale.lang(mContext);
        Context c = mLocContext;
        if (c == null || !lang.equals(mLocLang)) {
            try {
                c = PiLocale.wrap(mContext, lang);
            } catch (Throwable t) {
                c = mContext;
            }
            mLocContext = c;
            mLocLang = lang;
            mChannelsCreated = false;
        }
        return c;
    }

    private Locale locLocale() {
        try {
            return loc().getResources().getConfiguration().getLocales().get(0);
        } catch (Throwable t) {
            return Locale.US;
        }
    }

    private NotificationManager getNotificationManager() {
        try {
            return mContext.getSystemService(NotificationManager.class);
        } catch (Throwable t) {
            if (DEBUG) Log.w(TAG, "NotificationManager unavailable", t);
            return null;
        }
    }

    private boolean ensureChannels(NotificationManager nm) {
        Context res = loc();   // przy zmianie jezyka kasuje mChannelsCreated - kanaly dostaja nowe nazwy
        if (mChannelsCreated) return true;
        try {
            NotificationChannel insight = new NotificationChannel(CHANNEL_INSIGHT,
                    res.getString(R.string.power_insight_channel_insight), NotificationManager.IMPORTANCE_LOW);
            insight.setShowBadge(false);
            NotificationChannel service = new NotificationChannel(CHANNEL_SERVICE,
                    res.getString(R.string.power_insight_service_channel), NotificationManager.IMPORTANCE_MIN);
            service.setShowBadge(false);
            NotificationChannel alarm = new NotificationChannel(CHANNEL_ALARM,
                    res.getString(R.string.power_insight_channel_alarm), NotificationManager.IMPORTANCE_HIGH);
            alarm.setSound(null, null);   // dzwiek i wibracje alarmu odtwarza silnik (wybrany dzwiek z ustawien)
            alarm.enableVibration(false);
            nm.createNotificationChannel(insight);
            nm.createNotificationChannel(service);
            nm.createNotificationChannel(alarm);
            mChannelsCreated = true;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to create notification channels", t);
            return false;
        }
    }

    private PendingIntent openScreenIntent() {
        Intent i = new Intent(mContext, PowerInsightActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(mContext, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Powiadomienie dla uslugi pierwszoplanowej: pelne PowerInsight, gdy wlaczone, inaczej male powiadomienie uslugi. */
    public Notification buildNotification() {
        NotificationManager nm = getNotificationManager();
        if (nm != null) ensureChannels(nm);
        if (isEnabled() && isNotificationEnabled()) {
            mRichPosted = true;
            return buildInsightNotification();
        }
        return new Notification.Builder(mContext, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_power_insight_notify)
                .setContentTitle(loc().getString(R.string.power_insight_title))
                .setContentText(loc().getString(R.string.power_insight_service_running))
                .setContentIntent(openScreenIntent())
                .setShowWhen(false)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private Notification buildInsightNotification() {
        PowerInsightStats s = new PowerInsightStats();
        synchronized (mLock) {
            fillStats(s);
            s.level = mCurrentStats.level;
            s.isCharging = mCurrentStats.isCharging;
        }

        String currentStr = (s.currentNow > 0 ? "+" : s.currentNow < 0 ? "-" : "") + Math.abs(s.currentNow) + " mA";
        String statusStr = s.isCharging ? loc().getString(R.string.power_insight_notif_charging)
                                     : loc().getString(R.string.power_insight_notif_discharging);

        Locale lc = locLocale();
        // Franken: moc obok pradu; w tytule jednostka wybrana na ekranie PowerInsight
        String powerStr = String.format(lc, "%.2f W", s.powerWatts);
        String title = s.level + "% • " + statusStr + " • " + (isUnitWatts() ? powerStr : currentStr) + " • " + String.format(lc, "%.1f", s.temp / 10f) + "°C";

        StringBuilder content = new StringBuilder();
        content.append(loc().getString(R.string.power_insight_notif_active, String.format(lc, "%.1f", s.activeDrainRate))).append(" • ");
        content.append(loc().getString(R.string.power_insight_notif_idle, String.format(lc, "%.1f", s.idleDrainRate))).append("\n");

        content.append(loc().getString(R.string.power_insight_notif_screen_on, formatDuration(s.screenOnTime), String.valueOf(s.batteryDrainScreenOn))).append("\n");
        content.append(loc().getString(R.string.power_insight_notif_screen_off, formatDuration(s.screenOffTime), String.valueOf(s.batteryDrainScreenOff))).append("\n");

        float totalOff = Math.max(1, s.screenOffTime);
        content.append(loc().getString(R.string.power_insight_notif_awake, formatDuration(s.awakeTime), String.format(lc, "%.1f", s.awakeTime * 100f / totalOff))).append("\n");
        content.append(loc().getString(R.string.power_insight_notif_deep_sleep, formatDuration(s.deepSleepTime), String.format(lc, "%.1f", s.deepSleepTime * 100f / totalOff)));

        return new Notification.Builder(mContext, CHANNEL_INSIGHT)
            .setContentTitle(title)
            .setContentText(s.level + "% • " + currentStr + " • " + powerStr)
            .setStyle(new Notification.BigTextStyle().bigText(content.toString()))
            .setSmallIcon(R.drawable.ic_power_insight_notify)
            .setContentIntent(openScreenIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build();
    }

    private void updateNotification() {
        NotificationManager nm = getNotificationManager();
        if (nm == null || !ensureChannels(nm)) return;
        try {
            if (isEnabled() && isNotificationEnabled()) {
                nm.notify(NOTIF_ID, buildInsightNotification());
                mRichPosted = true;
            } else if (mRichPosted) {
                // w PenguinOS cancel(); tu powiadomienie uslugi pierwszoplanowej zostaje - wraca jego mala wersja
                if (mServiceRunning) nm.notify(NOTIF_ID, buildNotification());
                else nm.cancel(NOTIF_ID);
                mRichPosted = false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "notification update failed", t);
        }
    }

    /**
     * Ponowne wystawienie powiadomienia: po starcie uslugi przed odblokowaniem (jezyk z ustawien Franken Flashera
     * dostepny dopiero po odblokowaniu) i po zmianie jezyka na ekranie PowerInsight.
     */
    public void refreshNotification() {
        mHandler.post(() -> {
            NotificationManager nm = getNotificationManager();
            if (nm == null || !ensureChannels(nm)) return;
            try {
                if (isEnabled() && isNotificationEnabled()) {
                    nm.notify(NOTIF_ID, buildInsightNotification());
                    mRichPosted = true;
                } else if (mServiceRunning) {
                    nm.notify(NOTIF_ID, buildNotification());
                    mRichPosted = false;
                }
            } catch (Throwable t) {
                Log.w(TAG, "notification refresh failed", t);
            }
        });
    }

    private String formatDuration(long ms) {
        long s = ms / 1000;
        long m = s / 60;
        long h = m / 60;
        boolean pl = "pl".equals(mLocLang);
        return h > 0 ? String.format(Locale.US, pl ? "%d h %d min" : "%dh %dm", h, m % 60)
                : String.format(Locale.US, pl ? "%d min %d s" : "%dm %ds", m, s % 60);
    }

    // ------------------------------------------------------------------ odczyty

    /** Liczba z pliku /sys; null, gdy pliku nie ma albo nie da sie go odczytac (np. SELinux w miksie z ColorOS). */
    private Integer readSysfs(String path) {
        if (path == null) return null;
        try (FileInputStream fis = new FileInputStream(path)) {
            byte[] buffer = new byte[64];
            int len = fis.read(buffer);
            if (len <= 0) return null;
            String content = new String(buffer, 0, len, StandardCharsets.UTF_8).trim();
            int v = Integer.parseInt(content);
            mSysfsState = "ok";
            return v;
        } catch (IOException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("EACCES") || msg.contains("ermission")) mSysfsState = "odmowa (SELinux)";
            if (DEBUG) Log.w(TAG, "Failed to read " + path + ": " + msg);
            return null;
        } catch (Exception e) {
            if (DEBUG) Log.w(TAG, "Failed to read " + path + ": " + e.getMessage());
            return null;
        }
    }

    private static int orZero(Integer v) {
        return v == null ? 0 : v;
    }

    /** Stan zdrowia baterii z BatteryManager (API 34+, wymaga BATTERY_STATS); MIN_VALUE, gdy brak. */
    private int getStateOfHealth() {
        if (Build.VERSION.SDK_INT < 34 || mBatteryManager == null) return Integer.MIN_VALUE;
        try {
            int v = mBatteryManager.getIntProperty(BATTERY_PROPERTY_STATE_OF_HEALTH);
            mLastSoh = v;
            return v;
        } catch (Throwable t) {
            mLastSoh = Integer.MIN_VALUE;
            return Integer.MIN_VALUE;
        }
    }

    /** Pojemnosc projektowa [mAh] bez /sys: BatteryUsageStats (BATTERY_STATS), potem PowerProfile (ukryte API). */
    private int getApiDesignCapacity() {
        int cached = mApiDesignCapacity;
        if (cached > 0) return cached;
        try {
            Class<?> pp = Class.forName("com.android.internal.os.PowerProfile");
            Object profile = pp.getConstructor(Context.class).newInstance(mContext);
            double cap = (double) pp.getMethod("getBatteryCapacity").invoke(profile);
            if (cap > 0) mApiDesignCapacity = (int) Math.round(cap);
        } catch (Throwable ignored) {
        }
        return mApiDesignCapacity;
    }

    private String readBatteryHealth(int health) {
        switch (health) {
            case BatteryManager.BATTERY_HEALTH_GOOD: return "Good";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: return "Overheat";
            case BatteryManager.BATTERY_HEALTH_DEAD: return "Dead";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return "Over voltage";
            case BatteryManager.BATTERY_HEALTH_COLD: return "Cold";
            default: return "Unknown";
        }
    }

    private long getSystemDeepSleepTimeSafe() {
        return Math.max(0, SystemClock.elapsedRealtime() - SystemClock.uptimeMillis());
    }

    // ------------------------------------------------------------------ alarmy

    private void checkBatteryAlarms(int level) {
        if (level == 100 && isFullChargeAlarmEnabled() && !mFullChargeAlarmTriggered) {
            sendAlarmNotification(loc().getString(R.string.power_insight_alarm_full_title),
                    loc().getString(R.string.power_insight_alarm_full_text));
            mFullChargeAlarmTriggered = true;
            return;
        } else if (level < 100) {
            mFullChargeAlarmTriggered = false;
        }

        if (!isBatteryAlarmEnabled()) return;

        int low = getBatteryLowThreshold();
        int high = getBatteryHighThreshold();
        boolean isThresholdHit = level <= low || level >= high;

        if (!isThresholdHit) {
            mLastAlarmNotifiedLevel = -1;
            return;
        }

        int freq = getAlarmFrequency();
        long now = SystemClock.elapsedRealtime();

        boolean shouldNotify = false;
        switch (freq) {
            case 0: // Only once
                if (mLastAlarmNotifiedLevel == -1) shouldNotify = true;
                break;
            case 1: // Every 1% change
                if (level != mLastAlarmNotifiedLevel) shouldNotify = true;
                break;
            case 2: // Every 5% change
                if (mLastAlarmNotifiedLevel == -1 || Math.abs(level - mLastAlarmNotifiedLevel) >= 5) shouldNotify = true;
                break;
            case 3: // Every 10% change
                if (mLastAlarmNotifiedLevel == -1 || Math.abs(level - mLastAlarmNotifiedLevel) >= 10) shouldNotify = true;
                break;
            case 4: // Every 5 minutes
                if (now - mLastAlarmNotifiedTime >= 5 * 60 * 1000) shouldNotify = true;
                break;
        }

        if (shouldNotify) {
            String title = level <= low ? loc().getString(R.string.power_insight_alarm_low_title)
                    : loc().getString(R.string.power_insight_alarm_level_title);
            String text = loc().getString(R.string.power_insight_alarm_level_text, level);
            sendAlarmNotification(title, text);
            mLastAlarmNotifiedLevel = level;
            mLastAlarmNotifiedTime = now;
        }
    }

    private void sendAlarmNotification(String title, String text) {
        NotificationManager nm = getNotificationManager();
        if (nm == null) return;
        ensureChannels(nm);

        Notification.Builder builder = new Notification.Builder(mContext, CHANNEL_ALARM)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_pi_battery_alert)
            .setContentIntent(openScreenIntent())
            .setAutoCancel(true);

        try {
            nm.notify(ALARM_NOTIF_ID, builder.build());
        } catch (Throwable t) {
            Log.w(TAG, "alarm notification failed", t);
        }

        // Custom Sound
        String soundUri = getBatteryAlarmSound();
        if (soundUri != null && !soundUri.isEmpty()) {
            try {
                Uri uri = Uri.parse(soundUri);
                Ringtone r = RingtoneManager.getRingtone(mContext, uri);
                if (r != null) {
                    r.play();
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to play alarm sound", e);
            }
        }

        // Custom Vibration
        if (isBatteryAlarmVibrate()) {
            Vibrator v = mContext.getSystemService(Vibrator.class);
            if (v != null && v.hasVibrator()) {
                long[] pattern = {0, 500, 200, 500, 200, 500}; // Long triple buzz
                v.vibrate(VibrationEffect.createWaveform(pattern, -1));
            }
        }
    }

    // ------------------------------------------------------------------ ustawienia (dawniej AIDL)

    public boolean isEnabled() { return mPrefs.getBoolean(KEY_ENABLED, true); }
    public void setEnabled(boolean enabled) {
        Log.i(TAG, "setEnabled: " + enabled);
        mPrefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
        mHandler.removeMessages(MSG_MONITOR);
        if (enabled && mPowerManager.isInteractive()) {
            mHandler.sendEmptyMessage(MSG_MONITOR);
        }
        mHandler.post(this::updateNotification);
    }
    public boolean isNotificationEnabled() { return mPrefs.getBoolean(KEY_NOTIF_ENABLED, false); }
    public void setNotificationEnabled(boolean enabled) {
        mPrefs.edit().putBoolean(KEY_NOTIF_ENABLED, enabled).apply();
        mHandler.post(this::updateNotification);
    }
    public void resetStats() {
        synchronized (mLock) {
            resetStatsInternal("Manual reset");
        }
    }
    public void setAutoResetLevel(int level) { mPrefs.edit().putInt(KEY_AUTO_RESET_LEVEL, level).apply(); }
    public void setAutoResetLevelEnabled(boolean enabled) { mPrefs.edit().putBoolean(KEY_AUTO_RESET_LEVEL_ENABLED, enabled).apply(); }
    public void setResetOnPlugged(boolean enabled) { mPrefs.edit().putBoolean(KEY_RESET_ON_PLUGGED, enabled).apply(); }
    public void setResetOnReboot(boolean enabled) { mPrefs.edit().putBoolean(KEY_RESET_ON_REBOOT, enabled).apply(); }

    public int getMonitorInterval() { return mPrefs.getInt(KEY_MONITOR_INTERVAL, DEFAULT_MONITOR_INTERVAL); }

    /** Franken: moc w watach zamiast pradu w miliamperach (wykres, srednia, minimum, maksimum, tytul powiadomienia). */
    public boolean isUnitWatts() { return mPrefs.getBoolean(KEY_UNIT_WATTS, false); }
    public void setUnitWatts(boolean watts) {
        mPrefs.edit().putBoolean(KEY_UNIT_WATTS, watts).apply();
        mHandler.post(this::updateNotification);
    }
    public void setMonitorInterval(int intervalMs) {
        mPrefs.edit().putInt(KEY_MONITOR_INTERVAL, intervalMs).apply();
        mHandler.removeMessages(MSG_MONITOR);
        if (isEnabled() && mPowerManager.isInteractive()) {
            mHandler.sendEmptyMessage(MSG_MONITOR);
        }
    }

    public void setBatteryAlarmEnabled(boolean enabled) { mPrefs.edit().putBoolean(KEY_BATTERY_ALARM_ENABLED, enabled).apply(); }
    public void setBatteryLowThreshold(int threshold) { mPrefs.edit().putInt(KEY_BATTERY_LOW_THRESHOLD, threshold).apply(); }
    public void setBatteryHighThreshold(int threshold) { mPrefs.edit().putInt(KEY_BATTERY_HIGH_THRESHOLD, threshold).apply(); }
    public void setAlarmFrequency(int frequency) { mPrefs.edit().putInt(KEY_ALARM_FREQUENCY, frequency).apply(); }
    public void setFullChargeAlarmEnabled(boolean enabled) { mPrefs.edit().putBoolean(KEY_FULL_CHARGE_ALARM_ENABLED, enabled).apply(); }
    public void setBatteryAlarmSound(String uri) { mPrefs.edit().putString(KEY_BATTERY_ALARM_SOUND, uri).apply(); }
    public void setBatteryAlarmVibrate(boolean enabled) { mPrefs.edit().putBoolean(KEY_BATTERY_ALARM_VIBRATE, enabled).apply(); }

    private boolean isBatteryAlarmEnabled() { return mPrefs.getBoolean(KEY_BATTERY_ALARM_ENABLED, false); }
    private int getBatteryLowThreshold() { return mPrefs.getInt(KEY_BATTERY_LOW_THRESHOLD, 20); }
    private int getBatteryHighThreshold() { return mPrefs.getInt(KEY_BATTERY_HIGH_THRESHOLD, 80); }
    private int getAlarmFrequency() { return mPrefs.getInt(KEY_ALARM_FREQUENCY, 0); }
    private boolean isFullChargeAlarmEnabled() { return mPrefs.getBoolean(KEY_FULL_CHARGE_ALARM_ENABLED, false); }
    private String getBatteryAlarmSound() { return mPrefs.getString(KEY_BATTERY_ALARM_SOUND, null); }
    private boolean isBatteryAlarmVibrate() { return mPrefs.getBoolean(KEY_BATTERY_ALARM_VIBRATE, false); }

    public PowerInsightFlowSample[] getCurrentFlow(int minutes) {
        synchronized (mFlowSamples) {
            List<PowerInsightFlowSample> result = new ArrayList<>();
            long cutoff = minutes <= 0 ? Long.MIN_VALUE : System.currentTimeMillis() - (minutes * 60000L);
            for (PowerInsightFlowSample s : mFlowSamples) {
                if (s.timestamp >= cutoff) result.add(s.copy());
            }
            return result.toArray(new PowerInsightFlowSample[0]);
        }
    }

    public PowerInsightHistoryBucket[] getHistory() {
        synchronized (mHistoryBuckets) {
            PowerInsightHistoryBucket[] out = new PowerInsightHistoryBucket[mHistoryBuckets.size()];
            for (int i = 0; i < out.length; i++) out[i] = mHistoryBuckets.get(i).copy();
            return out;
        }
    }

    /**
     * Zuzycie aplikacji od ostatniego ladowania - BatteryStatsManager.getBatteryUsageStats() jak w PenguinOS, ale przez
     * refleksje (API systemowe spoza publicznego SDK). Wymaga android.permission.BATTERY_STATS: Franken dopisuje je do
     * privapp-permissions wbudowanej aplikacji; zwykla instalacja go nie dostaje - wtedy pusta lista.
     */
    public PowerInsightAppUsage[] getAppUsageSinceLastCharge(int maxEntries) {
        List<PowerInsightAppUsage> result = new ArrayList<>();
        if (mContext.checkSelfPermission(PERM_BATTERY_STATS) != PackageManager.PERMISSION_GRANTED) {
            mAppUsageAvailable = false;
            mLastAppUsageError = "brak uprawnienia BATTERY_STATS";
            mLastAppUsageCount = 0;
            return new PowerInsightAppUsage[0];
        }
        Object stats = null;
        try {
            Class<?> bsmClass = Class.forName("android.os.BatteryStatsManager");
            Object usageManager = mContext.getSystemService(bsmClass);
            if (usageManager == null) {
                mLastAppUsageError = "brak BatteryStatsManager";
                return new PowerInsightAppUsage[0];
            }
            stats = bsmClass.getMethod("getBatteryUsageStats").invoke(usageManager);
            if (stats == null) return new PowerInsightAppUsage[0];
            try {
                double cap = (double) stats.getClass().getMethod("getBatteryCapacity").invoke(stats);
                if (cap > 0) mApiDesignCapacity = (int) Math.round(cap);
            } catch (Throwable ignored) {
            }

            Class<?> ubc = Class.forName("android.os.UidBatteryConsumer");
            Method getUid = ubc.getMethod("getUid");
            Method getPower = ubc.getMethod("getConsumedPower");
            Method byProcState = null;
            Method byState = null;
            int psFg = 1, psBg = 2, psFgs = 3, psCached = 4;
            try {
                byProcState = ubc.getMethod("getTimeInProcessStateMs", int.class);
                psFg = ubc.getField("PROCESS_STATE_FOREGROUND").getInt(null);
                psBg = ubc.getField("PROCESS_STATE_BACKGROUND").getInt(null);
                psFgs = ubc.getField("PROCESS_STATE_FOREGROUND_SERVICE").getInt(null);
                psCached = ubc.getField("PROCESS_STATE_CACHED").getInt(null);
            } catch (Throwable t) {
                byProcState = null;
                try { byState = ubc.getMethod("getTimeInStateMs", int.class); } catch (Throwable ignored) { }
            }

            List<?> consumers = (List<?>) stats.getClass().getMethod("getUidBatteryConsumers").invoke(stats);
            PackageManager pm = mContext.getPackageManager();
            if (consumers != null) for (Object c : consumers) {
                int uid = (int) getUid.invoke(c);
                String[] packages = pm.getPackagesForUid(uid);
                if (packages == null || packages.length == 0) continue;
                String packageName = packages[0];
                if (packageName == null || packageName.startsWith("android.") || "android".equals(packageName)) continue;

                double powerMah = (double) getPower.invoke(c);
                long fgTime;
                long bgTime;
                if (byProcState != null) {
                    fgTime = (long) byProcState.invoke(c, psFg) + (long) byProcState.invoke(c, psFgs);
                    bgTime = (long) byProcState.invoke(c, psBg) + (long) byProcState.invoke(c, psCached);
                } else if (byState != null) {
                    fgTime = (long) byState.invoke(c, 0);   // UidBatteryConsumer.STATE_FOREGROUND (Android 12-13)
                    bgTime = (long) byState.invoke(c, 1);   // STATE_BACKGROUND
                } else {
                    fgTime = 0;
                    bgTime = 0;
                }

                // Ignore ghost entries
                if (powerMah < 0.01 && fgTime <= 0 && bgTime <= 0) {
                    continue;
                }

                PowerInsightAppUsage app = new PowerInsightAppUsage();
                app.uid = uid;
                app.packageName = packageName;
                app.consumedPowerMah = powerMah;
                app.foregroundTimeMs = fgTime;
                app.backgroundTimeMs = bgTime;

                try {
                    ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
                    CharSequence label = pm.getApplicationLabel(info);
                    app.appLabel = label != null ? label.toString() : packageName;
                } catch (Exception ignored) {
                    app.appLabel = packageName;
                }
                result.add(app);
            }
            result.sort(Comparator.comparingDouble((PowerInsightAppUsage a) -> a.consumedPowerMah).reversed());
            if (maxEntries > 0 && result.size() > maxEntries) {
                result = new ArrayList<>(result.subList(0, maxEntries));
            }
            mAppUsageAvailable = true;
            mLastAppUsageError = null;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof SecurityException) mAppUsageAvailable = false;
            mLastAppUsageError = cause.toString();
            Log.w(TAG, "Failed to collect app usage stats", cause);
        } catch (Throwable t) {
            mLastAppUsageError = t.toString();
            Log.w(TAG, "Failed to collect app usage stats", t);
        } finally {
            if (stats instanceof AutoCloseable) {
                try { ((AutoCloseable) stats).close(); } catch (Exception ignored) { }
            }
        }
        mLastAppUsageCount = result.size();
        return result.toArray(new PowerInsightAppUsage[0]);
    }

    private int getAutoResetLevel() { return mPrefs.getInt(KEY_AUTO_RESET_LEVEL, 100); }
    private boolean getAutoResetLevelEnabled() { return mPrefs.getBoolean(KEY_AUTO_RESET_LEVEL_ENABLED, false); }
    private boolean getResetOnPlugged() { return mPrefs.getBoolean(KEY_RESET_ON_PLUGGED, false); }
    private boolean getResetOnReboot() { return mPrefs.getBoolean(KEY_RESET_ON_REBOOT, false); }

    private void resetStatsInternal(String reason) {
        Log.i(TAG, "Resetting stats: " + reason);
        long now = SystemClock.elapsedRealtime();
        mScreenOnTime = 0; mScreenOffTime = 0; mDeepSleepTime = 0;
        mBatteryDrainOn = 0; mBatteryDrainOff = 0;
        mLastScreenToggleTime = now;
        mBootDeepSleepAtLastCheck = getSystemDeepSleepTimeSafe();
        mLastHistoryUpdate = now;

        mChargingStartTime = 0;
        mChargingEndTime = 0;
        mChargingStartLevel = -1;
        mChargingEndLevel = -1;
        mChargingStartCapacity = 0;
        mChargingEndCapacity = 0;
        mChargingScreenOnTime = 0;
        mChargingScreenOnLevelCharged = 0;
        mChargingScreenOnMahCharged = 0;
        mChargingScreenOffTime = 0;
        mChargingScreenOffLevelCharged = 0;
        mChargingScreenOffMahCharged = 0;
        mLastChargingScreenToggleTime = now;

        mFlowSamples.clear();
        mHistoryBuckets.clear();
        mMinCurrent = Integer.MAX_VALUE;
        mMaxCurrent = Integer.MIN_VALUE;
        mTotalCurrent = 0;
        mSampleCount = 0;
        mMinPowerMw = Integer.MAX_VALUE;
        mMaxPowerMw = Integer.MIN_VALUE;
        mTotalPowerMw = 0;
        mPowerCount = 0;
        mLastDiskSaveTime = System.currentTimeMillis();
        saveStats();
        if (isNotificationEnabled()) updateNotification();
    }

    /**
     * current_now is specified in uA, but some charger drivers (e.g. oplus_chg v2)
     * export the raw gauge value in mA. No phone battery delivers 20 A, so a
     * reading above that must be uA; once seen, keep treating the node as uA so
     * small currents near full charge are not misread. Sign is left to the caller.
     */
    private int toMilliamps(int raw) {
        if (Math.abs(raw) > 20000) mCurrentNodeIsMicroAmps = true;
        return mCurrentNodeIsMicroAmps ? raw / 1000 : raw;
    }

    private int getCurrentCapacityMah() {
        int chargeCounter = orZero(readSysfs(mBatteryBasePath + "/charge_counter"));
        if (chargeCounter == 0) chargeCounter = orZero(readSysfs(mBatteryBasePath + "/charge_now"));
        if (chargeCounter == 0) chargeCounter = orZero(readSysfs("/sys/class/power_supply/bms/charge_counter"));
        if (chargeCounter == 0 && mBatteryManager != null) {
            int api = mBatteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);   // uAh
            if (api != Integer.MIN_VALUE && api > 0) chargeCounter = api;
        }
        if (chargeCounter > 20000) chargeCounter /= 1000;
        if (chargeCounter <= 0) {
            int level = getBatteryLevelInternal();
            int total = getTotalCapacityMah();
            return level * total / 100;
        }
        return chargeCounter;
    }

    private int getTotalCapacityMah() {
        int chargeDesign = orZero(readSysfs(mBatteryBasePath + "/charge_full_design"));
        if (chargeDesign == 0) chargeDesign = orZero(readSysfs("/sys/class/power_supply/bms/charge_full_design"));
        if (chargeDesign > 20000) chargeDesign /= 1000;
        if (chargeDesign > 0) return chargeDesign;

        int capacityFull = orZero(readSysfs(mBatteryBasePath + "/capacity_full"));
        if (capacityFull == 0) capacityFull = orZero(readSysfs("/sys/class/power_supply/bms/capacity_full"));
        if (capacityFull > 20000) capacityFull /= 1000;
        if (capacityFull > 0) return capacityFull;

        int api = getApiDesignCapacity();
        if (api > 0) return api;

        return 5000;
    }

    private int getBatteryLevelInternal() {
        Intent batteryStatus = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batteryStatus != null) {
            return batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        }
        return mLastBatteryLevel != -1 ? mLastBatteryLevel : 100;
    }

    // ------------------------------------------------------------------ zapis

    private void loadStats() {
        mLastDiskSaveTime = System.currentTimeMillis();
        File file = mAtomicFile.getBaseFile();
        if (!file.exists()) return;
        try (FileInputStream fis = mAtomicFile.openRead()) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(fis, StandardCharsets.UTF_8.name());
            int type;
            boolean legacyFlow = false;
            while ((type = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (type == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("power-insight-stats".equals(tag)) {
                        // Flow samples before v2 were stored at 1/1000 scale on mA nodes.
                        legacyFlow = parseIntAttr(parser, "v", 1) < STATS_VERSION;
                    } else if ("current-stats".equals(tag)) {
                        mScreenOnTime = parseLongAttr(parser, "sot", 0L);
                        mScreenOffTime = parseLongAttr(parser, "soft", 0L);
                        mBatteryDrainOn = parseIntAttr(parser, "don", 0);
                        mBatteryDrainOff = parseIntAttr(parser, "doff", 0);
                        mDeepSleepTime = parseLongAttr(parser, "deep_sleep", 0L);
                    } else if ("charging-stats".equals(tag)) {
                        mChargingStartTime = parseLongAttr(parser, "start_time", 0L);
                        mChargingEndTime = parseLongAttr(parser, "end_time", 0L);
                        mChargingStartLevel = parseIntAttr(parser, "start_level", -1);
                        mChargingEndLevel = parseIntAttr(parser, "end_level", -1);
                        mChargingStartCapacity = parseIntAttr(parser, "start_cap", 0);
                        mChargingEndCapacity = parseIntAttr(parser, "end_cap", 0);
                        mChargingScreenOnTime = parseLongAttr(parser, "sot", 0L);
                        mChargingScreenOnLevelCharged = parseIntAttr(parser, "son_lvl", 0);
                        mChargingScreenOnMahCharged = parseIntAttr(parser, "son_mah", 0);
                        mChargingScreenOffTime = parseLongAttr(parser, "soft", 0L);
                        mChargingScreenOffLevelCharged = parseIntAttr(parser, "soff_lvl", 0);
                        mChargingScreenOffMahCharged = parseIntAttr(parser, "soff_mah", 0);
                        // Franken: proces aplikacji moze wstac ponownie w trakcie ladowania (aktualizacja, zabicie) -
                        // bez tego kazdy restart przy ladowarce zaczynalby nowa sesje ladowania
                        if ("1".equals(parser.getAttributeValue(null, "charging"))) {
                            mIsCharging = true;
                            mLastChargingScreenToggleTime = SystemClock.elapsedRealtime();
                        }
                    } else if ("flow-sample".equals(tag) && !legacyFlow) {
                        addFlowSample(new PowerInsightFlowSample(
                                parseLongAttr(parser, "t", 0L),
                                parseIntAttr(parser, "c", 0),
                                "1".equals(parser.getAttributeValue(null, "ch")),
                                parseIntAttr(parser, "mv", 0)));
                    } else if ("history-bucket".equals(tag)) {
                        PowerInsightHistoryBucket b = new PowerInsightHistoryBucket(
                                parseIntAttr(parser, "h", 0));
                        b.screenOnMs = parseLongAttr(parser, "s", 0L);
                        b.drainPercent = parseIntAttr(parser, "d", 0);
                        mHistoryBuckets.add(b);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Load failed, resetting persisted stats", e);
            resetStatsInternal("Corrupt persisted stats");
        }
    }

    private int parseIntAttr(XmlPullParser parser, String key, int def) {
        String value = parser.getAttributeValue(null, key);
        if (value == null) return def;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            if (DEBUG) Log.w(TAG, "Invalid int attr " + key + "=" + value);
            return def;
        }
    }

    private long parseLongAttr(XmlPullParser parser, String key, long def) {
        String value = parser.getAttributeValue(null, key);
        if (value == null) return def;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            if (DEBUG) Log.w(TAG, "Invalid long attr " + key + "=" + value);
            return def;
        }
    }

    /** Zapis teraz (usluga przy zatrzymaniu). */
    public void save() {
        synchronized (mLock) {
            long now = SystemClock.elapsedRealtime();
            updateScreenTimeDeltas(now);
            updateDeepSleepDelta();
            saveStats();
        }
    }

    private void saveStats() {
        FileOutputStream fos = null;
        try {
            fos = mAtomicFile.startWrite();
            XmlSerializer s = Xml.newSerializer();
            s.setOutput(fos, StandardCharsets.UTF_8.name());
            s.startDocument(null, true);
            s.startTag(null, "power-insight-stats");
            s.attribute(null, "v", String.valueOf(STATS_VERSION));
            s.startTag(null, "current-stats");
            s.attribute(null, "sot", String.valueOf(mScreenOnTime));
            s.attribute(null, "soft", String.valueOf(mScreenOffTime));
            s.attribute(null, "don", String.valueOf(mBatteryDrainOn));
            s.attribute(null, "doff", String.valueOf(mBatteryDrainOff));
            s.attribute(null, "deep_sleep", String.valueOf(mDeepSleepTime));
            s.endTag(null, "current-stats");

            s.startTag(null, "charging-stats");
            s.attribute(null, "start_time", String.valueOf(mChargingStartTime));
            s.attribute(null, "end_time", String.valueOf(mChargingEndTime));
            s.attribute(null, "start_level", String.valueOf(mChargingStartLevel));
            s.attribute(null, "end_level", String.valueOf(mChargingEndLevel));
            s.attribute(null, "start_cap", String.valueOf(mChargingStartCapacity));
            s.attribute(null, "end_cap", String.valueOf(mChargingEndCapacity));
            s.attribute(null, "sot", String.valueOf(mChargingScreenOnTime));
            s.attribute(null, "son_lvl", String.valueOf(mChargingScreenOnLevelCharged));
            s.attribute(null, "son_mah", String.valueOf(mChargingScreenOnMahCharged));
            s.attribute(null, "soft", String.valueOf(mChargingScreenOffTime));
            s.attribute(null, "soff_lvl", String.valueOf(mChargingScreenOffLevelCharged));
            s.attribute(null, "soff_mah", String.valueOf(mChargingScreenOffMahCharged));
            s.attribute(null, "charging", mIsCharging ? "1" : "0");
            s.endTag(null, "charging-stats");
            synchronized (mFlowSamples) {
                for (PowerInsightFlowSample f : mFlowSamples) {
                    s.startTag(null, "flow-sample");
                    s.attribute(null, "t", String.valueOf(f.timestamp));
                    s.attribute(null, "c", String.valueOf(f.current));
                    s.attribute(null, "ch", f.isCharging ? "1" : "0");
                    if (f.voltage > 0) s.attribute(null, "mv", String.valueOf(f.voltage));
                    s.endTag(null, "flow-sample");
                }
            }
            synchronized (mHistoryBuckets) {
                for (PowerInsightHistoryBucket b : mHistoryBuckets) {
                    s.startTag(null, "history-bucket");
                    s.attribute(null, "h", String.valueOf(b.hour));
                    s.attribute(null, "s", String.valueOf(b.screenOnMs));
                    s.attribute(null, "d", String.valueOf(b.drainPercent));
                    s.endTag(null, "history-bucket");
                }
            }
            s.endTag(null, "power-insight-stats");
            s.endDocument();
            mAtomicFile.finishWrite(fos);
        } catch (IOException e) {
            if (fos != null) mAtomicFile.failWrite(fos);
        }
    }

    // ------------------------------------------------------------------ diagnoza

    /** Stan dla "dumpsys activity service .../.powerinsight.PowerInsightService" - linie zaczynaja sie od "PowerInsight". */
    public void dump(PrintWriter pw) {
        PowerInsightStats s = getBatteryState();
        SimpleDateFormat f = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
        pw.println("PowerInsight silnik od " + f.format(new Date(mCreatedAt)) + " usluga=" + mServiceRunning
                + " monitorowanie=" + isEnabled() + " powiadomienie=" + isNotificationEnabled() + " interwal=" + getMonitorInterval() + " ms");
        pw.println("PowerInsight zrodlo=" + mLastSource + " pliki_sys=" + mSysfsState + " sciezka=" + mBatteryBasePath
                + " cykle=" + (mCycleCountPath != null ? mCycleCountPath : "-") + " prad_w_uA=" + mCurrentNodeIsMicroAmps);
        pw.println("PowerInsight bateria " + s.level + "% prad=" + s.currentNow + " mA napiecie=" + s.voltage + " mV temp=" + (s.temp / 10f)
                + " moc=" + String.format(Locale.US, "%.2f", s.powerWatts) + " W ladowanie=" + s.isCharging);
        pw.println("PowerInsight kondycja=" + (s.healthAvailable ? String.format(Locale.US, "%.1f%%", s.healthPercent) : "nieznana")
                + " pojemnosc=" + s.totalCapacity + " mAh pelna=" + s.currentCapacity + " mAh cykli=" + s.cycleCount
                + " SOH_api=" + (mLastSoh == Integer.MIN_VALUE ? "-" : String.valueOf(mLastSoh)) + " pojemnosc_api=" + mApiDesignCapacity);
        pw.println("PowerInsight BATTERY_STATS=" + (mContext.checkSelfPermission(PERM_BATTERY_STATS) == PackageManager.PERMISSION_GRANTED)
                + " aplikacje=" + mAppUsageAvailable + " ostatnio=" + mLastAppUsageCount
                + (mLastAppUsageError != null ? " blad=" + mLastAppUsageError : ""));
        pw.println("PowerInsight ekran_wl=" + formatDuration(s.screenOnTime) + " ekran_wyl=" + formatDuration(s.screenOffTime)
                + " gleboki_sen=" + formatDuration(s.deepSleepTime) + " zuzycie_wl=" + s.batteryDrainScreenOn + "% zuzycie_wyl=" + s.batteryDrainScreenOff
                + "% probek=" + mFlowSamples.size() + " godzin=" + mHistoryBuckets.size());
    }

    private static final int MSG_MONITOR = 1;
    private static final int MSG_INIT = 2;
    private class PowerInsightHandler extends Handler {
        PowerInsightHandler(Looper looper) { super(looper); }
        @Override
        public void handleMessage(Message msg) {
            switch (msg.what) {
                case MSG_MONITOR:
                    monitor();
                    break;
                case MSG_INIT:
                    synchronized (mLock) {
                        loadStats();
                        // "Zeruj po restarcie": proces aplikacji moze wstac bez restartu telefonu - licznik startow systemu
                        int boot = Settings.Global.getInt(mContext.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
                        boolean rebooted = mPrefs.getInt(KEY_BOOT_COUNT, -2) != boot;
                        mPrefs.edit().putInt(KEY_BOOT_COUNT, boot).apply();
                        if (rebooted && getResetOnReboot()) {
                            resetStatsInternal("Reboot reset");
                        }
                    }
                    registerReceivers();
                    if (isEnabled() && mPowerManager.isInteractive()) {
                        sendEmptyMessage(MSG_MONITOR);
                    }
                    Log.i(TAG, "PowerInsight init done. enabled=" + isEnabled() + " notif=" + isNotificationEnabled());
                    break;
            }
        }
    }
}
