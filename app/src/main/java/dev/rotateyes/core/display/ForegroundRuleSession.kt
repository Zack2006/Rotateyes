// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One foreground visit shared by intelligent and camera-free operation. Moving between
 * activities or toggling the master switch does not restart a finished launch rule.
 */
internal class ForegroundRuleSession(
    private val scope: CoroutineScope,
    private val stillDisplayed: (ScreenOrientation) -> Boolean,
    private val onHandoff: (String) -> Unit
) {
    private data class Selection(
        val pkg: String,
        val entry: AppRotationRule,
        val launchOnly: Boolean,
        val profile: DisplayFoldProfile,
        val landscape: Boolean
    )

    private class Visit(val selection: Selection, val policy: EffectiveForegroundOverride) {
        var handedOff = false
    }

    private var visit: Visit? = null
    private var handoff: Job? = null
    private var pendingOrientation: ScreenOrientation? = null

    fun enter(pkg: String, category: WindowCategory, settings: AppSettings, readDisplay: () -> DisplayGeometry) {
        val entry = settings.perAppRules[pkg]
        if (category != WindowCategory.NORMAL_APP || entry == null || entry == AppRotationRule.DEFAULT) {
            return clear()
        }
        val display = readDisplay()
        val applicability = settings.perAppRuleScopes[pkg] ?: RuleScreenScope.BOTH
        if (!applicability.matches(display.foldProfile)) return clear()
        val key = Selection(pkg, entry, pkg in settings.perAppLaunchOnly, display.foldProfile, display.isNaturalLandscape)
        if (visit?.selection == key) return
        clear()
        val policy = when (entry) {
            AppRotationRule.SYSTEM_NATIVE -> EffectiveForegroundOverride.SystemNative
            AppRotationRule.SYSTEM_AUTO_ROTATE -> EffectiveForegroundOverride.ForceSystemAutoRotate
            AppRotationRule.FOLLOW_ROTATEYES -> EffectiveForegroundOverride.None
            // Honor existing LOCK_CURRENT entries without offering the retired option for new rules.
            AppRotationRule.LOCK_CURRENT -> EffectiveForegroundOverride.ForceFixed(display.currentOrientation)
            else -> EffectiveForegroundOverride.ForceFixed(
                DisplayGeometry.resolveSemanticFixedOrientation(entry, display.isNaturalLandscape) ?: return
            )
        }
        visit = Visit(key, policy)
    }

    fun overrideFor(pkg: String): EffectiveForegroundOverride? {
        val current = visit?.takeIf { it.selection.pkg == pkg } ?: return null
        return if (current.handedOff) EffectiveForegroundOverride.None else current.policy
    }

    fun launchFinished(pkg: String) =
        visit?.let { it.selection.pkg == pkg && it.handedOff } == true

    /** A one-shot entry probe is meaningful only when Smart Rotation is already enabled. */
    fun consumeEntryProbe(pkg: String): Boolean {
        val current = visit ?: return false
        if (current.selection.pkg != pkg || current.handedOff || !current.selection.launchOnly ||
            current.selection.entry != AppRotationRule.FOLLOW_ROTATEYES
        ) return false
        current.handedOff = true
        return true
    }

    fun onSystemPolicyApplied(read: () -> ScreenOrientation) {
        val current = visit ?: return
        if (current.selection.launchOnly && !current.handedOff &&
            (current.policy == EffectiveForegroundOverride.SystemNative ||
                current.policy == EffectiveForegroundOverride.ForceSystemAutoRotate)
        ) onDisplaySample(read())
    }

    fun onDisplaySample(actual: ScreenOrientation) {
        val current = visit ?: return
        if (!current.selection.launchOnly || current.handedOff || current.policy == EffectiveForegroundOverride.None) return
        val fixed = current.policy as? EffectiveForegroundOverride.ForceFixed
        if (fixed != null && actual != fixed.orientation) return interruptStability()
        if (pendingOrientation == actual) return
        interruptStability()
        pendingOrientation = actual
        // Never count a settings write as a successful rotation. Wait for a stable
        // display, then verify it again, cancelling on a change of app or panel.
        handoff = scope.launch {
            delay(STABLE_DISPLAY_MS)
            if (visit !== current) return@launch
            handoff = null
            pendingOrientation = null
            if (!stillDisplayed(actual)) return@launch
            current.handedOff = true
            onHandoff(current.selection.pkg)
        }
    }

    fun interruptStability() {
        handoff?.cancel()
        handoff = null
        pendingOrientation = null
    }

    private fun clear() {
        interruptStability()
        visit = null
    }

    private companion object {
        const val STABLE_DISPLAY_MS = 1_200L
    }
}
