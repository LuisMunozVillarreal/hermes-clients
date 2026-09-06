package com.lm3labs.calllogcompanion.domain

import java.time.Instant

/** Single source of truth for the client↔receiver phone-data bounds. */
object PhoneDataContract {
    const val MAX_CONTACTS = 500
    const val MAX_CONTACT_NAME_LENGTH = 120
    const val MAX_SMS_MESSAGES = 500
    const val MAX_ADDRESS_LENGTH = 320
    const val MAX_BODY_LENGTH = 4000
    val MIN_UPLOAD_INSTANT: Instant = Instant.parse("2000-01-01T00:00:00Z")
}
