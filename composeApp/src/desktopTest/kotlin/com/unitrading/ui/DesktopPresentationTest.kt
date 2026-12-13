package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopPresentationTest {
    @Test fun widePositionsKeepTheCorrectSideOfTheMarketAndExistingActions() =
        runDesktopComposeUiTest(width = 1100, height = 480) {
            val broker = OfflineOrderBroker()
            val long = Position("long", broker.spec.symbol, Side.BUY, 300, 549_950, 0, marginMicros = 0)
            val short = long.copy(id = "short", side = Side.SELL)
            val account = AccountSnapshot("100", 25_000_000_000, positions = listOf(long, short))
            var protected: Position? = null
            setContent {
                CompositionLocalProvider(LocalFloatingUnit provides FloatingUnit.TICKS) {
                    TradingTheme {
                        TradeTerminal(broker, account, broker.market.value, null, false,
                            {}, {}, {}, { protected = it }, {}, {}, false, section = TerminalSection.POSITIONS)
                    }
                }
            }
            onNodeWithTag("position-long").assertTextContains("+2 ticks").assertTextContains(broker.spec.formatPrice(550000))
            onNodeWithTag("position-short").assertTextContains("-3 ticks").assertTextContains(broker.spec.formatPrice(550025))
            onNodeWithTag("protect-position-short").performClick()
            runOnIdle { assertEquals(short, protected) }
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun draftShortcutsRespectStepAndCapacityAndNeverSubmit() = runDesktopComposeUiTest {
        val broker = OfflineOrderBroker()
        val instrument = broker.spec.copy(minLotsHundredths = 200, lotStepHundredths = 200)
        val initial = OrderDraft(quantity = "4", side = Side.SELL, stopLoss = "5501.00")
        val draft = mutableStateOf(initial)
        setContent {
            TradingTheme {
                OrderQuantitySlider(instrument, draft.value, { draft.value = it }, true, QuantityCapacityState(600))
            }
        }
        onNodeWithTag("order-quantity-preset-100").assertDoesNotExist()
        onNodeWithTag("order-quantity-preset-300").assertDoesNotExist()
        onNodeWithTag("order-quantity-preset-1000").assertDoesNotExist()
        onNodeWithTag("order-quantity-preset-200").performClick().assertIsSelected()
        runOnIdle { assertEquals(initial.copy(quantity = "2"), draft.value) }
        onNodeWithTag("order-quantity-slider").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun settingsIndexRevealsTheExistingUnitAndLanguageControls() =
        runDesktopComposeUiTest(width = 1500, height = 920) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
            runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
            setContent { TradingScreen(runtime) }
            onNodeWithTag("terminal-floating-TICKS").performClick()
            waitUntil { runtime.tradingPreferences.preferences.value.floatingUnit == FloatingUnit.TICKS }
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("settings-language-CHINESE").assertIsDisplayed()
            onNodeWithTag("settings-floating-TICKS").assertIsDisplayed().assertIsSelected()
            onNodeWithTag("settings-nav-SETTINGS_ACCOUNT").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("settings-nav-SETTINGS_ACCOUNT").assertIsSelected()
        }
}
