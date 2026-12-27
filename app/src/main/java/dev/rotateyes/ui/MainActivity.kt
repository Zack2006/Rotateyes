// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.FaceServiceMode
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.SmartRotateService
import dev.rotateyes.service.SmartRotateTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PermissionSnapshot(
    val cameraGranted: Boolean,
    val notificationsGranted: Boolean,
    val writeSettingsGranted: Boolean,
    val overlayGranted: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val accessibilityGuardEnabled: Boolean,
    val hyperOsBackgroundPopupAllowed: Boolean? = null,
    val minimalNotifChannelHidden: Boolean = false,
    val loaded: Boolean = false
)

class MainActivity : ComponentActivity() {

    private lateinit var container: AppContainer
    private var permissionSnapshot by mutableStateOf(
        PermissionSnapshot(
            cameraGranted = false,
            notificationsGranted = false,
            writeSettingsGranted = false,
            overlayGranted = false,
            ignoringBatteryOptimizations = false,
            accessibilityGuardEnabled = false,
            hyperOsBackgroundPopupAllowed = null,
            minimalNotifChannelHidden = true,
            loaded = false
        )
    )
    private var selectedTab by mutableStateOf(AppTab.CONTROL)
    private var preventDebugScreenshots by mutableStateOf(false)
    private var resumeJob: Job? = null
    private var permissionRefreshJob: Job? = null

    private fun currentStrings(): UiStrings =
        AppLocaleHelper.stringsFor(this, container.settings.value.appLanguage)

    private fun localizedResContext(): Context =
        AppLocaleHelper.localizedContext(
            this,
            AppLocaleHelper.resolveLanguage(this, container.settings.value.appLanguage)
        )

