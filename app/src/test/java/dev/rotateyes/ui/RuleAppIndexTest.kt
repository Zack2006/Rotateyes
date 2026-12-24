// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.model.OuterRotationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleAppIndexTest {
    private val apps = listOf(
        RuleApp("org.chess", "Chess"),
        RuleApp("org.games.Racing", "Race"),
        RuleApp("org.video", "影院")
    )

    @Test
    fun hiddenRulesStayAccessibleAndConfiguredPackagesComeFirst() {
        val index = RuleAppIndex(apps, setOf("org.video", "org.hidden", "org.chess"))
        assertEquals(4, index.size)
        assertEquals(
            listOf("org.chess", "org.video", "org.hidden", "org.games.Racing"),
            index.filter("", false).map { it.packageName }
        )
        assertEquals(3, index.filter("", true).size)
        val hidden = index.filter("HIDDEN", true).single()
        assertEquals("org.hidden", hidden.packageName)
        assertFalse(hidden.launchable)
    }

    @Test
    fun searchesBothLabelsAndPackageNamesWithoutReordering() {
        val index = RuleAppIndex(apps, setOf("org.video"))
        assertEquals(listOf(apps[1]), index.filter("  racing ", false))
        assertEquals(listOf(apps[0]), index.filter("chEss", false))
        assertTrue(index.filter("chEss", true).isEmpty())
        assertEquals(listOf(apps[2]), index.filter("影院", true))
        assertEquals(index.filter("", false), index.filter("org.", false))
    }

    @Test
    fun missingRulesAreRemovedFromListAsSoonAsTheyAreDeleted() {
        assertEquals(0, RuleAppIndex(emptyList(), emptySet()).size)
        assertEquals("org.hidden", RuleAppIndex(emptyList(), setOf("org.hidden")).filter("", true).single().packageName)
        assertEquals(apps, RuleAppIndex(apps, emptySet()).filter("", false))
    }

    @Test
    fun largeScreensRequireWriteSettingsRegardlessOfOuterScreenEngine() {
        for (engine in OuterRotationEngine.entries) {
            assertFalse(engine.hasRotationPermission(true, false, true))
            assertTrue(engine.hasRotationPermission(true, true, false))
        }
        assertFalse(OuterRotationEngine.SYSTEM_COHERENT.hasRotationPermission(false, false, true))
        assertTrue(OuterRotationEngine.SYSTEM_COHERENT.hasRotationPermission(false, true, false))
        assertFalse(OuterRotationEngine.OVERLAY_APP_ONLY.hasRotationPermission(false, true, false))
        assertTrue(OuterRotationEngine.OVERLAY_APP_ONLY.hasRotationPermission(false, false, true))
    }
}
