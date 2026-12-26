package com.unitrading.ui

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutPreferences
import com.unitrading.chart.TabletChartMenuPosition
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TabletPanelTest {
    @Test fun transientPanelsDoNotOverwriteWidePreferences() {
        val saved = DesktopLayoutPreferences(orderOpen = true, marketOpen = true)
        assertEquals(TabletTier.DRAWER, tabletTier(949.dp))
        assertEquals(TabletTier.SINGLE, tabletTier(950.dp))
        assertEquals(TabletTier.SINGLE, tabletTier(1239.dp))
        assertEquals(TabletTier.DUAL, tabletTier(1240.dp))
        val drawer = TabletSlot(tabletTier(800.dp), saved, false)
        assertNull(drawer.pane)
        drawer.toggle(TabletPane.ORDER)
        assertEquals(TabletPane.ORDER, drawer.pane)
        drawer.toggle(TabletPane.MARKET)
        assertEquals(TabletPane.MARKET, drawer.pane)
        drawer.toggle(TabletPane.MARKET)
        assertNull(drawer.pane)
        assertEquals(TabletPane.ORDER, TabletSlot(tabletTier(1024.dp), saved, false).pane)
        assertEquals(TabletPane.MARKET, TabletSlot(tabletTier(1024.dp), saved, true).pane)
        assertTrue(saved.marketOpen && saved.orderOpen)
    }

    @Test fun menuAvoidsEdgesCutoutAndKeyboardInBothDirections() {
        val position = TabletChartMenuPosition(16, 20, 16, 190, 8)
        val window = IntSize(800, 600)
        val menu = IntSize(300, 315)
        for (x in listOf(0, 400, 790)) for (y in listOf(3, 230, 590)) {
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                val point = position.calculatePosition(IntRect(x, y, x + 1, y + 1), window, direction, menu)
                assertTrue(point.x >= 16 && point.x + menu.width <= 784)
                assertTrue(point.y >= 20 && point.y + menu.height <= 410)
                if (x == 790) assertTrue(point.x + menu.width < x)
                if (y == 3) assertTrue(point.y > y)
            }
        }
    }
}
