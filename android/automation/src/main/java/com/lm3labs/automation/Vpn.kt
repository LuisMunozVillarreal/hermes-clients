package com.lm3labs.automation

import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import java.util.regex.Pattern
import org.junit.Test

class Vpn : DeviceFlow() {
    private val origin = "https://10.77.0.1:8443"

    @Test
    fun setup() {
        launch()
        visible(id("btn_receiver_setup"), 60_000)
        control("nav_settings").click()
        control("open_vpn").click()
        visible(id("vpn_saved_values").text("No saved VPN"))
        scrollTo(id("vpn_import_button").enabled(true), Direction.DOWN).click()
        chooseTunnelFile()
        visible(text("Save imported VPN\\?"))
        visible(By.res("android", "button1").enabled(true)).click()
        scrollTo(id("vpn_feedback"), Direction.UP)
        visible(
            id("vpn_feedback").textStartsWith("Configuration saved. Android VPN permission was granted."),
            30_000,
        )
        device.pressBack()

        control("open_receiver").click()
        visible(id("receiver_edit").text("Set up receiver")).click()
        // Accessibility text replacement leaves the keyboard closed.
        control("edit_base_origin").setText(origin)
        scrollTo(id("edit_bearer_token").enabled(true), Direction.DOWN).setText(token)
        scrollTo(id("btn_save").enabled(true), Direction.DOWN).click()
        visible(
            id("tv_settings_feedback").textStartsWith("Configuration saved. The bearer token remains encrypted"),
            90_000,
        )
        verifySavedReceiver()
    }

    @Test
    fun connection() {
        launch()
        testReceiver()
        visible(id("tv_settings_feedback").textStartsWith("Connection test passed."), 90_000)
    }

    @Test
    fun sync() {
        launch()
        syncFromHome()
    }

    @Test
    fun existing() {
        launch()
        syncFromHome()
    }

    @Test
    fun unavailable() {
        launch()
        testReceiver()
        visible(
            text("Receiver unreachable through the current route.*It was left unchanged.*")
                .res(app, "tv_settings_feedback"),
            90_000,
        )
    }

    private fun chooseTunnelFile() {
        // DocumentsUI can show bridge.conf in Recents or reopen Downloads directly.
        val file = By.text("bridge.conf")
        if (!device.wait(Until.hasObject(file), 3_000)) {
            visible(By.desc(Pattern.compile("Show roots|Show navigation drawer"))).click()
            visible(By.text("Downloads")).click()
        }
        visible(file).click()
    }

    private fun verifySavedReceiver() {
        val saved = text("${Pattern.quote(origin)}.*Stored and encrypted.*").res(app, "settings_receiver_saved")
        scrollTo(saved, Direction.UP)
    }

    private fun testReceiver() {
        control("nav_settings").click()
        control("open_receiver").click()
        verifySavedReceiver()
        scrollTo(id("btn_test").enabled(true), Direction.DOWN).click()
    }

    private fun syncFromHome() {
        visible(id("nav_overview").desc("Home").enabled(true)).click()
        visible(id("btn_sync").enabled(true), 30_000).click()
        visible(text(".*Sync completed successfully.*"), 90_000)
        absent(id("progress_sync"))
        visible(id("btn_sync"))
    }
}
