package com.lm3labs.automation

import org.junit.Assert.assertTrue
import org.junit.Test

class Probe : DeviceFlow() {
    @Test fun failure() {
        launch()
        visible(text("Hermes Clients Emulator"))
        val sentinel = "RECORDING_FAILURE_SENTINEL_NOT_A_REAL_CONTROL"
        assertTrue(sentinel, device.hasObject(text(sentinel)))
    }
}
