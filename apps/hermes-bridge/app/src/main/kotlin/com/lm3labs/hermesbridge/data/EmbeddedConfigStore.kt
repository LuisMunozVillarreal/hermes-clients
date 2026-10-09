package com.lm3labs.hermesbridge.data

import android.annotation.SuppressLint
import android.content.Context
import com.wireguard.config.Config
import com.wireguard.config.Interface
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

@SuppressLint("UseKtx") // commit()'s Boolean is part of the persistence contract.
class EmbeddedConfigStore(
    context: Context,
    private val protector: TokenProtector = AndroidKeystoreTokenProtector("bridge_wireguard_v1"),
) {
    private val prefs = context.getSharedPreferences("embedded_wireguard", Context.MODE_PRIVATE)
    private val packageName = context.packageName

    fun beginMutation(): Long = synchronized(lock) { ++generation }

    fun isCurrentMutation(mutation: Long): Boolean = synchronized(lock) { mutation == generation }

    fun validateImport(input: InputStream): Config? {
        return try {
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (buffer.size() <= MAX_CONFIG_BYTES) {
                val count = input.read(chunk, 0, minOf(chunk.size, MAX_CONFIG_BYTES + 1 - buffer.size()))
                if (count < 0) break
                if (count == 0) return null
                buffer.write(chunk, 0, count)
            }
            val bytes = buffer.toByteArray()
            if (bytes.isEmpty() || bytes.size > MAX_CONFIG_BYTES) return null
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val parsed = Config.parse(text.byteInputStream())
            val iface = parsed.`interface`
            if (iface.includedApplications.isNotEmpty() || iface.excludedApplications.isNotEmpty()) return null
            if (iface.addresses.isEmpty() || parsed.peers.size != 1 ||
                parsed.peers.any { it.allowedIps.isEmpty() || !it.endpoint.isPresent }) return null
            val ownedInterface = Interface.Builder().addAddresses(iface.addresses)
                .addDnsServers(iface.dnsServers).addDnsSearchDomains(iface.dnsSearchDomains)
                .setKeyPair(iface.keyPair).includeApplication(packageName).apply {
                    iface.mtu.ifPresent { setMtu(it) }
                    iface.listenPort.ifPresent { setListenPort(it) }
                }.build()
            val owned = Config.Builder().setInterface(ownedInterface).addPeers(parsed.peers).build()
            owned
        } catch (_: Exception) { null }
    }

    fun importConfig(input: InputStream, mutation: Long): Boolean {
        val parsed = validateImport(input) ?: return false
        val envelope = try { protector.encrypt(parsed.toWgQuickString()) } catch (_: Exception) { return false }
        return synchronized(lock) {
            mutation == generation && prefs.edit().putString("config", envelope).putBoolean("enabled", prefs.getBoolean("enabled", false)).commit()
        }
    }

    fun load(): Config? = try {
        val envelope = prefs.all["config"] as? String ?: return null
        Config.parse(protector.decrypt(envelope).byteInputStream()).takeIf {
            it.`interface`.includedApplications == setOf(packageName) &&
                it.`interface`.excludedApplications.isEmpty() && it.peers.size == 1
        }
    } catch (_: Exception) { null } // Preserve ciphertext on transient Keystore failures.

    fun isEnabled(): Boolean = prefs.getBoolean("enabled", false)

    fun setEnabled(enabled: Boolean, mutation: Long): Boolean = synchronized(lock) {
        mutation == generation && prefs.edit().putBoolean("enabled", enabled).commit()
    }

    fun clear(mutation: Long): Boolean = synchronized(lock) {
        mutation == generation && prefs.edit().clear().commit()
    }

    companion object {
        const val MAX_CONFIG_BYTES = 65_536
        private val lock = Any()
        private var generation = 0L
    }
}
