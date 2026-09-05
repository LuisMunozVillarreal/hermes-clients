package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.SyncPrerequisites
import com.lm3labs.calllogcompanion.data.missingSyncPrerequisiteResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPrerequisitesTest {
    @Test
    fun `sync requires valid config and at least one data permission`() {
        val callOnly = SyncPrerequisites(
            hasCallLogPermission = true,
            hasSmsPermission = false,
            hasValidConfig = true,
        )
        assertTrue(callOnly.hasAnyDataPermission())
        assertTrue(callOnly.isSatisfied())
        assertTrue(callOnly.copy(hasSmsPermission = false).isSatisfied())

        val smsOnly = SyncPrerequisites(
            hasCallLogPermission = false,
            hasSmsPermission = true,
            hasValidConfig = true,
        )
        assertTrue(smsOnly.hasAnyDataPermission())
        assertTrue(smsOnly.isSatisfied())

        assertFalse(
            SyncPrerequisites(false, false, true).isSatisfied(),
        )
        assertFalse(callOnly.copy(hasValidConfig = false).isSatisfied())
    }

    @Test
    fun `missing any data permission is reported before missing configuration`() {
        assertEquals(
            R.string.status_denied,
            missingSyncPrerequisiteResource(
                SyncPrerequisites(
                    hasCallLogPermission = false,
                    hasSmsPermission = false,
                    hasValidConfig = false,
                ),
            ),
        )
        assertEquals(
            R.string.status_config_missing,
            missingSyncPrerequisiteResource(
                SyncPrerequisites(
                    hasCallLogPermission = true,
                    hasSmsPermission = false,
                    hasValidConfig = false,
                ),
            ),
        )
        assertEquals(
            R.string.status_config_missing,
            missingSyncPrerequisiteResource(
                SyncPrerequisites(
                    hasCallLogPermission = false,
                    hasSmsPermission = true,
                    hasValidConfig = false,
                ),
            ),
        )
    }
}
