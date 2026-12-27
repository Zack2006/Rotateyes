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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.FaceServiceMode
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

    private val requestCameraLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            openAppDetailsSettings()
            Toast.makeText(this, "请在应用权限中允许「相机」权限", Toast.LENGTH_LONG).show()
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
            Toast.makeText(this, "请在系统通知设置中允许通知权限", Toast.LENGTH_LONG).show()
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
        // onResume owns the initial read as well as returns from system settings.

        // Keep ActivityManager recents-hiding preference synced live and across restarts
        lifecycleScope.launch {
            container.settings
                .map { it.excludeFromRecentsEnabled }
                .distinctUntilChanged()
                .collect { exclude -> applyExcludeFromRecents(exclude) }
        }

        setContent {
            // Isolate live-report subscription so background probe updates never recompose root UI.
            DebugPreviewFlagSecureGuard(
                container = container,
                selectedTab = selectedTab,
                window = window,
                enabled = preventDebugScreenshots
            )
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
                        // Let users review the system list when they have background issues.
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

    override fun onResume() {
        super.onResume()
        container.refreshSystemPowerSaveMode(reason = "activity_resume", allowBackgroundRecovery = false)
        refreshPermissions()
        container.ensureInteractiveResumeIfNeeded()
        // The settings collector updates this task and the passive tile refreshes on bind.
        resumeJob = lifecycleScope.launch {
            container.awaitInitialSettings()
            // combine emits the initial state too. Keep one startup path per resume.
            // Saving a face rule or switching Battery Saver policy away from PAUSE_GLOBAL from the
            // visible editor lets Android grant the camera FGS directly in foreground.
            combine(container.effectiveSettings, LauncherGuardAccessibilityService.isRunning) { effective, connected ->
                FaceServiceMode.forSettings(effective).needsService(connected)
            }.distinctUntilChanged().collect { ready ->
                if (ready && container.needsAutoRecoveryFastCheck()) {
                    SmartRotateService.startFromForeground(this@MainActivity, showToastOnFailure = false, restoreOnly = true)
                }
            }
        }
    }

    override fun onPause() {
        // A slow DataStore read must not start a camera service after leaving this activity.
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
        // Immediately scrub RAM-only diagnostic preview when truly backgrounding (not during rotation).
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

    /**
     * Jumps directly to OEM background AutoStart settings (Xiaomi HyperOS/MIUI, Honor/Huawei,
     * OPPO/OnePlus/Realme, vivo/iQOO, Samsung), falling back gracefully to system App Info
     * (where HyperOS also exposes the AutoStart toggle right on the page).
     */
    private fun openOemAutoStartSettings() {
        val candidates = listOf(
            // Xiaomi HyperOS / MIUI direct AutoStart management list
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            // Xiaomi HyperOS / MIUI app-specific permission & autostart editor
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", packageName),
            // Honor / Huawei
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
            // OPPO / OnePlus / Realme (ColorOS)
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
            // vivo / iQOO (OriginOS)
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                )
            ),
            // Samsung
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

        // Universal fallback: App Info page (also contains AutoStart on HyperOS/ColorOS/OriginOS)
        openAppDetailsSettings()
        Toast.makeText(
            this,
            "请在应用详情中开启「自启动」与无限制省电策略",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun openHyperOsBackgroundPopupSettings() {
        for (intent in dev.rotateyes.service.OemBackgroundStartHelper.hyperOsPermissionEditorIntents(packageName)) {
            val launched = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) {
                Toast.makeText(
                    this,
                    "请开启「后台弹出界面」（允许重启或深度省电后自动拉起）",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        openAppDetailsSettings()
        Toast.makeText(
            this,
            "请在「权限管理」中开启「后台弹出界面」",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun openAccessibilitySettings() {
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            true
        }.getOrDefault(false)
        if (!ok) {
            openAppDetailsSettings()
        } else {
            Toast.makeText(
                this,
                "请在「已下载的应用」中开启「${getString(R.string.accessibility_launcher_guard_label)}」（若提示受限设置，先去应用详情右上角允许受限设置）",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openPermissionSettings(action: String) {
        val intent = Intent(action, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(intent) }.isSuccess) return
        // Some ROMs expose only the global permission management screen.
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
            Toast.makeText(this, "请在系统设置中查找 Rotateyes 并手动授权", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm != null) {
                sbm.requestAddTileService(
                    ComponentName(this, SmartRotateTileService::class.java),
                    getString(R.string.tile_label),
                    Icon.createWithResource(this, R.drawable.ic_tile_rotateyes),
                    mainExecutor
                ) { resultCode ->
                    val msg = when (resultCode) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                            "已将「智能旋转」添加到控制中心"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                            "控制中心中已存在「智能旋转」开关"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED ->
                            "未添加，可随时下拉控制中心手动编辑添加"
                        else -> "请在系统控制中心编辑面板中添加「智能旋转」"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                return
            }
        }
        Toast.makeText(
            this,
            "请下拉系统控制中心 → 点击编辑 → 拖入「智能旋转」开关",
            Toast.LENGTH_LONG
        ).show()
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
        SmartRotateService.ensureNotificationChannels(this)
        val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, SmartRotateService.CHANNEL_SILENT_HIDDEN)
        }
        val launched = runCatching { startActivity(channelIntent); true }.getOrDefault(false)
        if (!launched) {
            openAppNotificationSettings()
        }
        Toast.makeText(
            this,
            "关闭「${getString(R.string.notif_channel_minimal_name)}」通道即可隐藏系统强制占位通知，不影响后台运行",
            Toast.LENGTH_LONG
        ).show()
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
    container: AppContainer,
    selectedTab: AppTab,
    window: Window,
    enabled: Boolean
) {
    // Opt-in screenshot guard (default off so users can freely screenshot DebugScreen for bug reports).
    if (!enabled || selectedTab != AppTab.DEBUG) return
    val latestReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val frozenSnapshot by container.frozenDiagnostic.collectAsStateWithLifecycle()
    val hasLiveDebugPreview = latestReport?.debugRgbaBytes != null || frozenSnapshot?.report?.debugRgbaBytes != null
    if (hasLiveDebugPreview) {
        DisposableEffect(window) {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            val alreadySecure = window.attributes.flags and secure != 0
            window.addFlags(secure)
            onDispose { if (!alreadySecure) window.clearFlags(secure) }
        }
    }
}

@Composable
fun RotateyesTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = remember(darkTheme, context) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }
            darkTheme -> darkColorScheme(
                primary = Color(0xFF38BDF8),
                secondary = Color(0xFF818CF8),
                background = Color(0xFF0B1120),
                surface = Color(0xFF111827)
            )
            else -> lightColorScheme(
                primary = Color(0xFF0284C7),
                secondary = Color(0xFF4F46E5)
            )
        }
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}
