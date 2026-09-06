package com.lm3labs.calllogcompanion.domain

enum class SmsDirection {
    INCOMING,
    OUTGOING,
    OTHER,
}

val SmsDirection.serialized: String
    get() = when (this) {
        SmsDirection.INCOMING -> "incoming"
        SmsDirection.OUTGOING -> "outgoing"
        SmsDirection.OTHER -> "other"
    }
