package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.data.SyncFailure
import com.lm3labs.hermesbridge.worker.receiptPersistenceFailure
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncReceiptResultTest {
    @Test
    fun `successful upload fails visibly when receipt cannot be persisted`() {
        assertEquals(null, receiptPersistenceFailure(receiptSaved = true))
        assertEquals(
            SyncFailure.RECEIPT_PERSISTENCE,
            receiptPersistenceFailure(receiptSaved = false),
        )
    }
}