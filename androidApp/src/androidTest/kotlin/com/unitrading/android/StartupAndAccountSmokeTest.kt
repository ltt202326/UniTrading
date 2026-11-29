package com.unitrading.android

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unitrading.app.*
import com.unitrading.ui.LicenseGate
import com.unitrading.ui.TradingScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Isolated test package, synthetic data only. Production credentials never enter this source. */
class StartupAndAccountSmokeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ui get() = inst.uiAutomation
    private fun node(text: String): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 35) ui.clearCache()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let(queue::add)
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (item.isVisibleToUser && (item.text?.toString()?.contains(text) == true ||
                    item.contentDescription?.toString()?.contains(text) == true)) return item
            for (i in 0 until item.childCount) item.getChild(i)?.let(queue::add)
        }
        return null
    }
    private fun await(text: String): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 120_000
        while (SystemClock.uptimeMillis() < end) {
            node(text)?.let { return it }
            SystemClock.sleep(100)
        }
        error("Expected screen element was not visible: $text")
    }
    private fun click(text: String) {
        val item = await(text)
        val bounds = Rect().also(item::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            check(ui.injectInputEvent(event, true)); event.recycle()
        }
        SystemClock.sleep(500)
    }
    private fun editable(): AccessibilityNodeInfo {
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let(queue::add)
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            if (item.isEditable && item.isVisibleToUser) return item
            for (i in 0 until item.childCount) item.getChild(i)?.let(queue::add)
        }
        error("License field not found")
    }
    @Test fun freshInstallAndRecordedActivationReachTheRealLogin() {
        check(inst.targetContext.packageName.endsWith(".credentialtest"))
        val store = AndroidCredentialStore(inst.targetContext, AndroidCredentialStore.LICENSE_FILE, AndroidCredentialStore.LICENSE_KEY_ALIAS)
        runBlocking { store.clear() }
        ActivityScenario.launch(MainActivity::class.java).use { await("输入授权码") }
        runBlocking { store.write("""{"activation":{"keyId":"${ProductionLicenseKeys.first().id}","activatedAtMs":0}}""") }
        ActivityScenario.launch(MainActivity::class.java).use { await("登录交易账户") }
    }
    @Test fun productionKeyReachesLoginOnTheReleaseBuild() {
        check(inst.targetContext.packageName.endsWith(".credentialtest"))
        val store = AndroidCredentialStore(inst.targetContext, AndroidCredentialStore.LICENSE_FILE, AndroidCredentialStore.LICENSE_KEY_ALIAS)
        runBlocking { store.clear() }
        ActivityScenario.launch(MainActivity::class.java).use {
            await("输入授权码")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "propfirmvip") }
            assertTrue(editable().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            click("验证并进入")
            await("登录交易账户")
        }
    }
    @Test fun syntheticKeyActivationAndAccountSwitching() {
        check(inst.targetContext.packageName.endsWith(".credentialtest"))
        val synthetic = "synthetic-public-test-key"
        val salt = ByteArray(16) { it.toByte() }
        val keySpec = PBEKeySpec(synthetic.toCharArray(), salt, 600_000, 256)
        val verifier = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
        keySpec.clearPassword()
        fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val key = LicenseKey("synthetic-test", hex(salt), 600_000, hex(verifier))
        val memory = object : CredentialStore {
            var value: String? = null
            override suspend fun read() = value
            override suspend fun write(value: String) { this.value = value }
            override suspend fun clear() { value = null }
        }
        val license = LicenseController(memory, OfflineLicenseVerifier(listOf(key)))
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { LicenseGate(license, runtime.theme) { TradingScreen(runtime) } } }
            await("输入授权码")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, synthetic) }
            assertTrue(editable().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            click("验证并进入")
            await("Atlas · 主账户")
            assertEquals(LicenseStatus.ACTIVE, license.state.value.status)
            assertFalse(memory.value.orEmpty().contains(synthetic))
            click("Atlas · 主账户")
            click("Atlas · 策略账户")
            await("Atlas · 策略账户")
            click("Atlas Demo")
            click("Meridian Demo")
            await("Meridian · 主账户")
            click("Meridian · 主账户")
            click("Meridian · 策略账户")
            await("Meridian · 策略账户")
        }
        val restored = LicenseController(memory, OfflineLicenseVerifier(listOf(key)))
        runBlocking { restored.load() }
        assertEquals(LicenseStatus.ACTIVE, restored.state.value.status)
    }
}
