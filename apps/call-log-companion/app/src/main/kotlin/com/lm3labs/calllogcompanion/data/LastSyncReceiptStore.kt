package com.lm3labs.calllogcompanion.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.lm3labs.calllogcompanion.domain.UploadPayload
import kotlinx.serialization.json.Json
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val RECEIPT_PREFS_NAME = "last_sync_receipt"
private const val PREF_PAYLOAD = "payload"

private val RECEIPT_JSON = Json { ignoreUnknownKeys = true }
private val RECEIPT_TIME_FORMATTER = DateTimeFormatter.ofPattern("d MMM uuuu, HH:mm", Locale.US)

data class LastSyncReceipt(val payload: UploadPayload)

data class LastSyncReceiptDisplay(
    val heading: String,
    val details: String,
)

@SuppressLint("UseKtx")
class LastSyncReceiptStore(
    context: Context,
    private val payloadProtector: TokenProtector = AndroidKeystoreTokenProtector(),
) {
    private val prefs = context.getSharedPreferences(RECEIPT_PREFS_NAME, Context.MODE_PRIVATE)

    fun saveSuccessfulPayload(payloadJson: String): Boolean {
        if (decodePayload(payloadJson) == null) return false
        val encrypted = runCatching { payloadProtector.encrypt(payloadJson) }.getOrNull() ?: return false
        return prefs.edit().putString(PREF_PAYLOAD, encrypted).commit()
    }

    fun load(): LastSyncReceipt? = prefs.getString(PREF_PAYLOAD, null)
        ?.let { envelope -> runCatching { payloadProtector.decrypt(envelope) }.getOrNull() }
        ?.let(::decodePayload)
        ?.let(::LastSyncReceipt)

    fun observe(): Flow<LastSyncReceipt?> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == PREF_PAYLOAD) trySend(load())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(load())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    private fun decodePayload(payloadJson: String): UploadPayload? = runCatching {
        RECEIPT_JSON.decodeFromString<UploadPayload>(payloadJson)
    }.getOrNull()
}

fun formatLastSyncReceipt(
    receipt: LastSyncReceipt,
    zoneId: ZoneId = ZoneId.systemDefault(),
): LastSyncReceiptDisplay {
    val payload = receipt.payload
    val generatedAt = formatReceiptInstant(payload.generated_at, zoneId)
    val count = payload.contacts.size
    val heading = "$generatedAt · $count ${if (count == 1) "contact" else "contacts"}"
    val details = if (payload.contacts.isEmpty()) {
        "No named contacts were included in this upload."
    } else {
        payload.contacts.joinToString(separator = "\n") { contact ->
            val direction = contact.last_direction.replaceFirstChar { it.titlecase(Locale.UK) }
            val calls = "${contact.call_count} ${if (contact.call_count == 1) "call" else "calls"}"
            "${contact.contact} · $direction · $calls · ${formatReceiptInstant(contact.last_call_at, zoneId)}"
        }
    }
    return LastSyncReceiptDisplay(heading, details)
}

private fun formatReceiptInstant(value: String, zoneId: ZoneId): String = runCatching {
    RECEIPT_TIME_FORMATTER.format(Instant.parse(value).atZone(zoneId))
}.getOrDefault(value)
