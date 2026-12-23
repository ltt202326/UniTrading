package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.desktopCommunityEnabled
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class MacCommunityEntryTest {
    @Test fun normalLaunchOnly() {
        assertTrue(desktopCommunityEnabled(false, "Mac OS X"))
        assertTrue(desktopCommunityEnabled(false, "macOS"))
        assertTrue(desktopCommunityEnabled(false, "Windows 11"))
        assertFalse(desktopCommunityEnabled(true, "Mac OS X"))
        assertFalse(desktopCommunityEnabled(true, "Windows 11"))
        assertFalse(desktopCommunityEnabled(false, "Linux"))
    }

    @Test fun desktopAccountOpens() = runDesktopComposeUiTest(width = 1440, height = 960) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        var opens = 0
        val community = if (desktopCommunityEnabled(false, "Mac OS X")) CommunityActions({ opens++ }, {}) else null
        setContent {
            CompositionLocalProvider(LocalCommunity provides community, LocalDensity provides Density(1f),
                LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
        }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        onNodeWithTag("open-community").assertIsDisplayed().performClick()
        runOnIdle { assertEquals(1, opens) }
        assertTrue(broker.placed.isEmpty())
    }
}
