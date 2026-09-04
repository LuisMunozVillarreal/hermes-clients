package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.SyncPrerequisites
import com.lm3labs.calllogcompanion.data.missingSyncPrerequisiteResource
import org.junit.Assert.assertEquals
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

    @Test
    fun `missing call log access is reported before missing configuration`() {
        assertEquals(
            R.string.status_denied,
            missingSyncPrerequisiteResource(
                SyncPrerequisites(hasReadPermission = false, hasValidConfig = false),
            ),
        )
        assertEquals(
            R.string.status_config_missing,
            missingSyncPrerequisiteResource(
                SyncPrerequisites(hasReadPermission = true, hasValidConfig = false),
            ),
        )
    }
}
