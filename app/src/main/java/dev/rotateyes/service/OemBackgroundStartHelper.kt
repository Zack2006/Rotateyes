// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process

/**
 * Read-only OEM helper for Xiaomi HyperOS / MIUI "Background pop-up" (后台弹出界面, op 10021),
 * which HyperOS enforces separately from AutoStart when launching an invisible trampoline activity
 * after reboot or Ultra Battery Saver exit.
 */
object OemBackgroundStartHelper {

    private const val MIUI_OP_BACKGROUND_START_ACTIVITY = 10021

    fun isXiaomiOrHyperOs(): Boolean {
        val m = Build.MANUFACTURER.orEmpty()
        val b = Build.BRAND.orEmpty()
        return m.equals("Xiaomi", ignoreCase = true) ||
            b.equals("Xiaomi", ignoreCase = true) ||
            b.equals("Redmi", ignoreCase = true) ||
            b.equals("POCO", ignoreCase = true) ||
            b.equals("blackshark", ignoreCase = true)
    }

    private val checkOpNoThrowMethod: java.lang.reflect.Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try {
            AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns true/false on Xiaomi HyperOS/MIUI when detectable via AppOpsManager, or null on
     * non-Xiaomi devices or if the ROM restricts reflection.
     */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun isHyperOsBackgroundPopupAllowed(context: Context): Boolean? {
        if (!isXiaomiOrHyperOs()) return null
        val method = checkOpNoThrowMethod ?: return null
        return try {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return null
            val mode = method.invoke(
                ops,
                MIUI_OP_BACKGROUND_START_ACTIVITY,
                Process.myUid(),
                context.packageName
            ) as? Int ?: return null
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Direct intents for Xiaomi HyperOS/MIUI per-app permission editor (where "后台弹出界面"
     * and "锁屏显示" live).
     */
    fun hyperOsPermissionEditorIntents(packageName: String): List<Intent> = listOf(
        Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.PermissionsEditorActivity"
            )
            putExtra("extra_pkgname", packageName)
        },
        Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            putExtra("extra_pkgname", packageName)
        },
        Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.AppPermissionsEditorActivity"
            )
            putExtra("extra_pkgname", packageName)
        }
    )
}
