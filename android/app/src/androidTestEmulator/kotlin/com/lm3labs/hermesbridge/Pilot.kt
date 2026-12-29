package com.lm3labs.hermesbridge

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert
import org.junit.Test

// The host owns app data, permissions and process restarts between instrumentation runs.
class Pilot {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext

    @Test
    fun bootstrap() {
        val token = requireNotNull(InstrumentationRegistry.getArguments().getString("token"))
        require(token.isNotBlank())
        launch()
        visible(id("btn_receiver_setup"), 60_000).click()
        visible(id("receiver_edit").text("Set up receiver")).click()
        // Accessibility text actions don't need to open or dismiss an IME.
        visible(id("edit_base_origin")).setText("https://10.0.2.2:8443")
        receiverControl("edit_bearer_token").setText(token)
        receiverControl("btn_save").click()
        verifyResult("Configuration saved")
    }

    @Test
    fun connection() {
        launch()
        visible(id("nav_settings")).click()
        visible(id("open_receiver")).click()
        visible(storedToken())
        receiverControl("btn_test").click()
        verifyResult("Connection test passed")
    }

    @Test
    fun failure() {
        launch()
        visible(id("open_workspace").text("Conversations"))
        Assert.fail("PILOT_SENTINEL")
    }

    private fun launch() {
        val intent = requireNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun id(name: String) = By.res(app.packageName, name)

    private fun visible(selector: BySelector, timeout: Long = 15_000): UiObject2 =
        device.wait(Until.findObject(selector), timeout)
            ?: throw AssertionError("Not visible after $timeout ms: $selector")

    private fun receiverControl(name: String): UiObject2 {
        val selector = id(name).enabled(true)
        repeat(3) {
            device.findObject(selector)?.let { return it }
            visible(id("settings_scroll")).scroll(Direction.DOWN, 0.5f)
        }
        return visible(selector)
    }

    private fun storedToken() = id("settings_receiver_saved").textContains("Stored and encrypted")

    private fun verifyResult(prefix: String) {
        visible(id("tv_settings_feedback").textStartsWith(prefix), 30_000)
        if (!device.hasObject(storedToken())) {
            visible(id("settings_scroll")).scroll(Direction.UP, 1f)
        }
        visible(storedToken())
    }
}
