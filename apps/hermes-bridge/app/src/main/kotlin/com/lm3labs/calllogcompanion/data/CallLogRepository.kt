package com.lm3labs.calllogcompanion.data

import android.content.ContentResolver
import android.content.Context
import android.provider.CallLog
import com.lm3labs.calllogcompanion.domain.Call
import com.lm3labs.calllogcompanion.domain.CallDirectionMapper
import com.lm3labs.calllogcompanion.domain.CallLogAggregator
import com.lm3labs.calllogcompanion.domain.ContactSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class CallLogReadResult {
    data class Success(val summaries: List<ContactSummary>) : CallLogReadResult()
    data object Unavailable : CallLogReadResult()
}

class CallLogRepository(private val context: Context) {
    suspend fun readCallSummary(): CallLogReadResult = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.DATE,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
        )
        val resolver: ContentResolver = context.contentResolver
        try {
            resolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            ).use { cursor ->
                if (cursor == null) return@withContext CallLogReadResult.Unavailable

                val contactIndex = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val dateIndex = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val typeIndex = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val durationIndex = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)

                val calls = mutableListOf<Call>()
                while (cursor.moveToNext()) {
                    val contact = cursor.getString(contactIndex)
                    if (contact.isNullOrBlank()) continue
                    val dateMillis = cursor.getLong(dateIndex)
                    if (dateMillis <= 0L) continue
                    calls.add(
                        Call(
                            name = contact.trim(),
                            dateMillis = dateMillis,
                            direction = CallDirectionMapper.fromCallLogType(cursor.getInt(typeIndex)),
                            durationSeconds = maxOf(0L, cursor.getLong(durationIndex)),
                        ),
                    )
                }
                return@withContext CallLogReadResult.Success(CallLogAggregator().aggregate(calls))
            }
        } catch (_: SecurityException) {
            return@withContext CallLogReadResult.Unavailable
        } catch (_: RuntimeException) {
            return@withContext CallLogReadResult.Unavailable
        }
    }
}
