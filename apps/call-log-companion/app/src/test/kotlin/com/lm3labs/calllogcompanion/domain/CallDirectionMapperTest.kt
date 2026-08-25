package com.lm3labs.calllogcompanion.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class CallDirectionMapperTest {

    @Test
    fun `maps CallLog type codes to directions`() {
        assertEquals(CallDirection.INCOMING, CallDirectionMapper.fromCallLogType(1))
        assertEquals(CallDirection.OUTGOING, CallDirectionMapper.fromCallLogType(2))
        assertEquals(CallDirection.MISSED, CallDirectionMapper.fromCallLogType(3))
    }

    @Test
    fun `maps unknown type codes to OTHER`() {
        assertEquals(CallDirection.OTHER, CallDirectionMapper.fromCallLogType(4))
        assertEquals(CallDirection.OTHER, CallDirectionMapper.fromCallLogType(7))
        assertEquals(CallDirection.OTHER, CallDirectionMapper.fromCallLogType(-1))
    }
}
