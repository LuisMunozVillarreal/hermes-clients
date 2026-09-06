package com.lm3labs.calllogcompanion.domain

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED,
    OTHER,
}

val CallDirection.serialized: String
    get() = when (this) {
        CallDirection.INCOMING -> "incoming"
        CallDirection.OUTGOING -> "outgoing"
        CallDirection.MISSED -> "missed"
        CallDirection.OTHER -> "other"
    }
