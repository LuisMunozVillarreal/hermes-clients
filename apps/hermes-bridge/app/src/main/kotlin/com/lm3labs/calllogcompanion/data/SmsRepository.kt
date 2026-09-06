package com.lm3labs.calllogcompanion.data

import android.content.ContentResolver
import android.content.Context
import android.provider.Telephony
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_SMS_MESSAGES
import com.lm3labs.calllogcompanion.domain.SmsDirectionMapper
import com.lm3labs.calllogcompanion.domain.SmsMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class SmsReadResult {
    data class Success(val messages: List<SmsMessage>) : SmsReadResult()
    data object Unavailable : SmsReadResult()
}

class SmsRepository(private val context: Context) {
    suspend fun readRecentMessages(): SmsReadResult = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            Telephony.Sms.BODY,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
        )
        val resolver: ContentResolver = context.contentResolver
        try {
            // TelephonyProvider's SmsProvider does not honor ContentResolver.QUERY_ARG_LIMIT
            // (it drops the argument), so the 500-message bound is enforced in the cursor loop
            // below rather than via a SQL LIMIT. Newest-first ordering means the loop stops
            // after ~500 rows in practice.
            resolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.TYPE} != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}",
                null,
                "${Telephony.Sms.DATE} DESC",
            ).use { cursor ->
                if (cursor == null) return@withContext SmsReadResult.Unavailable

                val bodyIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val addressIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val readIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.READ)

                val messages = mutableListOf<SmsMessage>()
                while (cursor.moveToNext() && messages.size < MAX_SMS_MESSAGES) {
                    val address = cursor.getString(addressIndex)
                    if (address.isNullOrBlank()) continue
                    val dateMillis = cursor.getLong(dateIndex)
                    if (dateMillis <= 0L) continue
                    messages.add(
                        SmsMessage(
                            body = cursor.getString(bodyIndex).orEmpty(),
                            address = address.trim(),
                            timestampMillis = dateMillis,
                            direction = SmsDirectionMapper.fromSmsType(cursor.getInt(typeIndex)),
                            read = cursor.getInt(readIndex) != 0,
                        ),
                    )
                }
                return@withContext SmsReadResult.Success(messages)
            }
        } catch (_: SecurityException) {
            return@withContext SmsReadResult.Unavailable
        } catch (_: RuntimeException) {
            return@withContext SmsReadResult.Unavailable
        }
    }
}
