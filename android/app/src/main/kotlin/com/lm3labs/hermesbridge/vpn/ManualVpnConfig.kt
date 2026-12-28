package com.lm3labs.hermesbridge.vpn

import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer

/** A transient draft only. Never stringify, persist, log or include in saved state. */
internal class ManualVpnConfig(private val values: Map<VpnField, String>) {
    class Validation(val config: Config?, val errors: Set<VpnField>)

    fun validate(): Validation {
        val errors = linkedSetOf<VpnField>()
        val iface = Interface.Builder()
        val peer = Peer.Builder()
        fun field(field: VpnField, parse: (String) -> Unit) {
            val raw = values[field].orEmpty()
            val value = raw.trim()
            try {
                require(raw.length <= 4096 && raw.none { char ->
                    Character.isISOControl(char) || Character.getType(char) in setOf(
                        Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt()
                    )
                })
                if (value.isEmpty() && !field.required) return
                require(value.isNotEmpty())
                if (field in setOf(VpnField.ADDRESSES, VpnField.DNS, VpnField.ALLOWED_IPS)) {
                    require(value.split(',').all { it.isNotBlank() })
                }
                parse(value)
            } catch (_: Exception) { errors.add(field) }
        }
        field(VpnField.PRIVATE_KEY) { iface.parsePrivateKey(it) }
        field(VpnField.ADDRESSES) { iface.parseAddresses(it) }
        field(VpnField.DNS) { iface.parseDnsServers(it) }
        field(VpnField.LISTEN_PORT) { iface.parseListenPort(it) }
        field(VpnField.MTU) { iface.parseMtu(it) }
        field(VpnField.PEER_PUBLIC_KEY) { peer.parsePublicKey(it) }
        field(VpnField.PRESHARED_KEY) { peer.parsePreSharedKey(it) }
        field(VpnField.ENDPOINT) { peer.parseEndpoint(it) }
        field(VpnField.ALLOWED_IPS) { peer.parseAllowedIPs(it) }
        field(VpnField.KEEPALIVE) { peer.parsePersistentKeepalive(it) }
        if (errors.isNotEmpty()) return Validation(null, errors)
        return Validation(Config.Builder().setInterface(iface.build()).addPeer(peer.build()).build(), emptySet())
    }
}
