// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Automated UI layout safety contract guarding against fatal Compose runtime crashes and
 * regressions that JVM unit tests cannot catch without a live Compose renderer.
 */
class ComposeLayoutContractTest {

    private fun uiFile(name: String): String {
        val candidates = listOf(
            File("src/main/java/dev/rotateyes/ui/$name"),
            File("app/src/main/java/dev/rotateyes/ui/$name")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate UI source file $name from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun extractFunctionBody(source: String, signaturePrefix: String): String {
        val start = source.indexOf(signaturePrefix)
        assertTrue("Missing function $signaturePrefix", start >= 0)
        val openParen = source.indexOf('(', start)
        assertTrue("Missing parameter list for $signaturePrefix", openParen >= 0)
        var parenDepth = 0
        var closeParen = -1
        for (i in openParen until source.length) {
            when (source[i]) {
                '(' -> parenDepth++
                ')' -> {
                    parenDepth--
                    if (parenDepth == 0) {
                        closeParen = i
                        break
                    }
                }
            }
        }
        assertTrue("Unbalanced parameter list in $signaturePrefix", closeParen >= 0)
        val openBrace = source.indexOf('{', closeParen)
        assertTrue("Missing opening brace for $signaturePrefix", openBrace >= 0)
        var depth = 0
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openBrace, i + 1)
                }
            }
        }
        error("Unbalanced braces in $signaturePrefix")
    }

    @Test
    fun mainControlScreen_neverWrapsColumnsInFlowRowOrSubcomposePermissionRow() {
        val mainScreen = uiFile("MainScreen.kt")
        val mainControlBody = extractFunctionBody(mainScreen, "private fun MainControlScreen(")
        assertTrue(
            "MainControlScreen must use non-intrinsic ResponsiveTwoColumnLayout to preserve scroll/state safely",
            mainControlBody.contains("ResponsiveTwoColumnLayout(")
        )
        assertFalse(
            "MainControlScreen must never put weighted Column children inside FlowRow (triggers SubcomposeLayout intrinsic crash)",
            Regex("""FlowRow\s*\([^)]*verticalScroll""", setOf(RegexOption.DOT_MATCHES_ALL))
                .containsMatchIn(mainControlBody)
        )

        val permissionRowBody = extractFunctionBody(mainScreen, "private fun PermissionRow(")
        assertFalse(
            "PermissionRow must not depend on BoxWithConstraints (SubcomposeLayout breaks parent intrinsic queries)",
            permissionRowBody.contains("BoxWithConstraints")
        )
        assertTrue(
            "PermissionRow must use zero-subcompose AdaptiveTrailingRow",
            permissionRowBody.contains("AdaptiveTrailingRow(")
        )
    }

    @Test
    fun navigationRail_scrollsInternallyWithoutDirectOuterVerticalScroll() {
        val mainScreen = uiFile("MainScreen.kt")
        val scaffoldBody = extractFunctionBody(mainScreen, "fun RotateyesAppScaffold(")
        val railStart = scaffoldBody.indexOf("NavigationRail(")
        assertTrue("Missing NavigationRail in RotateyesAppScaffold", railStart >= 0)
        val railHeaderEnd = scaffoldBody.indexOf(')', railStart)
        val railParams = scaffoldBody.substring(railStart, railHeaderEnd + 1)
        assertFalse(
            "NavigationRail(modifier = ...) must not apply verticalScroll directly to Surface modifier",
            railParams.contains("verticalScroll")
        )
    }

    @Test
    fun debugScreen_usesFixedChunkedRowHudAndDeterministicActionBarWithoutFlowRowJitter() {
        val debugScreen = uiFile("DebugScreen.kt")
        val hudStart = debugScreen.indexOf("val postureAndPowerHudCard")
        val hudEnd = debugScreen.indexOf("val visualProbeCard", hudStart)
        assertTrue("Missing postureAndPowerHudCard section", hudStart >= 0 && hudEnd > hudStart)
        val hudBlock = debugScreen.substring(hudStart, hudEnd)
        assertFalse(
            "Debug HUD must never use FlowRow with weighted FixedHudCells (causes 450ms row-wrap jitter)",
            hudBlock.contains("FlowRow(")
        )
        assertTrue(
            "Debug HUD must lay out FixedHudCells in deterministic chunked Row grid",
            hudBlock.contains("hudCells.chunked(columns)")
        )

        val actionStart = debugScreen.indexOf("val actionBarBlock")
        assertTrue("Missing actionBarBlock section", actionStart >= 0 && hudStart > actionStart)
        val actionBlock = debugScreen.substring(actionStart, hudStart)
        assertFalse(
            "Debug actionBarBlock must use deterministic Column/Row instead of FlowRow to prevent mid-capture wrapping",
            actionBlock.contains("FlowRow(")
        )
    }

    @Test
    fun appRulesScreen_guardsRecycledBitmapAndUsesFocusPreservingToolbar() {
        val appRules = uiFile("AppRulesScreen.kt")
        val bitmapFn = extractFunctionBody(appRules, "private fun drawableToSmallBitmap(")
        assertTrue(
            "drawableToSmallBitmap must reject recycled OEM bitmaps before returning directly",
            bitmapFn.contains("!source.isRecycled")
        )
        assertTrue(
            "AppRulesScreen must use single-slot ResponsiveToolbarLayout to preserve search focus across resizes",
            appRules.contains("ResponsiveToolbarLayout(")
        )
    }

    @Test
    fun noFlowRowWithWeightedChildrenDirectlyContainsSubcomposeLayouts() {
        for (fileName in listOf("MainScreen.kt", "AppRulesScreen.kt", "DebugScreen.kt")) {
            val source = uiFile(fileName)
            var searchFrom = 0
            while (true) {
                val idx = source.indexOf("FlowRow(", searchFrom)
                if (idx < 0) break
                val openParen = source.indexOf('(', idx)
                var parenDepth = 0
                var closeParen = -1
                for (i in openParen until source.length) {
                    when (source[i]) {
                        '(' -> parenDepth++
                        ')' -> {
                            parenDepth--
                            if (parenDepth == 0) {
                                closeParen = i
                                break
                            }
                        }
                    }
                }
                if (closeParen < 0) break
                val openBrace = source.indexOf('{', closeParen)
                if (openBrace < 0) break
                var braceDepth = 0
                var closeBrace = -1
                for (i in openBrace until source.length) {
                    when (source[i]) {
                        '{' -> braceDepth++
                        '}' -> {
                            braceDepth--
                            if (braceDepth == 0) {
                                closeBrace = i
                                break
                            }
                        }
                    }
                }
                if (closeBrace < 0) break
                val body = source.substring(openBrace, closeBrace + 1)
                if (body.contains(".weight(")) {
                    assertFalse(
                        "$fileName has weighted FlowRow containing BoxWithConstraints",
                        body.contains("BoxWithConstraints")
                    )
                    assertFalse(
                        "$fileName has weighted FlowRow containing SubcomposeLayout",
                        body.contains("SubcomposeLayout")
                    )
                    assertFalse(
                        "$fileName has weighted FlowRow containing LazyVerticalGrid/LazyColumn",
                        body.contains("LazyVerticalGrid") || body.contains("LazyColumn")
                    )
                }
                searchFrom = closeBrace + 1
            }
        }
    }
}
