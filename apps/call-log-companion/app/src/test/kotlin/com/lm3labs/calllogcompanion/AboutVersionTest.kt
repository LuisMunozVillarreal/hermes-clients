package com.lm3labs.calllogcompanion

import org.junit.Assert.assertEquals
import org.junit.Test

class AboutVersionTest {
    @Test
    fun `about text identifies the installed build`() {
        assertEquals(
            "Version 1.8 (9)",
            formatInstalledVersion("1.8", 9),
        )
    }
}
