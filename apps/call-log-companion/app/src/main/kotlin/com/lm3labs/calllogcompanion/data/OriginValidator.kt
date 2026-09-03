package com.lm3labs.calllogcompanion.data

import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

private const val HTTPS_SCHEME = "https"
private const val MIN_ALLOWED_PORT = 1
private const val MAX_ALLOWED_PORT = 65535

private data class ParsedHostPort(val host: String, val port: Int?, val ipv6: Boolean)

data class OriginValidationResult(
    val normalized: String?,
    val isValid: Boolean,
    val message: String? = null,
)

fun normalizeHttpsOrigin(input: String): OriginValidationResult {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return invalidOrigin("empty")

    val uri = try {
        URI(trimmed)
    } catch (_: Exception) {
        return invalidOrigin("malformed")
    }
    if (!HTTPS_SCHEME.equals(uri.scheme, ignoreCase = true)) return invalidOrigin("scheme")
    if (uri.rawUserInfo != null) return invalidOrigin("credentials")
    if (!uri.rawPath.isNullOrEmpty()) return invalidOrigin("path")
    if (uri.rawQuery != null) return invalidOrigin("query")
    if (uri.rawFragment != null) return invalidOrigin("fragment")

    val authority = uri.rawAuthority ?: return invalidOrigin("host")
    val parsed = parseAuthority(authority) ?: return invalidOrigin("host")
    if (parsed.port != null && parsed.port !in MIN_ALLOWED_PORT..MAX_ALLOWED_PORT) {
        return invalidOrigin("port")
    }
    if (!isValidHost(parsed)) return invalidOrigin("host")

    val normalizedHost = if (parsed.ipv6) {
        "[${parsed.host.lowercase(Locale.ROOT)}]"
    } else {
        parsed.host.lowercase(Locale.ROOT)
    }
    val portSuffix = parsed.port?.takeUnless { it == 443 }?.let { ":$it" }.orEmpty()
    return OriginValidationResult("$HTTPS_SCHEME://$normalizedHost$portSuffix", true)
}

private fun invalidOrigin(reason: String) = OriginValidationResult(null, false, reason)

private fun parseAuthority(authority: String): ParsedHostPort? {
    if (authority.isBlank() || authority.contains('@') || authority.contains('%')) return null
    if (authority.startsWith('[')) {
        val closing = authority.indexOf(']')
        if (closing <= 1) return null
        val host = authority.substring(1, closing)
        val remainder = authority.substring(closing + 1)
        val port = when {
            remainder.isEmpty() -> null
            remainder.startsWith(':') && remainder.length > 1 -> remainder.substring(1).toIntOrNull()
            else -> return null
        }
        if (port == null && remainder.isNotEmpty()) return null
        return ParsedHostPort(host, port, ipv6 = true)
    }

    if (authority.count { it == ':' } > 1) return null
    val separator = authority.lastIndexOf(':')
    if (separator < 0) return ParsedHostPort(authority, null, ipv6 = false)
    val host = authority.substring(0, separator)
    val rawPort = authority.substring(separator + 1)
    if (host.isBlank() || rawPort.isBlank()) return null
    return ParsedHostPort(host, rawPort.toIntOrNull() ?: return null, ipv6 = false)
}

private fun isValidHost(parsed: ParsedHostPort): Boolean {
    if (parsed.ipv6) {
        return try {
            val address = InetAddress.getByName(parsed.host)
            address is Inet6Address && isPrivateTunnelAddress(address)
        } catch (_: Exception) {
            false
        }
    }
    if (parsed.host.all { it.isDigit() || it == '.' }) {
        if (!isValidIpv4(parsed.host)) return false
        return try {
            isPrivateTunnelAddress(InetAddress.getByName(parsed.host))
        } catch (_: Exception) {
            false
        }
    }
    return isValidDnsName(parsed.host)
}

private fun isValidIpv4(host: String): Boolean {
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() &&
            part.all(Char::isDigit) &&
            (part == "0" || !part.startsWith('0')) &&
            part.toIntOrNull() in 0..255
    }
}

private fun isValidDnsName(host: String): Boolean {
    if (host.length !in 1..253 || host.startsWith('.') || host.endsWith('.')) return false
    return host.split('.').all { label ->
        label.length in 1..63 &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }
    }
}
