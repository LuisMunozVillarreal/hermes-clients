package com.lm3labs.calllogcompanion.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsDirectionMapperTest {

    @Test
    fun `maps SMS type codes to incoming and outgoing`() {
        assertEquals(SmsDirection.INCOMING, SmsDirectionMapper.fromSmsType(1))
        assertEquals(SmsDirection.OUTGOING, SmsDirectionMapper.fromSmsType(2))
    }

    @Test
    fun `maps sent pipeline type codes to outgoing`() {
        assertEquals(SmsDirection.OUTGOING, SmsDirectionMapper.fromSmsType(4))
        assertEquals(SmsDirection.OUTGOING, SmsDirectionMapper.fromSmsType(5))
        assertEquals(SmsDirection.OUTGOING, SmsDirectionMapper.fromSmsType(6))
    }

    @Test
    fun `maps draft and unknown type codes to OTHER`() {
        assertEquals(SmsDirection.OTHER, SmsDirectionMapper.fromSmsType(0))
        assertEquals(SmsDirection.OTHER, SmsDirectionMapper.fromSmsType(3))
        assertEquals(SmsDirection.OTHER, SmsDirectionMapper.fromSmsType(-1))
    }
}
