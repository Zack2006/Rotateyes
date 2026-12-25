// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile

/** The retired LOCK_CURRENT rule is the only rule that samples a direction on entry.
 * Keep the sample across window changes and transfers between service and standalone control. */
internal class ForegroundRuleSession {
    private data class Sample(
        val pkg: String,
        val profile: DisplayFoldProfile,
        val landscape: Boolean,
        val lock: EffectiveForegroundOverride.ForceFixed
    )

    private var sample: Sample? = null

    fun enter(pkg: String, category: WindowCategory, settings: AppSettings, readDisplay: () -> DisplayGeometry) {
        val rules = settings.perAppRules[pkg]
        if (category != WindowCategory.NORMAL_APP || rules == null ||
            (rules.outer != AppRotationRule.LOCK_CURRENT && rules.inner != AppRotationRule.LOCK_CURRENT)
        ) {
            sample = null
            return
        }
        val display = readDisplay()
        val profile = display.foldProfile
        if (rules.ruleFor(profile) != AppRotationRule.LOCK_CURRENT) {
            sample = null
            return
        }
        val old = sample
        if (old?.pkg == pkg && old.profile == profile && old.landscape == display.isNaturalLandscape) return
        sample = Sample(pkg, profile, display.isNaturalLandscape,
            EffectiveForegroundOverride.ForceFixed(display.currentOrientation))
    }

    fun overrideFor(pkg: String) = sample?.takeIf { it.pkg == pkg }?.lock
}
