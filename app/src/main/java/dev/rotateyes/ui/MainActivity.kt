package dev.rotateyes.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.service.SmartRotateService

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

        setContent {
            RotateyesTheme {
                RotateyesAppScaffold(
                    container = container,
                    permissions = permissionSnapshot,
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                    onToggleService = { enabled ->
                        if (enabled) {
                            SmartRotateService.startFromForeground(this)
                        } else {
                            SmartRotateService.stop(this)
                        }
                    },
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
