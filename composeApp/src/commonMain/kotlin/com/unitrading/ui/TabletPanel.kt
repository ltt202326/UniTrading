package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

internal const val TabletPanelScale = .78f
private val LocalCompactPanel = staticCompositionLocalOf { false }

/** Re-measure in the smaller coordinate space. This keeps text, pointer coordinates and
 * scrolling together without scaling the chart. A child popup inherits the scale once. */
@Composable
internal fun TabletPanelDensity(
    enabled: Boolean = LocalTabletWorkspace.current,
    content: @Composable () -> Unit,
) {
    if (!enabled || LocalCompactPanel.current) return content()
    val host = LocalDensity.current
    val config = LocalViewConfiguration.current
    val density = remember(host) { Density(host.density * TabletPanelScale, host.fontScale) }
    val gestures = remember(config) {
        object : ViewConfiguration by config {
            override val minimumTouchTargetSize = DpSize(
                config.minimumTouchTargetSize.width / TabletPanelScale,
                config.minimumTouchTargetSize.height / TabletPanelScale,
            )
        }
    }
    CompositionLocalProvider(LocalCompactPanel provides true, LocalDensity provides density,
        LocalViewConfiguration provides gestures, content = content)
}

/** Bound fillMaxSize panels as well as fixed-dp panels. Subtract the IME and system bars
 * in device coordinates first. With a short keyboard viewport keep all available height. */
@Composable
internal fun TabletPanelContent(tablet: Boolean = LocalTabletWorkspace.current, content: @Composable () -> Unit) {
    if (!tablet || LocalCompactPanel.current) return content()
    Box(Modifier.safeDrawingPadding().imePadding().wrapContentSize().layout { measurable, limits ->
        val w = if (limits.hasBoundedWidth) (limits.maxWidth * TabletPanelScale).roundToInt() else limits.maxWidth
        val h = if (limits.hasBoundedHeight && limits.maxHeight >= 480.dp.roundToPx())
            (limits.maxHeight * TabletPanelScale).roundToInt() else limits.maxHeight
        val panel = measurable.measure(limits.copy(minWidth = 0, minHeight = 0, maxWidth = w, maxHeight = h))
        layout(panel.width, panel.height) { panel.placeRelative(0, 0) }
    }, contentAlignment = Alignment.Center) {
        TabletPanelDensity(enabled = true, content = content)
    }
}

@Composable
internal fun TabletPanelDialog(
    onDismissRequest: () -> Unit, properties: DialogProperties,
    tablet: Boolean = LocalTabletWorkspace.current, content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest, properties) { TabletPanelContent(tablet, content) }
}

@Composable
internal fun PanelViewport(tablet: Boolean, modifier: Modifier, content: @Composable BoxWithConstraintsScope.() -> Unit) {
    TabletPanelContent(tablet) {
        BoxWithConstraints(modifier, contentAlignment = Alignment.Center, content = content)
    }
}
