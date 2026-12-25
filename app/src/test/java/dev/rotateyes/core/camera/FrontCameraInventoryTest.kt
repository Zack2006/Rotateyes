// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.camera

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontCameraInventoryTest {
    private val outer = DisplayFoldProfile.OUTER_OR_SLAB
    private val inner = DisplayFoldProfile.INNER_UNFOLDED
    private var ids = arrayOf("rear", "cover")
    private var unreadable = ""
    private var lists = 0
    private var reads = 0
    private val inventory = FrontCameraInventory(
        enumerate = { lists++; ids },
        readFront = { id ->
            reads++
            check(id != unreadable)
            if (id == "rear") null else FrontCameraInfo(id, 270, true)
        }
    )

    private fun assertSelection(pin: String, vararg expected: String) {
        val available = inventory.listFrontCameras(outer, pin)
        assertEquals(expected.isNotEmpty(), FoldableCameraSelector.hasAvailableCamera(available, pin))
        val ranked = FoldableCameraSelector.rankFrontCameraCandidates(
            inventory.listFrontCameras(outer, pin), outer, userPinnedId = pin
        )
        assertEquals(expected.toList(), ranked.map { it.id })
    }

    @Test
    fun emptyDiscoveryIsRetriedAndLateFrontLensInvalidatesRearOnlySnapshot() {
        ids = emptyArray()
        assertTrue(inventory.listFrontCameras(outer).isEmpty())
        ids = arrayOf("rear")
        assertTrue(inventory.listFrontCameras(outer).isEmpty())
        assertEquals(2, lists)
        ids += "cover"
        assertTrue(inventory.updateAvailability("cover", true))
        assertEquals(2, lists) // No Camera2 call from the callback itself.
        repeat(100) { assertSelection("", "cover") }
        assertEquals(3, lists)
    }

    @Test
    fun newlyExposedPinDuringEnumerationDiscardsStaleCandidates() {
        lateinit var changing: FrontCameraInventory
        changing = FrontCameraInventory(
            enumerate = {
                if (++lists == 1) {
                    assertTrue(changing.updateAvailability("inner", true))
                    arrayOf("cover")
                } else arrayOf("inner", "cover")
            },
            readFront = { id -> FrontCameraInfo(id, 270, true) }
        )
        assertTrue(changing.listFrontCameras(inner, "inner").isEmpty())
        assertEquals(listOf("inner", "cover"), changing.listFrontCameras(inner, "inner").map { it.id })
        assertEquals(2, lists)
    }

    @Test
    fun missingPinFallsBackButAnEnumeratedBusyOrUnreadablePinCannotSwitchLenses() {
        assertSelection("inner", "cover")
        ids += "inner"
        assertTrue(inventory.updateAvailability("inner", false))
        unreadable = "inner"
        assertSelection("inner")
        assertTrue(inventory.updateAvailability("inner", true))
        assertSelection("inner")
        assertSelection("", "cover")
        unreadable = ""
        assertSelection("inner", "inner", "cover")
        assertEquals(2, lists)
    }

    @Test
    fun initialAndDuplicateCallbacksDoNotRefreshKnownMetadataOrArmRearOnlyGraceChecks() {
        assertSelection("", "cover")
        repeat(100) {
            assertFalse(inventory.updateAvailability("rear", true))
            assertFalse(inventory.updateAvailability("cover", true))
        }
        assertFalse(inventory.updateAvailability("rear", false))
        assertFalse(inventory.mayHaveBusyFrontCamera())
        assertTrue(inventory.updateAvailability("cover", false))
        assertTrue(inventory.mayHaveBusyFrontCamera())
        repeat(100) { assertFalse(inventory.updateAvailability("cover", false)) }
        assertSelection("cover")
        assertTrue(inventory.updateAvailability("cover", true))
        assertSelection("cover", "cover")
        assertEquals(1, lists)
        assertEquals(2, reads)
    }

    @Test
    fun profileChangeRefreshesCharacteristicsAndServiceRestartClearsAvailability() {
        assertSelection("", "cover")
        assertTrue(inventory.updateAvailability("cover", false))
        assertFalse(inventory.listFrontCameras(inner).single().isAvailable)
        assertEquals(2, lists)
        assertEquals(4, reads)
        inventory.clear()
        assertTrue(inventory.listFrontCameras(inner).single().isAvailable)
        assertEquals(3, lists)
    }
}
