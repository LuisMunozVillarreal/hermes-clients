package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.SyncFailure
import com.lm3labs.calllogcompanion.worker.receiptPersistenceFailure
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