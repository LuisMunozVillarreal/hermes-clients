package com.lm3labs.hermesbridge.vpn

import androidx.lifecycle.ViewModel
import com.wireguard.config.Config

/** In-memory only. No SavedStateHandle, Bundle, disk or autofill. */
class VpnDraft : ViewModel() {
    internal var values: Map<VpnField, String>? = null
    internal var original: Map<VpnField, String> = emptyMap()
    internal fun load(config: Config) {
        val iface = config.`interface`
        val peer = config.peers.single()
        values = mapOf(
            VpnField.PRIVATE_KEY to iface.keyPair.privateKey.toBase64(),
            VpnField.ADDRESSES to iface.addresses.joinToString(", "),
            VpnField.DNS to (iface.dnsServers.map { it.hostAddress.orEmpty() } + iface.dnsSearchDomains).joinToString(", "),
            VpnField.LISTEN_PORT to iface.listenPort.map { it.toString() }.orElse(""),
            VpnField.MTU to iface.mtu.map { it.toString() }.orElse(""),
            VpnField.PEER_PUBLIC_KEY to peer.publicKey.toBase64(),
            VpnField.PRESHARED_KEY to peer.preSharedKey.map { it.toBase64() }.orElse(""),
            VpnField.ENDPOINT to peer.endpoint.map { it.toString() }.orElse(""),
            VpnField.ALLOWED_IPS to peer.allowedIps.joinToString(", "),
            VpnField.KEEPALIVE to peer.persistentKeepalive.map { it.toString() }.orElse("")
        )
        original = values!!
    }
}