    private val requestCameraLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            openAppDetailsSettings()
            Toast.makeText(this, currentStrings().toastCameraDenied, Toast.LENGTH_LONG).show()
        }
    }

    private val requestNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            openAppNotificationSettings()
            Toast.makeText(this, currentStrings().toastNotifDenied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        selectedTab = savedInstanceState?.getString("selectedTab")
            ?.let { name -> AppTab.entries.firstOrNull { it.name == name } }
            ?: AppTab.CONTROL
        preventDebugScreenshots = savedInstanceState?.getBoolean("preventDebugScreenshots", false) ?: false
        container = (application as RotateyesApplication).container

        // Keep ActivityManager recents-hiding preference synced live and across restarts
        lifecycleScope.launch {
            container.settings
                .map { it.excludeFromRecentsEnabled }
                .distinctUntilChanged()
                .collect { exclude -> applyExcludeFromRecents(exclude) }
        }

        val initialLanguage = container.settings.value.appLanguage
        setContent {
            val appLanguagePref by remember(container) {
                container.settings.map { it.appLanguage }.distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = initialLanguage)
            val configuration = LocalConfiguration.current
            val resolvedLanguage = remember(appLanguagePref, configuration) {
                AppLocaleHelper.resolveLanguage(
                    appLanguagePref,
                    AppLocaleHelper.resolveSystemLocale(configuration)
                )
            }
            val strings = remember(resolvedLanguage) { AppLocaleHelper.stringsFor(resolvedLanguage) }

            DebugPreviewFlagSecureGuard(
                selectedTab = selectedTab,
                window = window,
                enabled = preventDebugScreenshots
            )
            CompositionLocalProvider(
                LocalAppLanguage provides resolvedLanguage,
                LocalStrings provides strings
            ) {
                RotateyesTheme {
                    RotateyesAppScaffold(
                        container = container,
                        permissions = permissionSnapshot,
                        selectedTab = selectedTab,
                        preventDebugScreenshots = preventDebugScreenshots,
                        onTogglePreventDebugScreenshots = { preventDebugScreenshots = it },
                        onSelectTab = { newTab ->
                            if (selectedTab == AppTab.DEBUG && newTab != AppTab.DEBUG) {
                                container.leaveDiagnostics(switchingTabs = true)
                            }
                            selectedTab = newTab
                        },
                        onSelectLanguage = ::onUserSelectLanguage,
                        onRefreshPermissions = ::refreshPermissions,
                        onToggleService = { enabled ->
                            if (enabled) {
                                SmartRotateService.startFromForeground(this)
                            } else {
                                SmartRotateService.stopByUser(this)
                            }
                        },
                        onRequestAddQuickSettingsTile = { requestAddQuickSettingsTile() },
                        onRequestCamera = {
                            requestCameraLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onRequestNotifications = {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                requestNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else if (!nm.areNotificationsEnabled()) {
                                openAppNotificationSettings()
                            }
                        },
                        onRequestWriteSettings = { openPermissionSettings(Settings.ACTION_MANAGE_WRITE_SETTINGS) },
                        onRequestOverlay = { openPermissionSettings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) },
                        onRequestBatteryExemption = {
                            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            if (runCatching { startActivity(intent) }.isFailure) openAppDetailsSettings()
                        },
                        onRequestAutoStart = { openOemAutoStartSettings() },
                        onRequestBackgroundPopup = { openHyperOsBackgroundPopupSettings() },
                        onHideMinimalNotification = { openMinimalNotificationChannelSettings() },
                        onOpenAppNotificationSettings = { openAppNotificationSettings() },
                        onRequestAccessibilityGuard = { openAccessibilitySettings() },
                        onOpenAppDetails = { openAppDetailsSettings() }
                    )
                }
            }
        }
    }

    private fun onUserSelectLanguage(language: AppLanguage) {
        container.saveAppLanguage(language) {
            AppLocaleHelper.syncPlatformAppLocales(this, language)
            val resolved = AppLocaleHelper.resolveLanguage(this, language)
            SmartRotateService.ensureNotificationChannels(
                AppLocaleHelper.localizedContext(this, resolved),
                force = true
            )
            SmartRotateService.requestTileRefresh(this)
        }
    }

    override fun onResume() {
        super.onResume()
        container.refreshSystemPowerSaveMode(reason = "activity_resume", allowBackgroundRecovery = false)
        refreshPermissions()
        container.ensureInteractiveResumeIfNeeded()
        resumeJob = lifecycleScope.launch {
            val loadedSettings = container.awaitInitialSettings()
            // Reconcile Android 13+ System Settings -> App Languages changes when returning to app.
            val platformLang = AppLocaleHelper.readPlatformAppLanguage(this@MainActivity)
            if (platformLang != null && platformLang != loadedSettings.appLanguage) {
                container.saveAppLanguage(platformLang) {
                    val resolved = AppLocaleHelper.resolveLanguage(this@MainActivity, platformLang)
                    SmartRotateService.ensureNotificationChannels(
                        AppLocaleHelper.localizedContext(this@MainActivity, resolved),
                        force = true
                    )
                    SmartRotateService.requestTileRefresh(this@MainActivity)
                }
            }
            combine(container.effectiveSettings, LauncherGuardAccessibilityService.isRunning) { effective, connected ->
                FaceServiceMode.forSettings(effective).needsService(connected)
            }.distinctUntilChanged().collect { ready ->
                if (ready && container.needsAutoRecoveryFastCheck()) {
                    SmartRotateService.startFromForeground(
                        this@MainActivity,
                        showToastOnFailure = false,
                        restoreOnly = true
                    )
                }
            }
        }
    }

    override fun onPause() {
        resumeJob?.cancel()
        resumeJob = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selectedTab", selectedTab.name)
        outState.putBoolean("preventDebugScreenshots", preventDebugScreenshots)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            if (selectedTab == AppTab.DEBUG) {
                container.leaveDiagnostics()
            } else {
                container.unfreezeDiagnostics()
                container.stateMachine.cancelDebugCapture()
            }
        }
        super.onStop()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return
        am.appTasks.forEach { task ->
            runCatching { task.setExcludeFromRecents(exclude) }
        }
    }

    private fun openOemAutoStartSettings() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", packageName),
            Intent().setComponent(
                ComponentName(
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.safecenter",
                    "com.oplus.safecenter.permission.startup.StartupAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.battery.ui.BatteryActivity"
                )
            )
        )

        for (intent in candidates) {
            val launched = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }

        openAppDetailsSettings()
        Toast.makeText(this, currentStrings().toastAutoStartFallback, Toast.LENGTH_LONG).show()
    }

    private fun openHyperOsBackgroundPopupSettings() {
        for (intent in dev.rotateyes.service.OemBackgroundStartHelper.hyperOsPermissionEditorIntents(packageName)) {
            val launched = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) {
                Toast.makeText(this, currentStrings().toastHyperOsPopupGuide, Toast.LENGTH_LONG).show()
                return
            }
        }
        openAppDetailsSettings()
        Toast.makeText(this, currentStrings().toastHyperOsPopupFallback, Toast.LENGTH_LONG).show()
    }

    private fun openAccessibilitySettings() {
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            true
        }.getOrDefault(false)
        if (!ok) {
            openAppDetailsSettings()
        } else {
            val a11yLabel = localizedResContext().getString(R.string.accessibility_launcher_guard_label)
            Toast.makeText(this, currentStrings().toastA11yGuide(a11yLabel), Toast.LENGTH_LONG).show()
        }
    }

    private fun openPermissionSettings(action: String) {
        val intent = Intent(action, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(intent) }.isSuccess) return
        if (runCatching { startActivity(Intent(action)) }.isFailure) openAppDetailsSettings()
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            Toast.makeText(this, currentStrings().toastAppDetailsFallback, Toast.LENGTH_LONG).show()
        }
    }

    private fun requestAddQuickSettingsTile() {
        val strings = currentStrings()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm != null) {
                sbm.requestAddTileService(
                    ComponentName(this, SmartRotateTileService::class.java),
                    strings.tileLabel,
                    Icon.createWithResource(this, R.drawable.ic_tile_rotateyes),
                    mainExecutor
                ) { resultCode ->
                    val latestStrings = currentStrings()
                    val msg = when (resultCode) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> latestStrings.toastTileAdded
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> latestStrings.toastTileAlreadyAdded
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> latestStrings.toastTileNotAdded
                        else -> latestStrings.toastTileManual
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                return
            }
        }
        Toast.makeText(this, strings.toastTilePre13Manual, Toast.LENGTH_LONG).show()
    }

    private fun openAppNotificationSettings() {
        val appNotifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        if (runCatching { startActivity(appNotifIntent) }.isFailure) {
            openAppDetailsSettings()
        }
    }

    private fun openMinimalNotificationChannelSettings() {
        val resCtx = localizedResContext()
        SmartRotateService.ensureNotificationChannels(resCtx, force = true)
        val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, SmartRotateService.CHANNEL_SILENT_HIDDEN)
        }
        val launched = runCatching { startActivity(channelIntent); true }.getOrDefault(false)
        if (!launched) {
            openAppNotificationSettings()
        }
        val channelName = resCtx.getString(R.string.notif_channel_minimal_name)
        Toast.makeText(this, currentStrings().toastMinimalChannelGuide(channelName), Toast.LENGTH_LONG).show()
    }

    private fun refreshPermissions() {
        val appCtx = applicationContext
        permissionRefreshJob?.cancel()
        permissionRefreshJob = lifecycleScope.launch(Dispatchers.IO) {
            val snapshot = readPermissionSnapshot(appCtx)
            withContext(Dispatchers.Main) {
                permissionSnapshot = snapshot
            }
        }
    }

    private fun readPermissionSnapshot(appCtx: Context): PermissionSnapshot {
        val cameraGranted = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val nm = appCtx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val runtimeNotifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val notificationsGranted = runtimeNotifGranted && nm.areNotificationsEnabled()
        val writeSettingsGranted = Settings.System.canWrite(appCtx)
        val overlayGranted = Settings.canDrawOverlays(appCtx)
        val pm = appCtx.getSystemService(POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(appCtx.packageName)
        val accessibilityGuard = LauncherGuardAccessibilityService.isEnabledInSettings(appCtx)
        val hyperOsPopup = dev.rotateyes.service.OemBackgroundStartHelper.isHyperOsBackgroundPopupAllowed(appCtx)
        val minimalNotifHidden = SmartRotateService.isMinimalNotificationChannelHidden(appCtx)

        return PermissionSnapshot(
            cameraGranted = cameraGranted,
            notificationsGranted = notificationsGranted,
            writeSettingsGranted = writeSettingsGranted,
            overlayGranted = overlayGranted,
            ignoringBatteryOptimizations = ignoringBattery,
            accessibilityGuardEnabled = accessibilityGuard,
            hyperOsBackgroundPopupAllowed = hyperOsPopup,
            minimalNotifChannelHidden = minimalNotifHidden,
            loaded = true
        )
    }
}

@Composable
private fun DebugPreviewFlagSecureGuard(
    selectedTab: AppTab,
    window: Window,
    enabled: Boolean
) {
    if (!enabled || selectedTab != AppTab.DEBUG) return
    DisposableEffect(window) {
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = window.attributes.flags and secure != 0
        window.addFlags(secure)
        onDispose { if (!alreadySecure) window.clearFlags(secure) }
    }
}
