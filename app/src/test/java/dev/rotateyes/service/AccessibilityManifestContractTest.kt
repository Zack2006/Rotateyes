// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.accessibilityservice.AccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the AndroidManifest.xml and accessibility XML contract against silent OS ignore bugs
 * (such as misspelling AccessibilityService.SERVICE_META_DATA or setting flagDefault, either of
 * which lets the service connect while receiving ZERO AccessibilityEvents).
 */
class AccessibilityManifestContractTest {

    private fun resolveMainFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/$relativePath"),
            File("app/src/main/$relativePath")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    @Test
    fun manifestDeclaresExactAccessibilityMetaDataAndExportedPermissionGuard() {
        val manifest = resolveMainFile("AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val services = doc.getElementsByTagName("service")
        var foundService = false
        for (i in 0 until services.length) {
            val service = services.item(i) as org.w3c.dom.Element
            if (service.getAttributeNS(androidNs, "name") == ".service.LauncherGuardAccessibilityService") {
                foundService = true
                assertEquals("true", service.getAttributeNS(androidNs, "exported"))
                assertEquals(
                    "android.permission.BIND_ACCESSIBILITY_SERVICE",
                    service.getAttributeNS(androidNs, "permission")
                )
                val metaNodes = service.getElementsByTagName("meta-data")
                assertEquals("Expected one accessibility meta-data tag", 1, metaNodes.length)
                val meta = metaNodes.item(0) as org.w3c.dom.Element
                assertEquals(
                    "Meta-data name MUST equal AccessibilityService.SERVICE_META_DATA (android.accessibilityservice)",
                    AccessibilityService.SERVICE_META_DATA,
                    meta.getAttributeNS(androidNs, "name")
                )
                assertEquals(
                    "@xml/launcher_guard_accessibility",
                    meta.getAttributeNS(androidNs, "resource")
                )
            }
        }
        assertTrue("LauncherGuardAccessibilityService not found in AndroidManifest.xml", foundService)
    }

    @Test
    fun accessibilityXmlSubscribesToInteractiveWindowBoundsWithoutFlagDefaultOrInvasiveCapabilities() {
        val xml = resolveMainFile("res/xml/launcher_guard_accessibility.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(xml)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val root = doc.documentElement
        assertNotNull(root)
        val eventTypes = root.getAttributeNS(androidNs, "accessibilityEventTypes")
        assertTrue(eventTypes.contains("typeWindowStateChanged"))
        assertTrue(eventTypes.contains("typeViewFocused"))
        assertTrue(eventTypes.contains("typeWindowContentChanged"))
        assertTrue(eventTypes.contains("typeWindowsChanged"))
        assertEquals("feedbackGeneric", root.getAttributeNS(androidNs, "accessibilityFeedbackType"))
        assertEquals("true", root.getAttributeNS(androidNs, "canRetrieveWindowContent"))
        val flags = root.getAttributeNS(androidNs, "accessibilityFlags")
        assertTrue("Interactive window bounds are required for freeform/mini-window/split-screen detection", flags.contains("flagRetrieveInteractiveWindows"))
        assertFalse("flagDefault starves events when any other accessibility service is active", flags.contains("flagDefault"))
        assertFalse("Must not request view resource IDs", flags.contains("flagReportViewIds"))
        assertFalse("Must not inspect non-important views", flags.contains("flagIncludeNotImportantViews"))
        assertFalse("Must not request gesture injection", root.getAttributeNS(androidNs, "canPerformGestures") == "true")
        assertFalse("Must not request screen capture", root.getAttributeNS(androidNs, "canTakeScreenshot") == "true")
    }
}
