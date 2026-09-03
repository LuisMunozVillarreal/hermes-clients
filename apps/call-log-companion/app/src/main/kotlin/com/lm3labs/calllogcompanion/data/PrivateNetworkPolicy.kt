package com.lm3labs.calllogcompanion.data

import android.net.Network
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

fun isPrivateTunnelAddress(address: InetAddress): Boolean = when (address) {
    is Inet4Address -> {
        val bytes = address.address.map(Byte::toInt).map { it and 0xff }
        bytes[0] == 10 ||
            (bytes[0] == 172 && bytes[1] in 16..31) ||
            (bytes[0] == 192 && bytes[1] == 168)
    }
    is Inet6Address -> {
        val first = address.address[0].toInt() and 0xff
        first and 0xfe == 0xfc // RFC 4193 unique-local addresses (fc00::/7).
    }
    else -> false
}

class PrivateOnlyDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !isPrivateTunnelAddress(it) }) {
            throw UnknownHostException("destination is not private")
        }
        return addresses
    }
}

class NetworkPrivateDns(network: Network) : Dns {
    private val privateOnly = PrivateOnlyDns(
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                network.getAllByName(hostname).toList()
        },
    )

    override fun lookup(hostname: String): List<InetAddress> = privateOnly.lookup(hostname)
}
