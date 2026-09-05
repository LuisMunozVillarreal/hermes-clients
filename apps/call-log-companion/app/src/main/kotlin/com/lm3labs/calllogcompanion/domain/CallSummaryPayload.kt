package com.lm3labs.calllogcompanion.domain

import kotlinx.serialization.Serializable

@Serializable
data class UploadContact(
    val contact: String,
    val last_call_at: String,
    val last_direction: String,
    val call_count: Int,
)

@Serializable
data class UploadSmsMessage(
    val address: String,
    val body: String,
    val timestamp: String,
    val direction: String,
    val read: Boolean,
)

@Serializable
data class UploadPayload(
    val generated_at: String,
    val contacts: List<UploadContact> = emptyList(),
    val messages: List<UploadSmsMessage> = emptyList(),
)
