package com.lm3labs.hermesbridge.vpn

import com.lm3labs.hermesbridge.R

internal enum class VpnField(val inputId: Int, val layoutId: Int, val errorId: Int, val required: Boolean) {
    PRIVATE_KEY(R.id.vpn_private_key_input, R.id.vpn_private_key_layout, R.string.vpn_error_private_key, true),
    ADDRESSES(R.id.vpn_addresses_input, R.id.vpn_addresses_layout, R.string.vpn_error_addresses, true),
    DNS(R.id.vpn_dns_input, R.id.vpn_dns_layout, R.string.vpn_error_dns, false),
    LISTEN_PORT(R.id.vpn_listen_port_input, R.id.vpn_listen_port_layout, R.string.vpn_error_listen_port, false),
    MTU(R.id.vpn_mtu_input, R.id.vpn_mtu_layout, R.string.vpn_error_mtu, false),
    PEER_PUBLIC_KEY(R.id.vpn_peer_public_key_input, R.id.vpn_peer_public_key_layout, R.string.vpn_error_peer_public_key, true),
    PRESHARED_KEY(R.id.vpn_preshared_key_input, R.id.vpn_preshared_key_layout, R.string.vpn_error_preshared_key, false),
    ENDPOINT(R.id.vpn_endpoint_input, R.id.vpn_endpoint_layout, R.string.vpn_error_endpoint, true),
    ALLOWED_IPS(R.id.vpn_allowed_ips_input, R.id.vpn_allowed_ips_layout, R.string.vpn_error_allowed_ips, true),
    KEEPALIVE(R.id.vpn_keepalive_input, R.id.vpn_keepalive_layout, R.string.vpn_error_keepalive, false);
}
