package com.lm3labs.automation

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.regex.Pattern

abstract class DeviceFlow {
    protected val device: UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    protected val app = "com.lm3labs.hermesbridge.ci"
    protected val token: String get() = requireNotNull(InstrumentationRegistry.getArguments().getString("token"))

    protected fun id(name: String): BySelector = By.res(app, name)
    protected fun text(regex: String): BySelector = By.pkg(app).text(Pattern.compile(regex, Pattern.DOTALL))
    protected fun visible(selector: BySelector, timeout: Long = 15000): UiObject2 =
        device.wait(Until.findObject(selector), timeout)
            ?: throw AssertionError("Missing $selector in ${device.currentPackageName}")

    protected fun control(name: String): UiObject2 = visible(id(name).enabled(true))
    protected fun absent(selector: BySelector) {
        if (device.hasObject(selector)) throw AssertionError("Unexpected $selector")
    }

    protected fun launch() {
        val result = device.executeShellCommand(
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n $app/com.lm3labs.hermesbridge.conversations.WorkspaceLauncher"
        )
        check(result.contains("Status: ok")) { result }
    }

    protected fun restart() {
        device.executeShellCommand("am force-stop $app")
        launch()
    }

    protected fun scrollTo(selector: BySelector, direction: Direction, timeout: Long = 15000): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            device.findObject(selector)?.let { return it }
            try {
                val scroll = device.findObject(By.pkg(app).scrollable(true))
                if (scroll == null || !scroll.scroll(direction, 0.65f)) SystemClock.sleep(150)
            } catch (_: StaleObjectException) {
                // The page can be replaced while a receiver response arrives.
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Could not scroll $direction to $selector")
    }
}
