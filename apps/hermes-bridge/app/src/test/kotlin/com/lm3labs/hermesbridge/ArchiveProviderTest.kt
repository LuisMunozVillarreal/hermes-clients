package com.lm3labs.hermesbridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver

@org.robolectric.annotation.Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ArchiveProviderTest {
    @Test fun `all SMS pages include old recipientless drafts beyond five hundred`() = runBlocking {
        ShadowContentResolver.registerProviderInternal("sms", object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection!!
                val cursor = MatrixCursor(columns)
                val rows = if (order?.contains("DESC") == true) listOf(601L) else (1L..601L).filter { it > (args?.firstOrNull()?.toLong() ?: 0) }.take(64)
                rows.forEach { id -> cursor.addRow(columns.map { column -> when(column) {
                    "_id" -> id; "date" -> 1L; "address" -> null; "body" -> "draft-$id"; "type" -> 3; "read" -> 0; "status" -> -1; else -> null
                } }.toTypedArray()) }
                return cursor
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
        var total = 0
        ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone").read("sms") { page ->
            assertTrue(page.records.size <= 64)
            assertEquals(0, page.skipped)
            total += page.records.size
        }
        assertEquals(601, total)
    }
}
