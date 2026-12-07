/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-FileCopyrightText: Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 *
 * PowerInsight z PenguinOS (packages/apps/Settings, fuelgauge/powerinsight) przeniesiony do Franken Flashera:
 * osobna ikona "PowerInsight" (ta sama aplikacja), ekran z PowerInsightSettings bez Fragmentu i wyszukiwarki Ustawien,
 * motyw Material 3 z kolorami tapety zamiast SettingsTheme.
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package pl.luki.frankenflasher.powerinsight

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import pl.luki.frankenflasher.R
import java.util.Locale

class PowerInsightActivity : ComponentActivity() {

    // Franken: jezyk Franken Flashera (PL/EN) tylko dla tego ekranu - zasoby i formaty liczb, bez zmiany Locale procesu
    override fun attachBaseContext(newBase: Context) {
        val lang = PiLocale.lang(newBase)
        PiLocale.locale = PiLocale.localeFor(lang, newBase)
        super.attachBaseContext(PiLocale.wrap(newBase, lang))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        PiLocale.syncI18n(this)
        // usluga zbiera statystyki takze przy zamknietym ekranie PowerInsight (w PenguinOS robil to system_server)
        PowerInsightService.ensure(this, "ekran PowerInsight")
        setContent {
            PowerInsightAppTheme {
                PowerInsightAccentTheme {
                    PowerInsightRoot()
                }
            }
        }
    }
}

/** Material 3 z kolorami tapety (Android 12+) - w PenguinOS motyw Ustawien (SettingsTheme). */
@Composable
fun PowerInsightAppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private enum class PowerInsightTab(@StringRes val labelRes: Int) {
    Live(R.string.power_insight_tab_live),
    Battery(R.string.power_insight_tab_battery),
    History(R.string.power_insight_tab_history),
    Apps(R.string.power_insight_tab_apps),
    Settings(R.string.power_insight_tab_settings),
}

@Composable
fun PowerInsightRoot(viewModel: PowerInsightViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showHealthDialog by remember { mutableStateOf(false) }
    var showSessionDetails by rememberSaveable { mutableStateOf(false) }

    val ringtonePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            }
            viewModel.setAlarmSound(uri?.toString())
        }
    }

    // Franken: Android 13+ pokazuje powiadomienia (PowerInsight i alarmy baterii) tylko po zgodzie
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    val needNotifications: () -> Unit = {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val currentSound = state.config.alarmSound
    val pickerTitle = stringResource(R.string.power_insight_alarm_sound)
    val launchRingtonePicker: () -> Unit = {
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, pickerTitle)
            if (!currentSound.isNullOrEmpty()) {
                putExtra(
                    RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                    Uri.parse(currentSound),
                )
            }
        }
        runCatching { ringtonePicker.launch(intent) }
    }

    if (showSessionDetails) {
        BackHandler { showSessionDetails = false }
        SessionDetailsScreen(
            stats = state.stats,
            onBack = { showSessionDetails = false },
        )
        return
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.power_insight_title)) },
                actions = {
                    // Franken: PL/EN - wspolny jezyk z Franken Flasherem
                    TextButton(
                        onClick = {
                            PiLocale.save(context, if (PiLocale.polish) "en" else "pl")
                            PowerInsightService.ensure(context, "jezyk")   // powiadomienie w nowym jezyku
                            (context as? Activity)?.recreate()
                        },
                    ) {
                        Text(PiLocale.locale.language.uppercase(Locale.ROOT))
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            MonitorHeroCard(
                enabled = state.monitoringEnabled,
                serviceAvailable = state.serviceAvailable || state.loading,
                charging = state.stats.isCharging,
                onToggle = viewModel::setEnabled,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            // Franken: 5 kart (z Bateria) - przewijany pasek, zeby etykiety sie nie lamaly
            PrimaryScrollableTabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
                divider = {},
                edgePadding = 8.dp,
            ) {
                PowerInsightTab.entries.forEachIndexed { index, tab ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(stringResource(tab.labelRes)) },
                    )
                }
            }

            when {
                state.loading -> LoadingPane(Modifier.weight(1f))
                !state.serviceAvailable -> ServiceUnavailablePane(Modifier.weight(1f))
                else -> AnimatedContent(
                    targetState = selectedTab,
                    transitionSpec = {
                        val forward = targetState > initialState
                        val shift: (Int) -> Int = { full -> full / 8 }
                        (
                            slideInHorizontally(tween(220)) {
                                if (forward) shift(it) else -shift(it)
                            } + fadeIn(tween(160))
                            ) togetherWith (
                            slideOutHorizontally(tween(220)) {
                                if (forward) -shift(it) else shift(it)
                            } + fadeOut(tween(120))
                            )
                    },
                    label = "tabContent",
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) { tab ->
                    when (PowerInsightTab.entries[tab]) {
                        PowerInsightTab.Live -> RealtimeScreen(
                            state = state,
                            onOpenHealth = { showHealthDialog = true },
                            onOpenSession = { showSessionDetails = true },
                            onToggleUnit = { viewModel.setUnitWatts(!state.config.unitWatts) },
                        )
                        PowerInsightTab.Battery -> BatteryDetailsScreen()
                        PowerInsightTab.History -> HistoryScreen(state.history)
                        PowerInsightTab.Apps -> AppsScreen(
                            apps = state.apps,
                            available = state.appUsageAvailable,
                            rootMessage = state.rootMessage,
                            onGrantRoot = viewModel::grantWithRoot,
                        )
                        PowerInsightTab.Settings -> PowerInsightConfigScreen(
                            state = state,
                            viewModel = viewModel,
                            onPickSound = launchRingtonePicker,
                            onNeedNotifications = needNotifications,
                        )
                    }
                }
            }
        }
    }

    if (showHealthDialog) {
        BatteryHealthDialog(
            stats = state.stats,
            onDismiss = { showHealthDialog = false },
        )
    }
}

@Composable
private fun MonitorHeroCard(
    enabled: Boolean,
    serviceAvailable: Boolean,
    charging: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val badgeContainer = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHighest
        charging -> accents.chargeContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val badgeContent = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        charging -> accents.charge
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    val status = when {
        !serviceAvailable -> stringResource(R.string.power_insight_status_service_unavailable)
        !enabled -> stringResource(R.string.power_insight_status_paused)
        charging -> stringResource(R.string.power_insight_status_charging)
        else -> stringResource(R.string.power_insight_status_active)
    }
    val statusColor = when {
        !serviceAvailable -> MaterialTheme.colorScheme.error
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        charging -> accents.charge
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        shape = PowerInsightShapes.hero,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExpressiveIconBadge(
                icon = when {
                    !serviceAvailable -> PiIcons.Warning
                    enabled -> PiIcons.BatteryChargingFull
                    else -> PiIcons.PowerSettingsNew
                },
                containerColor = badgeContainer,
                contentColor = badgeContent,
                active = enabled && serviceAvailable,
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.power_insight_title),
                    style = PowerInsightType.tileMetric,
                )
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = statusColor,
                )
            }
            Spacer(Modifier.width(12.dp))
            PowerInsightSwitch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = serviceAvailable,
            )
        }
    }
}

@Composable
private fun LoadingPane(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun ServiceUnavailablePane(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        EmptyState(
            icon = PiIcons.Warning,
            title = stringResource(R.string.power_insight_service_unavailable_title),
            body = stringResource(R.string.power_insight_service_unavailable_body),
        )
    }
}
