package com.lm3labs.automation

import android.os.SystemClock
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import org.junit.Assert.assertTrue
import org.junit.Test

class Sync : DeviceFlow() {
    @Test
    fun sync() {
        launch()
        openHome()
        startSync {
            visible(id("tv_status").textContains("Waiting to retry"), 30_000)
        }
        // WorkManager retries the rejected upload without another tap.
        completed(90_000)
        absent(id("progress_sync"))
        verifyHistory()
    }

    @Test
    fun cancellation() {
        // Continue from History in the same process while the receiver holds /archive.
        openHome()
        startSync {
            val connecting = id("tv_status").text("Connecting to receiver")
            visible(connecting, 10_000)
            visible(id("progress_sync"))
            // Connecting starts before TLS. Give the request time to reach the hold,
            // which the host independently verifies before releasing the response.
            SystemClock.sleep(1_000)
            visible(connecting)
            control("btn_cancel_sync").click()
        }
        visible(id("tv_status").textContains("Sync was cancelled"), 30_000)
    }

    @Test
    fun resume() {
        // The host has released the response and checked for uploads without restarting.
        visible(id("tv_status").textContains("Sync was cancelled"))
        control("btn_sync").click()
        completed(60_000)
    }

    @Test
    fun persistence() {
        launch()
        verifyHistory()
        control("nav_settings").click()
        control("open_receiver").click()
        visible(id("settings_receiver_saved").textContains("Stored and encrypted"))
        device.pressBack()
        openHome()
        scrollTo(id("tv_status"), Direction.UP, 60_000)
        startSync {
            // Both SMS share one encrypted page. Observe both ends of its read.
            for (processed in 0..1) {
                visible(text("Preparing sync.*$processed of 1 preparation steps"), 30_000)
                visible(id("progress_sync"))
            }
        }
        completed(60_000)
        absent(id("progress_sync"))
        absent(text(".*preparation steps.*"))
    }

    private fun openHome() {
        tapTab("nav_overview", "Home")
        scrollTo(id("btn_sync").enabled(true), Direction.UP, 60_000)
    }

    private fun verifyHistory() {
        tapTab("nav_synced", "History")
        // Don't match the Home completion message while the tab changes.
        visible(id("page_synced"))
        scrollTo(text(".*[Ss]uccessful.*"), Direction.DOWN, 30_000)
    }

    private fun tapTab(name: String, label: String) {
        val tab = control(name)
        assertTrue("Expected $label on $name",
            tab.contentDescription == label || tab.text == label || tab.hasObject(By.text(label)))
        tab.click()
    }

    private fun startSync(observe: () -> Unit) {
        // The progress animation can keep accessibility busy past a preparation phase.
        val config = Configurator.getInstance()
        val previous = config.getWaitForIdleTimeout()
        try {
            config.setWaitForIdleTimeout(100)
            control("btn_sync").click()
            observe()
        } finally {
            config.setWaitForIdleTimeout(previous)
        }
    }

    private fun completed(timeout: Long) {
        visible(id("tv_status").textContains("Sync completed successfully"), timeout)
    }
}
