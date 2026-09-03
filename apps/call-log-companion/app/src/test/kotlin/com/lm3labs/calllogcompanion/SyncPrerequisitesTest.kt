package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.SyncPrerequisites
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPrerequisitesTest {
    @Test
    fun `sync requires call log access and valid config but not location access`() {
        val satisfied = SyncPrerequisites(
            hasReadPermission = true,
            hasValidConfig = true,
        )
        assertTrue(satisfied.isSatisfied())
        assertFalse(satisfied.copy(hasReadPermission = false).isSatisfied())
        assertFalse(satisfied.copy(hasValidConfig = false).isSatisfied())
    }
}
