package dev.rotateyes.ui

import android.Manifest
import android.app.ActivityManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.service.SmartRotateService
import dev.rotateyes.service.SmartRotateTileService
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class PermissionSnapshot(
    val cameraGranted: Boolean,
    val notificationsGranted: Boolean,
    val writeSettingsGranted: Boolean,
    val overlayGranted: Boolean,
    val ignoringBatteryOptimizations: Boolean
)

class MainActivity : ComponentActivity() {

    private lateinit var container: AppContainer
    private var permissionSnapshot by mutableStateOf(
        PermissionSnapshot(
            cameraGranted = false,
            notificationsGranted = false,
            writeSettingsGranted = false,
            overlayGranted = false,
            ignoringBatteryOptimizations = false
        )
    )
    private var selectedTab by mutableIntStateOf(0)

    private val requestCameraLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissions() }

    private val requestNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissions() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        container = (application as RotateyesApplication).container
        refreshPermissions()

        // Keep ActivityManager recents-hiding preference synced live and across restarts
        lifecycleScope.launch {
            container.settings
                .map { it.excludeFromRecentsEnabled }
                .distinctUntilChanged()
                .collect { exclude -> applyExcludeFromRecents(exclude) }
        }

        setContent {
            RotateyesTheme {
                RotateyesAppScaffold(
                    container = container,
                    permissions = permissionSnapshot,
                    selectedTab = selectedTab,
                    onSelectTab = { newTab ->
                        if (selectedTab == 1 && newTab != 1) {
                            container.stateMachine.clearDebugPreview()
                        }
                        selectedTab = newTab
                    },
                    onToggleService = { enabled ->
                        if (enabled) {
                            SmartRotateService.startFromForeground(this)
                        } else {
                            SmartRotateService.stop(this)
                        }
                    },
                    onRequestAddQuickSettingsTile = { requestAddQuickSettingsTile() },
                    onRequestCamera = {
                        requestCameraLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onRequestNotifications = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onRequestWriteSettings = {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    },
                    onRequestOverlay = {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    },
                    onRequestBatteryExemption = {
                        @Suppress("BatteryLife")
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        applyExcludeFromRecents(container.settings.value.excludeFromRecentsEnabled)
    }

    override fun onStop() {
        // Immediately scrub and drop any RAM-only diagnostic preview image when app goes to background
        container.stateMachine.clearDebugPreview()
        super.onStop()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return
        am.appTasks.forEach { task ->
            runCatching { task.setExcludeFromRecents(exclude) }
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

    private fun refreshPermissions() {
        val cameraGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val writeSettingsGranted = Settings.System.canWrite(this)
        val overlayGranted = Settings.canDrawOverlays(this)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)

        permissionSnapshot = PermissionSnapshot(
            cameraGranted = cameraGranted,
            notificationsGranted = notificationsGranted,
            writeSettingsGranted = writeSettingsGranted,
            overlayGranted = overlayGranted,
            ignoringBatteryOptimizations = ignoringBattery
        )
    }
}

@Composable
fun RotateyesTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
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
    MaterialTheme(colorScheme = colorScheme, content = content)
}
