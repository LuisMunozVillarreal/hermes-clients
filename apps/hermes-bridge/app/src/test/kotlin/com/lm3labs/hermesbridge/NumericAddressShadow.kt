package com.lm3labs.hermesbridge

import java.net.InetAddress
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Robolectric's default shadow resolves hostnames, unlike Android's numeric-only API. */
@Implements(android.net.InetAddresses::class)
class NumericAddressShadow {
    companion object {
        @JvmStatic @Implementation
        fun parseNumericAddress(value: String): InetAddress {
            require(value.matches(Regex("[0-9.]+")) || (value.contains(':') && value.matches(Regex("[0-9a-fA-F:.]+"))))
            return try { InetAddress.getByName(value) } catch (_: Exception) { throw IllegalArgumentException() }
        }
    }
}
