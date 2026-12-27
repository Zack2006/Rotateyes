// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.compose.runtime.compositionLocalOf
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.core.model.ResolvedLanguage
import java.util.Locale

val LocalAppLanguage = compositionLocalOf { ResolvedLanguage.ZH }
val LocalStrings = compositionLocalOf<UiStrings> { ZhStrings }

object AppLocaleHelper {

    fun resolveLanguage(preference: AppLanguage, locale: Locale): ResolvedLanguage = when (preference) {
        AppLanguage.ZH_CN -> ResolvedLanguage.ZH
        AppLanguage.EN -> ResolvedLanguage.EN
        AppLanguage.SYSTEM -> if (locale.language.equals("zh", ignoreCase = true)) {
            ResolvedLanguage.ZH
        } else {
            ResolvedLanguage.EN
        }
    }

    fun resolveLanguage(context: Context, preference: AppLanguage): ResolvedLanguage {
        val locales = context.resources.configuration.locales
        val primary = if (!locales.isEmpty) locales[0] else Locale.getDefault()
        return resolveLanguage(preference, primary)
    }

    fun resolveSystemLocale(configuration: Configuration): Locale {
        val locales = configuration.locales
        return if (!locales.isEmpty) locales[0] else Locale.getDefault()
    }

    fun stringsFor(language: ResolvedLanguage): UiStrings = when (language) {
        ResolvedLanguage.ZH -> ZhStrings
        ResolvedLanguage.EN -> EnStrings
    }

    fun stringsFor(context: Context, preference: AppLanguage): UiStrings =
        stringsFor(resolveLanguage(context, preference))

    fun localizedContext(context: Context, language: ResolvedLanguage): Context {
        val targetLocale = when (language) {
            ResolvedLanguage.ZH -> Locale.SIMPLIFIED_CHINESE
            ResolvedLanguage.EN -> Locale.ENGLISH
        }
        val config = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(targetLocale))
        }
        return context.createConfigurationContext(config)
    }

    /**
     * Synchronizes Android 13+ per-app system language settings so Android Settings -> App Languages,
     * notification channels, and the Quick Settings tile match the in-app selection seamlessly.
     */
    fun syncPlatformAppLocales(context: Context, preference: AppLanguage) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val manager = context.getSystemService(LocaleManager::class.java) ?: return
        val desired = when (preference) {
            AppLanguage.SYSTEM -> LocaleList.getEmptyLocaleList()
            AppLanguage.ZH_CN -> LocaleList.forLanguageTags("zh-Hans")
            AppLanguage.EN -> LocaleList.forLanguageTags("en")
        }
        runCatching {
            if (manager.applicationLocales != desired) {
                manager.applicationLocales = desired
            }
        }
    }

    /**
     * Reads any language override the user configured in Android 13+ System Settings -> App Languages.
     */
    fun readPlatformAppLanguage(context: Context): AppLanguage? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val manager = context.getSystemService(LocaleManager::class.java) ?: return null
        val locales = runCatching { manager.applicationLocales }.getOrNull() ?: return null
        if (locales.isEmpty) return AppLanguage.SYSTEM
        val first = locales[0] ?: return AppLanguage.SYSTEM
        return if (first.language.equals("zh", ignoreCase = true)) AppLanguage.ZH_CN else AppLanguage.EN
    }
}
