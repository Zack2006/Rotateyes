// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Owns RAM-only frozen diagnostic snapshots (strictly scrubbed on unfreeze/trim/leave) and
 * async recovery-trace persistence so [RotateyesApplication.onCreate] performs zero synchronous
 * disk I/O on the main thread.
 */
internal class DiagnosticSessionStore(
    private val appContext: Context,
    private val appScope: CoroutineScope
) {
    private val diagPrefs by lazy(LazyThreadSafetyMode.PUBLICATION) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var hasRecordedRecoveryTrace = false

    private val _recoveryTrace = MutableStateFlow(DEFAULT_RECOVERY_TRACE)
    val recoveryTrace: StateFlow<String> = _recoveryTrace.asStateFlow()

    private val _frozenDiagnostic = MutableStateFlow<AppContainer.FrozenDiagnosticSnapshot?>(null)
    val frozenDiagnostic: StateFlow<AppContainer.FrozenDiagnosticSnapshot?> = _frozenDiagnostic.asStateFlow()

    init {
        appScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    diagPrefs.getString(KEY_LAST_RECOVERY_TRACE, null).orEmpty().trim()
                }.getOrDefault("")
            }
            if (!hasRecordedRecoveryTrace && saved.isNotEmpty()) {
                _recoveryTrace.value = saved
            }
        }
    }

    fun recordRecoveryTrace(message: String) {
        hasRecordedRecoveryTrace = true
        val stamp = LocalTime.now().format(TRACE_TIME_FORMATTER)
        val line = "$stamp $message"
        _recoveryTrace.value = line
        appScope.launch(Dispatchers.IO) {
            val latest = _recoveryTrace.value
            runCatching { diagPrefs.edit().putString(KEY_LAST_RECOVERY_TRACE, latest).apply() }
        }
        android.util.Log.i("RotateyesRecovery", line)
    }

    fun freeze(snapshot: AppContainer.FrozenDiagnosticSnapshot) {
        val previous = _frozenDiagnostic.value
        val isolatedReport = snapshot.report?.let { rep ->
            val copiedBytes = rep.debugRgbaBytes?.copyOf()
            rep.copy(debugRgbaBytes = copiedBytes)
        }
        _frozenDiagnostic.value = snapshot.copy(report = isolatedReport)
        previous?.report?.debugRgbaBytes?.fill(0)
    }

    fun unfreeze() {
        val previous = _frozenDiagnostic.value ?: return
        _frozenDiagnostic.value = null
        previous.report?.debugRgbaBytes?.fill(0)
    }

    /** Scrubs only the face preview pixels while keeping frozen text telemetry & scoreboard visible. */
    fun clearFrozenPreview() {
        val current = _frozenDiagnostic.value ?: return
        val bytes = current.report?.debugRgbaBytes ?: return
        _frozenDiagnostic.value = current.copy(
            report = current.report.copy(debugRgbaBytes = null, debugWidth = 0, debugHeight = 0)
        )
        bytes.fill(0)
    }

    companion object {
        private const val PREFS_NAME = "rotateyes_diag"
        private const val KEY_LAST_RECOVERY_TRACE = "last_recovery_trace"
        private const val DEFAULT_RECOVERY_TRACE = "尚无自启恢复记录"
        val TRACE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }
}
