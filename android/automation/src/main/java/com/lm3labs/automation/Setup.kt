package com.lm3labs.automation

import androidx.test.uiautomator.Direction
import java.util.regex.Pattern
import org.junit.Test

class Setup : DeviceFlow() {
    private val origin = "https://10.0.2.2:8443"

    @Test
    fun configuration() {
        launch()
        saveReceiver()
        device.pressBack()
        scrollTo(id("btn_live_voice"), Direction.DOWN).click()
        visible(id("voice_status"))
        control("voice_back").click()
        openSavedReceiver()
    }

    @Test
    fun bootstrap() {
        launch()
        saveReceiver()
    }

    @Test
    fun upgrade() {
        launch()
        openSavedReceiver()
        control("receiver_edit").click()
        visible(id("edit_base_origin").text(origin)).setText("https://192.168.99.99:8443")
        discardChanges(Direction.DOWN)
        verifySavedReceiver()

        // Leave the token blank to reuse the credential retained across the upgrade.
        control("receiver_edit").click()
        saveAndVerify()
        restart()
        openSavedReceiver()
    }

    @Test
    fun connection() {
        launch()
        openSavedReceiver()
        testConnection()
        verifySavedReceiver()
    }

    @Test
    fun rejection() {
        launch()
        openSavedReceiver()
        control("receiver_edit").click()
        control("edit_base_origin").setText("$origin/archive")
        tapSave()
        scrollTo(
            id("tv_settings_feedback").textStartsWith("Invalid origin. Use HTTPS without a path"),
            Direction.DOWN,
        )
        discardChanges(Direction.UP)

        control("receiver_edit").click()
        visible(id("edit_base_origin").text(origin))
        enterToken("incorrectreceivercredentialforacceptance")
        tapSave()
        scrollTo(
            id("tv_settings_feedback").textStartsWith("Not saved. Enter a private HTTPS origin and a valid bearer token"),
            Direction.DOWN,
            30_000,
        )
        scrollTo(id("btn_save").enabled(true), Direction.UP)

        // Kill the process with the rejected token still in the editor.
        restart()
        openSavedReceiver()
        testConnection()
    }

    private fun saveReceiver() {
        visible(id("btn_receiver_setup"), 60_000).click()
        visible(id("receiver_edit").text("Set up receiver")).click()
        // Accessibility text replacement doesn't open the keyboard.
        control("edit_base_origin").setText(origin)
        enterToken(token)
        saveAndVerify()
    }

    private fun enterToken(value: String) {
        scrollTo(id("edit_bearer_token").enabled(true), Direction.DOWN).setText(value)
    }

    private fun tapSave() {
        scrollTo(id("btn_save").enabled(true), Direction.DOWN).click()
    }

    private fun saveAndVerify() {
        tapSave()
        visible(id("tv_settings_feedback").textStartsWith("Configuration saved"), 30_000)
        verifySavedReceiver()
    }

    private fun openSavedReceiver() {
        control("nav_settings").click()
        control("open_receiver").click()
        verifySavedReceiver()
    }

    private fun verifySavedReceiver() {
        val saved = Pattern.compile("${Pattern.quote(origin)}.*Stored and encrypted.*", Pattern.DOTALL)
        scrollTo(id("settings_receiver_saved").text(saved), Direction.UP)
    }

    private fun discardChanges(direction: Direction) {
        scrollTo(id("settings_cancel_edit").enabled(true), direction).click()
        visible(text("(?i)Discard")).click()
    }

    private fun testConnection() {
        scrollTo(id("btn_test").enabled(true), Direction.DOWN).click()
        visible(id("tv_settings_feedback").textStartsWith("Connection test passed"), 30_000)
    }
}
